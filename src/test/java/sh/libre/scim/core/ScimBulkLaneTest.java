package sh.libre.scim.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class ScimBulkLaneTest {

    @Test
    void coalescesQueuedOpsIntoBatchesGroupedByComponent() throws Exception {
        var batches = new ConcurrentLinkedQueue<List<BulkUserOp>>();
        var seen = new CountDownLatch(30);
        var lane = ScimBulkLane.forTest(10, 1, group -> { batches.add(group); group.forEach(o -> seen.countDown()); });
        for (int i = 0; i < 30; i++) {
            lane.submit(new BulkUserOp("r", "comp-A", "u" + i));
        }
        assertThat(seen.await(5, TimeUnit.SECONDS)).isTrue();
        lane.close();
        assertThat(batches.stream().mapToInt(List::size).sum()).isEqualTo(30);
        assertThat(batches).allSatisfy(b -> assertThat(b).allMatch(o -> o.componentId().equals("comp-A")));
        assertThat(batches).allSatisfy(b -> assertThat(b.size()).isLessThanOrEqualTo(10));
    }

    @Test
    void splitsAMixedComponentBatchPerComponent() throws Exception {
        var batches = new ConcurrentLinkedQueue<List<BulkUserOp>>();
        var seen = new CountDownLatch(4);
        var lane = ScimBulkLane.forTest(10, 1, group -> { batches.add(group); group.forEach(o -> seen.countDown()); });
        lane.submit(new BulkUserOp("r", "comp-A", "u1"));
        lane.submit(new BulkUserOp("r", "comp-B", "u2"));
        lane.submit(new BulkUserOp("r", "comp-A", "u3"));
        lane.submit(new BulkUserOp("r", "comp-B", "u4"));
        assertThat(seen.await(5, TimeUnit.SECONDS)).isTrue();
        lane.close();
        assertThat(batches).allSatisfy(b ->
            assertThat(b.stream().map(BulkUserOp::componentId).distinct().count()).isEqualTo(1L));
    }

    @Test
    void aFailedGroupDoesNotDropTheOtherComponents() throws Exception {
        var gate = new CountDownLatch(1);
        var sent = new ConcurrentLinkedQueue<String>();
        var seenB = new CountDownLatch(1);
        var lane = ScimBulkLane.forTest(10, 1, group -> {
            String c = group.get(0).componentId();
            if (c.equals("comp-gate")) {
                try { gate.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return;
            }
            if (c.equals("comp-A")) {
                throw new IllegalStateException("send failed");
            }
            group.forEach(o -> sent.add(o.kcUserId()));
            seenB.countDown();
        });
        // Hold the only thread, so A and B land in one drain.
        lane.submit(new BulkUserOp("r", "comp-gate", "g"));
        lane.submit(new BulkUserOp("r", "comp-A", "a1"));
        lane.submit(new BulkUserOp("r", "comp-B", "b1"));
        gate.countDown();
        assertThat(seenB.await(5, TimeUnit.SECONDS)).isTrue();
        lane.close();
        assertThat(sent).containsExactly("b1");
    }

    @Test
    void pendingCountsAnOpUntilItsBatchIsSent() throws Exception {
        var release = new CountDownLatch(1);
        var sent = new CountDownLatch(1);
        var lane = ScimBulkLane.forTest(10, 1, group -> {
            try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            sent.countDown();
        });
        try {
            lane.submit(new BulkUserOp("r", "comp-A", "u1"));
            assertThat(lane.pending()).isEqualTo(1);
            release.countDown();
            assertThat(sent.await(5, TimeUnit.SECONDS)).isTrue();
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (lane.pending() != 0 && System.nanoTime() < deadline) Thread.sleep(10);
            assertThat(lane.pending()).isZero();
        } finally {
            lane.close();
        }
    }

    @Test
    void chunksSplitAGroupIntoTheComponentBatchSize() {
        var ops = new java.util.ArrayList<BulkUserOp>();
        for (int i = 0; i < 7; i++) {
            ops.add(new BulkUserOp("r", "comp-A", "u" + i));
        }

        assertThat(ScimBulkLane.chunks(ops, 3)).extracting(List::size).containsExactly(3, 3, 1);
        assertThat(ScimBulkLane.chunks(ops, 7)).extracting(List::size).containsExactly(7);
        assertThat(ScimBulkLane.chunks(ops, 20)).extracting(List::size).containsExactly(7);
        assertThat(ScimBulkLane.chunks(ops, 0)).isEmpty();
    }
}
