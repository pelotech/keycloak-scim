package sh.libre.scim.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.keycloak.representations.idm.RoleRepresentation;

/**
 * Keycloak-internal role and workflow events send the user when its SCIM
 * body changed. The role events exist from Keycloak 26.4, and the workflow
 * step event from 26.6. Older versions skip those tests.
 */
class ScimRoleAndWorkflowEventsIT extends IntegrationTestBase {

    private static final String ENTERPRISE_URN =
        "urn:ietf:params:scim:schemas:extension:enterprise:2.0:User";

    /** Keycloak grants the default role when it creates a user. That must not send a second request. */
    @Test
    void anAdminUserCreateSendsOnePostAndNoPut() {
        stubScimUserCreateOk();
        stubScimUserUpdateOk();
        var r = newRealm();

        createAdminUser(r.realm(), "rw-create", "rw-create@test.local");
        awaitUserPostFor("rw-create");
        awaitScimIdle();

        assertEquals(0, putsFor("rw-create"), "the default-role grant does not send the user again");
    }

    /**
     * An admin role mapping sends the user at once, and fires the role grant
     * event too. The event must not send the user a second time.
     */
    @Test
    void anAdminRoleMappingSendsExactlyOnePut() {
        assumeVersionAtLeast(26, 4, "the role grant event");
        stubScimUserCreateOk();
        stubScimUserUpdateOk();
        var r = newRealm();
        var role = new RoleRepresentation();
        role.setName("scim-viewer");
        role.setAttributes(Map.of("scim", List.of("true")));
        r.realm().roles().create(role);
        String userId = createAdminUser(r.realm(), "rw-admin-role", "rw-admin-role@test.local");
        awaitUserPostFor("rw-admin-role");
        awaitScimIdle();

        r.realm().users().get(userId).roles().realmLevel()
            .add(List.of(r.realm().roles().get("scim-viewer").toRepresentation()));
        awaitScimIdle();

        assertEquals(1, putsFor("rw-admin-role"), "one PUT, from the admin path");
    }

    @Test
    void aWorkflowStepThatSetsAnAttributeSendsTheUserOnce() throws Exception {
        assumeVersionAtLeast(26, 6, "the workflow step event");
        stubScimUserCreateOk();
        stubScimUserUpdateOk();
        var r = newRealm();
        String userId = createAdminUser(r.realm(), "rw-attr", "rw-attr@test.local");
        awaitUserPostFor("rw-attr");
        awaitScimIdle();

        runWorkflow(r.name(), userId, "set-ops", """
            {"uses": "set-user-attribute", "with": {"kcDept": "Ops"}}""");
        await().atMost(20, SECONDS).untilAsserted(() -> assertEquals(1,
            wireMock.countRequestsMatching(putRequestedFor(urlPathMatching("/Users/.*"))
                .withRequestBody(matchingJsonPath("$.userName", equalTo("rw-attr")))
                .withRequestBody(matchingJsonPath("$['" + ENTERPRISE_URN + "'].department", equalTo("Ops")))
                .build()).getCount()));

        // The same value again changes nothing, so the hash skip sends nothing.
        runWorkflow(r.name(), userId, "set-ops-again", """
            {"uses": "set-user-attribute", "with": {"kcDept": "Ops"}}""");
        awaitScimIdle();
        assertEquals(1, putsFor("rw-attr"), "an unchanged user is not sent again");
    }

    @Test
    void aWorkflowRoleGrantSendsTheUserWithTheRole() throws Exception {
        assumeVersionAtLeast(26, 6, "workflows with the role grant event");
        stubScimUserCreateOk();
        stubScimUserUpdateOk();
        var r = newRealm();
        var role = new RoleRepresentation();
        role.setName("scim-auditor");
        role.setAttributes(Map.of("scim", List.of("true")));
        r.realm().roles().create(role);
        String userId = createAdminUser(r.realm(), "rw-role", "rw-role@test.local");
        awaitUserPostFor("rw-role");
        awaitScimIdle();

        runWorkflow(r.name(), userId, "grant-auditor", """
            {"uses": "grant-role", "with": {"role": "scim-auditor"}}""");
        await().atMost(20, SECONDS).untilAsserted(() -> assertEquals(1,
            wireMock.countRequestsMatching(putRequestedFor(urlPathMatching("/Users/.*"))
                .withRequestBody(matchingJsonPath("$.userName", equalTo("rw-role")))
                .withRequestBody(matchingJsonPath("$.roles[0].value", equalTo("scim-auditor")))
                .build()).getCount()));
    }

    /**
     * A step that fires no event of its own reaches the plugin only through
     * the workflow step event. A custom step provider takes the same path.
     */
    @Test
    void aWorkflowStepWithoutItsOwnEventSendsTheUser() throws Exception {
        assumeVersionAtLeast(26, 6, "the workflow step event");
        stubScimUserCreateOk();
        stubScimUserUpdateOk();
        var r = newRealm();
        String userId = createAdminUser(r.realm(), "rw-disable", "rw-disable@test.local");
        awaitUserPostFor("rw-disable");
        awaitScimIdle();

        runWorkflow(r.name(), userId, "disable", """
            {"uses": "disable-user"}""");
        await().atMost(20, SECONDS).untilAsserted(() -> assertEquals(1,
            wireMock.countRequestsMatching(putRequestedFor(urlPathMatching("/Users/.*"))
                .withRequestBody(matchingJsonPath("$.userName", equalTo("rw-disable")))
                .withRequestBody(matchingJsonPath("$.active", equalTo("false")))
                .build()).getCount()));
        awaitScimIdle();
        assertEquals(1, putsFor("rw-disable"), "the step sends the user once");
    }

    private TestRealm newRealm() {
        var r = newRealmWithScimAndLdapAndConfig(cfg ->
            cfg.put("users-extension-attributes", List.of("kcDept = " + ENTERPRISE_URN + ":department")));
        enableScimEventListener(r.realm());
        enableUnmanagedUserAttributes(r.realm());
        return r;
    }

    private int putsFor(String userName) {
        return wireMock.countRequestsMatching(putRequestedFor(urlPathMatching("/Users/.*"))
            .withRequestBody(matchingJsonPath("$.userName", equalTo(userName))).build()).getCount();
    }

    /** Creates an ad-hoc workflow with one step and runs it for one user. */
    private void runWorkflow(String realm, String userId, String name, String stepJson) throws Exception {
        String base = keycloak().getAuthServerUrl() + "/admin/realms/" + realm + "/workflows";
        var created = send(HttpRequest.newBuilder(URI.create(base))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(
                "{\"name\": \"" + name + "\", \"steps\": [" + stepJson + "]}")));
        assertTrue(created.statusCode() == 201, "workflow create: " + created.statusCode() + " " + created.body());
        String location = created.headers().firstValue("Location").orElseThrow();
        String workflowId = location.substring(location.lastIndexOf('/') + 1);
        var activated = send(HttpRequest.newBuilder(URI.create(base + "/" + workflowId + "/activate/USERS/" + userId))
            .POST(HttpRequest.BodyPublishers.noBody()));
        assertTrue(activated.statusCode() / 100 == 2,
            "workflow activate: " + activated.statusCode() + " " + activated.body());
    }

    private static HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build().send(
            request.header("Authorization", "Bearer " + masterAdminToken()).build(),
            HttpResponse.BodyHandlers.ofString());
    }

    private static void assumeVersionAtLeast(int major, int minor, String what) {
        String version = admin().serverInfo().getInfo().getSystemInfo().getVersion();
        String[] parts = version.split("[.-]");
        int haveMajor = Integer.parseInt(parts[0]);
        int haveMinor = Integer.parseInt(parts[1]);
        assumeTrue(haveMajor > major || (haveMajor == major && haveMinor >= minor),
            what + " needs Keycloak " + major + "." + minor + "; this is " + version);
    }
}
