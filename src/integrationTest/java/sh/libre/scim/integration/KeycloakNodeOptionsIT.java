package sh.libre.scim.integration;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dasniko.testcontainers.keycloak.KeycloakContainer;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.ContainerLaunchException;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.output.ToStringConsumer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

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
        // A plain container: KeycloakContainer waits for the health URL, and a
        // Keycloak that stops never serves it. Wait for the error or for the start.
        try (var keycloak = new GenericContainer<>(DockerImageName.parse(IntegrationTestBase.KEYCLOAK_IMAGE))
                .withCopyFileToContainer(MountableFile.forHostPath(IntegrationTestBase.PLUGIN_JAR.toPath()),
                    "/opt/keycloak/providers/keycloak-scim.jar")
                .withEnv("KC_SPI_EVENTS_LISTENER_SCIM_DISPATCH_THREADS", "0")
                .withCommand("start-dev")
                .withLogConsumer(log)
                .waitingFor(Wait.forLogMessage(".*(Bad SCIM node setting|Listening on).*", 1)
                    .withStartupTimeout(Duration.ofMinutes(3)))) {
            try {
                keycloak.start();
            } catch (ContainerLaunchException e) {
                // Keycloak can exit before Testcontainers checks that it runs.
            }

            await().atMost(10, SECONDS).untilAsserted(() -> assertTrue(
                log.toUtf8String().contains("spi-events-listener-scim-dispatch-threads is '0'"),
                "the error names the option and the value: " + log.toUtf8String()));
            assertFalse(log.toUtf8String().contains("Listening on"), "Keycloak must not start: " + log.toUtf8String());
        }
    }
}
