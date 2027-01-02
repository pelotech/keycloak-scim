package sh.libre.scim.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import sh.libre.scim.core.exceptions.InvalidResponseFromScimEndpointException;

class OutboxSenderTest {

    private static final long NOW = 1_000_000;

    private static InvalidResponseFromScimEndpointException answer(int status, Duration retryAfter) {
        return new InvalidResponseFromScimEndpointException(status, "x", retryAfter);
    }

    @Test
    void throttledAnswerPausesForItsRetryAfter() {
        assertThat(OutboxSender.pauseUntil(answer(429, Duration.ofSeconds(20)), NOW)).isEqualTo(NOW + 20_000);
        assertThat(OutboxSender.pauseUntil(answer(503, Duration.ofSeconds(20)), NOW)).isEqualTo(NOW + 20_000);
    }

    @Test
    void longRetryAfterIsCappedAtTheMaxBackoff() {
        assertThat(OutboxSender.pauseUntil(answer(429, Duration.ofHours(1)), NOW))
            .isEqualTo(NOW + OutboxSender.MAX_BACKOFF_MS);
    }

    @Test
    void wrappedAnswerPausesToo() {
        var wrapped = new RuntimeException("tx", answer(429, Duration.ofSeconds(5)));
        assertThat(OutboxSender.pauseUntil(wrapped, NOW)).isEqualTo(NOW + 5_000);
    }

    @Test
    void noPauseWithoutRetryAfterOrForOtherStatuses() {
        assertThat(OutboxSender.pauseUntil(answer(429, null), NOW)).isZero();
        assertThat(OutboxSender.pauseUntil(answer(500, Duration.ofSeconds(5)), NOW)).isZero();
        assertThat(OutboxSender.pauseUntil(new IllegalStateException("x"), NOW)).isZero();
    }

    @Test
    void aTransientFailureGetsAboutADayOfTriesBeforeTheRowsFail() {
        int outage = OutboxSender.MAX_ATTEMPTS + OutboxSender.TRANSIENT_EXTRA_ATTEMPTS;
        assertThat(OutboxSender.maxAttempts(answer(503, null))).isEqualTo(outage);
        assertThat(OutboxSender.maxAttempts(new RuntimeException("tx", answer(429, null)))).isEqualTo(outage);
        assertThat(OutboxSender.maxAttempts(InvalidResponseFromScimEndpointException.transport("refused", null))).isEqualTo(outage);
        assertThat(OutboxSender.maxAttempts(answer(400, null))).isEqualTo(OutboxSender.MAX_ATTEMPTS);
        assertThat(OutboxSender.maxAttempts(new IllegalStateException("x"))).isEqualTo(OutboxSender.MAX_ATTEMPTS);
    }
}
