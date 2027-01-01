package sh.libre.scim.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dasniko.testcontainers.keycloak.KeycloakContainer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.representations.idm.RealmRepresentation;

/**
 * Failed outbox rows: the status shows them, the failed route lists them,
 * and the retry route sends them again. Its own Keycloak sets the test aid
 * {@code -Dscim.outbox.maxAttempts=2}, so a row fails after two sends
 * instead of after about 8 minutes of backoff.
 */
class ScimOutboxFailedIT extends IntegrationTestBase {

    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private static final ObjectMapper JSON = new ObjectMapper();
    private static KeycloakContainer node;
    private static Keycloak nodeAdmin;

    @BeforeAll
    static void startNode() {
        node = newKeycloak()
            .withEnabledMetrics()
            .withEnv("JAVA_OPTS_APPEND", "-Dscim.outbox.maxAttempts=2");
        node.start();
        nodeAdmin = AdminClients.forContainer(node);
    }

    @AfterAll
    static void stopNode() {
        if (nodeAdmin != null) {
            nodeAdmin.close();
        }
        if (node != null) {
            node.stop();
        }
    }

    private JsonNode call(String method, String realm, String path) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(node.getAuthServerUrl() + "/admin/realms/" + realm
                + "/scim/components/" + path))
            .header("Authorization", "Bearer " + nodeAdmin.tokenManager().getAccessTokenString())
            .method(method, HttpRequest.BodyPublishers.noBody())
            .build();
        var response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), method + " " + path + " gave: " + response.body());
        return JSON.readTree(response.body());
    }

    @Test
    void aFailedCreateIsListedAndTheRetryRouteSendsIt() throws Exception {
        wireMock.stubFor(post(urlPathEqualTo("/Users")).willReturn(aResponse().withStatus(503)));
        String realmName = "failed-" + UUID.randomUUID().toString().substring(0, 8);
        var rep = new RealmRepresentation();
        rep.setRealm(realmName);
        rep.setEnabled(true);
        nodeAdmin.realms().create(rep);
        RealmResource realm = nodeAdmin.realm(realmName);
        addScimStorageProvider(realm, cfg -> cfg.putSingle("groups-enabled", "false"));
        enableScimEventListener(realm);
        String componentId = realm.components().query(null, "org.keycloak.storage.UserStorageProvider").stream()
            .filter(c -> "scim".equals(c.getProviderId())).findFirst().orElseThrow().getId();
        String userId = createAdminUser(realm, "stuck", "stuck@test.local");

        // Two failed sends, 1 s apart, make the row failed.
        await().atMost(60, SECONDS).untilAsserted(() ->
            assertEquals(1, call("GET", realmName, componentId + "/status").path("outbox").path("failed").asInt()));
        var failed = call("GET", realmName, componentId + "/outbox/failed");
        assertEquals(1, failed.size(), "failed rows: " + failed);
        assertEquals("User", failed.get(0).path("type").asText());
        assertEquals(userId, failed.get(0).path("resourceId").asText());
        assertEquals("create", failed.get(0).path("op").asText());
        assertEquals(2, failed.get(0).path("attempts").asInt());
        assertTrue(!failed.get(0).path("lastError").asText().isEmpty(), "the error: " + failed);
        await().atMost(15, SECONDS).untilAsserted(() -> assertEquals(1.0,
            scimMetrics(node).get("keycloak_scim_outbox_rows{state=\"failed\"}"), "the metric shows the row"));

        stubScimUserCreateOk();
        var retried = call("POST", realmName, componentId + "/outbox/retry?type=User&resourceId=" + userId);
        assertEquals(1, retried.path("retried").asInt());

        var stuck = postRequestedFor(urlPathEqualTo("/Users"))
            .withRequestBody(matchingJsonPath("$.userName", equalTo("stuck")));
        await().atMost(30, SECONDS).untilAsserted(() -> {
            var status = call("GET", realmName, componentId + "/status").path("outbox");
            assertEquals(0, status.path("failed").asInt(), "status: " + status);
            assertEquals(0, status.path("ready").asInt(), "status: " + status);
        });
        assertTrue(wireMock.findAll(stuck).size() >= 3, "two failed POSTs and the retried one");
        assertEquals(0, call("GET", realmName, componentId + "/outbox/failed").size());
    }
}
