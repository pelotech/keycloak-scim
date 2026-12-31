package sh.libre.scim.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import org.jboss.logging.Logger;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.utils.KeycloakModelUtils;

import sh.libre.scim.config.NodeSettings;
import sh.libre.scim.storage.ScimStorageProviderFactory;

/**
 * Collects group membership changes, so that one request carries many
 * changes to one group. It has the shape of {@link ScimBulkLane}: daemon
 * workers, bounded queues, a full queue that blocks the caller, and a count
 * in the pending work.
 *
 * <p>Each worker has its own queue. One group always goes to the same
 * worker, so the changes to one group stay in order. A worker takes the
 * first change, waits up to {@code groups-coalesce-seconds}, and then takes
 * all queued changes. It sends the state that the database has at send
 * time, not the queued changes. See {@link ScimClient#sendMembershipBatch}.
 */
final class ScimGroupLane {

    private static final Logger LOGGER = Logger.getLogger(ScimGroupLane.class);

    /**
     * One membership change, about 200 bytes.
     *
     * @param waitSeconds the component's groups-coalesce-seconds when the change was queued
     */
    record Item(String realmId, String componentId, String groupId, String userId, boolean isAdd,
                int waitSeconds) {}

    private static volatile ScimGroupLane instance;

    static ScimGroupLane get(KeycloakSession session) {
        var local = instance;
        if (local == null) {
            synchronized (ScimGroupLane.class) {
                local = instance;
                if (local == null) {
                    local = production(session.getKeycloakSessionFactory());
                    instance = local;
                }
            }
        }
        return local;
    }

    private final List<BlockingQueue<Item>> queues = new ArrayList<>();
    private final int capacity;
    private final long blockWarnMs;
    private final AtomicLong blockedWarnings = new AtomicLong();
    /** Changes submitted and not yet sent, queued or in a batch in progress. */
    private final AtomicInteger pending = new AtomicInteger();
    private final ComponentCounter pendingByComponent = new ComponentCounter();
    /** Sends the changes to one group. */
    private final Consumer<List<Item>> groupSink;

    private ScimGroupLane(int threads, int capacity, long blockWarnMs, Consumer<List<Item>> groupSink) {
        this.capacity = capacity;
        this.blockWarnMs = blockWarnMs;
        this.groupSink = groupSink;
        for (int i = 0; i < threads; i++) {
            var queue = new ArrayBlockingQueue<Item>(capacity);
            queues.add(queue);
            var t = new Thread(() -> consumeLoop(queue), "scim-group-" + (i + 1));
            t.setDaemon(true);
            t.start();
        }
    }

    private static ScimGroupLane production(KeycloakSessionFactory factory) {
        var settings = NodeSettings.require();
        return new ScimGroupLane(settings.dispatchThreads(), settings.dispatchQueueCapacity(),
            settings.dispatchBlockWarnSeconds() * 1000L, items -> sendGroup(factory, items));
    }

    static ScimGroupLane forTest(int threads, int capacity, Consumer<List<Item>> sink) {
        return new ScimGroupLane(threads, capacity, 10_000L, sink);
    }

    /** Changes not yet sent in the production lane, or 0 before its first use. */
    static int pendingOps() {
        var local = instance;
        return local == null ? 0 : local.pending.get();
    }

    /** Changes of one component not yet sent in the production lane, or 0 before its first use. */
    static int pendingOps(String componentId) {
        var local = instance;
        return local == null ? 0 : local.pendingByComponent.get(componentId);
    }

    int pending() {
        return pending.get();
    }

    long blockedWarnings() {
        return blockedWarnings.get();
    }

    /** The worker of a group. The same group always gets the same worker. */
    int workerOf(Item item) {
        return Math.floorMod(Objects.hash(item.componentId(), item.groupId()), queues.size());
    }

    /** Queues a change. A full queue blocks the caller. It never drops a change. */
    void submit(Item item) {
        if (ScimDispatcher.draining()) {
            // Nobody drains the queue after this, so the change must not wait in it.
            sendBatch(List.of(item));
            return;
        }
        pending.incrementAndGet();
        pendingByComponent.increment(item.componentId());
        try {
            BackpressureSupport.blockingPut(queues.get(workerOf(item)), item, blockWarnMs, capacity,
                blockedWarnings, () -> false);
        } catch (InterruptedException e) {
            pending.decrementAndGet();
            pendingByComponent.decrement(item.componentId());
            Thread.currentThread().interrupt();
            throw new RejectedExecutionException("interrupted submitting to the SCIM group lane", e);
        } catch (RuntimeException e) {
            pending.decrementAndGet();
            pendingByComponent.decrement(item.componentId());
            throw e;
        }
    }

    private void consumeLoop(BlockingQueue<Item> queue) {
        while (true) {
            var batch = new ArrayList<Item>();
            try {
                batch.add(queue.take());
                awaitMore(queue, batch.get(0).waitSeconds() * 1000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            // The queue capacity bounds the batch.
            queue.drainTo(batch);
            try {
                sendBatch(batch);
            } finally {
                pending.addAndGet(-batch.size());
                pendingByComponent.decrementAll(batch, Item::componentId);
            }
        }
    }

    /**
     * Waits for more changes. A drain ends the wait, so that the node can stop.
     * A full queue ends it too: a longer wait cannot make the batch larger, and
     * the callers that wait for space are admin requests.
     */
    private static void awaitMore(BlockingQueue<Item> queue, long millis) throws InterruptedException {
        long deadline = System.nanoTime() + millis * 1_000_000L;
        while (!ScimDispatcher.draining() && queue.remainingCapacity() > 0 && System.nanoTime() < deadline) {
            Thread.sleep(Math.max(1, Math.min(50, (deadline - System.nanoTime()) / 1_000_000L)));
        }
    }

    /** Sends each group of the batch. A failed group does not stop the others. */
    private void sendBatch(List<Item> batch) {
        for (var group : byGroup(batch)) {
            try {
                groupSink.accept(group);
            } catch (RuntimeException e) {
                ScimDispatcher.countDrainFailure(group.size());
                LOGGER.errorf(e, "SCIM group lane: %d membership changes of group %s on component %s failed",
                    group.size(), group.get(0).groupId(), group.get(0).componentId());
            }
        }
    }

    /** The batch split by realm, component, and group, in the order of the first change of each. */
    static List<List<Item>> byGroup(List<Item> batch) {
        Map<List<String>, List<Item>> groups = new LinkedHashMap<>();
        for (var item : batch) {
            groups.computeIfAbsent(List.of(item.realmId(), item.componentId(), item.groupId()),
                k -> new ArrayList<>()).add(item);
        }
        return new ArrayList<>(groups.values());
    }

    /** Sends the changes to one group in a new transaction, if the realm and the component still exist. */
    private static void sendGroup(KeycloakSessionFactory factory, List<Item> items) {
        var first = items.get(0);
        KeycloakModelUtils.runJobInTransaction(factory, session -> {
            var realm = session.realms().getRealm(first.realmId());
            if (realm == null) {
                return;
            }
            session.getContext().setRealm(realm);
            var component = realm.getComponent(first.componentId());
            if (component == null || !ScimStorageProviderFactory.ID.equals(component.getProviderId())) {
                return;
            }
            new ScimClient(component, session).sendMembershipBatch(GroupAdapter::new, first.groupId(), items);
        });
    }
}
