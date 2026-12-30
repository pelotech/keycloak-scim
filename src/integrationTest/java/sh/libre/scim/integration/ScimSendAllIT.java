package sh.libre.scim.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HashMap;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.common.util.MultivaluedHashMap;
import org.keycloak.representations.idm.ComponentRepresentation;
import org.keycloak.representations.idm.RealmRepresentation;

/**
 * The realm-wide send route sends one user to each SCIM component, and
 * reports each result. The SCIM event listener is off, so only the route sends.
 */
class ScimSendAllIT extends IntegrationTestBase {

    private static final ObjectMapper JSON = new ObjectMapper();

    private HttpResponse<String> sendToAll(String realmName, String path) throws Exception {
        var http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        var request = HttpRequest.newBuilder(URI.create(keycloak().getAuthServerUrl() + "/admin/realms/"
                + realmName + "/scim/" + path + "/send"))
            .POST(HttpRequest.BodyPublishers.noBody())
            .header("Authorization", "Bearer " + reconcileToken(realmName))
            .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void eachComponentGetsTheUserAndAFailureGives502() throws Exception {
        wireMock.stubFor(post(urlPathEqualTo("/send-a/Users")).willReturn(aResponse()
            .withStatus(201)
            .withHeader("Content-Type", "application/scim+json")
            .withBody("""
                {"id": "%s", "userName": "placeholder", "active": true,
                 "schemas": ["urn:ietf:params:scim:schemas:core:2.0:User"]}""".formatted(UUID.randomUUID()))));
        wireMock.stubFor(post(urlPathEqualTo("/send-b/Users")).willReturn(aResponse()
            .withStatus(400)
            .withHeader("Content-Type", "application/scim+json")
            .withBody("{\"detail\": \"userName is not valid\"}")));
        String realmName = "send-all-" + UUID.randomUUID().toString().substring(0, 8);
        var rep = new RealmRepresentation();
        rep.setRealm(realmName);
        rep.setEnabled(true);
        admin().realms().create(rep);
        var realm = admin().realm(realmName);
        try {
            addScimComponent(realm, "send-a", "/send-a");
            addScimComponent(realm, "send-b", "/send-b");
            String userId = createAdminUser(realm, "send-all", "send-all@test.local");

            var response = sendToAll(realmName, "users/" + userId);

            assertEquals(502, response.statusCode(), "body was: " + response.body());
            var byName = new HashMap<String, JsonNode>();
            JSON.readTree(response.body()).path("components").forEach(c -> byName.put(c.path("componentName").asText(), c));
            assertTrue(byName.get("send-a").path("send").path("sent").asBoolean(), "got: " + byName);
            assertFalse(byName.get("send-b").path("send").path("sent").asBoolean(), "got: " + byName);

            assertEquals(404, sendToAll(realmName, "users/no-such-user").statusCode());
        } finally {
            realm.remove();
        }
    }

    private void addScimComponent(RealmResource realm, String name, String pathPrefix) {
        var scim = new ComponentRepresentation();
        scim.setName(name);
        scim.setProviderType("org.keycloak.storage.UserStorageProvider");
        scim.setProviderId("scim");
        var cfg = new MultivaluedHashMap<String, String>();
        cfg.putSingle("endpoint", "http://host.testcontainers.internal:" + wireMock.port() + pathPrefix);
        cfg.putSingle("auth-method", "none");
        cfg.putSingle("users-enabled", "true");
        cfg.putSingle("groups-enabled", "false");
        cfg.putSingle("enabled", "true");
        scim.setConfig(cfg);
        try (var resp = realm.components().add(scim)) {
            if (resp.getStatus() >= 400) {
                throw new IllegalStateException("SCIM provider create failed: " + resp.getStatus());
            }
        }
    }
}
