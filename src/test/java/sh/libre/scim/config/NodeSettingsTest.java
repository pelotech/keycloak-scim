package sh.libre.scim.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

class NodeSettingsTest {

    private static NodeSettings read(Map<String, String> options, Map<String, String> properties) {
        return NodeSettings.read(options::get, properties::get);
    }

    @Test
    void defaults() {
        var s = read(Map.of(), Map.of());

        assertThat(s.dispatchThreads()).isEqualTo(8);
        assertThat(s.dispatchQueueCapacity()).isEqualTo(256);
        assertThat(s.dispatchBlockWarnSeconds()).isEqualTo(10);
        assertThat(s.httpMaxConcurrent()).isEqualTo(32);
        assertThat(s.roleRefreshDelaySeconds()).isEqualTo(60);
        assertThat(s.bulkDrainSize()).isEqualTo(20);
        assertThat(s.summary()).contains("dispatch-threads=8 (default)", "bulk-drain-size=20 (default)");
    }

    @Test
    void optionWinsOverOldProperty() {
        var s = read(Map.of("dispatch-threads", "16"), Map.of("scim.dispatch.threads", "4"));

        assertThat(s.dispatchThreads()).isEqualTo(16);
        assertThat(s.summary()).contains("dispatch-threads=16 (option)");
    }

    @Test
    void oldPropertiesStillWork() {
        var s = read(Map.of(), Map.of(
            "scim.dispatch.threads", "4",
            "scim.dispatch.queueCapacity", "512",
            "scim.http.maxConcurrent", "64",
            "scim.roles.refreshDelaySeconds", "5"));

        assertThat(s.dispatchThreads()).isEqualTo(4);
        assertThat(s.dispatchQueueCapacity()).isEqualTo(512);
        assertThat(s.httpMaxConcurrent()).isEqualTo(64);
        assertThat(s.roleRefreshDelaySeconds()).isEqualTo(5);
        assertThat(s.summary()).contains("dispatch-threads=4 (old -D property)");
    }

    @Test
    void oldBlockWarnMillisecondsRoundUpToSeconds() {
        assertThat(read(Map.of(), Map.of("scim.dispatch.blockWarnMs", "1")).dispatchBlockWarnSeconds()).isEqualTo(1);
        assertThat(read(Map.of(), Map.of("scim.dispatch.blockWarnMs", "2001")).dispatchBlockWarnSeconds()).isEqualTo(3);
        assertThat(read(Map.of(), Map.of("scim.dispatch.blockWarnMs", "5000")).dispatchBlockWarnSeconds()).isEqualTo(5);
    }

    @Test
    void oldBulkBatchSizeRaisesTheDrainSize() {
        assertThat(read(Map.of(), Map.of("scim.dispatch.bulkBatchSize", "50")).bulkDrainSize()).isEqualTo(50);
        var s = read(Map.of(), Map.of("scim.dispatch.bulkBatchSize", "150"));
        assertThat(s.bulkDrainSize()).isEqualTo(150);
        assertThat(s.summary()).contains("bulk-drain-size=150 (old -D property)");
    }

    @Test
    void derivedDrainSizeStaysWithinTheQueue() {
        assertThat(read(Map.of("dispatch-queue-capacity", "8"), Map.of()).bulkDrainSize()).isEqualTo(8);
        assertThat(read(Map.of(), Map.of("scim.dispatch.bulkBatchSize", "1000")).bulkDrainSize()).isEqualTo(256);
    }

    @Test
    void drainSizeOptionLargerThanTheQueueFails() {
        assertThatThrownBy(() -> read(Map.of("bulk-drain-size", "300"), Map.of()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("spi-events-listener-scim-bulk-drain-size")
            .hasMessageContaining("300")
            .hasMessageContaining("dispatch-queue-capacity");
    }

    @ParameterizedTest
    @ValueSource(strings = {"abc", "0", "-1", "", "1.5", "99999999999"})
    void badOptionFails(String value) {
        assertThatThrownBy(() -> read(Map.of("http-max-concurrent", value), Map.of()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("option spi-events-listener-scim-http-max-concurrent")
            .hasMessageContaining("'" + value + "'");
    }

    @ParameterizedTest
    @ValueSource(strings = {"scim.dispatch.threads", "scim.dispatch.blockWarnMs", "scim.dispatch.bulkBatchSize"})
    void badOldPropertyFails(String property) {
        assertThatThrownBy(() -> read(Map.of(), Map.of(property, "0")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("-D" + property)
            .hasMessageContaining("'0'");
    }

    @Test
    void optionsAreDeclared() {
        assertThat(NodeSettings.metadata()).extracting(p -> p.getName()).containsExactly(
            "dispatch-threads", "dispatch-queue-capacity", "dispatch-block-warn-seconds",
            "http-max-concurrent", "role-refresh-delay-seconds", "bulk-drain-size", "shutdown-drain-seconds",
            "service-provider-config-ignore");
    }

    @Test
    void theIgnoredServiceProviderConfigFieldsAreReadAndChecked() {
        assertThat(read(Map.of(), Map.of()).ignoredServiceProviderConfig()).isEmpty();
        assertThat(read(Map.of("service-provider-config-ignore", " patch.supported, bulk.maxPayloadSize ,"), Map.of())
            .ignoredServiceProviderConfig()).containsExactlyInAnyOrder("patch.supported", "bulk.maxPayloadSize");
        assertThatThrownBy(() -> read(Map.of("service-provider-config-ignore", "patch"), Map.of()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("\"patch\"").hasMessageContaining("patch.supported");
    }

    @Test
    void theShutdownDrainWaitsTenSecondsByDefault() {
        assertThat(read(Map.of(), Map.of()).shutdownDrainSeconds()).isEqualTo(10);
        assertThat(read(Map.of("shutdown-drain-seconds", "0"), Map.of()).shutdownDrainSeconds()).isZero();
        assertThat(read(Map.of("shutdown-drain-seconds", "25"), Map.of()).shutdownDrainSeconds()).isEqualTo(25);
        assertThatThrownBy(() -> read(Map.of("shutdown-drain-seconds", "-1"), Map.of()))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
