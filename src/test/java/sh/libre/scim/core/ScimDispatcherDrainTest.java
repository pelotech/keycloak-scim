package sh.libre.scim.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import sh.libre.scim.config.NodeSettings;

/** The shutdown drain of the SCIM queues. */
class ScimDispatcherDrainTest {

    @Test
    void theDrainWaitsForTheQueuedTasks() {
        var pending = new AtomicInteger(3);
        var worker = new Thread(() -> {
            while (pending.get() > 0) {
                sleep(30);
                pending.decrementAndGet();
            }
        });
        worker.start();

        var result = ScimDispatcher.drain(pending::get, () -> 0, 5_000);

        assertThat(result).isEqualTo(new ScimDispatcher.DrainResult(3, 3, 0));
    }

    @Test
    void theDrainStopsAtTheTimeLimitAndCountsWhatIsLeftAsDropped() {
        long start = System.nanoTime();

        var result = ScimDispatcher.drain(() -> 4, () -> 0, 100);

        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isBetween(100L, 2_000L);
        assertThat(result).isEqualTo(new ScimDispatcher.DrainResult(4, 0, 4));
    }

    @Test
    void aTaskThatFailsDuringTheDrainCountsAsDropped() {
        // Five tasks are queued. They all end at once, and two of them fail.
        // Seven failures came before the drain and do not count.
        var pending = new AtomicInteger(5);
        var failures = new AtomicInteger(7);

        var result = ScimDispatcher.drain(() -> pending.getAndSet(0), () -> failures.getAndAdd(2), 1_000);

        assertThat(result).isEqualTo(new ScimDispatcher.DrainResult(5, 3, 2));
    }

    @Test
    void aTaskSubmittedDuringTheDrainRunsOnTheCallersThread() throws Exception {
        NodeSettings.install(NodeSettings.read(k -> "shutdown-drain-seconds".equals(k) ? "5" : null, k -> null));
        try {
            ScimDispatcher.drainOnShutdown();
            assertThat(ScimDispatcher.draining()).isTrue();
            var ranOn = new AtomicReference<Thread>();

            ScimDispatcher.dispatchAsync(() -> ranOn.set(Thread.currentThread())).get(5, TimeUnit.SECONDS);

            assertThat(ranOn.get()).isSameAs(Thread.currentThread());
        } finally {
            ScimDispatcher.endDrainForTest();
            NodeSettings.install(NodeSettings.read(k -> null, k -> null));
        }
    }

    @Test
    void zeroTurnsTheDrainOff() {
        NodeSettings.install(NodeSettings.read(k -> "shutdown-drain-seconds".equals(k) ? "0" : null, k -> null));
        try {
            ScimDispatcher.drainOnShutdown();

            assertThat(ScimDispatcher.draining()).isFalse();
        } finally {
            ScimDispatcher.endDrainForTest();
            NodeSettings.install(NodeSettings.read(k -> null, k -> null));
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
