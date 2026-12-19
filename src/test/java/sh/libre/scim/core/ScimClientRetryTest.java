package sh.libre.scim.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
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
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import sh.libre.scim.wire.WireIOException;
import sh.libre.scim.wire.WireResult;

class ScimClientRetryTest {

    @ParameterizedTest
    @ValueSource(ints = {429, 500, 502, 503, 504})
    void retryableStatuses(int status) {
        assertThat(ScimClient.isRetryableStatus(status)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 201, 400, 401, 403, 404, 409})
    void nonRetryableStatuses(int status) {
        assertThat(ScimClient.isRetryableStatus(status)).isFalse();
    }

    @Test
    void defaultRetryConfigKeepsTenAttempts() {
        assertThat(ScimClient.defaultRetryConfig().getMaxAttempts()).isEqualTo(10);
    }

    @Test
    void syncRetryConfigUsesThreeAttempts() {
        assertThat(ScimClient.syncRetryConfig().getMaxAttempts()).isEqualTo(3);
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
        var config = ScimClient.syncRetryConfig();
        var interval = ScimClient.syncInterval();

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
        var fastConfig = RetryConfig.from(ScimClient.syncRetryConfig())
            .intervalFunction(IntervalFunction.of(1))
            .build();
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
        var retry = Retry.of("wire-fault-test", RetryConfig.from(ScimClient.syncRetryConfig())
            .intervalFunction(IntervalFunction.of(1))
            .build());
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
        config.putSingle("auth-mode", "NONE");
        config.putSingle("endpoint", "https://scim.example/scim/v2");
        config.putSingle("content-type", "application/scim+json");
        model.setConfig(config);
        model.setId("comp-page");

        var client = ScimClient.forSyncPage(model, mock(KeycloakSession.class));
        try {
            assertThat(client.registry.getDefaultConfig().getMaxAttempts()).isEqualTo(3);
        } finally {
            client.close();
        }
    }

    @Test
    void defaultClientUsesThirtySecondHttpTimeouts() {
        var model = new ComponentModel();
        var config = new MultivaluedHashMap<String, String>();
        config.putSingle("auth-mode", "NONE");
        config.putSingle("endpoint", "https://scim.example/scim/v2");
        config.putSingle("content-type", "application/scim+json");
        model.setConfig(config);
        model.setId("comp-default");

        var client = new ScimClient(model, mock(KeycloakSession.class));
        try {
            var scimClientConfig = client.genScimClientConfig();
            assertThat(scimClientConfig.getConnectTimeout()).isEqualTo(30);
            assertThat(scimClientConfig.getRequestTimeout()).isEqualTo(30);
            assertThat(scimClientConfig.getSocketTimeout()).isEqualTo(30);
        } finally {
            client.close();
        }
    }

    @Test
    void forSyncPageClientUsesShorterPerComponentHttpTimeouts() {
        var model = new ComponentModel();
        var config = new MultivaluedHashMap<String, String>();
        config.putSingle("auth-mode", "NONE");
        config.putSingle("endpoint", "https://scim.example/scim/v2");
        config.putSingle("content-type", "application/scim+json");
        model.setConfig(config);
        model.setId("comp-page-timeouts");

        var client = ScimClient.forSyncPage(model, mock(KeycloakSession.class));
        try {
            var scimClientConfig = client.genScimClientConfig();
            assertThat(scimClientConfig.getRequestTimeout()).isEqualTo(1);
            assertThat(scimClientConfig.getConnectTimeout()).isEqualTo(3);
            assertThat(scimClientConfig.getSocketTimeout()).isEqualTo(10);
        } finally {
            client.close();
        }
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
        config.putSingle("auth-mode", "NONE");
        config.putSingle("endpoint", "https://scim.example/scim/v2");
        config.putSingle("content-type", "application/scim+json");
        model.setConfig(config);
        model.setId("comp-interactive");

        var client = ScimClient.forInteractive(model, mock(KeycloakSession.class));
        try {
            assertThat(client.registry.getDefaultConfig().getMaxAttempts()).isEqualTo(3);
            var scimClientConfig = client.genScimClientConfig();
            assertThat(scimClientConfig.getRequestTimeout()).isEqualTo(1);
            assertThat(scimClientConfig.getConnectTimeout()).isEqualTo(3);
            assertThat(scimClientConfig.getSocketTimeout()).isEqualTo(10);
        } finally {
            client.close();
        }
    }

    @Test
    void forBatchSyncCapsTheAttemptsButKeepsTheDefaultHttpTimeouts() {
        var model = new ComponentModel();
        var config = new MultivaluedHashMap<String, String>();
        config.putSingle("auth-mode", "NONE");
        config.putSingle("endpoint", "https://scim.example/scim/v2");
        config.putSingle("content-type", "application/scim+json");
        model.setConfig(config);
        model.setId("comp-batch");

        var client = ScimClient.forBatchSync(model, mock(KeycloakSession.class));
        try {
            assertThat(client.registry.getDefaultConfig().getMaxAttempts()).isEqualTo(3);
            var scimClientConfig = client.genScimClientConfig();
            assertThat(scimClientConfig.getRequestTimeout()).isEqualTo(30);
            assertThat(scimClientConfig.getConnectTimeout()).isEqualTo(30);
            assertThat(scimClientConfig.getSocketTimeout()).isEqualTo(30);
        } finally {
            client.close();
        }
    }

    @Test
    void aFailureToCloseAClientStaysOutOfTheCallersTransaction() {
        var client = mock(ScimClient.class);
        doThrow(new IllegalStateException("pool already shut down")).when(client).close();

        assertThatCode(() -> ScimClient.closeQuietly(client)).doesNotThrowAnyException();
        verify(client).close();
    }
}
