package sh.libre.scim.integration;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dasniko.testcontainers.keycloak.KeycloakContainer;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.output.ToStringConsumer;

/**
 * The node settings are SPI options. Each test runs its own Keycloak, because
 * an option is read once at startup.
 */
class KeycloakNodeOptionsIT {

    private static KeycloakContainer keycloakWith(String env, String value, ToStringConsumer log) {
        return new KeycloakContainer(IntegrationTestBase.KEYCLOAK_IMAGE)
            .withProviderLibsFrom(List.of(IntegrationTestBase.PLUGIN_JAR))
            .withEnv(env, value)
            .withLogConsumer(log);
    }

    @Test
    void anEnvVariableSetsTheDispatchThreads() {
        var log = new ToStringConsumer();
        try (var keycloak = keycloakWith("KC_SPI_EVENTS_LISTENER_SCIM_DISPATCH_THREADS", "3", log)) {
            keycloak.start();

            String out = log.toUtf8String();
            assertTrue(out.contains("dispatch-threads=3 (option)"), "the startup line shows the option: " + out);
            assertTrue(out.contains("dispatch-queue-capacity=256 (default)"), out);
        }
    }

    @Test
    void aBadValueStopsTheStart() {
        var log = new ToStringConsumer();
        // Keycloak stops, so the wait for its health URL runs until this timeout.
        try (var keycloak = keycloakWith("KC_SPI_EVENTS_LISTENER_SCIM_DISPATCH_THREADS", "0", log)
                .withStartupTimeout(Duration.ofSeconds(45))) {
            assertThrows(RuntimeException.class, keycloak::start);

            String out = log.toUtf8String();
            assertTrue(out.contains("spi-events-listener-scim-dispatch-threads is '0'"),
                "the error names the option and the value: " + out);
        }
    }
}
