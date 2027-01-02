package sh.libre.scim.core;

import java.time.Duration;
import io.github.resilience4j.core.IntervalFunction;
import io.github.resilience4j.core.IntervalBiFunction;
import io.github.resilience4j.retry.RetryConfig;
import sh.libre.scim.wire.WireIOException;
import sh.libre.scim.wire.WireResult;

/** The retry policies of {@link ScimClient}. */
final class ScimRetryPolicy {
    private ScimRetryPolicy() {}

    /** Retry policy for background calls, which no person waits for. */
    static RetryConfig defaultRetryConfig() {
        return retryConfig(10, IntervalFunction.ofExponentialBackoff(), DEFAULT_RETRY_AFTER_CAP);
    }

    /** Retry policy for every part of a sync: three attempts instead of the default ten. */
    static RetryConfig syncRetryConfig() {
        return retryConfig(3, syncInterval(), SYNC_RETRY_AFTER_CAP);
    }

    // The longest wait that a Retry-After header can ask for. A background
    // call holds an outbox worker thread while it waits; a sync or interactive call
    // must fit its time budget, and a person may wait for it.
    static final Duration DEFAULT_RETRY_AFTER_CAP = Duration.ofSeconds(30);
    static final Duration SYNC_RETRY_AFTER_CAP = Duration.ofSeconds(5);

    /**
     * The wait before the next attempt: the backoff, or the server's
     * {@code Retry-After} if it is longer. The {@code Retry-After} wait is
     * capped at {@code cap}. Each wait uses one attempt of the budget.
     */
    // package-private for tests
    static IntervalBiFunction<Object> retryAfterInterval(IntervalFunction backoff, Duration cap) {
        return (attempt, outcome) -> {
            long wait = backoff.apply(attempt);
            if (outcome != null && outcome.isRight()
                    && outcome.get() instanceof WireResult<?> result && result.retryAfter() != null) {
                wait = Math.max(wait, Math.min(result.retryAfter().toMillis(), cap.toMillis()));
            }
            return wait;
        };
    }

    // package-private for tests
    static IntervalFunction syncInterval() {
        // Backoff starts at 500ms and multiplies by 1.5, capped at 5s. At
        // three attempts there are two waits: 500ms and 750ms. Neither
        // reaches the cap. The cap stays as a ceiling in case the attempt
        // count rises later.
        return IntervalFunction.ofExponentialBackoff(Duration.ofMillis(500), 1.5, Duration.ofSeconds(5));
    }

    // package-private for tests
    static RetryConfig retryConfig(int maxAttempts, IntervalFunction interval, Duration retryAfterCap) {
        return RetryConfig.custom()
            .maxAttempts(maxAttempts)
            .intervalBiFunction(retryAfterInterval(interval, retryAfterCap))
            // The transport throws WireIOException for every I/O fault, a
            // timeout included, and all of them retry.
            //
            // An HTTP error response does not throw; it comes back as a
            // WireResult. The result predicate retries the transient ones
            // (429 and any 5xx but 501 — see isRetryableStatus). See
            // ScimResilienceIT#serverErrorIsRetriedAndEventuallySucceeds.
            .retryExceptions(WireIOException.class)
            .retryOnResult(result ->
                result instanceof WireResult<?> wire && isRetryableStatus(wire.status()))
            .build();
    }

    // 429 (rate-limited) and any 5xx but 501 are transient; retry with backoff.
    // 501 means the server does not implement the request, so a retry cannot help.
    // 401/403 are deliberately excluded — sendWithAuthRefresh handles those
    // (token re-mint + one retry), and this retry runs inside that wrapper.
    // package-private for tests
    static boolean isRetryableStatus(int status) {
        return status == 429 || (status >= 500 && status != 501);
    }
}
