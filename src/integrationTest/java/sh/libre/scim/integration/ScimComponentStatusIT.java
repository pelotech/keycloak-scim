package sh.libre.scim.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.patchRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import sh.libre.scim.config.ScimSettings;

/**
 * The status route reads the last sync, the last reconcile, and the newest
 * read of /ServiceProviderConfig from the database, and gives 404 for an id
 * that is not a SCIM component.
 */
class ScimComponentStatusIT extends IntegrationTestBase {

    private static final ObjectMapper JSON = new ObjectMapper();

    private HttpResponse<String> getStatus(String realmName, String componentId) throws Exception {
        var http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        var request = HttpRequest.newBuilder(URI.create(keycloak().getAuthServerUrl() + "/admin/realms/"
                + realmName + "/scim/components/" + componentId + "/status"))
            .GET()
            .header("Authorization", "Bearer " + reconcileToken(realmName))
            .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode status(String realmName, String componentId) throws Exception {
        var response = getStatus(realmName, componentId);
        assertEquals(200, response.statusCode(), "status body was: " + response.body());
        return JSON.readTree(response.body());
    }

    @Test
    void theStatusShowsTheLastSyncAndReconcile() throws Exception {
        stubScimUserCreateOk();
        stubScimUserUpdateOk();
        var r = newRealmWithScimAndLdapAndConfig(cfg -> cfg.putSingle("sync-export", "true"));
        String componentId = scimComponent(r.realm()).getId();

        var before = status(r.name(), componentId);
        assertTrue(before.path("lastSync").isMissingNode(), "no sync yet, got: " + before);
        assertTrue(before.path("node").isObject(), "the node part is always there, got: " + before);

        r.realm().userStorage().syncUsers(componentId, "triggerFullSync");
        var afterSync = status(r.name(), componentId);
        assertTrue(afterSync.path("lastSync").path("result").asText().contains("updated users"),
            "the sync result is stored, got: " + afterSync);
        assertTrue(afterSync.path("lease").isMissingNode(), "the sync released its lease, got: " + afterSync);

        var reconcile = postReconcile(r.name(), componentId, null);
        assertEquals(200, reconcile.statusCode(), "reconcile body was: " + reconcile.body());
        var afterReconcile = status(r.name(), componentId);
        assertTrue(afterReconcile.path("lastReconcile").path("result").asText().startsWith("admin call removed"),
            "the reconcile result is stored, got: " + afterReconcile);
    }

    @Test
    void theStatusShowsTheStoredServiceProviderConfig() throws Exception {
        wireMock.stubFor(get(urlPathEqualTo("/ServiceProviderConfig")).willReturn(aResponse()
            .withStatus(200)
            .withHeader("Content-Type", "application/scim+json")
            .withBody("""
                {"schemas":["urn:ietf:params:scim:schemas:core:2.0:ServiceProviderConfig"],
                 "patch":{"supported":true},"etag":{"supported":false}}""")));
        stubScimUserCreateOk();
        stubScimUserUpdateOk();
        var r = newRealmWithScimAndLdapAndConfig(cfg -> cfg.putSingle(ScimSettings.USERS_UPDATE_METHOD, "patch"));
        enableScimEventListener(r.realm());
        String componentId = scimComponent(r.realm()).getId();
        String userId = createAdminUser(r.realm(), "status-spc", "status-spc@test.local");
        awaitUserPostFor("status-spc");
        var resource = r.realm().users().get(userId);
        var rep = resource.toRepresentation();
        rep.setFirstName("Changed");
        resource.update(rep);
        await().atMost(30, SECONDS).until(() ->
            wireMock.countRequestsMatching(patchRequestedFor(urlPathMatching("/Users/.*")).build()).getCount() > 0);

        var spc = status(r.name(), componentId).path("serviceProviderConfig");
        assertTrue(spc.path("patch.supported").asBoolean(), "got: " + spc);
        assertTrue(spc.path("readAt").isTextual(), "got: " + spc);
    }

    @Test
    void anIdThatIsNotAScimComponentGives404() throws Exception {
        var r = newRealmWithScimAndLdap();

        assertEquals(404, getStatus(r.name(), r.ldapId()).statusCode());
    }
}
