package sh.libre.scim.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.deleteRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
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

        // The status endpoint keeps the counts of the last check.
        var http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        var status = http.send(HttpRequest.newBuilder(URI.create(keycloak().getAuthServerUrl() + "/admin/realms/"
                + r.name() + "/scim/components/" + componentId + "/status"))
            .GET().header("Authorization", "Bearer " + reconcileToken(r.name())).build(),
            HttpResponse.BodyHandlers.ofString());
        JsonNode lastDrift = JSON.readTree(status.body()).path("lastDriftCheck");
        assertTrue(lastDrift.path("result").asText().startsWith("users: 1 unmapped, 1 gone"), "got: " + status.body());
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

    @Test
    void aGroupListWithoutMembersIsReadByIdAndComparesMembers() throws Exception {
        var r = newRealmWithScimAndLdapAndConfig(cfg -> cfg.putSingle("groups-enabled", "true"));
        String componentId = scimComponent(r.realm()).getId();
        String alice = createAdminUser(r.realm(), "drift-member", "drift-member@test.local");
        String groupId = createGroup(r.realm(), "drift-team");
        r.realm().users().get(alice).joinGroup(groupId);
        sendWithRemoteId(r.name(), componentId, alice, "srv-member");
        wireMock.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post(urlPathEqualTo("/Groups"))
            .willReturn(aResponse().withStatus(201)
                .withHeader("Content-Type", "application/scim+json")
                .withBody("""
                    {"schemas": ["urn:ietf:params:scim:schemas:core:2.0:Group"], "id": "srv-team",
                     "displayName": "drift-team"}""")));
        var sent = post(r.name(), "components/" + componentId + "/groups/" + groupId + "/send");
        assertEquals(200, sent.statusCode(), "group send body was: " + sent.body());

        wireMock.stubFor(get(urlPathEqualTo("/Users")).willReturn(aResponse()
            .withStatus(200)
            .withHeader("Content-Type", "application/scim+json")
            .withBody("""
                {"schemas": ["urn:ietf:params:scim:api:messages:2.0:ListResponse"],
                 "totalResults": 1, "startIndex": 1, "itemsPerPage": 1,
                 "Resources": [{"schemas": ["urn:ietf:params:scim:schemas:core:2.0:User"], "id": "srv-member",
                                "externalId": "%s", "userName": "drift-member"}]}""".formatted(alice))));
        // The list leaves out members. The group read by id has none: Keycloak has one.
        wireMock.stubFor(get(urlPathEqualTo("/Groups")).willReturn(aResponse()
            .withStatus(200)
            .withHeader("Content-Type", "application/scim+json")
            .withBody("""
                {"schemas": ["urn:ietf:params:scim:api:messages:2.0:ListResponse"],
                 "totalResults": 1, "startIndex": 1, "itemsPerPage": 1,
                 "Resources": [{"schemas": ["urn:ietf:params:scim:schemas:core:2.0:Group"], "id": "srv-team",
                                "externalId": "%s", "displayName": "drift-team"}]}""".formatted(groupId))));
        wireMock.stubFor(get(urlPathEqualTo("/Groups/srv-team")).willReturn(aResponse()
            .withStatus(200)
            .withHeader("Content-Type", "application/scim+json")
            .withBody("""
                {"schemas": ["urn:ietf:params:scim:schemas:core:2.0:Group"], "id": "srv-team",
                 "externalId": "%s", "displayName": "drift-team", "members": []}""".formatted(groupId))));

        var response = post(r.name(), "components/" + componentId + "/drift");

        assertEquals(200, response.statusCode(), "drift body was: " + response.body());
        var report = JSON.readTree(response.body());
        assertEquals(1, report.path("groups").path("membersDiffer").asInt(), "got: " + report);
        assertTrue(report.path("notes").toString().contains("read each mapped group by id"), "got: " + report);
    }

    private static String userList(String... idAndExternalId) {
        var resources = new StringBuilder();
        for (int i = 0; i < idAndExternalId.length; i += 2) {
            if (resources.length() > 0) {
                resources.append(',');
            }
            resources.append("""
                {"schemas": ["urn:ietf:params:scim:schemas:core:2.0:User"], "id": "%s", "externalId": "%s",
                 "userName": "%s"}""".formatted(idAndExternalId[i], idAndExternalId[i + 1], idAndExternalId[i]));
        }
        int n = idAndExternalId.length / 2;
        return """
            {"schemas": ["urn:ietf:params:scim:api:messages:2.0:ListResponse"],
             "totalResults": %d, "startIndex": 1, "itemsPerPage": %d, "Resources": [%s]}""".formatted(n, n, resources);
    }

    @Test
    void theRepairAdoptsAnUnmappedUserAndRecreatesAGoneOne() throws Exception {
        // A sorted list lets the repair act on gone resources.
        wireMock.stubFor(get(urlPathEqualTo("/ServiceProviderConfig")).willReturn(aResponse()
            .withStatus(200)
            .withHeader("Content-Type", "application/scim+json")
            .withBody("""
                {"schemas": ["urn:ietf:params:scim:schemas:core:2.0:ServiceProviderConfig"],
                 "sort": {"supported": true}, "filter": {"supported": true, "maxResults": 100}}""")));
        var r = newRealmWithScimAndLdap();
        String componentId = scimComponent(r.realm()).getId();
        String alice = createAdminUser(r.realm(), "repair-alice", "repair-alice@test.local");
        String bob = createAdminUser(r.realm(), "repair-bob", "repair-bob@test.local");
        String carol = createAdminUser(r.realm(), "repair-carol", "repair-carol@test.local");
        sendWithRemoteId(r.name(), componentId, alice, "srv-alice");
        sendWithRemoteId(r.name(), componentId, carol, "srv-carol");

        wireMock.stubFor(get(urlPathEqualTo("/Users")).willReturn(aResponse()
            .withStatus(200)
            .withHeader("Content-Type", "application/scim+json")
            .withBody(userList("srv-alice", alice, "srv-bob", bob))));
        wireMock.stubFor(com.github.tomakehurst.wiremock.client.WireMock.put(urlPathEqualTo("/Users/srv-carol"))
            .willReturn(aResponse().withStatus(404)));
        stubScimUserCreateOk("srv-carol-new");

        var response = post(r.name(), "components/" + componentId + "/drift?repair=true");

        assertEquals(200, response.statusCode(), "repair body was: " + response.body());
        var users = JSON.readTree(response.body()).path("users");
        assertEquals(1, users.path("adopted").asInt(), "got: " + users);
        assertEquals(1, users.path("recreated").asInt(), "got: " + users);
        assertEquals(0, users.path("failed").asInt(), "got: " + users);

        wireMock.stubFor(get(urlPathEqualTo("/Users")).willReturn(aResponse()
            .withStatus(200)
            .withHeader("Content-Type", "application/scim+json")
            .withBody(userList("srv-alice", alice, "srv-bob", bob, "srv-carol-new", carol))));
        var again = JSON.readTree(post(r.name(), "components/" + componentId + "/drift").body()).path("users");
        assertEquals(0, again.path("unmapped").asInt(), "the repair left no unmapped user, got: " + again);
        assertEquals(0, again.path("gone").asInt(), "the repair left no gone mapping, got: " + again);
    }

    @Test
    void aSortedServerThatSendsIdsOutOfOrderIsComparedInMemory() throws Exception {
        wireMock.stubFor(get(urlPathEqualTo("/ServiceProviderConfig")).willReturn(aResponse()
            .withStatus(200)
            .withHeader("Content-Type", "application/scim+json")
            .withBody("""
                {"schemas": ["urn:ietf:params:scim:schemas:core:2.0:ServiceProviderConfig"],
                 "sort": {"supported": true}, "filter": {"supported": true, "maxResults": 100}}""")));
        var r = newRealmWithScimAndLdap();
        String componentId = scimComponent(r.realm()).getId();
        String alice = createAdminUser(r.realm(), "order-alice", "order-alice@test.local");
        String bob = createAdminUser(r.realm(), "order-bob", "order-bob@test.local");
        sendWithRemoteId(r.name(), componentId, alice, "srv-a");
        sendWithRemoteId(r.name(), componentId, bob, "srv-b");
        // Upper case sorts before lower case in Java, so "srv-b" before "SRV-C" is out of order.
        wireMock.stubFor(get(urlPathEqualTo("/Users")).willReturn(aResponse()
            .withStatus(200)
            .withHeader("Content-Type", "application/scim+json")
            .withBody(userList("srv-a", alice, "srv-b", bob, "SRV-C", "not-a-keycloak-id"))));

        var body = JSON.readTree(post(r.name(), "components/" + componentId + "/drift").body());

        var users = body.path("users");
        assertEquals(3, users.path("onServer").asInt(), "got: " + body);
        assertEquals(0, users.path("unmapped").asInt(), "got: " + body);
        assertEquals(0, users.path("gone").asInt(), "got: " + body);
        assertTrue(body.path("notes").toString().contains("do not sort the ids in the same order"),
            "the note says why the check used memory, got: " + body);
    }

    private static void stubSortedServer() {
        wireMock.stubFor(get(urlPathEqualTo("/ServiceProviderConfig")).willReturn(aResponse()
            .withStatus(200)
            .withHeader("Content-Type", "application/scim+json")
            .withBody("""
                {"schemas": ["urn:ietf:params:scim:schemas:core:2.0:ServiceProviderConfig"],
                 "sort": {"supported": true}, "filter": {"supported": true, "maxResults": 100}}""")));
    }

    @Test
    void aServerDuplicateIsLeftUnlessTheRepairIsAskedToDeleteIt() throws Exception {
        stubSortedServer();
        var r = newRealmWithScimAndLdap();
        String componentId = scimComponent(r.realm()).getId();
        String dana = createAdminUser(r.realm(), "dup-dana", "dup-dana@test.local");
        sendWithRemoteId(r.name(), componentId, dana, "srv-dana");
        wireMock.stubFor(get(urlPathEqualTo("/Users")).willReturn(aResponse()
            .withStatus(200)
            .withHeader("Content-Type", "application/scim+json")
            .withBody(userList("srv-dana", dana, "srv-dana-2", dana))));
        wireMock.stubFor(com.github.tomakehurst.wiremock.client.WireMock.delete(urlPathEqualTo("/Users/srv-dana-2"))
            .willReturn(aResponse().withStatus(204)));

        var left = JSON.readTree(post(r.name(), "components/" + componentId + "/drift?repair=true").body())
            .path("users");
        assertEquals(1, left.path("skipped").asInt(), "got: " + left);
        assertEquals(0, left.path("duplicatesDeleted").asInt(), "got: " + left);
        assertTrue(left.path("problems").toString().contains("duplicates=delete"), "got: " + left);
        wireMock.verify(0, deleteRequestedFor(urlPathEqualTo("/Users/srv-dana-2")));

        var response = post(r.name(), "components/" + componentId + "/drift?repair=true&duplicates=delete");
        assertEquals(200, response.statusCode(), "repair body was: " + response.body());
        var deleted = JSON.readTree(response.body()).path("users");
        assertEquals(1, deleted.path("duplicatesDeleted").asInt(), "got: " + deleted);
        assertEquals(0, deleted.path("adopted").asInt(), "got: " + deleted);
        wireMock.verify(1, deleteRequestedFor(urlPathEqualTo("/Users/srv-dana-2")));
        wireMock.verify(0, deleteRequestedFor(urlPathEqualTo("/Users/srv-dana")));

        assertEquals(400, post(r.name(), "components/" + componentId + "/drift?repair=true&duplicates=yes")
            .statusCode());
    }

    @Test
    void theMappingMovesToTheUnmappedCopyWhenTheMappedOneIsGone() throws Exception {
        stubSortedServer();
        var r = newRealmWithScimAndLdap();
        String componentId = scimComponent(r.realm()).getId();
        String erin = createAdminUser(r.realm(), "move-erin", "move-erin@test.local");
        sendWithRemoteId(r.name(), componentId, erin, "srv-erin-old");
        wireMock.stubFor(get(urlPathEqualTo("/Users")).willReturn(aResponse()
            .withStatus(200)
            .withHeader("Content-Type", "application/scim+json")
            .withBody(userList("srv-erin-new", erin))));

        var response = post(r.name(), "components/" + componentId + "/drift?repair=true");

        assertEquals(200, response.statusCode(), "repair body was: " + response.body());
        var users = JSON.readTree(response.body()).path("users");
        assertEquals(1, users.path("moved").asInt(), "got: " + users);
        assertEquals(1, users.path("adopted").asInt(), "got: " + users);
        assertEquals(0, users.path("recreated").asInt(), "the gone copy is not created again, got: " + users);
        assertEquals(0, users.path("skipped").asInt(), "got: " + users);
        wireMock.verify(0, putRequestedFor(urlPathEqualTo("/Users/srv-erin-old")));
        var again = JSON.readTree(post(r.name(), "components/" + componentId + "/drift").body()).path("users");
        assertEquals(0, again.path("unmapped").asInt(), "got: " + again);
        assertEquals(0, again.path("gone").asInt(), "got: " + again);
    }
}
