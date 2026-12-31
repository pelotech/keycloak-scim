package sh.libre.scim.integration;

import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.UUID;
import java.util.regex.Pattern;

import dasniko.testcontainers.keycloak.KeycloakContainer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.representations.idm.RealmRepresentation;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import sh.libre.scim.config.ScimSettings;

/**
 * Two clustered nodes on one database. A schedule setting that node A saves
 * reaches the timers of node B within the watch interval (one minute),
 * without a restart. A component that node A removes stops on node B too.
 */
class ScimScheduleClusterIT extends IntegrationTestBase {

    /** The watch interval and some time for the cache and the check itself. */
    private static final Duration WATCH_WAIT = Duration.ofSeconds(100);

    private static GenericContainer<?> postgres;
    private static KeycloakContainer nodeA;
    private static KeycloakContainer nodeB;
    private static Keycloak adminA;

    @BeforeAll
    static void startCluster() {
        postgres = new GenericContainer<>("postgres:16-alpine")
            .withNetwork(network)
            .withNetworkAliases("schedule-db")
            .withEnv("POSTGRES_DB", "keycloak")
            .withEnv("POSTGRES_USER", "keycloak")
            .withEnv("POSTGRES_PASSWORD", "keycloak")
            .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2));
        postgres.start();
        // One node at a time: the first one creates the schema and the admin user.
        nodeA = clusterNode();
        nodeA.start();
        nodeB = clusterNode();
        nodeB.start();
        await().atMost(Duration.ofSeconds(60)).until(() ->
            Pattern.compile("ISPN000094.*\\(2\\)").matcher(nodeB.getLogs()).find());
        adminA = AdminClients.forContainer(nodeA);
    }

    private static KeycloakContainer clusterNode() {
        // start-dev, not --optimized: the test image is built for dev-file.
        return new KeycloakContainer(KEYCLOAK_IMAGE)
            .withNetwork(network)
            .withEnv("KC_CACHE", "ispn")
            .withEnv("KC_DB", "postgres")
            .withEnv("KC_DB_URL", "jdbc:postgresql://schedule-db:5432/keycloak")
            .withEnv("KC_DB_USERNAME", "keycloak")
            .withEnv("KC_DB_PASSWORD", "keycloak");
    }

    @AfterAll
    static void stopCluster() {
        for (var c : new java.lang.AutoCloseable[] {adminA, nodeB, nodeA, postgres}) {
            try {
                if (c != null) {
                    c.close();
                }
            } catch (Exception e) {
                // Ryuk removes what is left.
            }
        }
    }

    private static void awaitNodeBLog(String line) {
        await().atMost(WATCH_WAIT).pollInterval(Duration.ofSeconds(2)).until(() ->
            nodeB.getLogs().contains(line));
    }

    @Test
    void aDriftIntervalSavedOnOneNodeIsScheduledAndRemovedOnTheOther() {
        String realmName = "sched-" + UUID.randomUUID().toString().substring(0, 8);
        var realmRep = new RealmRepresentation();
        realmRep.setRealm(realmName);
        realmRep.setEnabled(true);
        adminA.realms().create(realmRep);
        RealmResource realm = adminA.realm(realmName);
        addScimStorageProvider(realm, cfg -> cfg.putSingle(ScimSettings.DRIFT_CHECK_INTERVAL_SECONDS, "0"));
        String componentId = scimComponent(realm).getId();
        String task = "Drift check scim-drift-" + componentId;

        var rep = realm.components().component(componentId).toRepresentation();
        rep.getConfig().putSingle(ScimSettings.DRIFT_CHECK_INTERVAL_SECONDS, "300");
        realm.components().component(componentId).update(rep);
        awaitNodeBLog(task + " scheduled: interval=300s");

        realm.components().component(componentId).remove();
        awaitNodeBLog(task + " cancelled");
    }
}
