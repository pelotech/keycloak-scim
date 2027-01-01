package sh.libre.scim.integration;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dasniko.testcontainers.keycloak.KeycloakContainer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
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
 * The plugin keeps its state in the Keycloak database, so a restart loses
 * nothing. The first Keycloak sends a user and runs a sync. A second
 * Keycloak on the same database, after the first one stops, must update and
 * delete the same server user, and show the sync result.
 */
class ScimRestartIT extends IntegrationTestBase {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    private static GenericContainer<?> postgres;
    private static Scim2Server server;

    @BeforeAll
    static void startDatabaseAndServer() {
        postgres = new GenericContainer<>("postgres:16-alpine")
            .withNetwork(network)
            .withNetworkAliases("restart-db")
            .withEnv("POSTGRES_DB", "keycloak")
            .withEnv("POSTGRES_USER", "keycloak")
            .withEnv("POSTGRES_PASSWORD", "keycloak")
            .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2));
        postgres.start();
        server = new Scim2Server(network, "scim2-restart");
    }

    @AfterAll
    static void stopDatabaseAndServer() {
        if (server != null) {
            server.close();
        }
        if (postgres != null) {
            postgres.stop();
        }
    }

    private static KeycloakContainer node() {
        // start-dev, not --optimized, because the image is built for dev-file.
        return new KeycloakContainer(KEYCLOAK_IMAGE)
            .withNetwork(network)
            .withEnv("KC_DB", "postgres")
            .withEnv("KC_DB_URL", "jdbc:postgresql://restart-db:5432/keycloak")
            .withEnv("KC_DB_USERNAME", "keycloak")
            .withEnv("KC_DB_PASSWORD", "keycloak");
    }

    private static JsonNode status(KeycloakContainer node, Keycloak admin, String realm, String componentId)
            throws Exception {
        var request = HttpRequest.newBuilder(URI.create(node.getAuthServerUrl() + "/admin/realms/" + realm
                + "/scim/components/" + componentId + "/status"))
            .header("Authorization", "Bearer " + admin.tokenManager().getAccessTokenString())
            .GET()
            .build();
        var response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), "status body was: " + response.body());
        return JSON.readTree(response.body());
    }

    @Test
    void aRestartedKeycloakUpdatesAndDeletesTheSameServerUser() throws Exception {
        String tenant = "restart";
        String userId;
        String componentId;
        String serverId;
        String lastSync;
        try (var first = node()) {
            first.start();
            try (var admin = AdminClients.forContainer(first)) {
                var rep = new RealmRepresentation();
                rep.setRealm(tenant);
                rep.setEnabled(true);
                admin.realms().create(rep);
                RealmResource realm = admin.realm(tenant);
                addScimStorageProvider(realm, cfg -> {
                    cfg.putSingle(ScimSettings.ENDPOINT, server.endpoint(tenant));
                    cfg.putSingle(ScimSettings.AUTH_METHOD, "bearer");
                    cfg.putSingle(ScimSettings.AUTH_BEARER_TOKEN, Scim2Server.TOKEN);
                    cfg.putSingle(ScimSettings.SYNC_EXPORT, "true");
                    // The delete needs the mapping, so it shows that the mapping survived.
                    cfg.putSingle(ScimSettings.USERS_REMOVAL, "delete");
                });
                enableScimEventListener(realm);
                componentId = scimComponent(realm).getId();
                userId = createAdminUser(realm, "restart-ann", "restart-ann@test.local");
                serverId = server.awaitOne(tenant, "Users", "externalId eq \"" + userId + "\"").path("id").asText();

                var result = realm.userStorage().syncUsers(componentId, "triggerFullSync");
                assertEquals(0, result.getFailed(), "sync: " + result.getStatus());
                lastSync = status(first, admin, tenant, componentId).path("lastSync").path("at").asText();
                assertTrue(!lastSync.isEmpty(), "the sync result is stored");
            }
            // A graceful stop, as in a real restart. close() alone kills the container.
            first.getDockerClient().stopContainerCmd(first.getContainerId()).withTimeout(30).exec();
        }

        try (var second = node()) {
            second.start();
            try (var admin = AdminClients.forContainer(second)) {
                RealmResource realm = admin.realm(tenant);
                assertEquals(lastSync, status(second, admin, tenant, componentId).path("lastSync").path("at").asText(),
                    "the second Keycloak shows the sync of the first one");

                var user = realm.users().get(userId);
                var rep = user.toRepresentation();
                rep.setEmail("restart-ann-2@test.local");
                user.update(rep);
                // The first node stopped and gave back its outbox lease, so the
                // second node sends at once, not after the 60 s stale time.
                await().atMost(30, SECONDS).untilAsserted(() -> {
                    var found = server.find(tenant, "Users", "userName eq \"restart-ann\"");
                    assertEquals(1, found.size(), "no second server user: " + found);
                    assertEquals(serverId, found.get(0).path("id").asText(), "the same server user: " + found);
                    assertEquals("restart-ann-2@test.local",
                        found.get(0).path("emails").path(0).path("value").asText(), "got: " + found);
                });

                user.remove();
                await().atMost(30, SECONDS).untilAsserted(() -> assertEquals(0,
                    server.find(tenant, "Users", "userName eq \"restart-ann\"").size(),
                    "the server user is removed"));
            }
        }
    }
}
