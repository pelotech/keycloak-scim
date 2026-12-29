package sh.libre.scim.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import sh.libre.scim.config.NodeSettings;
import sh.libre.scim.core.ScimGroupLane.Item;

class ScimGroupLaneTest {

    /** Waits until the condition is true, or fails after {@code seconds}. */
    private static void awaitTrue(int seconds, BooleanSupplier condition) {
        long deadline = System.nanoTime() + seconds * 1_000_000_000L;
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("condition within %d s", seconds).isLessThan(deadline);
            java.util.concurrent.locks.LockSupport.parkNanos(10_000_000L);
        }
    }

    private static Item item(String groupId, String userId, boolean isAdd, int waitSeconds) {
        return new Item("realm-1", "comp-1", groupId, userId, isAdd, waitSeconds);
    }

    @Test
    void oneGroupAlwaysGoesToOneWorker() {
        var lane = ScimGroupLane.forTest(4, 10, batch -> {});
        var workers = IntStream.range(0, 50)
            .mapToObj(i -> lane.workerOf(item("g1", "u" + i, i % 2 == 0, 0)))
            .distinct()
            .toList();
        assertThat(workers).hasSize(1);
    }

    @Test
    void theWorkerWaitsAndSendsTheChangesToOneGroupTogether() {
        var batches = Collections.synchronizedList(new ArrayList<List<Item>>());
        var lane = ScimGroupLane.forTest(1, 100, batches::add);

        for (int i = 0; i < 20; i++) {
            lane.submit(item("g1", "u" + i, true, 1));
        }

        awaitTrue(5, () -> lane.pending() == 0);
        assertThat(batches).hasSize(1);
        assertThat(batches.get(0)).hasSize(20);
    }

    @Test
    void aDrainEndsTheWaitAndSendsNewChangesOnTheCallersThread() {
        var sentOn = Collections.synchronizedList(new ArrayList<Thread>());
        var lane = ScimGroupLane.forTest(1, 10, batch -> sentOn.add(Thread.currentThread()));
        lane.submit(item("g1", "u1", true, 60));
        NodeSettings.install(NodeSettings.read(k -> "shutdown-drain-seconds".equals(k) ? "5" : null, k -> null));
        try {
            ScimDispatcher.drainOnShutdown();

            // The worker stops its 60-second wait and sends.
            awaitTrue(5, () -> lane.pending() == 0);
            lane.submit(item("g1", "u2", true, 60));

            assertThat(sentOn).hasSize(2);
            assertThat(sentOn.get(1)).isSameAs(Thread.currentThread());
        } finally {
            ScimDispatcher.endDrainForTest();
            NodeSettings.install(NodeSettings.read(k -> null, k -> null));
        }
    }

    @Test
    void aBatchIsSplitByGroupInTheOrderOfTheFirstChange() {
        var batch = List.of(item("g2", "u1", true, 0), item("g1", "u2", true, 0), item("g2", "u3", false, 0));
        var groups = ScimGroupLane.byGroup(batch);
        assertThat(groups).hasSize(2);
        assertThat(groups.get(0)).extracting(Item::userId).containsExactly("u1", "u3");
        assertThat(groups.get(1)).extracting(Item::userId).containsExactly("u2");
    }

    @Test
    void aFullQueueBlocksTheCallerAndDropsNothing() throws Exception {
        var release = new CountDownLatch(1);
        var inSend = new CountDownLatch(1);
        var sent = Collections.synchronizedList(new ArrayList<Item>());
        var lane = ScimGroupLane.forTest(1, 1, batch -> {
            inSend.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            sent.addAll(batch);
        });
        // The worker takes the first change and blocks in the send. The second fills the queue.
        lane.submit(item("g1", "u1", true, 0));
        // Wait until the worker is in the send. Before that, it can take the
        // second change into the same batch, and the queue never fills.
        assertThat(inSend.await(2, TimeUnit.SECONDS)).isTrue();
        lane.submit(item("g1", "u2", true, 0));

        var third = new Thread(() -> lane.submit(item("g1", "u3", true, 0)));
        third.start();
        third.join(300);
        assertThat(third.isAlive()).as("the third submit blocks on the full queue").isTrue();

        release.countDown();
        third.join(5_000);
        awaitTrue(5, () -> lane.pending() == 0);
        assertThat(sent).extracting(Item::userId).containsExactlyInAnyOrder("u1", "u2", "u3");
    }

    @Test
    void aFullQueueEndsTheWaitAtOnce() {
        var batches = Collections.synchronizedList(new ArrayList<List<Item>>());
        var lane = ScimGroupLane.forTest(1, 3, batches::add);
        long start = System.nanoTime();
        // A 60 s wait: the first change is in the worker, three more fill the queue.
        for (int i = 0; i < 4; i++) {
            lane.submit(item("g1", "u" + i, true, 60));
        }
        awaitTrue(5, () -> lane.pending() == 0);
        long millis = (System.nanoTime() - start) / 1_000_000;

        assertThat(millis).as("the full queue ends the 60 s wait").isLessThan(5_000);
        assertThat(batches).hasSize(1);
        assertThat(batches.get(0)).extracting(Item::userId).containsExactly("u0", "u1", "u2", "u3");
    }

    @Test
    void aFailedGroupDoesNotStopTheOtherGroups() {
        var sent = Collections.synchronizedList(new ArrayList<String>());
        var lane = ScimGroupLane.forTest(1, 10, batch -> {
            if (batch.get(0).groupId().equals("bad")) {
                throw new IllegalStateException("server down");
            }
            sent.add(batch.get(0).groupId());
        });
        lane.submit(item("bad", "u1", true, 1));
        lane.submit(item("good", "u2", true, 1));

        awaitTrue(5, () -> lane.pending() == 0);
        assertThat(sent).containsExactly("good");
    }

    /**
     * Two nodes, each with its own lane, share one database and one server.
     * Node A queues an add, and node B then queues a remove of the same user.
     * Both read the database at send time, so the server ends with the
     * database state.
     */
    @Test
    void twoLanesThatShareADatabaseEndInTheDatabaseState() {
        Set<String> database = ConcurrentHashMap.newKeySet();
        Set<String> server = ConcurrentHashMap.newKeySet();
        Consumer<List<Item>> sink = batch -> {
            var delta = ScimMembership.membershipDelta(batch, Set.copyOf(database));
            server.addAll(delta.get(true));
            delta.get(false).forEach(server::remove);
        };
        var nodeA = ScimGroupLane.forTest(1, 10, sink);
        var nodeB = ScimGroupLane.forTest(1, 10, sink);

        database.add("u1");
        nodeA.submit(item("g1", "u1", true, 1));
        database.remove("u1");
        nodeB.submit(item("g1", "u1", false, 1));
        database.add("u2");
        nodeB.submit(item("g1", "u2", true, 1));

        awaitTrue(5, () -> nodeA.pending() == 0 && nodeB.pending() == 0);
        assertThat(server).isEqualTo(database);
    }

    @Test
    void theDeltaSendsTheStateAtSendTime() {
        // add, then remove: not a member now, and was not before. Nothing.
        assertDelta(List.of(item("g", "u", true, 0), item("g", "u", false, 0)), Set.of(), List.of(), List.of());
        // remove, then add: a member now. A leave says nothing about before, so send the add.
        assertDelta(List.of(item("g", "u", false, 0), item("g", "u", true, 0)), Set.of("u"), List.of("u"), List.of());
        // add: a member now.
        assertDelta(List.of(item("g", "u", true, 0)), Set.of("u"), List.of("u"), List.of());
        // remove: not a member now.
        assertDelta(List.of(item("g", "u", false, 0)), Set.of(), List.of(), List.of("u"));
        // add, remove, add: a member now.
        assertDelta(List.of(item("g", "u", true, 0), item("g", "u", false, 0), item("g", "u", true, 0)),
            Set.of("u"), List.of("u"), List.of());
        // The database wins: a queued remove of a user who is a member again sends an add.
        assertDelta(List.of(item("g", "u", false, 0)), Set.of("u"), List.of("u"), List.of());
        // The database wins: a queued add of a user who left in another node sends nothing.
        assertDelta(List.of(item("g", "u", true, 0)), Set.of(), List.of(), List.of());
    }

    private static void assertDelta(List<Item> items, Set<String> membersNow, List<String> adds,
            List<String> removes) {
        Map<Boolean, List<String>> delta = ScimMembership.membershipDelta(items, membersNow);
        assertThat(delta.get(true)).as("adds").isEqualTo(adds);
        assertThat(delta.get(false)).as("removes").isEqualTo(removes);
    }
}
