package sh.libre.scim.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.representations.idm.RealmRepresentation;
import sh.libre.scim.config.ScimSettings;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import org.keycloak.common.util.MultivaluedHashMap;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs the plugin against a real SCIM server, not a stub. The server
 * (scim2-server, Apache-2.0) validates each request against RFC 7643 and
 * RFC 7644, so a bad schema URN, attribute, filter or PATCH path fails here.
 * Each test reads the result back through the server's own API.
 *
 * <p>The server makes one tenant, with its own resources, for each URL
 * prefix. Each test uses its realm name as the prefix, so each test starts
 * with an empty server.
 */
class ScimConformanceIT extends IntegrationTestBase {

    private static final String TOKEN = Scim2Server.TOKEN;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    private static Scim2Server server;

    @BeforeAll
    static void startServer() {
        server = new Scim2Server(network, "scim2");
    }

    @AfterAll
    static void stopServer() {
        if (server != null) {
            server.close();
        }
    }

    private record Tenant(String name, RealmResource realm, String componentId) {}

    /** A realm without LDAP, whose SCIM component sends to its own tenant. */
    private Tenant newTenant(Consumer<MultivaluedHashMap<String, String>> customizer) {
        String name = "conf-" + UUID.randomUUID().toString().substring(0, 8);
        var rep = new RealmRepresentation();
        rep.setRealm(name);
        rep.setEnabled(true);
        admin().realms().create(rep);
        RealmResource realm = admin().realm(name);
        addScimStorageProvider(realm, cfg -> {
            cfg.putSingle(ScimSettings.ENDPOINT, server.endpoint(name));
            cfg.putSingle(ScimSettings.AUTH_METHOD, "bearer");
            cfg.putSingle(ScimSettings.AUTH_BEARER_TOKEN, TOKEN);
            OFF_BEFORE_3_0.forEach(cfg::remove); // a real server: test the 3.0 defaults
            customizer.accept(cfg);
        });
        enableScimEventListener(realm);
        return new Tenant(name, realm, scimComponent(realm).getId());
    }

    // ---------- the server's own API ----------

    private static HttpResponse<String> serverRequest(String method, String tenant, String path, String body)
            throws Exception {
        return server.request(method, tenant, path, body);
    }

    private static List<JsonNode> find(String tenant, String type, String filter) throws Exception {
        return server.find(tenant, type, filter);
    }

    private static JsonNode awaitOne(String tenant, String type, String filter) {
        return server.awaitOne(tenant, type, filter);
    }

    private HttpResponse<String> adminPost(String realmName, String path) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(keycloak().getAuthServerUrl() + "/admin/realms/"
                + realmName + "/scim/" + path))
            .POST(HttpRequest.BodyPublishers.noBody())
            .header("Authorization", "Bearer " + reconcileToken(realmName))
            .build();
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    }

    // ---------- tests ----------

    @Test
    void aUserIsCreatedReplacedAndDeactivated() throws Exception {
        var t = newTenant(cfg -> {});

        String id = createAdminUser(t.realm(), "conf-alice", "conf-alice@test.local");
        var created = awaitOne(t.name(), "Users", "externalId eq \"" + id + "\"");
        assertEquals("conf-alice", created.path("userName").asText(), "got: " + created);

        var user = t.realm().users().get(id);
        var rep = user.toRepresentation();
        rep.setEmail("conf-alice-2@test.local");
        user.update(rep);
        await().atMost(30, SECONDS).untilAsserted(() -> {
            var replaced = awaitOne(t.name(), "Users", "externalId eq \"" + id + "\"");
            assertEquals("conf-alice-2@test.local", replaced.path("emails").path(0).path("value").asText(),
                "got: " + replaced);
        });

        user.remove();
        await().atMost(30, SECONDS).untilAsserted(() -> {
            var removed = awaitOne(t.name(), "Users", "externalId eq \"" + id + "\"");
            assertEquals(false, removed.path("active").asBoolean(true), "got: " + removed);
        });
    }

    @Test
    void aDeletedUserIsDeletedOnTheServer() throws Exception {
        var t = newTenant(cfg -> cfg.putSingle(ScimSettings.USERS_REMOVAL, "delete"));

        String id = createAdminUser(t.realm(), "conf-dan", "conf-dan@test.local");
        awaitOne(t.name(), "Users", "externalId eq \"" + id + "\"");

        t.realm().users().get(id).remove();
        await().atMost(30, SECONDS).untilAsserted(() ->
            assertEquals(List.of(), find(t.name(), "Users", "externalId eq \"" + id + "\"")));
    }

    @Test
    void groupMembersArePatched() throws Exception {
        // PATCH is the default group method. This server answers a PATCH with 204 and no body.
        var t = newTenant(cfg -> cfg.putSingle(ScimSettings.GROUPS_ENABLED, "true"));

        String userId = createAdminUser(t.realm(), "conf-bob", "conf-bob@test.local");
        String serverUserId = awaitOne(t.name(), "Users", "externalId eq \"" + userId + "\"").path("id").asText();
        String groupId = createGroup(t.realm(), "conf-group");
        awaitOne(t.name(), "Groups", "externalId eq \"" + groupId + "\"");

        t.realm().users().get(userId).joinGroup(groupId);
        await().atMost(30, SECONDS).untilAsserted(() -> {
            var group = awaitOne(t.name(), "Groups", "externalId eq \"" + groupId + "\"");
            assertEquals(serverUserId, group.path("members").path(0).path("value").asText(), "got: " + group);
        });

        t.realm().users().get(userId).leaveGroup(groupId);
        await().atMost(30, SECONDS).untilAsserted(() -> {
            var group = awaitOne(t.name(), "Groups", "externalId eq \"" + groupId + "\"");
            assertEquals(0, group.path("members").size(), "got: " + group);
        });

        t.realm().groups().group(groupId).remove();
        await().atMost(30, SECONDS).untilAsserted(() ->
            assertEquals(List.of(), find(t.name(), "Groups", "externalId eq \"" + groupId + "\"")));
    }

    @Test
    void aCreateThatGets409AdoptsTheServerUserByUserName() throws Exception {
        var t = newTenant(cfg -> cfg.putSingle(ScimSettings.USERS_ADOPT_ON_CONFLICT, "external-id-or-username"));
        var existing = serverRequest("POST", t.name(), "/Users", """
            {"schemas": ["urn:ietf:params:scim:schemas:core:2.0:User"], "userName": "conf-carol"}""");
        assertEquals(201, existing.statusCode(), "server create: " + existing.body());
        String serverId = JSON.readTree(existing.body()).path("id").asText();

        String id = createAdminUser(t.realm(), "conf-carol", "conf-carol@test.local");

        var adopted = awaitOne(t.name(), "Users", "externalId eq \"" + id + "\"");
        assertEquals(serverId, adopted.path("id").asText(), "the plugin adopts the server user, got: " + adopted);
        assertEquals(1, find(t.name(), "Users", "userName eq \"conf-carol\"").size());
    }

    @Test
    void aBulkCreateFromAnLdapSyncReachesTheServerAndTheDriftCheckIsClean() throws Exception {
        var uids = seedLdapUsers("conf-bulk", 3);
        String realmName = "conf-" + UUID.randomUUID().toString().substring(0, 8);
        var r = newRealmWithScimAndLdapAndConfig(cfg -> {
            // The tenant name only has to be unique; the LDAP helper picks the realm name.
            cfg.putSingle(ScimSettings.ENDPOINT, server.endpoint(realmName));
            cfg.putSingle(ScimSettings.AUTH_METHOD, "bearer");
            cfg.putSingle(ScimSettings.AUTH_BEARER_TOKEN, TOKEN);
            cfg.putSingle(ScimSettings.USERS_BULK_CREATE, "true");
        });

        r.realm().userStorage().syncUsers(r.ldapId(), "triggerFullSync");

        for (String uid : uids) {
            var user = awaitOne(realmName, "Users", "userName eq \"" + uid + "\"");
            assertTrue(!user.path("externalId").asText().isEmpty(), "got: " + user);
        }
        awaitScimIdle();

        var drift = adminPost(r.name(), "components/" + scimComponent(r.realm()).getId() + "/drift");
        assertEquals(200, drift.statusCode(), "drift body was: " + drift.body());
        JsonNode users = JSON.readTree(drift.body()).path("users");
        assertEquals(0, users.path("unmapped").asInt(), "got: " + users);
        assertEquals(0, users.path("gone").asInt(), "got: " + users);
    }

    @Test
    void anEditOnTheServerGives412AndThePluginSendsTheKeycloakStateAgain() throws Exception {
        var t = newTenant(cfg -> cfg.putSingle(ScimSettings.IF_MATCH, "true"));
        String series = "keycloak_scim_conflicts_total{component=\"" + t.componentId()
            + "\",realm=\"" + t.name() + "\",resource=\"User\"}";

        String id = createAdminUser(t.realm(), "conf-erin", "conf-erin@test.local");
        String serverId = awaitOne(t.name(), "Users", "externalId eq \"" + id + "\"").path("id").asText();

        // Someone edits the user on the server, so its version changes.
        var edit = serverRequest("PATCH", t.name(), "/Users/" + serverId, """
            {"schemas": ["urn:ietf:params:scim:api:messages:2.0:PatchOp"],
             "Operations": [{"op": "replace", "path": "nickName", "value": "edited-on-server"}]}""");
        assertTrue(edit.statusCode() == 200 || edit.statusCode() == 204, "server edit: " + edit.body());

        updateEmail(t, id, "conf-erin-2@test.local");
        awaitEmail(t, id, "conf-erin-2@test.local");
        awaitScimIdle();
        assertEquals(1.0, scimMetrics().get(series), "one conflict, in " + scimMetrics());

        // The plugin stored the version of its own PUT, so the next change has no conflict.
        updateEmail(t, id, "conf-erin-3@test.local");
        awaitEmail(t, id, "conf-erin-3@test.local");
        awaitScimIdle();
        assertEquals(1.0, scimMetrics().get(series), "still one conflict, in " + scimMetrics());
    }

    @Test
    void aPatchAfterAServerEditGets412AndSendsAllAttributesAgain() throws Exception {
        // This server answers a PATCH with 204, so the plugin reads the version after each PATCH.
        var t = newTenant(cfg -> {
            cfg.putSingle(ScimSettings.USERS_UPDATE_METHOD, "patch");
            cfg.putSingle(ScimSettings.USERS_PATCH_CHANGED_ONLY, "true");
            cfg.putSingle(ScimSettings.IF_MATCH, "true");
        });
        String series = conflicts(t, "User");
        String id = createAdminUser(t.realm(), "conf-gil", "conf-gil@test.local");
        String serverId = awaitOne(t.name(), "Users", "externalId eq \"" + id + "\"").path("id").asText();
        var user = t.realm().users().get(id);
        var rep = user.toRepresentation();
        rep.setFirstName("Gil");
        user.update(rep);
        await().atMost(30, SECONDS).untilAsserted(() -> assertEquals("Gil",
            awaitOne(t.name(), "Users", "externalId eq \"" + id + "\"").path("name").path("givenName").asText()));
        awaitScimIdle();

        serverPatch(t.name(), "/Users/" + serverId,
            "{\"op\": \"replace\", \"path\": \"name.givenName\", \"value\": \"Edited\"}");

        // Only the email changed in Keycloak, but the 412 makes the PATCH full.
        updateEmail(t, id, "conf-gil-2@test.local");
        awaitEmail(t, id, "conf-gil-2@test.local");
        awaitScimIdle();
        assertEquals(1.0, scimMetrics().get(series), "one conflict, in " + scimMetrics());
        assertEquals("Gil", awaitOne(t.name(), "Users", "externalId eq \"" + id + "\"")
            .path("name").path("givenName").asText(), "the Keycloak value is back");

        updateEmail(t, id, "conf-gil-3@test.local");
        awaitEmail(t, id, "conf-gil-3@test.local");
        awaitScimIdle();
        assertEquals(1.0, scimMetrics().get(series), "still one conflict, in " + scimMetrics());
    }

    @Test
    void aMemberPatchIsNotAConflictForTheNextGroupPatch() throws Exception {
        var t = newTenant(cfg -> {
            cfg.putSingle(ScimSettings.GROUPS_ENABLED, "true");
            cfg.putSingle(ScimSettings.IF_MATCH, "true");
        });
        String series = conflicts(t, "Group");
        String userId = createAdminUser(t.realm(), "conf-hal", "conf-hal@test.local");
        awaitOne(t.name(), "Users", "externalId eq \"" + userId + "\"");
        String groupId = createGroup(t.realm(), "conf-hal-group");
        awaitOne(t.name(), "Groups", "externalId eq \"" + groupId + "\"");

        t.realm().users().get(userId).joinGroup(groupId);
        await().atMost(30, SECONDS).untilAsserted(() -> assertEquals(1,
            awaitOne(t.name(), "Groups", "externalId eq \"" + groupId + "\"").path("members").size()));
        awaitScimIdle();

        var group = t.realm().groups().group(groupId);
        var rep = group.toRepresentation();
        rep.setName("conf-hal-renamed");
        group.update(rep);
        await().atMost(30, SECONDS).untilAsserted(() -> assertEquals("conf-hal-renamed",
            awaitOne(t.name(), "Groups", "externalId eq \"" + groupId + "\"").path("displayName").asText()));
        awaitScimIdle();
        assertNull(scimMetrics().get(series), "no conflict, in " + scimMetrics());
    }

    @Test
    void aMemberPatchAfterAServerEditGets412AndAddsTheMember() throws Exception {
        var t = newTenant(cfg -> {
            cfg.putSingle(ScimSettings.GROUPS_ENABLED, "true");
            cfg.putSingle(ScimSettings.IF_MATCH, "true");
        });
        String series = conflicts(t, "Group");
        String userId = createAdminUser(t.realm(), "conf-ivy", "conf-ivy@test.local");
        awaitOne(t.name(), "Users", "externalId eq \"" + userId + "\"");
        String groupId = createGroup(t.realm(), "conf-ivy-group");
        String serverId = awaitOne(t.name(), "Groups", "externalId eq \"" + groupId + "\"").path("id").asText();
        awaitScimIdle();

        // Someone edits the group on the server, so the version from the create is old.
        serverPatch(t.name(), "/Groups/" + serverId,
            "{\"op\": \"replace\", \"path\": \"displayName\", \"value\": \"edited-on-server\"}");

        t.realm().users().get(userId).joinGroup(groupId);
        await().atMost(30, SECONDS).untilAsserted(() -> assertEquals(1,
            awaitOne(t.name(), "Groups", "externalId eq \"" + groupId + "\"").path("members").size()));
        awaitScimIdle();
        assertEquals(1.0, scimMetrics().get(series), "one conflict, in " + scimMetrics());
    }

    @Test
    void aBulkReplaceAfterAServerEditGets412AndSendsTheKeycloakStateAgain() throws Exception {
        var t = newTenant(cfg -> {
            cfg.putSingle(ScimSettings.SYNC_EXPORT, "true");
            cfg.putSingle(ScimSettings.USERS_BULK_REPLACE, "true");
            cfg.putSingle(ScimSettings.IF_MATCH, "true");
        });
        String series = conflicts(t, "User");
        String id = createAdminUser(t.realm(), "conf-ida", "conf-ida@test.local");
        String serverId = awaitOne(t.name(), "Users", "externalId eq \"" + id + "\"").path("id").asText();
        serverPatch(t.name(), "/Users/" + serverId,
            "{\"op\": \"replace\", \"path\": \"emails\", \"value\": [{\"value\": \"edited@test.local\"}]}");
        awaitScimIdle();

        var result = t.realm().userStorage().syncUsers(t.componentId(), "triggerFullSync");

        assertEquals(0, result.getFailed(), "sync: " + result.getStatus());
        awaitEmail(t, id, "conf-ida@test.local");
        assertEquals(1.0, scimMetrics().get(series), "one conflict, in " + scimMetrics());
    }

    @Test
    void aChangedOnlyPatchKeepsAServerEditUntilAFullSyncAndRemovesAGoneEmail() throws Exception {
        var t = newTenant(cfg -> {
            cfg.putSingle(ScimSettings.USERS_UPDATE_METHOD, "patch");
            cfg.putSingle(ScimSettings.USERS_PATCH_CHANGED_ONLY, "true");
            cfg.putSingle(ScimSettings.SYNC_EXPORT, "true");
            // With If-Match, the server edit gives a 412, and the full PATCH overwrites it.
            cfg.putSingle(ScimSettings.IF_MATCH, "false");
        });
        String id = createAdminUser(t.realm(), "conf-fay", "conf-fay@test.local");
        String serverId = awaitOne(t.name(), "Users", "externalId eq \"" + id + "\"").path("id").asText();

        // The first PATCH is full, and stores the state.
        var user = t.realm().users().get(id);
        var rep = user.toRepresentation();
        rep.setFirstName("Fay");
        user.update(rep);
        await().atMost(30, SECONDS).untilAsserted(() -> assertEquals("Fay",
            awaitOne(t.name(), "Users", "externalId eq \"" + id + "\"").path("name").path("givenName").asText()));
        awaitScimIdle();

        // Someone edits the given name on the server.
        var edit = serverRequest("PATCH", t.name(), "/Users/" + serverId, """
            {"schemas": ["urn:ietf:params:scim:api:messages:2.0:PatchOp"],
             "Operations": [{"op": "replace", "path": "name.givenName", "value": "Edited"}]}""");
        assertTrue(edit.statusCode() == 200 || edit.statusCode() == 204, "server edit: " + edit.body());

        // Only the email changes in Keycloak, so only the email is sent.
        updateEmail(t, id, "conf-fay-2@test.local");
        awaitEmail(t, id, "conf-fay-2@test.local");
        assertEquals("Edited", awaitOne(t.name(), "Users", "externalId eq \"" + id + "\"")
            .path("name").path("givenName").asText(), "the server edit stays");

        // A full sync sends all attributes again, so the server edit is overwritten.
        awaitScimIdle();
        var result = t.realm().userStorage().syncUsers(t.componentId(), "triggerFullSync");
        assertEquals(0, result.getFailed(), "sync: " + result.getStatus());
        assertEquals("Fay", awaitOne(t.name(), "Users", "externalId eq \"" + id + "\"")
            .path("name").path("givenName").asText(), "the full sync sent the Keycloak value back");

        // A gone email is removed on the server.
        rep = user.toRepresentation();
        rep.setEmail("");
        user.update(rep);
        await().atMost(30, SECONDS).untilAsserted(() -> {
            var now = awaitOne(t.name(), "Users", "externalId eq \"" + id + "\"");
            assertEquals(0, now.path("emails").size(), "got: " + now);
        });
    }

    @Test
    void aLargeGroupCreateSendsItsMembersInBatches() throws Exception {
        // Groups are off at first, so the group is first sent with all its members.
        var t = newTenant(cfg -> cfg.putSingle(ScimSettings.GROUPS_PATCH_BATCH_SIZE, "2"));
        var serverIds = new ArrayList<String>();
        String groupId = createGroup(t.realm(), "conf-big");
        for (int i = 0; i < 5; i++) {
            String userId = createAdminUser(t.realm(), "conf-member" + i, "conf-member" + i + "@test.local");
            serverIds.add(awaitOne(t.name(), "Users", "externalId eq \"" + userId + "\"").path("id").asText());
            t.realm().users().get(userId).joinGroup(groupId);
        }
        var component = t.realm().components().component(t.componentId());
        var rep = component.toRepresentation();
        rep.getConfig().putSingle(ScimSettings.GROUPS_ENABLED, "true");
        component.update(rep);

        var send = adminPost(t.name(), "components/" + t.componentId() + "/groups/" + groupId + "/send");

        assertEquals(200, send.statusCode(), "send body was: " + send.body());
        var group = awaitOne(t.name(), "Groups", "externalId eq \"" + groupId + "\"");
        var members = new ArrayList<String>();
        group.path("members").forEach(m -> members.add(m.path("value").asText()));
        assertEquals(serverIds.stream().sorted().toList(), members.stream().sorted().toList(), "got: " + group);
        // 5 members at 2 for each request: the POST holds 2, and two PATCHes add 2 and 1.
        String patches = "keycloak_scim_requests_seconds_count{component=\"" + t.componentId()
            + "\",operation=\"group_member_batch\",outcome=\"success\",realm=\"" + t.name()
            + "\",resource=\"Group\"}";
        assertEquals(2.0, scimMetrics().get(patches), "in " + scimMetrics());
    }

    private static HttpResponse<String> serverPatch(String tenant, String path, String operation) throws Exception {
        var response = serverRequest("PATCH", tenant, path, """
            {"schemas": ["urn:ietf:params:scim:api:messages:2.0:PatchOp"], "Operations": [%s]}""".formatted(operation));
        assertTrue(response.statusCode() == 200 || response.statusCode() == 204, "server edit: " + response.body());
        return response;
    }

    @Test
    void aFullSyncWithBulkReplacesSendsTheKeycloakValuesBack() throws Exception {
        var t = newTenant(cfg -> {
            cfg.putSingle(ScimSettings.SYNC_EXPORT, "true");
            cfg.putSingle(ScimSettings.USERS_BULK_REPLACE, "true");
        });
        var ids = new ArrayList<String>();
        for (int i = 0; i < 3; i++) {
            String id = createAdminUser(t.realm(), "conf-sync" + i, "conf-sync" + i + "@test.local");
            ids.add(id);
            String serverId = awaitOne(t.name(), "Users", "externalId eq \"" + id + "\"").path("id").asText();
            // Someone changes the email on the server.
            serverPatch(t.name(), "/Users/" + serverId,
                "{\"op\": \"replace\", \"path\": \"emails\", \"value\": [{\"value\": \"edited@test.local\"}]}");
        }
        awaitScimIdle();

        var result = t.realm().userStorage().syncUsers(t.componentId(), "triggerFullSync");

        assertEquals(0, result.getFailed(), "sync: " + result.getStatus());
        for (int i = 0; i < 3; i++) {
            var user = awaitOne(t.name(), "Users", "externalId eq \"" + ids.get(i) + "\"");
            assertEquals("conf-sync" + i + "@test.local", user.path("emails").path(0).path("value").asText(),
                "the /Bulk replace sent the Keycloak email back: " + user);
        }
    }

    @Test
    void aFullSyncSendsAnEmptyMemberListAsARemove() throws Exception {
        var t = newTenant(cfg -> {
            cfg.putSingle(ScimSettings.SYNC_EXPORT, "true");
            cfg.putSingle(ScimSettings.GROUPS_ENABLED, "true");
        });
        String userId = createAdminUser(t.realm(), "conf-stray", "conf-stray@test.local");
        String serverUserId = awaitOne(t.name(), "Users", "externalId eq \"" + userId + "\"").path("id").asText();
        String groupId = createGroup(t.realm(), "conf-empty");
        String serverGroupId = awaitOne(t.name(), "Groups", "externalId eq \"" + groupId + "\"").path("id").asText();
        // The server group gets a member that Keycloak does not have.
        serverPatch(t.name(), "/Groups/" + serverGroupId,
            "{\"op\": \"add\", \"path\": \"members\", \"value\": [{\"value\": \"" + serverUserId + "\"}]}");
        awaitScimIdle();

        var result = t.realm().userStorage().syncUsers(t.componentId(), "triggerFullSync");

        assertEquals(0, result.getFailed(), "sync: " + result.getStatus());
        var group = awaitOne(t.name(), "Groups", "externalId eq \"" + groupId + "\"");
        assertEquals(0, group.path("members").size(), "the sync removed the stray member: " + group);
    }

    @Test
    void aReconcileWithBulkDeletesRemovesStaleUsersAndGroupsFromTheServer() throws Exception {
        var uids = seedLdapUsers("conf-gone", 3);
        String tenant = "conf-" + UUID.randomUUID().toString().substring(0, 8);
        try {
            var r = newRealmWithScimAndLdapAndConfig(cfg -> {
                cfg.putSingle(ScimSettings.ENDPOINT, server.endpoint(tenant));
                cfg.putSingle(ScimSettings.AUTH_METHOD, "bearer");
                cfg.putSingle(ScimSettings.AUTH_BEARER_TOKEN, TOKEN);
                cfg.putSingle(ScimSettings.USERS_REMOVAL, "delete");
                cfg.putSingle(ScimSettings.USERS_BULK_DELETE, "true");
                cfg.putSingle(ScimSettings.GROUPS_ENABLED, "true");
                cfg.putSingle(ScimSettings.GROUPS_BULK_DELETE, "true");
            });
            enableScimEventListener(r.realm());
            triggerFullSync(r);
            for (String uid : uids) {
                awaitOne(tenant, "Users", "userName eq \"" + uid + "\"");
            }
            // A group with no members is stale for the reconciler.
            String groupId = createGroup(r.realm(), "conf-stale-group");
            awaitOne(tenant, "Groups", "externalId eq \"" + groupId + "\"");
            awaitScimIdle();

            var response = postReconcileAllStale(r.name(), scimComponent(r.realm()).getId());

            assertEquals(200, response.statusCode(), "reconcile: " + response.body());
            await().atMost(30, SECONDS).untilAsserted(() -> {
                for (String uid : uids) {
                    assertEquals(List.of(), find(tenant, "Users", "userName eq \"" + uid + "\""), uid);
                }
                assertEquals(List.of(), find(tenant, "Groups", "externalId eq \"" + groupId + "\""));
            });
        } finally {
            for (String uid : uids) {
                try {
                    deleteLdapEntry(ldapUserDn(uid));
                } catch (javax.naming.NamingException ignored) {
                    // already gone
                }
            }
        }
    }

    @Test
    void aLongUserNameWithAPlusIsAdoptedThroughAFilter() throws Exception {
        var t = newTenant(cfg -> cfg.putSingle(ScimSettings.USERS_ADOPT_ON_CONFLICT, "external-id-or-username"));
        // Keycloak allows 255 characters and a plus in a user name, but no apostrophe.
        String prefix = "conf-zoe+obrien@";
        String userName = prefix + "x".repeat(255 - prefix.length());
        var body = JSON.createObjectNode();
        body.putArray("schemas").add("urn:ietf:params:scim:schemas:core:2.0:User");
        body.put("userName", userName);
        var existing = serverRequest("POST", t.name(), "/Users", body.toString());
        assertEquals(201, existing.statusCode(), "server create: " + existing.body());
        String serverId = JSON.readTree(existing.body()).path("id").asText();

        String id = createAdminUser(t.realm(), userName, "conf-obrien@test.local");
        var user = t.realm().users().get(id);
        var rep = user.toRepresentation();
        rep.setFirstName("Zoë");
        rep.setLastName("O'Brien-Müller 李");
        user.update(rep);

        // The 409 makes the plugin find the user by a filter with the name in it.
        await().atMost(30, SECONDS).untilAsserted(() -> {
            var adopted = awaitOne(t.name(), "Users", "externalId eq \"" + id + "\"");
            assertEquals(serverId, adopted.path("id").asText(), "the plugin adopts the server user, got: " + adopted);
            assertEquals(userName, adopted.path("userName").asText(), "got: " + adopted);
            assertEquals("O'Brien-Müller 李", adopted.path("name").path("familyName").asText(), "got: " + adopted);
        });
    }

    @Test
    void aGroupNameWithQuotesABackslashAndUnicodeReachesTheServerAsItIs() throws Exception {
        var t = newTenant(cfg -> cfg.putSingle(ScimSettings.GROUPS_ENABLED, "true"));
        String name = "R&D \"core\" \\ Ünïcødé [ops] 运维";
        String userId = createAdminUser(t.realm(), "conf-rd", "conf-rd@test.local");
        String userServerId = awaitOne(t.name(), "Users", "externalId eq \"" + userId + "\"").path("id").asText();
        String groupId = createGroup(t.realm(), name);
        t.realm().users().get(userId).joinGroup(groupId);

        await().atMost(30, SECONDS).untilAsserted(() -> {
            var group = awaitOne(t.name(), "Groups", "externalId eq \"" + groupId + "\"");
            assertEquals(name, group.path("displayName").asText(), "got: " + group);
            assertEquals(userServerId, group.path("members").path(0).path("value").asText(), "got: " + group);
        });
        // A filter on the name finds it, so the name was stored as it is.
        assertEquals(1, find(t.name(), "Groups", "displayName eq " + JSON.writeValueAsString(name)).size());
        awaitScimIdle();

        var drift = adminPost(t.name(), "components/" + t.componentId() + "/drift");
        assertEquals(200, drift.statusCode(), "drift body was: " + drift.body());
        JsonNode groups = JSON.readTree(drift.body()).path("groups");
        assertEquals(0, groups.path("unmapped").asInt(), "got: " + groups);
        assertEquals(0, groups.path("gone").asInt(), "got: " + groups);
        assertEquals(0, groups.path("membersDiffer").asInt(), "got: " + groups);
    }

    private static String conflicts(Tenant t, String resource) {
        return "keycloak_scim_conflicts_total{component=\"" + t.componentId()
            + "\",realm=\"" + t.name() + "\",resource=\"" + resource + "\"}";
    }

    private static void updateEmail(Tenant t, String userId, String email) {
        var user = t.realm().users().get(userId);
        var rep = user.toRepresentation();
        rep.setEmail(email);
        user.update(rep);
    }

    private static void awaitEmail(Tenant t, String userId, String email) {
        await().atMost(30, SECONDS).untilAsserted(() -> {
            var user = awaitOne(t.name(), "Users", "externalId eq \"" + userId + "\"");
            assertEquals(email, user.path("emails").path(0).path("value").asText(), "got: " + user);
        });
    }
}
