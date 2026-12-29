package sh.libre.scim.integration;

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
 * The status route reads the last sync and the last reconcile from the
 * database, and gives 404 for an id that is not a SCIM component.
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
        var r = newRealmWithScimAndLdapAndConfig(cfg -> cfg.putSingle("sync-refresh", "true"));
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
    void anIdThatIsNotAScimComponentGives404() throws Exception {
        var r = newRealmWithScimAndLdap();

        assertEquals(404, getStatus(r.name(), r.ldapId()).statusCode());
    }
}
