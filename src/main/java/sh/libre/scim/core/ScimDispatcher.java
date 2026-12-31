package sh.libre.scim.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import org.jboss.logging.Logger;
import org.keycloak.component.ComponentModel;
import org.keycloak.models.AbstractKeycloakTransaction;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.KeycloakTransaction;
import org.keycloak.models.ModelException;
import org.keycloak.models.UserModel;
import org.keycloak.models.utils.KeycloakModelUtils;
import org.keycloak.storage.UserStorageUtil;

import sh.libre.scim.config.NodeSettings;
import sh.libre.scim.config.ScimSettings;
import sh.libre.scim.core.exceptions.ScimPropagationException;
import sh.libre.scim.storage.ScimStorageProviderFactory;

public class ScimDispatcher implements AutoCloseable {
    public static final String SCOPE_USER = "user";
    public static final String SCOPE_GROUP = "group";
    private static final String ROLLBACK_VETO = ScimDispatcher.class.getName() + ".rollback-veto";

    final private KeycloakSession session;
    private static final Logger LOGGER = Logger.getLogger(ScimDispatcher.class);
    /**
     * Cache of {@link ScimClient}s keyed by SCIM provider component id.
     *
     * <p>Construction of a {@link ScimClient} is non-trivial: it builds an
     * Apache HttpClient pool, configures auth headers, and instantiates a
     * resilience4j RetryRegistry. Doing that on every event scales linearly
     * with event volume — for a 10k-user federation sync, 10k client setups.
     * Caching by component id within a dispatcher's lifetime collapses that
     * to one client per (dispatcher, component) pair.
     *
     * <p>Lifetime: the dispatcher is owned by an {@link sh.libre.scim.event.ScimEventListenerProvider}
     * (one per Keycloak session), or an {@link sh.libre.scim.ldap.ScimLdapStorageMapper}
     * (one per LDAP-mapper instance, also per-session).
     * Each owner must call {@link #close()} when done so the HTTP clients
     * are released.
     */
    private final Map<String, ScimClient> clients = new HashMap<>();

    /*
     * Worker pool for runAsync. It is JVM-global: all dispatchers and sessions
     * share it. Its threads are daemons, so they do not block JVM shutdown.
     * The node options dispatch-threads, dispatch-queue-capacity and
     * dispatch-block-warn-seconds size it (see NodeSettings).
     *
     * The queue is bounded. It caps the waiting tasks, and so the memory, at
     * the capacity, whatever the sync size. When the queue is full,
     * BlockingPolicy blocks the producer instead of growing the queue.
     */
    private static final ThreadFactory THREAD_FACTORY = new ThreadFactory() {
        private final AtomicInteger counter = new AtomicInteger();
        @Override
        public Thread newThread(Runnable r) {
            var t = new Thread(r, "scim-dispatch-" + counter.incrementAndGet());
            t.setDaemon(true);
            return t;
        }
    };

    /** Tasks submitted to the pool and not yet finished, queued or running. */
    private static final AtomicInteger PENDING = new AtomicInteger();
    /** The part of PENDING that {@link #submit} counts for each component. */
    private static final ComponentCounter PENDING_BY_COMPONENT = new ComponentCounter();

    /** True once the node stops. A new task then runs on the caller's thread, not in a queue. */
    private static volatile boolean draining;
    private static final AtomicBoolean DRAIN_STARTED = new AtomicBoolean();
    /** Tasks that failed while the node drained. */
    private static final AtomicInteger DRAIN_FAILURES = new AtomicInteger();

    private static volatile BlockingPolicy backpressurePolicy;
    private static volatile ThreadPoolExecutor asyncExecutor;

    /**
     * The worker pool. The first call builds it from the node settings. Before
     * the event listener factory has run init, this throws, so no work runs
     * with settings the operator did not choose.
     */
    private static ThreadPoolExecutor executor() {
        var local = asyncExecutor;
        if (local != null) {
            return local;
        }
        synchronized (ScimDispatcher.class) {
            if (asyncExecutor == null) {
                var settings = NodeSettings.require();
                int threads = settings.dispatchThreads();
                int capacity = settings.dispatchQueueCapacity();
                backpressurePolicy = new BlockingPolicy(capacity, settings.dispatchBlockWarnSeconds() * 1000L);
                asyncExecutor = new ThreadPoolExecutor(
                    threads, threads,
                    0L, TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(capacity),
                    THREAD_FACTORY,
                    backpressurePolicy) {
                    @Override
                    public void execute(Runnable task) {
                        if (draining) {
                            // Nobody drains the queue after this, so the task must not wait in it.
                            task.run();
                            return;
                        }
                        // One counter around the whole task. The pool's own queue size and
                        // active count leave a gap while a worker takes a task.
                        PENDING.incrementAndGet();
                        try {
                            super.execute(() -> {
                                try {
                                    task.run();
                                } finally {
                                    PENDING.decrementAndGet();
                                }
                            });
                        } catch (RuntimeException e) {
                            PENDING.decrementAndGet();
                            throw e;
                        }
                    }
                };
                ScimMetrics.bindDispatchExecutor(asyncExecutor);
            }
            return asyncExecutor;
        }
    }

    /**
     * Async SCIM work on this node not yet finished: tasks in the dispatch
     * pool, operations in the bulk lane, and changes in the group lane.
     * Zero means this node has no SCIM call in progress or waiting.
     * Integration tests wait for zero before they check that a call did not
     * occur.
     */
    public static int pendingAsyncWork() {
        return PENDING.get() + ScimBulkLane.pendingOps() + ScimGroupLane.pendingOps();
    }

    /** The part of {@link #pendingAsyncWork()} that is for one component. */
    public static int pendingAsyncWork(String componentId) {
        return PENDING_BY_COMPONENT.get(componentId) + ScimBulkLane.pendingOps(componentId)
            + ScimGroupLane.pendingOps(componentId);
    }

    /** Submits the work of one component to the pool, and counts it for that component. */
    private static void submit(String componentId, Runnable task) {
        PENDING_BY_COMPONENT.increment(componentId);
        try {
            executor().submit(() -> {
                try {
                    task.run();
                } finally {
                    PENDING_BY_COMPONENT.decrement(componentId);
                }
            });
        } catch (RuntimeException e) {
            PENDING_BY_COMPONENT.decrement(componentId);
            throw e;
        }
    }

    /** Whether the node drains its queues because it stops. */
    static boolean draining() {
        return draining;
    }

    /** Counts {@code tasks} as failed, if the node drains. A failure before the drain does not count. */
    static void countDrainFailure(int tasks) {
        if (draining) {
            DRAIN_FAILURES.addAndGet(tasks);
        }
    }

    /** What a drain did. A task is one dispatch task or one bulk create. */
    record DrainResult(int queued, int sent, int dropped) {}

    /**
     * Drains the SCIM queues once, when the node stops. Only the reconcile
     * factory calls this, from its close(). Keycloak closes that factory
     * before the providers in its dependsOn(), so the drain runs while they
     * are open. The close order of a factory with no dependsOn() is not
     * fixed, so no other factory may call this.
     *
     * <p>It stops the intake first: a new task runs on the caller's thread.
     * Then it waits up to {@code shutdown-drain-seconds} for the queues to
     * empty. A task that fails in that time is not retried. The next changed
     * users sync repairs what the drain did not send.
     */
    public static void drainOnShutdown() {
        if (!DRAIN_STARTED.compareAndSet(false, true)) {
            return;
        }
        int seconds;
        try {
            seconds = NodeSettings.require().shutdownDrainSeconds();
        } catch (IllegalStateException e) {
            return; // the node never started, so nothing is queued
        }
        if (seconds == 0) {
            return;
        }
        draining = true;
        if (pendingAsyncWork() == 0) {
            return;
        }
        LOGGER.infof("SCIM shutdown drain: %d queued tasks, waiting up to %d s", pendingAsyncWork(), seconds);
        var result = drain(ScimDispatcher::pendingAsyncWork, DRAIN_FAILURES::get, seconds * 1000L);
        if (result.dropped() == 0) {
            LOGGER.infof("SCIM shutdown drain: %d queued tasks sent", result.sent());
        } else {
            LOGGER.warnf("SCIM shutdown drain: %d of %d queued tasks sent, %d dropped. The next changed users "
                + "sync sends what was dropped.", result.sent(), result.queued(), result.dropped());
        }
    }

    /** Ends a drain, so that a unit test leaves the pool as it found it. */
    static void endDrainForTest() {
        draining = false;
        DRAIN_STARTED.set(false);
    }

    /**
     * Waits until {@code pending} is zero or the time limit ends. A task still
     * pending at the limit, or one that failed, counts as dropped.
     */
    static DrainResult drain(IntSupplier pending, IntSupplier failures, long limitMillis) {
        int queued = pending.getAsInt();
        int failedBefore = failures.getAsInt();
        long deadline = System.nanoTime() + limitMillis * 1_000_000L;
        while (pending.getAsInt() > 0 && System.nanoTime() < deadline) {
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        int left = Math.max(0, pending.getAsInt());
        int done = Math.max(0, queued - left);
        int failed = Math.min(done, failures.getAsInt() - failedBefore);
        return new DrainResult(queued, done - failed, left + failed);
    }

    /**
     * Count of back-pressure WARN events emitted by the dispatch pool, for
     * operational visibility (a rising count means a slow/wedged SCIM sink is
     * throttling syncs). {@link ScimMetrics} exports it to {@code /metrics}.
     */
    public static long backpressureWarnings() {
        var policy = backpressurePolicy;
        return policy == null ? 0 : policy.blockedWarnings();
    }

    /**
     * Submit a task to the shared SCIM worker pool. Same pool that
     * {@link #runAsync} uses; consumers can compose {@link CompletableFuture}s
     * around it for parallel-with-await patterns (e.g. the reconciler's
     * batch-delete path needs to fire N deletes in parallel and only return
     * after all complete).
     */
    public static java.util.concurrent.CompletableFuture<Void> dispatchAsync(Runnable task) {
        return java.util.concurrent.CompletableFuture.runAsync(task, executor());
    }

    public ScimDispatcher(KeycloakSession session) {
        this.session = session;
    }

    /** The component is on, and it propagates this scope ("user" or "group"). */
    private static boolean scopeEnabled(ComponentModel m, String scope) {
        var s = ScimSettings.of(m);
        return s.enabled() && (SCOPE_USER.equals(scope) ? s.usersEnabled() : s.groupsEnabled());
    }

    public void run(String scope, Consumer<ScimClient> f) {
        session.getContext().getRealm().getComponentsStream()
                .filter(m -> {
                    return ScimStorageProviderFactory.ID.equals(m.getProviderId()) && scopeEnabled(m, scope);
                })
                .forEach(m -> runOne(m, f));
    }

    public void runOne(ComponentModel m, Consumer<ScimClient> f) {
        LOGGER.debugf("%s %s %s %s", m.getId(), m.getName(), m.getProviderId(), m.getProviderType());
        // This runs inside the caller's request, so a person waits for it.
        var client = clients.computeIfAbsent(m.getId(), id -> ScimClient.forInteractive(m, session));
        try {
            f.accept(client);
        } catch (ScimPropagationException e) {
            boolean rollback = switch (ScimSettings.of(m).adminOnFailure()) {
                case UNDO_CHANGE -> true;
                // Unlike sync-on-failure, this still counts a 429 as critical: isTransient() has no throttle carve-out here.
                case UNDO_IF_TEMPORARY -> e.isTransient();
                default -> false;
            };
            if (rollback) {
                LOGGER.errorf(e, "SCIM critical-path failure on component %s (%s); marking rollback-only and vetoing commit",
                    m.getId(), m.getName());
                requireRollback(e);
            } else {
                LOGGER.warnf(e, "SCIM dispatch failed on component %s (%s)", m.getId(), m.getName());
            }
        } catch (Exception e) {
            LOGGER.errorf(e, "SCIM dispatch failed on component %s (%s)", m.getId(), m.getName());
        }
    }

    /**
     * Requests normal rollback and prevents endpoints from explicitly committing
     * the transaction anyway. Keycloak's transaction manager does not consult
     * its rollback-only flag in commit(), but rolls back all enlisted resources
     * when a prepare participant fails, before committing the main participants.
     * One veto is shared by every dispatcher in this request's session.
     */
    private void requireRollback(ScimPropagationException failure) {
        var transactions = session.getTransactionManager();
        transactions.setRollbackOnly();
        if (session.getAttribute(ROLLBACK_VETO) != null) {
            return;
        }
        transactions.enlistPrepare(new AbstractKeycloakTransaction() {
            @Override
            protected void commitImpl() {
                throw new ModelException("SCIM propagation failed; refusing to commit the Keycloak change", failure);
            }

            @Override
            protected void rollbackImpl() {
                // Normal rollback already undoes the actual persistence work.
            }
        });
        session.setAttribute(ROLLBACK_VETO, Boolean.TRUE);
    }

    /**
     * Submits SCIM operations for asynchronous execution on a worker pool.
     *
     * <p>Caller returns immediately. Each matching SCIM provider component
     * gets one queued task; the task runs on a worker thread, opens its own
     * Keycloak session via {@code runJobInTransaction}, looks up the
     * component, and invokes {@code op} with a freshly-constructed
     * {@link ScimClient} bound to that worker session.
     *
     * <p>Why async at all: 98% of per-call cost is the SCIM HTTP send
     * (~43ms in our perf measurement). Serializing thousands of these
     * inside the user-import path makes 10k-user syncs take ~7 minutes.
     * With 8 workers in parallel, we approach (request_rate / pool_size)
     * scaling — typically an order-of-magnitude throughput improvement.
     *
     * <p>Trade-off: {@code op} runs in a different session and transaction
     * than the caller. The {@link BiConsumer} receives the worker's session
     * so it can re-fetch any model objects it needs by id rather than
     * relying on captured references. If the caller's transaction rolls
     * back, the worker may still execute (already-fired). Mappings saved
     * by the worker commit independently. This is consistent with the
     * plugin's existing fail-open posture.
     *
     * <p>For synchronous fan-out (e.g., the reconciler endpoint, where the
     * caller wants a result count), use {@link #run} instead.
     */
    public void runAsync(String scope, BiConsumer<ScimClient, KeycloakSession> op) {
        var realm = session.getContext().getRealm();
        var realmId = realm.getId();
        // Snapshot matching component ids in the caller's session — accessing
        // them from the worker via a new session is fine (re-read) but doing
        // the filter here keeps the worker thin and avoids one JPA query per
        // worker.
        List<String> componentIds = realm.getComponentsStream()
            .filter(m -> ScimStorageProviderFactory.ID.equals(m.getProviderId())
                && scopeEnabled(m, scope))
            .map(ComponentModel::getId)
            .toList();
        if (componentIds.isEmpty()) return;
        KeycloakSessionFactory factory = session.getKeycloakSessionFactory();

        // Defer submission until the caller's transaction commits. Submitting
        // immediately would have workers open their own sessions BEFORE the
        // caller's writes are committed, so the worker's
        // session.users().getUserById(...) sees a stale (typically empty)
        // database state — exactly what broke the LDAP-import tests when
        // this was naive submit-on-call. enlistAfterCompletion only fires
        // commit() on success; rollback() skips submission so we don't
        // dispatch SCIM ops for users the caller decided not to persist.
        enlistAfterUserCache(new KeycloakTransaction() {
            private volatile boolean done = false;

            @Override public void begin() {}

            @Override
            public void commit() {
                submitToComponents(factory, realmId, componentIds, op);
                done = true;
            }

            @Override
            public void rollback() {
                LOGGER.debugf("scim async skipped for %d component(s): caller transaction rolled back",
                    componentIds.size());
                done = true;
            }

            @Override public void setRollbackOnly() {}
            @Override public boolean getRollbackOnly() { return false; }
            @Override public boolean isActive() { return !done; }
        });
    }

    /**
     * Runs {@code op} once per component on the worker pool, each in its own
     * session and transaction, with the realm set in the session context.
     * Call it only after the caller's transaction has committed, so that the
     * workers see the caller's writes.
     */
    static void submitToComponents(KeycloakSessionFactory factory, String realmId,
            List<String> componentIds, BiConsumer<ScimClient, KeycloakSession> op) {
        for (String componentId : componentIds) {
            submit(componentId, () -> {
                try {
                    KeycloakModelUtils.runJobInTransaction(factory, workerSession -> {
                        var workerRealm = workerSession.realms().getRealm(realmId);
                        if (workerRealm == null) {
                            LOGGER.warnf("scim async: realm %s gone", realmId);
                            return;
                        }
                        workerSession.getContext().setRealm(workerRealm);
                        var component = workerRealm.getComponent(componentId);
                        if (component == null
                            || !ScimStorageProviderFactory.ID.equals(component.getProviderId())) {
                            LOGGER.debugf("scim async: component %s gone", componentId);
                            return;
                        }
                        op.accept(new ScimClient(component, workerSession), workerSession);
                    });
                } catch (RuntimeException e) {
                    countDrainFailure(1);
                    LOGGER.errorf(e, "scim async dispatch failed for component %s", componentId);
                }
            });
        }
    }

    /**
     * Tells the commit-time send that the LDAP mapper handles this user, so
     * the internal membership events of its import are not sent twice.
     */
    public void markHandledByLdap(RealmModel realm, String userId) {
        PendingChanges.handledByLdap(session, realm, userId);
    }

    /**
     * Route a federation-imported user CREATE. Per users-enabled component:
     * users-bulk-create → submit an id-only op to the bulk lane on commit; otherwise →
     * the existing per-op create worker. Mirrors runAsync's afterCompletion deferral
     * (rollback → skip). Does NOT reuse runAsync (which would re-include bulk
     * components and double-create). Payload is built in the worker, not eagerly
     * (the import thread lacks the user's email/name until the attribute mappers run).
     */
    public void dispatchUserCreate(UserModel user) {
        var realm = session.getContext().getRealm();
        String realmId = realm.getId();
        String userId = user.getId();

        var components = realm.getComponentsStream()
            .filter(m -> ScimStorageProviderFactory.ID.equals(m.getProviderId())
                && scopeEnabled(m, SCOPE_USER))
            .toList();
        if (components.isEmpty()) return;

        var bulkOps = new ArrayList<BulkUserOp>();
        var perOpComponentIds = new ArrayList<String>();
        for (var component : components) {
            if (ScimSettings.of(component).usersBulkCreate()) {
                bulkOps.add(new BulkUserOp(realmId, component.getId(), userId));
            } else {
                perOpComponentIds.add(component.getId());
            }
        }

        KeycloakSessionFactory factory = session.getKeycloakSessionFactory();
        var laneRef = bulkOps.isEmpty() ? null : ScimBulkLane.get(session);

        enlistAfterUserCache(new KeycloakTransaction() {
            private volatile boolean done = false;

            @Override public void begin() {}

            @Override
            public void commit() {
                for (var op : bulkOps) {
                    laneRef.submit(op);
                }
                for (var componentId : perOpComponentIds) {
                    submit(componentId, () -> {
                        try {
                            KeycloakModelUtils.runJobInTransaction(factory, ws -> {
                                var wr = ws.realms().getRealm(realmId);
                                if (wr == null) return;
                                ws.getContext().setRealm(wr);
                                var component = wr.getComponent(componentId);
                                if (component == null
                                    || !ScimStorageProviderFactory.ID.equals(component.getProviderId())) return;
                                var u = ws.users().getUserById(wr, userId);
                                if (u == null) return;
                                new ScimClient(component, ws).create(UserAdapter::new, u);
                            });
                        } catch (RuntimeException e) {
                            countDrainFailure(1);
                            LOGGER.errorf(e, "scim dispatchUserCreate failed for component %s", componentId);
                        }
                    });
                }
                done = true;
            }

            @Override
            public void rollback() {
                LOGGER.debugf("scim dispatchUserCreate skipped for %d bulk + %d per-op component(s): "
                    + "caller transaction rolled back",
                    bulkOps.size(), perOpComponentIds.size());
                done = true;
            }

            @Override public void setRollbackOnly() {}
            @Override public boolean getRollbackOnly() { return false; }
            @Override public boolean isActive() { return !done; }
        });
    }

    /**
     * Enlists {@code tx} as an after-completion transaction that runs after
     * this session's user-cache invalidation.
     *
     * <p>Keycloak runs after-completion transactions in enlistment order, and
     * the user cache session enlists its invalidation when it is first
     * created. The LDAP sync update path calls the mappers' {@code
     * onImportUserFromLDAP} before it first touches the user cache (to evict
     * the user), so without this the worker submitted by {@code tx} can read
     * the user from the cache before the invalidation runs and push stale
     * state (e.g. {@code active=true} for a user just disabled in LDAP).
     * Creating the cache session first puts its invalidation ahead of
     * {@code tx}.
     */
    private void enlistAfterUserCache(KeycloakTransaction tx) {
        enlistAfterUserCache(session, tx);
    }

    /** As {@link #enlistAfterUserCache(KeycloakTransaction)}, for a caller that holds only the session. */
    static void enlistAfterUserCache(KeycloakSession session, KeycloakTransaction tx) {
        UserStorageUtil.userCache(session);
        session.getTransactionManager().enlistAfterCompletion(tx);
    }

    /**
     * Asks for one role refresh of every SCIM component in the realm that has
     * enabled=true and users-enabled=true. The request is made after the
     * caller's transaction commits, so the refresh reads the change it serves.
     * A rollback makes no request.
     */
    public void requestRoleRefresh() {
        var scheduler = RoleRefreshScheduler.current();
        if (scheduler == null) {
            return;
        }
        var realm = session.getContext().getRealm();
        var realmId = realm.getId();
        List<String> componentIds = realm.getComponentsStream()
            .filter(RoleRefreshScheduler::refreshable)
            .map(ComponentModel::getId)
            .toList();
        if (componentIds.isEmpty()) {
            return;
        }
        session.getTransactionManager().enlistAfterCompletion(new KeycloakTransaction() {
            private volatile boolean done = false;

            @Override public void begin() {}

            @Override
            public void commit() {
                componentIds.forEach(id -> scheduler.request(realmId, id));
                done = true;
            }

            @Override
            public void rollback() {
                done = true;
            }

            @Override public void setRollbackOnly() {}
            @Override public boolean getRollbackOnly() { return false; }
            @Override public boolean isActive() { return !done; }
        });
    }

    @Override
    public void close() {
        clients.clear();
    }
}
