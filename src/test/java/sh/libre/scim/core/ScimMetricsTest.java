package sh.libre.scim.core;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ScimMetricsTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @BeforeEach
    void addRegistry() {
        Metrics.globalRegistry.add(registry);
    }

    @AfterEach
    void removeRegistry() {
        Metrics.globalRegistry.remove(registry);
        registry.close();
    }

    @Test
    void aRequestIsCountedWithItsTags() {
        ScimMetrics.recordRequest("r1", "c1", "User", "create", "success", 1_000_000L);
        ScimMetrics.recordRequest("r1", "c1", "User", "create", "success", 1_000_000L);

        var timer = registry.get("keycloak.scim.requests")
            .tags("realm", "r1", "component", "c1", "resource", "User", "operation", "create", "outcome", "success")
            .timer();
        assertThat(timer.count()).isEqualTo(2);
    }

    @Test
    void theStatusGivesTheOutcome() {
        assertThat(ScimMetrics.outcome(201)).isEqualTo("success");
        assertThat(ScimMetrics.outcome(404)).isEqualTo("client_error");
        assertThat(ScimMetrics.outcome(429)).isEqualTo("client_error");
        assertThat(ScimMetrics.outcome(503)).isEqualTo("server_error");
    }

    @Test
    void theGaugesAndCountersAreRegistered() {
        ScimMetrics.register();

        assertThat(registry.get("keycloak.scim.async.pending").gauge().value()).isEqualTo(ScimDispatcher.pendingAsyncWork() + RoleRefreshScheduler.runningRefreshes());
        assertThat(registry.get("keycloak.scim.bulk.queue.size").gauge()).isNotNull();
        assertThat(registry.get("keycloak.scim.backpressure.warnings").tag("queue", "dispatch").functionCounter()).isNotNull();
        assertThat(registry.get("keycloak.scim.backpressure.warnings").tag("queue", "bulk").functionCounter()).isNotNull();
    }
}
