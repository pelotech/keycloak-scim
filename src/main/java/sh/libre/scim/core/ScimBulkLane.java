package sh.libre.scim.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import org.jboss.logging.Logger;
import org.keycloak.component.ComponentModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.utils.KeycloakModelUtils;

import sh.libre.scim.config.NodeSettings;
import sh.libre.scim.config.ScimSettings;
import sh.libre.scim.storage.ScimStorageProviderFactory;

/**
 * Batched user-create lane: a bounded queue of create ops drained by N daemon
 * workers. Each worker takes up to {@code bulk-drain-size} ops, groups them by
 * component, and sends each group in SCIM /Bulk requests of at most that
 * component's {@code users-bulk-batch-size} ops. Producer back-pressure when
 * full (shared {@link BackpressureSupport}); never drops. JVM-global, mirroring
 * {@link ScimDispatcher}'s executor. The node settings size it.
 */
final class ScimBulkLane implements AutoCloseable {

    private static final Logger LOGGER = Logger.getLogger(ScimBulkLane.class);

    private static volatile ScimBulkLane instance;

    static ScimBulkLane get(KeycloakSession session) {
        var local = instance;
        if (local == null) {
            synchronized (ScimBulkLane.class) {
                local = instance;
                if (local == null) {
                    local = production(session.getKeycloakSessionFactory());
                    instance = local;
                }
            }
        }
        return local;
    }

    private final BlockingQueue<BulkUserOp> queue;
    private final int batchSize;
    private final int capacity;
    private final long blockWarnMs;
    private final AtomicLong blockedWarnings = new AtomicLong();
    /** Operations submitted and not yet sent, queued or in a batch in progress. */
    private final AtomicInteger pending = new AtomicInteger();
    private final ComponentCounter pendingByComponent = new ComponentCounter();
    private final Consumer<List<BulkUserOp>> componentGroupSink;
    private final List<Thread> workers = new ArrayList<>();
    private volatile boolean running = true;

    private ScimBulkLane(int batchSize, int threads, int capacity, long blockWarnMs,
                         Consumer<List<BulkUserOp>> componentGroupSink) {
        this.batchSize = batchSize;
        this.capacity = capacity;
        this.blockWarnMs = blockWarnMs;
        this.queue = new ArrayBlockingQueue<>(capacity);
        this.componentGroupSink = componentGroupSink;
        for (int i = 0; i < threads; i++) {
            var t = new Thread(this::consumeLoop, "scim-bulk-" + (i + 1));
            t.setDaemon(true);
            t.start();
            workers.add(t);
        }
    }

    private static ScimBulkLane production(KeycloakSessionFactory factory) {
        var settings = NodeSettings.require();
        return new ScimBulkLane(settings.bulkDrainSize(), settings.dispatchThreads(),
            settings.dispatchQueueCapacity(), settings.dispatchBlockWarnSeconds() * 1000L,
            group -> sendGroup(factory, group));
    }

    static ScimBulkLane forTest(int batchSize, int threads, Consumer<List<BulkUserOp>> sink) {
        return new ScimBulkLane(batchSize, threads, Math.max(batchSize * 4, 64), 10_000L, sink);
    }

    /** Operations not yet sent in the production lane, or 0 before its first use. */
    static int pendingOps() {
        var local = instance;
        return local == null ? 0 : local.pending();
    }

    /** Operations of one component not yet sent in the production lane, or 0 before its first use. */
    static int pendingOps(String componentId) {
        var local = instance;
        return local == null ? 0 : local.pendingByComponent.get(componentId);
    }

    /** Operations waiting in the production lane queue, or 0 before its first use. */
    static int queuedOps() {
        var local = instance;
        return local == null ? 0 : local.queue.size();
    }

    /** Back-pressure warnings of the production lane, or 0 before its first use. */
    static long backpressureWarnings() {
        var local = instance;
        return local == null ? 0 : local.blockedWarnings();
    }

    int pending() { return pending.get(); }

    void submit(BulkUserOp op) {
        if (ScimDispatcher.draining()) {
            // Nobody drains the queue after this, so the op must not wait in it.
            sendOnCaller(op);
            return;
        }
        pending.incrementAndGet();
        pendingByComponent.increment(op.componentId());
        try {
            BackpressureSupport.blockingPut(queue, op, blockWarnMs, capacity, blockedWarnings, () -> !running);
        } catch (InterruptedException e) {
            pending.decrementAndGet();
            pendingByComponent.decrement(op.componentId());
            Thread.currentThread().interrupt();
            throw new RejectedExecutionException("interrupted submitting to SCIM bulk lane", e);
        } catch (RuntimeException e) {
            pending.decrementAndGet();
            pendingByComponent.decrement(op.componentId());
            throw e;
        }
    }

    private void sendOnCaller(BulkUserOp op) {
        try {
            componentGroupSink.accept(List.of(op));
        } catch (RuntimeException e) {
            LOGGER.errorf(e, "scim bulk lane: 1 operation for component %s failed", op.componentId());
        }
    }

    private void consumeLoop() {
        while (running) {
            List<BulkUserOp> batch;
            try {
                BulkUserOp first = queue.take();
                batch = new ArrayList<>(batchSize);
                batch.add(first);
                queue.drainTo(batch, batchSize - 1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            try {
                Map<String, List<BulkUserOp>> byComponent =
                    batch.stream().collect(Collectors.groupingBy(BulkUserOp::componentId));
                // A failed group must not drop the groups of other components.
                for (var group : byComponent.values()) {
                    try {
                        componentGroupSink.accept(group);
                    } catch (RuntimeException e) {
                        ScimDispatcher.countDrainFailure(group.size());
                        LOGGER.errorf(e, "scim bulk lane: %d operations for component %s failed",
                            group.size(), group.get(0).componentId());
                    }
                }
            } finally {
                pending.addAndGet(-batch.size());
                pendingByComponent.decrementAll(batch, BulkUserOp::componentId);
            }
        }
    }

    /**
     * Sends one component's group in chunks of that component's
     * users-bulk-batch-size, capped at the server's maxOperations, each chunk
     * in its own transaction. A failed chunk does not undo the mappings of the
     * chunks before it, and does not stop the chunks after it.
     */
    private static void sendGroup(KeycloakSessionFactory factory, List<BulkUserOp> group) {
        int[] batchSize = {0};
        withComponent(factory, group, (session, component) ->
            batchSize[0] = new ScimClient(component, session).serverCapabilities()
                .batchSize(ScimSettings.of(component).usersBulkBatchSize()));
        for (var chunk : chunks(group, batchSize[0])) {
            try {
                withComponent(factory, chunk, (session, component) ->
                    new ScimClient(component, session).bulkCreateUsers(chunk));
            } catch (RuntimeException e) {
                ScimDispatcher.countDrainFailure(chunk.size());
                LOGGER.errorf(e, "scim bulk lane: a chunk of %d operations for component %s failed",
                    chunk.size(), chunk.get(0).componentId());
            }
        }
    }

    /** Splits {@code ops} into lists of at most {@code size} ops. No lists when size is 0. */
    static List<List<BulkUserOp>> chunks(List<BulkUserOp> ops, int size) {
        var result = new ArrayList<List<BulkUserOp>>();
        for (int from = 0; size > 0 && from < ops.size(); from += size) {
            result.add(ops.subList(from, Math.min(ops.size(), from + size)));
        }
        return result;
    }

    /** Runs {@code job} in a transaction, when the group's realm and component still exist. */
    private static void withComponent(KeycloakSessionFactory factory, List<BulkUserOp> group,
            BiConsumer<KeycloakSession, ComponentModel> job) {
        String realmId = group.get(0).realmId();
        String componentId = group.get(0).componentId();
        KeycloakModelUtils.runJobInTransaction(factory, session -> {
            var realm = session.realms().getRealm(realmId);
            if (realm == null) return;
            session.getContext().setRealm(realm);
            var component = realm.getComponent(componentId);
            if (component == null || !ScimStorageProviderFactory.ID.equals(component.getProviderId())) {
                return;
            }
            job.accept(session, component);
        });
    }

    long blockedWarnings() { return blockedWarnings.get(); }

    @Override
    public void close() {
        running = false;
        workers.forEach(Thread::interrupt);
    }
}
