package sh.libre.scim.outbox;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import org.jboss.logging.Logger;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.utils.KeycloakModelUtils;

import sh.libre.scim.config.NodeSettings;
import sh.libre.scim.config.ScimSettings;
import sh.libre.scim.jpa.ScimOutboxRow;
import sh.libre.scim.core.OutboxSends;
import sh.libre.scim.core.exceptions.InvalidResponseFromScimEndpointException;
import sh.libre.scim.core.exceptions.ScimPropagationException;
import sh.libre.scim.storage.ScimStorageProviderFactory;

/**
 * Sends the outbox rows of the components whose lease this node holds. One
 * poll thread finds the work, and {@code dispatch-threads} worker threads
 * send it. One key always goes to the same worker thread, so the sends of
 * one resource never overlap.
 *
 * <p>A pass sends in three steps, each after the one before it ends: user
 * and group creates and replaces, then membership changes, then deletes. So
 * a membership PATCH finds the mapping of a user that the same pass created.
 */
public final class OutboxSender {

    private static final Logger LOGGER = Logger.getLogger(OutboxSender.class);

    /** The most rows that one pass reads for one component. */
    static final int BATCH_SIZE = 100;
    /** Failed tries before a row becomes failed. */
    static final int MAX_ATTEMPTS = Integer.getInteger("scim.outbox.maxAttempts", 10);
    /** More tries after a transient failure: about one day more at the 5 minute backoff. */
    static final int TRANSIENT_EXTRA_ATTEMPTS = 288;
    /**
     * The poll delay while rows wait for their coalesce time, and the longest
     * delay when there are none. After a pass that sent rows, the next pass
     * starts at once.
     */
    static final long BUSY_POLL_MS = 1_000;
    static final long IDLE_POLL_MS = 5_000;
    /** The longest backoff between two tries of one resource. */
    static final long MAX_BACKOFF_MS = 300_000;

    private static volatile OutboxSender instance;

    private final KeycloakSessionFactory factory;
    private final OutboxLease lease;
    private final List<ExecutorService> workers = new ArrayList<>();
    private final Thread poller;
    private final LongSupplier clock = System::currentTimeMillis;
    private final Object wakeLock = new Object();
    private boolean wakeRequested;
    private volatile boolean running = true;

    private OutboxSender(KeycloakSessionFactory factory, int threads) {
        this.factory = factory;
        this.lease = new OutboxLease(factory);
        for (int i = 0; i < threads; i++) {
            int n = i + 1;
            workers.add(Executors.newSingleThreadExecutor(r -> {
                var t = new Thread(r, "scim-outbox-" + n);
                t.setDaemon(true);
                return t;
            }));
        }
        poller = new Thread(this::pollLoop, "scim-outbox-poll");
        poller.setDaemon(true);
    }

    /** Starts the sender of this node, once. */
    public static synchronized void start(KeycloakSessionFactory factory) {
        if (instance != null) {
            return;
        }
        instance = new OutboxSender(factory, NodeSettings.require().dispatchThreads());
        instance.poller.start();
        LOGGER.infof("SCIM outbox sender started (node %s)", OutboxLease.NODE);
        if (System.getProperty("scim.outbox.maxAttempts") != null) {
            LOGGER.warnf("Test aid -Dscim.outbox.maxAttempts=%d is set: outbox rows fail after that many sends. "
                + "Leave it unset in production.", MAX_ATTEMPTS);
        }
    }

    /** Stops the sender and gives back its leases. A send in progress may end; its rows stay if it does not. */
    public static synchronized void stop() {
        var local = instance;
        if (local == null) {
            return;
        }
        instance = null;
        local.running = false;
        local.wake();
        local.workers.forEach(ExecutorService::shutdown);
        try {
            for (var w : local.workers) {
                w.awaitTermination(5, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        local.lease.releaseAll();
    }

    /** Asks the sender of this node to look for work now, for example after a commit that added rows. */
    public static void wakeUp() {
        var local = instance;
        if (local != null) {
            local.wake();
        }
    }

    /**
     * The rows of all components that wait to be sent now, or 0 when the
     * sender has not started. A row in its backoff does not count.
     */
    public static long pendingRows() {
        var local = instance;
        if (local == null) {
            return 0;
        }
        try {
            return KeycloakModelUtils.runJobInTransactionWithResult(local.factory,
                s -> store(s).dueCount(local.clock.getAsLong()));
        } catch (RuntimeException e) {
            LOGGER.debugf(e, "SCIM outbox: could not count the rows");
            return 0;
        }
    }

    /** How long the metrics reuse one count, so that a scrape costs at most one query in this time. */
    static final long COUNTS_TTL_MS = 5_000;
    private static volatile OutboxStore.Counts cachedCounts = new OutboxStore.Counts(0, 0, null);
    private static volatile long cachedAt;

    /**
     * The rows of all components, for the metrics. It reuses one count for
     * {@link #COUNTS_TTL_MS}. Before the sender starts, or when the count
     * fails, it gives the last count.
     */
    public static OutboxStore.Counts counts() {
        var local = instance;
        long now = System.currentTimeMillis();
        if (local != null && now - cachedAt >= COUNTS_TTL_MS) {
            cachedAt = now;
            try {
                cachedCounts = KeycloakModelUtils.runJobInTransactionWithResult(local.factory, s -> store(s).counts());
            } catch (RuntimeException e) {
                LOGGER.debugf(e, "SCIM outbox: could not count the rows");
            }
        }
        return cachedCounts;
    }

    private void wake() {
        synchronized (wakeLock) {
            wakeRequested = true;
            wakeLock.notifyAll();
        }
    }

    private void pollLoop() {
        long delay = BUSY_POLL_MS;
        while (running) {
            Found found = Found.NOTHING;
            try {
                found = pass();
            } catch (RuntimeException e) {
                LOGGER.warnf(e, "SCIM outbox: a pass failed; the next pass tries again");
            }
            if (found == Found.SENT && running) {
                continue;
            }
            delay = found == Found.WAITING ? BUSY_POLL_MS : Math.min(IDLE_POLL_MS, delay * 2);
            synchronized (wakeLock) {
                if (!wakeRequested && running) {
                    try {
                        wakeLock.wait(delay);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                if (wakeRequested) {
                    delay = BUSY_POLL_MS;
                }
                wakeRequested = false;
            }
        }
    }

    /** What a pass found: no rows, only rows that wait for their coalesce time, or rows that it sent. */
    enum Found { NOTHING, WAITING, SENT }

    /** One pass over the components with due rows. */
    Found pass() {
        long now = clock.getAsLong();
        List<String[]> due = KeycloakModelUtils.runJobInTransactionWithResult(factory, s -> store(s).dueComponents(now));
        Found found = Found.NOTHING;
        // shortcut: the components go one after the other, so a slow one delays the rest; send them in parallel if that matters.
        for (var ids : due) {
            if (running && lease.hold(ids[1], now)) {
                var one = sendComponent(ids[0], ids[1]);
                found = one.compareTo(found) > 0 ? one : found;
            }
        }
        return found;
    }

    /**
     * @param attempts the failed tries so far of each key, the most of its rows
     * @param bulkCreate whether the component sends user creates in /Bulk requests
     */
    private record Batch(List<OutboxWork.Send> sends, boolean bulkCreate, Map<OutboxWork.Key, Integer> attempts) {}

    private Found sendComponent(String realmId, String componentId) {
        long now = clock.getAsLong();
        Batch batch = KeycloakModelUtils.runJobInTransactionWithResult(factory, s -> {
            var realm = s.realms().getRealm(realmId);
            var component = realm == null ? null : realm.getComponent(componentId);
            if (component == null || !ScimStorageProviderFactory.ID.equals(component.getProviderId())) {
                // The foreign keys remove the rows of a removed component. This only covers the time until then.
                return null;
            }
            var settings = ScimSettings.of(component);
            // A membership row waits groups-coalesce-seconds, so that one PATCH carries more changes. The
            // query leaves out the rows that still wait, so they do not fill the batch and hold back the rest.
            var rows = store(s).ready(componentId, now, now - settings.groupsCoalesceSeconds() * 1000L, BATCH_SIZE);
            var attempts = new HashMap<OutboxWork.Key, Integer>();
            rows.forEach(r -> attempts.merge(OutboxWork.Key.of(r), r.getAttempts(), Math::max));
            return new Batch(OutboxWork.collapse(rows), settings.usersBulkCreate(), attempts);
        });
        if (batch == null) {
            return Found.NOTHING;
        }
        if (batch.sends().isEmpty()) {
            // The component has due rows, and all of them wait for their coalesce time.
            return Found.WAITING;
        }
        var creates = new ArrayList<OutboxWork.Upsert>();
        var upserts = new ArrayList<OutboxWork.Send>();
        var members = new ArrayList<OutboxWork.Send>();
        var deletes = new ArrayList<OutboxWork.Send>();
        for (var send : batch.sends()) {
            switch (send) {
                // Its PATCHes need the mappings of the users that this pass creates.
                case OutboxWork.Upsert u when ScimOutboxRow.LDAP_GROUPS.equals(u.key().type()) -> members.add(u);
                case OutboxWork.Upsert u when batch.bulkCreate() && ScimOutboxRow.USER.equals(u.key().type())
                    && ScimOutboxRow.CREATE.equals(u.op()) -> creates.add(u);
                case OutboxWork.Upsert u -> upserts.add(u);
                case OutboxWork.Delete d -> deletes.add(d);
                case OutboxWork.Members m -> members.add(m);
            }
        }
        var bulk = creates.isEmpty() ? CompletableFuture.completedFuture(null)
            : CompletableFuture.runAsync(() -> sendBulk(realmId, componentId, creates, batch.attempts()), workers.get(0));
        runStep(realmId, componentId, upserts, batch.attempts());
        try {
            bulk.join();
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "SCIM outbox: a bulk create of component %s did not end", componentId);
        }
        runStep(realmId, componentId, members, batch.attempts());
        runStep(realmId, componentId, deletes, batch.attempts());
        return Found.SENT;
    }

    /**
     * Sends user creates in /Bulk requests. The mappings of the users that the
     * server created commit in any case. When a user failed, all rows are tried
     * again: a user that has a mapping is then skipped.
     */
    private void sendBulk(String realmId, String componentId, List<OutboxWork.Upsert> creates,
            Map<OutboxWork.Key, Integer> attempts) {
        var ids = creates.stream().map(u -> u.key().resourceId()).toList();
        int failed;
        try {
            failed = KeycloakModelUtils.runJobInTransactionWithResult(factory, s -> {
                var realm = s.realms().getRealm(realmId);
                var component = realm == null ? null : realm.getComponent(componentId);
                int n = 0;
                if (component != null) {
                    s.getContext().setRealm(realm);
                    n = OutboxSends.bulkCreateUsers(s, realm, component, ids);
                }
                if (n == 0) {
                    var store = store(s);
                    creates.forEach(u -> {
                        store.deleteCovered(u);
                        store.delete(u.rowIds());
                    });
                }
                return n;
            });
        } catch (RuntimeException e) {
            creates.forEach(u -> failed(componentId, u, attempts.getOrDefault(u.key(), 0), e));
            return;
        }
        if (failed > 0) {
            var e = new IllegalStateException(failed + " of " + ids.size() + " users failed in the /Bulk create");
            creates.forEach(u -> failed(componentId, u, attempts.getOrDefault(u.key(), 0), e));
        }
    }

    /** Sends the sends on the worker threads, one key to one thread, and waits for all of them. */
    private void runStep(String realmId, String componentId, List<OutboxWork.Send> sends,
            Map<OutboxWork.Key, Integer> attempts) {
        if (sends.isEmpty()) {
            return;
        }
        var futures = new ArrayList<CompletableFuture<Void>>(sends.size());
        for (var send : sends) {
            var worker = workers.get(Math.floorMod(send.key().hashCode(), workers.size()));
            int tries = attempts.getOrDefault(send.key(), 0);
            futures.add(CompletableFuture.runAsync(() -> sendOne(realmId, componentId, send, tries), worker));
        }
        try {
            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).join();
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "SCIM outbox: a send step of component %s did not end", componentId);
        }
    }

    /** Sends one key. Success deletes its rows, and the rows they make redundant, in the same transaction. Failure counts a try. */
    void sendOne(String realmId, String componentId, OutboxWork.Send send, int attempts) {
        try {
            KeycloakModelUtils.runJobInTransaction(factory, s -> {
                var realm = s.realms().getRealm(realmId);
                if (realm != null) {
                    s.getContext().setRealm(realm);
                    var component = realm.getComponent(componentId);
                    if (component != null) {
                        OutboxSends.perform(s, realm, component, send);
                    }
                }
                var store = store(s);
                // An older row of the key that waits for its backoff can undo this
                // send later. Drop the older rows that this send covers.
                store.deleteCovered(send);
                store.delete(send.rowIds());
            });
        } catch (RuntimeException e) {
            failed(componentId, send, attempts, e);
        }
    }

    /**
     * Counts a failed try of {@code send}: its rows wait for their backoff, or become failed.
     * After a 429 or 503 with a {@code Retry-After}, all ready rows of the component wait too.
     */
    private void failed(String componentId, OutboxWork.Send send, int attempts, RuntimeException e) {
        long now = clock.getAsLong();
        long pauseUntil = pauseUntil(e, now);
        try {
            KeycloakModelUtils.runJobInTransaction(factory, s -> {
                var store = store(s);
                store.fail(send.rowIds(), describe(e), Math.max(now + backoffMs(attempts), pauseUntil), maxAttempts(e));
                store.compact(send.key());
                if (pauseUntil > now) {
                    store.pause(componentId, pauseUntil);
                }
            });
        } catch (RuntimeException e2) {
            LOGGER.warnf(e2, "SCIM outbox: could not count the failed try of %s", send.key());
        }
        LOGGER.warnf("SCIM outbox: %s %s of component %s failed; it is tried again later: %s",
            send.key().type(), send.key().resourceId(), componentId, describe(e));
    }

    /**
     * The time until which the component waits after {@code e}: now plus the
     * {@code Retry-After} of a 429 or 503 answer, at most {@link #MAX_BACKOFF_MS}.
     * 0 when {@code e} asks for no wait.
     */
    static long pauseUntil(Throwable e, long now) {
        for (var t = e; t != null; t = t.getCause()) {
            if (t instanceof InvalidResponseFromScimEndpointException r && r.retryAfter() != null
                    && (r.httpStatus() == 429 || r.httpStatus() == 503)) {
                return now + Math.min(MAX_BACKOFF_MS, Math.max(0, r.retryAfter().toMillis()));
            }
        }
        return 0;
    }

    /** The failed sends after which rows become failed. A server outage does not make them failed for about a day. */
    static int maxAttempts(Throwable e) {
        for (var t = e; t != null; t = t.getCause()) {
            if (t instanceof ScimPropagationException p) {
                return p.isTransient() ? MAX_ATTEMPTS + TRANSIENT_EXTRA_ATTEMPTS : MAX_ATTEMPTS;
            }
        }
        return MAX_ATTEMPTS;
    }

    /** Exponential: 1 s, 2 s, 4 s, ... up to {@link #MAX_BACKOFF_MS}. */
    static long backoffMs(int attempts) {
        return Math.min(MAX_BACKOFF_MS, 1_000L << Math.min(attempts, 20));
    }

    static String describe(Throwable e) {
        String message = e.getMessage();
        return e.getClass().getSimpleName() + (message == null ? "" : ": " + message);
    }

    private static OutboxStore store(KeycloakSession session) {
        return new OutboxStore(session.getProvider(JpaConnectionProvider.class).getEntityManager());
    }
}
