package sh.libre.scim.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

/**
 * The drift route lists the server's users and compares them with the
 * mapping table. The send route makes the mappings, so nothing is async.
 */
class ScimDriftIT extends IntegrationTestBase {

    private static final ObjectMapper JSON = new ObjectMapper();

    private HttpResponse<String> post(String realmName, String path) throws Exception {
        var http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        var request = HttpRequest.newBuilder(URI.create(keycloak().getAuthServerUrl() + "/admin/realms/"
                + realmName + "/scim/" + path))
            .POST(HttpRequest.BodyPublishers.noBody())
            .header("Authorization", "Bearer " + reconcileToken(realmName))
            .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private void sendWithRemoteId(String realmName, String componentId, String userId, String remoteId)
            throws Exception {
        stubScimUserCreateOk(remoteId);
        var response = post(realmName, "components/" + componentId + "/users/" + userId + "/send");
        assertEquals(200, response.statusCode(), "send body was: " + response.body());
    }

    @Test
    void theCheckFindsAnUnmappedServerUserAndAGoneMapping() throws Exception {
        var r = newRealmWithScimAndLdap();
        String componentId = scimComponent(r.realm()).getId();
        String alice = createAdminUser(r.realm(), "drift-alice", "drift-alice@test.local");
        String bob = createAdminUser(r.realm(), "drift-bob", "drift-bob@test.local");
        String carol = createAdminUser(r.realm(), "drift-carol", "drift-carol@test.local");
        sendWithRemoteId(r.name(), componentId, alice, "srv-alice");
        sendWithRemoteId(r.name(), componentId, carol, "srv-carol");

        // The server has alice (mapped), and bob (no mapping). Carol's server user is gone.
        wireMock.stubFor(get(urlPathEqualTo("/Users")).willReturn(aResponse()
            .withStatus(200)
            .withHeader("Content-Type", "application/scim+json")
            .withBody("""
                {"schemas": ["urn:ietf:params:scim:api:messages:2.0:ListResponse"],
                 "totalResults": 2, "startIndex": 1, "itemsPerPage": 2,
                 "Resources": [
                   {"schemas": ["urn:ietf:params:scim:schemas:core:2.0:User"], "id": "srv-alice",
                    "externalId": "%s", "userName": "drift-alice"},
                   {"schemas": ["urn:ietf:params:scim:schemas:core:2.0:User"], "id": "srv-bob",
                    "externalId": "%s", "userName": "drift-bob"}]}""".formatted(alice, bob))));

        var response = post(r.name(), "components/" + componentId + "/drift");

        assertEquals(200, response.statusCode(), "drift body was: " + response.body());
        JsonNode users = JSON.readTree(response.body()).path("users");
        assertEquals(2, users.path("onServer").asInt(), "got: " + users);
        assertEquals(1, users.path("unmapped").asInt(), "got: " + users);
        assertEquals(bob, users.path("unmappedListed").path(0).path("keycloakId").asText(), "got: " + users);
        assertEquals(1, users.path("gone").asInt(), "got: " + users);
        assertEquals("srv-carol", users.path("goneListed").path(0).path("serverId").asText(), "got: " + users);
    }

    @Test
    void aFailedListGives502() throws Exception {
        wireMock.stubFor(get(urlPathEqualTo("/Users")).willReturn(aResponse().withStatus(403)));
        var r = newRealmWithScimAndLdap();
        String componentId = scimComponent(r.realm()).getId();

        var response = post(r.name(), "components/" + componentId + "/drift");

        assertEquals(502, response.statusCode(), "drift body was: " + response.body());
        var body = JSON.readTree(response.body());
        assertTrue(!body.path("complete").asBoolean() && body.path("error").asText().contains("403"),
            "got: " + body);
    }
}
