package sh.libre.scim.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.patch;
import static com.github.tomakehurst.wiremock.client.WireMock.patchRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import com.github.tomakehurst.wiremock.matching.RequestPatternBuilder;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import jakarta.ws.rs.BadRequestException;
import org.junit.jupiter.api.Test;

/**
 * Membership changes with {@code groups-coalesce-seconds} above 0: the group
 * lane collects the changes to one group and sends them together, after the
 * commit.
 */
class ScimGroupCoalesceIT extends IntegrationTestBase {

    private static final Pattern MEMBER_VALUE = Pattern.compile("\"value\":\"([0-9a-f-]{36})\"");

    private TestRealm realm(String updateMethod, String coalesceSeconds) {
        var r = newRealmWithScimAndLdapAndConfig(cfg -> {
            cfg.putSingle("groups-enabled", "true");
            cfg.putSingle("groups-update-method", updateMethod);
            cfg.putSingle("groups-coalesce-seconds", coalesceSeconds);
        });
        enableScimEventListener(r.realm());
        return r;
    }

    /** Creates users. Returns their Keycloak ids, and adds their remote ids to {@code remoteIds}. */
    private List<String> createUsers(TestRealm r, String prefix, int count, Set<String> remoteIds) {
        var ids = new ArrayList<String>();
        for (int i = 0; i < count; i++) {
            String name = prefix + i;
            remoteIds.add(stubScimUserCreateOkFor(name));
            ids.add(createAdminUser(r.realm(), name, name + "@test.local"));
        }
        return ids;
    }

    private List<String> bodies(RequestPatternBuilder pattern) {
        return wireMock.findAll(pattern).stream().map(LoggedRequest::getBodyAsString).toList();
    }

    private static Set<String> members(String body) {
        var result = new HashSet<String>();
        var m = MEMBER_VALUE.matcher(body);
        while (m.find()) {
            result.add(m.group(1));
        }
        return result;
    }

    @Test
    void fiftyJoinsGoOutInFarFewerPatches() {
        stubScimGroupCreateOk();
        stubScimGroupPatchOk();
        var r = realm("patch", "1");
        var remoteIds = new HashSet<String>();
        var userIds = createUsers(r, "co-p", 50, remoteIds);
        String groupId = createGroup(r.realm(), "co-patch");
        awaitGroupPostFor("co-patch");

        userIds.forEach(id -> r.realm().users().get(id).joinGroup(groupId));
        awaitScimIdle();

        var patches = bodies(patchRequestedFor(urlPathMatching("/Groups/.*")));
        var sent = new HashSet<String>();
        patches.forEach(body -> sent.addAll(members(body)));
        assertTrue(patches.size() <= 10, "expected far fewer than 50 PATCH requests, got " + patches.size());
        assertEquals(remoteIds, sent, "the PATCH requests together add every user");
    }

    @Test
    void withPutTheLastPutHasAllTheMembers() {
        stubScimGroupCreateOk();
        stubScimGroupUpdateOk();
        var r = realm("put", "1");
        var remoteIds = new HashSet<String>();
        var userIds = createUsers(r, "co-u", 10, remoteIds);
        String groupId = createGroup(r.realm(), "co-put");
        awaitGroupPostFor("co-put");

        userIds.forEach(id -> r.realm().users().get(id).joinGroup(groupId));
        awaitScimIdle();

        // WireMock lists the newest request first.
        var puts = bodies(putRequestedFor(urlPathMatching("/Groups/.*")));
        assertTrue(!puts.isEmpty() && puts.size() < 10, "expected 1 to 9 PUT requests, got " + puts.size());
        assertEquals(remoteIds, members(puts.get(0)), "the last PUT lists every member");
    }

    @Test
    void aJoinAndALeaveInOneWaitSendNothing() {
        stubScimGroupCreateOk();
        stubScimGroupPatchOk();
        var r = realm("patch", "2");
        var userIds = createUsers(r, "co-r", 1, new HashSet<>());
        String groupId = createGroup(r.realm(), "co-revert");
        awaitGroupPostFor("co-revert");

        r.realm().users().get(userIds.get(0)).joinGroup(groupId);
        r.realm().users().get(userIds.get(0)).leaveGroup(groupId);
        awaitScimIdle();

        assertEquals(0, wireMock.countRequestsMatching(patchRequestedFor(urlPathMatching("/Groups/.*")).build())
            .getCount(), "the user was not a member before and is not now");
    }

    @Test
    void aServerThatRejectsManyMembersGetsOneMemberPerRequest() {
        stubScimGroupCreateOk();
        stubScimGroupPatchOk();
        // Added last, so it wins: a PATCH that adds two or more members gets a 400.
        wireMock.stubFor(patch(urlPathMatching("/Groups/.*"))
            .withRequestBody(matchingJsonPath("$.Operations[0].value[1]"))
            .willReturn(aResponse().withStatus(400).withHeader("Content-Type", "application/scim+json")
                .withBody("{\"schemas\":[\"urn:ietf:params:scim:api:messages:2.0:Error\"],\"status\":\"400\"}")));
        var r = realm("patch", "2");
        var remoteIds = new HashSet<String>();
        var userIds = createUsers(r, "co-f", 5, remoteIds);
        String groupId = createGroup(r.realm(), "co-fallback");
        awaitGroupPostFor("co-fallback");

        userIds.forEach(id -> r.realm().users().get(id).joinGroup(groupId));
        awaitScimIdle();

        var patches = bodies(patchRequestedFor(urlPathMatching("/Groups/.*")));
        var singles = new HashSet<String>();
        patches.stream().map(ScimGroupCoalesceIT::members).filter(m -> m.size() == 1).forEach(singles::addAll);
        assertTrue(patches.stream().anyMatch(body -> members(body).size() > 1),
            "the lane first sends one PATCH with many members");
        assertEquals(remoteIds, singles, "then each member goes in a request of its own");
    }

    @Test
    void aSaveThatCanUndoAChangeIsRejected() {
        var r = realm("patch", "1");
        var c = scimComponent(r.realm());
        c.getConfig().putSingle("admin-on-failure", "undo-change");

        var e = assertThrows(BadRequestException.class,
            () -> r.realm().components().component(c.getId()).update(c));
        String body = e.getResponse().readEntity(String.class);
        assertTrue(body.contains("groups-coalesce-seconds"), body);
    }

    /**
     * The net-out rule of the lane needs this: Keycloak fires no admin event
     * for a join of a direct member, nor for a leave of a user who is not a
     * member. Without coalescing, each event sends one PATCH, so the PATCH
     * count shows the events.
     */
    @Test
    void keycloakFiresNoEventForAJoinOfAMemberOrALeaveOfANonMember() {
        stubScimGroupCreateOk();
        stubScimGroupPatchOk();
        var r = realm("patch", "0");
        var userIds = createUsers(r, "co-e", 2, new HashSet<>());
        String groupId = createGroup(r.realm(), "co-events");
        awaitGroupPostFor("co-events");

        r.realm().users().get(userIds.get(0)).joinGroup(groupId);
        r.realm().users().get(userIds.get(0)).joinGroup(groupId);
        r.realm().users().get(userIds.get(1)).leaveGroup(groupId);
        awaitScimIdle();

        assertEquals(1, memberAddPatchCount(), "one add for two joins of the same user");
        assertEquals(0, memberRemovePatchCount(), "no remove for a user who was not a member");
    }
}
