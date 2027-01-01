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
        assertThat(s.httpMaxConcurrent()).isEqualTo(32);
        assertThat(s.roleRefreshDelaySeconds()).isEqualTo(60);
        assertThat(s.summary()).contains("dispatch-threads=8 (default)");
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
            "scim.http.maxConcurrent", "64",
            "scim.roles.refreshDelaySeconds", "5"));

        assertThat(s.dispatchThreads()).isEqualTo(4);
        assertThat(s.httpMaxConcurrent()).isEqualTo(64);
        assertThat(s.roleRefreshDelaySeconds()).isEqualTo(5);
        assertThat(s.summary()).contains("dispatch-threads=4 (old -D property)");
    }

    @ParameterizedTest
    @ValueSource(strings = {"dispatch-queue-capacity", "dispatch-block-warn-seconds", "bulk-drain-size",
        "shutdown-drain-seconds"})
    void aRemovedOptionIsIgnored(String option) {
        // It only logs a WARN, so a node that still sets it starts.
        assertThat(read(Map.of(option, "0"), Map.of()).summary()).doesNotContain(option);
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
    @ValueSource(strings = {"scim.dispatch.threads", "scim.dispatch.bulkBatchSize"})
    void badOldPropertyFails(String property) {
        assertThatThrownBy(() -> read(Map.of(), Map.of(property, "0")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("-D" + property)
            .hasMessageContaining("'0'");
    }

    @Test
    void optionsAreDeclared() {
        assertThat(NodeSettings.metadata()).extracting(p -> p.getName()).containsExactly(
            "dispatch-threads", "http-max-concurrent", "role-refresh-delay-seconds",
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
}
