package sh.libre.scim.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

    private JsonNode testConnection(String realmName, String componentId) throws Exception {
        var http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        var request = HttpRequest.newBuilder(URI.create(keycloak().getAuthServerUrl() + "/admin/realms/"
                + realmName + "/scim/components/" + componentId + "/test-connection"))
            .POST(HttpRequest.BodyPublishers.noBody())
            .header("Authorization", "Bearer " + reconcileToken(realmName))
            .build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), "test-connection body was: " + response.body());
        return JSON.readTree(response.body());
    }

    @Test
    void aServerThatAnswersIsOk() throws Exception {
        wireMock.stubFor(get(urlPathEqualTo("/ServiceProviderConfig")).willReturn(aResponse()
            .withStatus(200)
            .withHeader("Content-Type", "application/scim+json")
            .withBody("""
                {"schemas": ["urn:ietf:params:scim:schemas:core:2.0:ServiceProviderConfig"],
                 "patch": {"supported": true}, "filter": {"supported": true, "maxResults": 100}}""")));
        var r = newRealmWithScimAndLdap();

        var test = testConnection(r.name(), scimComponent(r.realm()).getId());

        assertTrue(test.path("ok").asBoolean(), "got: " + test);
        assertEquals(100, test.path("serviceProviderConfig").path("filter.maxResults").asInt(), "got: " + test);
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
}
