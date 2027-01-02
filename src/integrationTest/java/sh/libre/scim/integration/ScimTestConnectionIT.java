package sh.libre.scim.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

/** The test-connection route sends one request, and says what failed. */
class ScimTestConnectionIT extends IntegrationTestBase {

    private static final ObjectMapper JSON = new ObjectMapper();

    private HttpResponse<String> post(String realmName, String componentId, String token, String body)
            throws Exception {
        var http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        var request = HttpRequest.newBuilder(URI.create(keycloak().getAuthServerUrl() + "/admin/realms/"
                + realmName + "/scim/components/" + componentId + "/test-connection"))
            .POST(body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + token)
            .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode testConnection(String realmName, String componentId) throws Exception {
        var response = post(realmName, componentId, reconcileToken(realmName), null);
        assertEquals(200, response.statusCode(), "test-connection body was: " + response.body());
        return JSON.readTree(response.body());
    }

    private static void stubServiceProviderConfig() {
        wireMock.stubFor(get(urlPathEqualTo("/ServiceProviderConfig")).willReturn(aResponse()
            .withStatus(200)
            .withHeader("Content-Type", "application/scim+json")
            .withBody("""
                {"schemas": ["urn:ietf:params:scim:schemas:core:2.0:ServiceProviderConfig"],
                 "patch": {"supported": true}, "filter": {"supported": true, "maxResults": 100}}""")));
    }

    private static void stubUserList(int status) {
        wireMock.stubFor(get(urlPathEqualTo("/Users")).willReturn(aResponse()
            .withStatus(status)
            .withHeader("Content-Type", "application/scim+json")
            .withBody(status == 200
                ? "{\"schemas\": [\"urn:ietf:params:scim:api:messages:2.0:ListResponse\"], \"totalResults\": 0, "
                    + "\"startIndex\": 1, \"itemsPerPage\": 0, \"Resources\": []}"
                : "{\"detail\": \"insufficient scope\"}")));
    }

    @Test
    void aServerThatAnswersIsOk() throws Exception {
        stubServiceProviderConfig();
        stubUserList(200);
        var r = newRealmWithScimAndLdap();

        var test = testConnection(r.name(), scimComponent(r.realm()).getId());

        assertTrue(test.path("ok").asBoolean(), "got: " + test);
        assertEquals(100, test.path("serviceProviderConfig").path("filter.maxResults").asInt(), "got: " + test);
        assertEquals(2, test.path("checked").size(), "the test reads /Users too, got: " + test);
    }

    @Test
    void aRefusedUserReadIsAnAuthProblem() throws Exception {
        stubServiceProviderConfig();
        stubUserList(403);
        var r = newRealmWithScimAndLdap();

        var test = testConnection(r.name(), scimComponent(r.realm()).getId());

        assertEquals("auth", test.path("problem").asText(), "got: " + test);
        assertEquals(403, test.path("status").asInt(), "got: " + test);
        assertTrue(test.path("detail").asText().contains("/Users"), "got: " + test);
    }

    @Test
    void unsavedSettingsNeedManageRealmAndTheSecretForANewUrl() throws Exception {
        stubServiceProviderConfig();
        stubUserList(200);
        var r = newRealmWithScimAndLdapAndConfig(cfg -> {
            cfg.putSingle("endpoint", "http://host.testcontainers.internal:1");
            cfg.putSingle("auth-method", "bearer");
            cfg.putSingle("auth-bearer-token", "saved-token");
        });
        String componentId = scimComponent(r.realm()).getId();
        String wireMockUrl = "http://host.testcontainers.internal:" + wireMock.port();
        String masked = "{\"config\": {\"endpoint\": \"" + wireMockUrl + "\", \"auth-bearer-token\": \"**********\"}}";
        String given = "{\"config\": {\"endpoint\": \"" + wireMockUrl + "\", \"auth-bearer-token\": \"new-token\"}}";

        assertEquals(403, post(r.name(), componentId, reconcileToken(r.name()), given).statusCode(),
            "manage-users alone cannot test unsaved settings");
        String adminToken = admin().tokenManager().getAccessTokenString();
        var refused = post(r.name(), componentId, adminToken, masked);
        assertEquals(400, refused.statusCode(), "a saved secret must not go to a new URL, got: " + refused.body());

        var response = post(r.name(), componentId, adminToken, given);
        assertEquals(200, response.statusCode(), "body was: " + response.body());
        var test = JSON.readTree(response.body());
        assertTrue(test.path("ok").asBoolean(), "got: " + test);
        assertEquals("[\"auth-bearer-token\",\"endpoint\"]", test.path("overridden").toString(), "got: " + test);
        wireMock.verify(com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor(
                urlPathEqualTo("/ServiceProviderConfig"))
            .withHeader("Authorization", com.github.tomakehurst.wiremock.client.WireMock.equalTo("Bearer new-token")));
    }

    @Test
    void aRefusedCredentialIsAnAuthProblem() throws Exception {
        wireMock.stubFor(get(urlPathEqualTo("/ServiceProviderConfig")).willReturn(aResponse()
            .withStatus(401)
            .withBody("{\"detail\":\"bad token\"}")));
        var r = newRealmWithScimAndLdap();

        var test = testConnection(r.name(), scimComponent(r.realm()).getId());

        assertFalse(test.path("ok").asBoolean(), "got: " + test);
        assertEquals("auth", test.path("problem").asText(), "got: " + test);
        assertEquals(401, test.path("status").asInt(), "got: " + test);
    }

    @Test
    void aClosedPortIsAConnectProblem() throws Exception {
        var r = newRealmWithScimAndLdapAndConfig(cfg ->
            cfg.putSingle("endpoint", "http://host.testcontainers.internal:1"));

        var test = testConnection(r.name(), scimComponent(r.realm()).getId());

        assertFalse(test.path("ok").asBoolean(), "got: " + test);
        assertEquals("connect", test.path("problem").asText(), "got: " + test);
    }

    @Test
    void testOnSaveStopsAFailedSaveAndIsNeverStored() throws Exception {
        wireMock.stubFor(get(urlPathEqualTo("/ServiceProviderConfig")).willReturn(aResponse()
            .withStatus(401)
            .withBody("{\"detail\":\"bad token\"}")));
        var r = newRealmWithScimAndLdap();
        var component = scimComponent(r.realm());
        var resource = r.realm().components().component(component.getId());
        String savedName = component.getName();
        component.setName("renamed");
        component.getConfig().putSingle("test-connection-on-save", "true");

        var refused = assertThrows(jakarta.ws.rs.BadRequestException.class, () -> resource.update(component));
        String message = JSON.readTree(refused.getResponse().readEntity(String.class)).path("errorMessage").asText();
        assertTrue(message.startsWith("Connection test failed (auth)"), "got: " + message);
        assertTrue(message.contains("{\"detail\":\"bad token\"}"), "the server's answer is not changed, got: " + message);
        assertEquals(savedName, resource.toRepresentation().getName(), "a failed test stops the save");

        stubServiceProviderConfig();
        stubUserList(200);
        resource.update(component);
        var saved = resource.toRepresentation();
        assertEquals("renamed", saved.getName(), "a good test saves");
        assertFalse(saved.getConfig().containsKey("test-connection-on-save"), "got: " + saved.getConfig());
    }
}
