package sh.libre.scim.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.keycloak.common.util.MultivaluedHashMap;
import org.keycloak.component.ComponentModel;
import org.keycloak.models.KeycloakSession;

import de.captaingoldfish.scim.sdk.common.resources.User;
import io.github.resilience4j.core.IntervalFunction;
import io.github.resilience4j.core.functions.Either;
import java.time.Duration;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import sh.libre.scim.wire.WireIOException;
import sh.libre.scim.wire.WireResult;

class ScimClientRetryTest {

    @ParameterizedTest
    @ValueSource(ints = {429, 500, 502, 503, 504})
    void retryableStatuses(int status) {
        assertThat(ScimRetryPolicy.isRetryableStatus(status)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 201, 400, 401, 403, 404, 409, 501})
    void nonRetryableStatuses(int status) {
        assertThat(ScimRetryPolicy.isRetryableStatus(status)).isFalse();
    }

    @Test
    void defaultRetryConfigKeepsTenAttempts() {
        assertThat(ScimRetryPolicy.defaultRetryConfig().getMaxAttempts()).isEqualTo(10);
    }

    @Test
    void syncRetryConfigUsesThreeAttempts() {
        assertThat(ScimRetryPolicy.syncRetryConfig().getMaxAttempts()).isEqualTo(3);
    }

    /**
     * Asserts the actual waits a sync-page retry performs, not the interval
     * function's shape in isolation. With three attempts there are only two
     * waits (500, 750ms); the cap at 5s never applies at this attempt count,
     * so an assertion against it would pass even if someone quietly changed
     * the backoff to grow unbounded again.
     */
    @Test
    void syncIntervalWaitsSumToTheExpectedBudget() {
        var config = ScimRetryPolicy.syncRetryConfig();
        var interval = ScimRetryPolicy.syncInterval();

        long totalWaitMillis = 0;
        for (int attempt = 1; attempt < config.getMaxAttempts(); attempt++) {
            totalWaitMillis += interval.apply(attempt);
        }

        assertThat(totalWaitMillis).isEqualTo(1250L);
    }

    /**
     * Pins the attempt count and the retry-on-result predicate together: a
     * retry built from the sync-page config must call the supplier exactly
     * three times when every response is a retryable 503. The interval
     * function is swapped for a 1ms one so the test doesn't actually wait
     * out the real backoff; that shape is covered separately above.
     */
    @Test
    @SuppressWarnings("unchecked")
    void syncPageRetryInvokesSupplierExactlyThreeTimesOn503() {
        var fastConfig = fastSyncConfig();
        var retry = Retry.of("sync-page-test", fastConfig);
        var calls = new AtomicInteger();

        WireResult<User> response = new WireResult.Rejected<>(503, null, "");

        retry.executeSupplier(() -> {
            calls.incrementAndGet();
            return response;
        });

        assertThat(calls.get()).isEqualTo(3);
    }

    @Test
    void aWireTransportFaultIsRetried() {
        var retry = Retry.of("wire-fault-test", fastSyncConfig());
        var calls = new AtomicInteger();

        catchThrowable(() -> retry.executeSupplier(() -> {
            calls.incrementAndGet();
            throw new WireIOException(WireIOException.Reason.READ_TIMEOUT, "read timed out", null);
        }));

        assertThat(calls.get()).isEqualTo(3);
    }

    @Test
    void forSyncPageBuildsAClientWithTheSyncPagePolicy() {
        var model = new ComponentModel();
        var config = new MultivaluedHashMap<String, String>();
        config.putSingle("auth-method", "none");
        config.putSingle("endpoint", "https://scim.example/scim/v2");
        config.putSingle("content-type", "application/scim+json");
        model.setConfig(config);
        model.setId("comp-page");

        var client = ScimClient.forSyncPage(model, mock(KeycloakSession.class));
        assertThat(client.registry.getDefaultConfig().getMaxAttempts()).isEqualTo(3);
    }

    @Test
    void defaultClientUsesThirtySecondHttpTimeouts() {
        var model = new ComponentModel();
        var config = new MultivaluedHashMap<String, String>();
        config.putSingle("auth-method", "none");
        config.putSingle("endpoint", "https://scim.example/scim/v2");
        config.putSingle("content-type", "application/scim+json");
        model.setConfig(config);
        model.setId("comp-default");

        var client = new ScimClient(model, mock(KeycloakSession.class));
        assertThat(client.timeouts.connectMillis()).isEqualTo(30_000);
        assertThat(client.timeouts.leaseMillis()).isEqualTo(30_000);
        assertThat(client.timeouts.socketMillis()).isEqualTo(30_000);
    }

    @Test
    void forSyncPageClientUsesShorterPerComponentHttpTimeouts() {
        var model = new ComponentModel();
        var config = new MultivaluedHashMap<String, String>();
        config.putSingle("auth-method", "none");
        config.putSingle("endpoint", "https://scim.example/scim/v2");
        config.putSingle("content-type", "application/scim+json");
        model.setConfig(config);
        model.setId("comp-page-timeouts");

        var client = ScimClient.forSyncPage(model, mock(KeycloakSession.class));
        assertThat(client.timeouts.leaseMillis()).isEqualTo(1_000);
        assertThat(client.timeouts.connectMillis()).isEqualTo(3_000);
        assertThat(client.timeouts.socketMillis()).isEqualTo(10_000);
    }

    /**
     * A person waits for an interactive call, so it gets the sync page's
     * budget: three attempts and short timeouts. Against a server that
     * answers 5xx, it gives up after about 1.3 seconds, not about 37.
     */
    @Test
    void forInteractiveUsesTheSmallBudget() {
        var model = new ComponentModel();
        var config = new MultivaluedHashMap<String, String>();
        config.putSingle("auth-method", "none");
        config.putSingle("endpoint", "https://scim.example/scim/v2");
        config.putSingle("content-type", "application/scim+json");
        model.setConfig(config);
        model.setId("comp-interactive");

        var client = ScimClient.forInteractive(model, mock(KeycloakSession.class));
        assertThat(client.registry.getDefaultConfig().getMaxAttempts()).isEqualTo(3);
        assertThat(client.timeouts.leaseMillis()).isEqualTo(1_000);
        assertThat(client.timeouts.connectMillis()).isEqualTo(3_000);
        assertThat(client.timeouts.socketMillis()).isEqualTo(10_000);
    }

    @Test
    void forBatchSyncCapsTheAttemptsButKeepsTheDefaultHttpTimeouts() {
        var model = new ComponentModel();
        var config = new MultivaluedHashMap<String, String>();
        config.putSingle("auth-method", "none");
        config.putSingle("endpoint", "https://scim.example/scim/v2");
        config.putSingle("content-type", "application/scim+json");
        model.setConfig(config);
        model.setId("comp-batch");

        var client = ScimClient.forBatchSync(model, mock(KeycloakSession.class));
        assertThat(client.registry.getDefaultConfig().getMaxAttempts()).isEqualTo(3);
        assertThat(client.timeouts.leaseMillis()).isEqualTo(30_000);
        assertThat(client.timeouts.connectMillis()).isEqualTo(30_000);
        assertThat(client.timeouts.socketMillis()).isEqualTo(30_000);
    }

    private static RetryConfig fastSyncConfig() {
        return ScimRetryPolicy.retryConfig(ScimRetryPolicy.syncRetryConfig().getMaxAttempts(),
            IntervalFunction.of(1), Duration.ofMillis(1));
    }

    @Test
    void aRetryAfterLongerThanTheBackoffSetsTheWait() {
        var interval = ScimRetryPolicy.retryAfterInterval(IntervalFunction.of(500), Duration.ofSeconds(5));
        WireResult<User> asks2s = new WireResult.Rejected<>(429, null, "", Duration.ofSeconds(2));

        assertThat(interval.apply(1, Either.right(asks2s))).isEqualTo(2000L);
    }

    @Test
    void aRetryAfterIsCapped() {
        var interval = ScimRetryPolicy.retryAfterInterval(IntervalFunction.of(500), Duration.ofSeconds(5));
        WireResult<User> asks60s = new WireResult.Rejected<>(503, null, "", Duration.ofSeconds(60));

        assertThat(interval.apply(1, Either.right(asks60s))).isEqualTo(5000L);
    }

    @Test
    void aShortOrMissingRetryAfterKeepsTheBackoff() {
        var interval = ScimRetryPolicy.retryAfterInterval(IntervalFunction.of(500), Duration.ofSeconds(5));
        WireResult<User> asksZero = new WireResult.Rejected<>(503, null, "", Duration.ZERO);
        WireResult<User> asksNothing = new WireResult.Rejected<>(503, null, "");

        assertThat(interval.apply(1, Either.right(asksZero))).isEqualTo(500L);
        assertThat(interval.apply(1, Either.right(asksNothing))).isEqualTo(500L);
        assertThat(interval.apply(1, Either.left(new RuntimeException()))).isEqualTo(500L);
    }

    @Test
    void theRetryAfterWaitUsesAnAttempt() {
        var retry = Retry.of("retry-after-test", ScimRetryPolicy.retryConfig(3, IntervalFunction.of(1), Duration.ofMillis(20)));
        var calls = new AtomicInteger();
        WireResult<User> response = new WireResult.Rejected<>(429, null, "", Duration.ofSeconds(30));

        long start = System.nanoTime();
        retry.executeSupplier(() -> {
            calls.incrementAndGet();
            return response;
        });

        assertThat(calls.get()).isEqualTo(3);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
    }
}
