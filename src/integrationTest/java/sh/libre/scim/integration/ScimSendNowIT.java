package sh.libre.scim.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

/**
 * The send routes send one user or group at once, and return the mapping.
 * The SCIM event listener is off, so only the route sends.
 */
class ScimSendNowIT extends IntegrationTestBase {

    private static final ObjectMapper JSON = new ObjectMapper();

    private HttpResponse<String> send(String realmName, String componentId, String path) throws Exception {
        var http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        var request = HttpRequest.newBuilder(URI.create(keycloak().getAuthServerUrl() + "/admin/realms/"
                + realmName + "/scim/components/" + componentId + "/" + path + "/send"))
            .POST(HttpRequest.BodyPublishers.noBody())
            .header("Authorization", "Bearer " + reconcileToken(realmName))
            .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void aFirstSendCreatesAndASecondSendReplaces() throws Exception {
        stubScimUserCreateOk();
        stubScimUserUpdateOk();
        var r = newRealmWithScimAndLdap();
        String componentId = scimComponent(r.realm()).getId();
        String userId = createAdminUser(r.realm(), "send-now", "send-now@test.local");

        var first = send(r.name(), componentId, "users/" + userId);
        assertEquals(200, first.statusCode(), "body was: " + first.body());
        var created = JSON.readTree(first.body());
        assertEquals("create", created.path("action").asText(), "got: " + created);
        assertTrue(created.path("sent").asBoolean(), "got: " + created);
        assertFalse(created.path("remoteId").asText().isEmpty(), "the mapping has a remote id, got: " + created);
        assertEquals(1, wireMock.countRequestsMatching(postRequestedFor(urlPathEqualTo("/Users")).build()).getCount());

        var second = send(r.name(), componentId, "users/" + userId);
        assertEquals(200, second.statusCode(), "body was: " + second.body());
        assertEquals("replace", JSON.readTree(second.body()).path("action").asText(), "got: " + second.body());
        assertEquals(1, wireMock.countRequestsMatching(putRequestedFor(urlPathMatching("/Users/.*")).build()).getCount());
    }

    @Test
    void aRefusedSendGives502WithTheReason() throws Exception {
        wireMock.stubFor(post(urlPathEqualTo("/Users")).willReturn(aResponse()
            .withStatus(400)
            .withHeader("Content-Type", "application/scim+json")
            .withBody("{\"detail\":\"userName is not valid\"}")));
        var r = newRealmWithScimAndLdap();
        String componentId = scimComponent(r.realm()).getId();
        String userId = createAdminUser(r.realm(), "send-bad", "send-bad@test.local");

        var response = send(r.name(), componentId, "users/" + userId);

        assertEquals(502, response.statusCode(), "body was: " + response.body());
        var body = JSON.readTree(response.body());
        assertFalse(body.path("sent").asBoolean(), "got: " + body);
        assertTrue(body.path("detail").asText().contains("400"), "the reason names the status, got: " + body);
    }

    @Test
    void anUnknownUserGives404AndGroupsOffGives409() throws Exception {
        var r = newRealmWithScimAndLdap();
        String componentId = scimComponent(r.realm()).getId();
        String groupId = createGroup(r.realm(), "send-group");

        assertEquals(404, send(r.name(), componentId, "users/no-such-user").statusCode());
        assertEquals(409, send(r.name(), componentId, "groups/" + groupId).statusCode());
    }
}
