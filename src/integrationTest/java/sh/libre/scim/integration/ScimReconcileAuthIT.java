package sh.libre.scim.integration;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Authorization on the reconcile route of the admin API,
 * {@code /admin/realms/{realm}/scim/...}. Keycloak checks the token, and the
 * route requires manage-users on the realm in the path.
 *
 * <p>The reconcile route runs a real deprovisioning pass, so an open route
 * would let any caller who guessed a component id delete a realm's users from
 * the downstream SCIM service.
 */
class ScimReconcileAuthIT extends IntegrationTestBase {

    private static final String CLIENT_WITHOUT_ROLE = "it-no-admin-role";

    @Test
    void reconcile_withoutToken_is401() throws Exception {
        var r = newRealmWithScimAndLdap();
        String componentId = scimComponent(r.realm()).getId();

        var response = postReconcile(r.name(), componentId, FORTY_EIGHT_HOURS, null);

        assertEquals(401, response.statusCode(),
            "no Authorization header must not reach the reconciler; body was: " + response.body());
    }

    @Test
    void reconcile_withGarbageToken_is401() throws Exception {
        var r = newRealmWithScimAndLdap();
        String componentId = scimComponent(r.realm()).getId();

        var response = postReconcile(r.name(), componentId, FORTY_EIGHT_HOURS, "not-a-jwt");

        assertEquals(401, response.statusCode(),
            "an unverifiable token must be rejected; body was: " + response.body());
    }

    @Test
    void reconcile_withTokenLackingTheRole_is403() throws Exception {
        var r = newRealmWithScimAndLdap();
        String componentId = scimComponent(r.realm()).getId();
        createServiceAccountClient(r.name(), CLIENT_WITHOUT_ROLE, false);

        var response = postReconcile(
            r.name(), componentId, FORTY_EIGHT_HOURS, serviceAccountToken(r.name(), CLIENT_WITHOUT_ROLE));

        assertEquals(403, response.statusCode(),
            "an authenticated caller without manage-users must be refused; body was: "
                + response.body());
    }

    @Test
    void reconcile_withRealmTokenHoldingTheRole_is200() throws Exception {
        var r = newRealmWithScimAndLdap();
        String componentId = scimComponent(r.realm()).getId();

        // reconcileToken provisions a realm-local service account holding
        // realm-management manage-users.
        var response = postReconcile(r.name(), componentId, FORTY_EIGHT_HOURS);

        assertEquals(200, response.statusCode(),
            "an authorized caller should get the normal response; body was: " + response.body());
        assertEquals("{\"usersRemoved\":0,\"usersRemoval\":\"deactivate\",\"groupsRemoved\":0,"
                + "\"staleThresholdSeconds\":" + FORTY_EIGHT_HOURS + "}", response.body(),
            "expected the reconcile JSON body");
    }

    @Test
    void reconcile_withMasterAdminTokenForAnotherRealm_is200() throws Exception {
        var r = newRealmWithScimAndLdap();
        String componentId = scimComponent(r.realm()).getId();

        // The master admin manages every realm through the admin API.
        var response = postReconcile(r.name(), componentId, FORTY_EIGHT_HOURS, masterAdminToken());

        assertEquals(200, response.statusCode(),
            "a master realm admin may reconcile another realm; body was: " + response.body());
    }

    @Test
    void reconcile_unknownComponent_stillNeedsAuthFirst() throws Exception {
        var r = newRealmWithScimAndLdap();

        // The 404 path must not double as an unauthenticated probe for which
        // component ids exist.
        var unauthenticated = postReconcile(r.name(), "no-such-component", FORTY_EIGHT_HOURS, null);
        assertEquals(401, unauthenticated.statusCode(),
            "auth is checked before component lookup; body was: " + unauthenticated.body());

        var authorized = postReconcile(r.name(), "no-such-component", FORTY_EIGHT_HOURS, reconcileToken(r.name()));
        assertEquals(404, authorized.statusCode(),
            "an authorized caller still gets 404 for an unknown component; body was: "
                + authorized.body());
        assertTrue(authorized.body().contains("\"error\":\"no SCIM provider component"),
            "expected our JSON error body, got: " + authorized.body());
    }

    @Test
    void reconcile_thresholdBelowOne_is400() throws Exception {
        var r = newRealmWithScimAndLdap();
        String componentId = scimComponent(r.realm()).getId();

        var response = postReconcile(r.name(), componentId, 0L);

        assertEquals(400, response.statusCode(), "a threshold of 0 must be refused; body was: " + response.body());
        assertTrue(response.body().contains("\"error\""), "expected our JSON error body, got: " + response.body());
    }

    @Test
    void oldRoutes_are410WithTheNewPath() throws Exception {
        var r = newRealmWithScimAndLdap();
        String base = keycloak().getAuthServerUrl() + "/realms/" + r.name() + "/scim-reconcile/";
        var http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

        var post = http.send(HttpRequest.newBuilder(URI.create(base + scimComponent(r.realm()).getId()))
            .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
        var get = http.send(HttpRequest.newBuilder(URI.create(base + "metrics")).GET().build(),
            HttpResponse.BodyHandlers.ofString());

        for (var response : java.util.List.of(post, get)) {
            assertEquals(410, response.statusCode(), "the old route must be gone; body was: " + response.body());
            assertTrue(response.body().contains("/admin/realms/" + r.name() + "/scim/components/"),
                "expected the new path in the body, got: " + response.body());
        }
    }
}
