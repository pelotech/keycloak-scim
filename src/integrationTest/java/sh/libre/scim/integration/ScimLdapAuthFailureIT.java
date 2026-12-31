package sh.libre.scim.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

/**
 * An LDAP auth failure must not look like a removed user. Keycloak cannot
 * read the directory, so it must not remove its local users, and the plugin
 * must send no change to the SCIM server.
 */
class ScimLdapAuthFailureIT extends IntegrationTestBase {

    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    /** Requests that change a user on the server: anything but a GET. */
    private static long userChanges() {
        return wireMock.findAll(anyRequestedFor(urlPathMatching("/Users.*"))).stream()
            .filter(r -> !"GET".equals(r.getMethod().getName()))
            .count();
    }

    private static int login(String realmName, String userName, String password) throws Exception {
        String form = "grant_type=password&client_id=admin-cli&username=" + userName
            + "&password=" + URLEncoder.encode(password, StandardCharsets.UTF_8);
        var request = HttpRequest.newBuilder(URI.create(keycloak().getAuthServerUrl() + "/realms/" + realmName
                + "/protocol/openid-connect/token"))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(form))
            .build();
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    private static void setBindCredential(TestRealm r, String credential) {
        var ldap = r.realm().components().component(r.ldapId());
        var rep = ldap.toRepresentation();
        rep.getConfig().putSingle("bindCredential", credential);
        ldap.update(rep);
    }

    @Test
    void aWrongPasswordAndAWrongBindCredentialSendNothingAndRemoveNoUser() throws Exception {
        stubScimUserCreateOk();
        stubScimUserUpdateOk();
        stubScimUserDeleteOk();
        // The delete mode is the worst case: a wrong removal would delete the server user.
        var r = newRealmWithScimAndLdapAndConfig(cfg -> cfg.putSingle("users-removal", "delete"));
        enableScimEventListener(r.realm());
        String aliceId = r.realm().users().search("alice", 0, 10).get(0).getId();
        awaitUserPostFor("alice");
        assertEquals(200, login(r.name(), "alice", "alicepass"), "the seed password works");
        awaitScimIdle();
        wireMock.resetRequests();

        // The LDAP bind of the user fails.
        assertNotEquals(200, login(r.name(), "alice", "wrong-password"));

        // The bind of Keycloak itself fails, for a sync, a read and a login.
        setBindCredential(r, "wrong-bind-credential");
        try {
            try {
                r.realm().userStorage().syncUsers(r.ldapId(), "triggerFullSync");
            } catch (RuntimeException expected) {
                // Keycloak can answer the failed sync with an error.
            }
            r.realm().clearUserCache();
            try {
                r.realm().users().get(aliceId).toRepresentation();
            } catch (RuntimeException expected) {
                // Keycloak cannot check the user against the directory.
            }
            assertNotEquals(200, login(r.name(), "alice", "alicepass"), "a login needs the directory");
            awaitScimIdle();

            assertEquals(0, userChanges(), "an LDAP auth failure sends no change: "
                + wireMock.findAll(anyRequestedFor(urlPathMatching("/Users.*"))));
        } finally {
            setBindCredential(r, "adminpassword");
        }

        r.realm().clearUserCache();
        assertEquals("alice", r.realm().users().get(aliceId).toRepresentation().getUsername(),
            "Keycloak kept the user");
        assertEquals(200, login(r.name(), "alice", "alicepass"));
        awaitScimIdle();
        assertEquals(0, userChanges(), "a good login sends no change");
    }
}
