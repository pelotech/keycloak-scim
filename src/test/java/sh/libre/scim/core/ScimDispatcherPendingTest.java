package sh.libre.scim.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import sh.libre.scim.config.NodeSettings;

class ScimDispatcherPendingTest {

    @Test
    void pendingAsyncWorkCountsATaskUntilItEnds() throws Exception {
        NodeSettings.install(NodeSettings.read(k -> null, k -> null));
        int before = ScimDispatcher.pendingAsyncWork();
        var release = new CountDownLatch(1);
        var future = ScimDispatcher.dispatchAsync(() -> {
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertThat(ScimDispatcher.pendingAsyncWork()).isEqualTo(before + 1);

        release.countDown();
        future.get(5, TimeUnit.SECONDS);
        // The count drops just after the future completes, in the task's finally.
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (ScimDispatcher.pendingAsyncWork() != before && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(ScimDispatcher.pendingAsyncWork()).isEqualTo(before);
    }
}
