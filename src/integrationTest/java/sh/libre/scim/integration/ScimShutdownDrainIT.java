package sh.libre.scim.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.UUID;

import dasniko.testcontainers.keycloak.KeycloakContainer;
import org.junit.jupiter.api.Test;
import org.keycloak.representations.idm.RealmRepresentation;

/**
 * The shutdown drain of the SCIM queues. Each start runs its own Keycloak on
 * a Postgres database, queues creates against a slow SCIM server, and stops
 * the container with SIGTERM. It prints how many creates the drain sent.
 * Keycloak closes the provider factories in no fixed order, so the test
 * repeats over several starts.
 */
class ScimShutdownDrainIT extends IntegrationTestBase {

    private static final int USERS = 20;
    private static final int STARTS = 3;
    private static final int CREATE_DELAY_MS = 250;

    /** Removes the users of one start, so the next start queues the same number. */
    private void removeLdapUsers(List<String> uids) {
        for (String uid : uids) {
            try {
                deleteLdapEntry(ldapUserDn(uid));
            } catch (Exception e) {
                // The next run seeds new names, so a left entry does no harm.
            }
        }
    }

    private int userPosts() {
        return wireMock.countRequestsMatching(postRequestedFor(urlPathEqualTo("/Users")).build()).getCount();
    }

    @Test
    void aStoppingNodeDrainsWithinItsLimit() throws Exception {
        stubScimUserCreateOk(CREATE_DELAY_MS);
        // A real database server. The dev H2 database closes itself at the
        // first signal, before Keycloak closes anything, so it cannot show
        // what the drain does.
        var postgres = new org.testcontainers.containers.GenericContainer<>("postgres:16-alpine")
            .withNetwork(network)
            .withNetworkAliases("drain-db")
            .withEnv("POSTGRES_DB", "keycloak")
            .withEnv("POSTGRES_USER", "keycloak")
            .withEnv("POSTGRES_PASSWORD", "keycloak")
            .waitingFor(org.testcontainers.containers.wait.strategy.Wait.forLogMessage(
                ".*database system is ready to accept connections.*", 2));
        postgres.start();
        try {
            runStarts();
        } finally {
            postgres.stop();
        }
    }

    private void runStarts() throws Exception {
        var lines = new java.util.ArrayList<String>();
        for (int start = 1; start <= STARTS; start++) {
            wireMock.resetRequests();
            // The test image already holds the plugin. start-dev, not --optimized,
            // because the image is built for dev-file and this node uses Postgres.
            var node = new KeycloakContainer(KEYCLOAK_IMAGE)
                .withNetwork(network)
                // One worker and a slow server, so the creates wait in the queue.
                .withEnv("KC_SPI_EVENTS_LISTENER_SCIM_DISPATCH_THREADS", "1")
                .withEnv("KC_SPI_EVENTS_LISTENER_SCIM_SHUTDOWN_DRAIN_SECONDS", "30")
                .withEnv("KC_DB", "postgres")
                .withEnv("KC_DB_URL", "jdbc:postgresql://drain-db:5432/keycloak")
                .withEnv("KC_DB_USERNAME", "keycloak")
                .withEnv("KC_DB_PASSWORD", "keycloak");
            node.start();
            try (var admin = AdminClients.forContainer(node)) {
                String name = "drain-" + UUID.randomUUID().toString().substring(0, 8);
                var rep = new RealmRepresentation();
                rep.setRealm(name);
                rep.setEnabled(true);
                admin.realms().create(rep);
                var realm = admin.realm(name);
                addScimStorageProvider(realm, cfg -> {});
                String ldapId = addLdapFederation(realm);
                attachScimMapper(realm, ldapId);
                var seeded = seedLdapUsers(name + "-", USERS);
                try {

                    triggerFullSync(realm, ldapId);
                int beforeStop = userPosts();

                // docker stop sends SIGTERM, and SIGKILL only after the timeout.
                long stopStart = System.nanoTime();
                node.getDockerClient().stopContainerCmd(node.getContainerId()).withTimeout(60).exec();
                long stopSeconds = (System.nanoTime() - stopStart) / 1_000_000_000L;
                int sent = userPosts();
                String drainLine = node.getLogs().lines()
                    .filter(l -> l.contains("SCIM shutdown drain") && l.contains("sent"))
                    .findFirst().orElse("(no drain line)");
                lines.add("start " + start + ": " + beforeStop + " sent before the stop, "
                    + (sent - beforeStop) + " during the stop, stop took "
                    + stopSeconds + " s; " + drainLine);
                assertTrue(drainLine.contains("SCIM shutdown drain"), "the drain reports its result");
                assertTrue(stopSeconds < 40, "the drain ends within its limit: " + stopSeconds + " s");
                } finally {
                    removeLdapUsers(seeded);
                }
            } finally {
                node.stop();
            }
        }
        // Measured on 26.0.8 and 26.8.3: Keycloak stops its caches before it
        // closes the plugin factories, so the queued tasks fail. See the
        // release 2.0 design, part 5. This is why the drain is off by default.
        lines.forEach(l -> System.out.println("DRAIN " + KEYCLOAK_IMAGE + " " + l));
    }
}
