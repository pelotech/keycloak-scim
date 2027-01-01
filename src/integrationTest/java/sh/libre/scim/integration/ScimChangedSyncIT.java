package sh.libre.scim.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.patchRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.keycloak.representations.idm.SynchronizationResultRepresentation;

/**
 * The changed-users sync sends new users and the mapped users whose SCIM body
 * changed. The full sync still sends every user.
 *
 * <p>Nothing enables the SCIM event listener, so an admin change here fires no
 * SCIM call. That is the case the changed sync exists for: a change that no
 * event sends.
 */
class ScimChangedSyncIT extends IntegrationTestBase {

    private SynchronizationResultRepresentation sync(TestRealm r, String action) {
        return r.realm().userStorage().syncUsers(scimComponent(r.realm()).getId(), action);
    }

    private SynchronizationResultRepresentation changedSync(TestRealm r) {
        return sync(r, "triggerChangedUsersSync");
    }

    private int postsFor(String userName) {
        return wireMock.countRequestsMatching(postRequestedFor(urlPathEqualTo("/Users"))
            .withRequestBody(matchingJsonPath("$.userName", equalTo(userName))).build()).getCount();
    }

    private int putsFor(String userName) {
        return wireMock.countRequestsMatching(putRequestedFor(urlPathMatching("/Users/.*"))
            .withRequestBody(matchingJsonPath("$.userName", equalTo(userName))).build()).getCount();
    }

    private void update(TestRealm r, String userId, java.util.function.Consumer<
            org.keycloak.representations.idm.UserRepresentation> change) {
        var resource = r.realm().users().get(userId);
        var rep = resource.toRepresentation();
        change.accept(rep);
        resource.update(rep);
    }

    private int groupRequests() {
        return wireMock.countRequestsMatching(anyRequestedFor(urlPathMatching("/Groups.*")).build()).getCount();
    }

    /** Requests that send the whole member list of the group: a PUT, or a PATCH that replaces members. */
    private int memberListSends(String method, String member) {
        var request = "put".equals(method)
            ? putRequestedFor(urlPathMatching("/Groups/.*"))
                .withRequestBody(matchingJsonPath("$.members[?(@.value == '" + member + "')]"))
            : patchRequestedFor(urlPathMatching("/Groups/.*"))
                .withRequestBody(matchingJsonPath(
                    "$.Operations[?(@.path == 'members' && @.op == 'replace')].value[?(@.value == '"
                        + member + "')]"));
        return wireMock.countRequestsMatching(request.build()).getCount();
    }

    /**
     * No event listener runs here, so a join sends nothing. That is a lost
     * membership send. The next changed sync repairs it, for both update
     * methods, and the sync after that sends nothing.
     */
    @ParameterizedTest
    @ValueSource(strings = {"patch", "put"})
    void aChangedSyncRepairsALostMembershipSend(String method) {
        stubScimUserCreateOkFor("cg-a");
        String bExternalId = stubScimUserCreateOkFor("cg-b");
        stubScimGroupCreateOk();
        stubScimGroupPatchOk();
        stubScimGroupUpdateOk();
        var r = newRealmWithScimAndLdapAndConfig(cfg -> {
            cfg.putSingle("sync-export", "true");
            cfg.putSingle("groups-enabled", "true");
            cfg.putSingle("groups-update-method", method);
        });
        String aId = createAdminUser(r.realm(), "cg-a", "cg-a@test.local");
        String bId = createAdminUser(r.realm(), "cg-b", "cg-b@test.local");
        String groupId = createGroup(r.realm(), "cg-team");
        r.realm().users().get(aId).joinGroup(groupId);

        changedSync(r);
        assertEquals(1, wireMock.countRequestsMatching(postRequestedFor(urlPathEqualTo("/Groups"))
            .withRequestBody(matchingJsonPath("$.members[0].value")).build()).getCount(),
            "the first changed sync creates the group with its member");
        int afterCreate = groupRequests();

        changedSync(r);
        assertEquals(afterCreate, groupRequests(), "with no change, the changed sync sends no group request");

        r.realm().users().get(bId).joinGroup(groupId);
        changedSync(r);
        assertEquals(afterCreate + 1, groupRequests(), "the changed group is sent once");
        assertEquals(1, memberListSends(method, bExternalId),
            "the send carries the member that the lost send left out");

        changedSync(r);
        assertEquals(afterCreate + 1, groupRequests(), "the sync after the repair sends nothing");
    }

    /**
     * An add is sent, and the send of the remove that follows fails. The
     * changes cancel out, so Keycloak's members equal the last sync, but the
     * server keeps the member. Each membership change clears the group hash,
     * so the next changed sync still sends the group.
     */
    @ParameterizedTest
    @ValueSource(strings = {"patch", "put"})
    void aChangedSyncRepairsALostRemoveAfterChangesThatCancelOut(String method) {
        String aExternalId = stubScimUserCreateOkFor("cl-a");
        String bExternalId = stubScimUserCreateOkFor("cl-b");
        stubScimGroupCreateOk();
        stubScimGroupPatchOk();
        stubScimGroupUpdateOk();
        var r = newRealmWithScimAndLdapAndConfig(cfg -> {
            cfg.putSingle("sync-export", "true");
            cfg.putSingle("groups-enabled", "true");
            cfg.putSingle("groups-update-method", method);
        });
        String aId = createAdminUser(r.realm(), "cl-a", "cl-a@test.local");
        String bId = createAdminUser(r.realm(), "cl-b", "cl-b@test.local");
        String groupId = createGroup(r.realm(), "cl-team");
        r.realm().users().get(aId).joinGroup(groupId);
        changedSync(r);
        enableScimEventListener(r.realm());

        r.realm().users().get(bId).joinGroup(groupId);
        awaitScimIdle();
        var failing = wireMock.stubFor(any(urlPathMatching("/Groups/.*"))
            .willReturn(aResponse().withStatus(500)));
        try {
            r.realm().users().get(bId).leaveGroup(groupId);
            awaitScimIdle();
        } finally {
            wireMock.removeStub(failing);
        }
        // The outbox sends the failed remove again after its backoff. The idle wait does not see a row
        // that waits, so let that send end before the counts.
        sleepQuietly(3);
        awaitScimIdle();
        int aSends = memberListSends(method, aExternalId);
        int bSends = memberListSends(method, bExternalId);

        changedSync(r);

        assertEquals(aSends + 1, memberListSends(method, aExternalId), "the changed sync sends the group's members");
        assertEquals(bSends, memberListSends(method, bExternalId), "the members it sends do not include b");
    }

    /**
     * A changed group with more members than groups-patch-batch-size goes
     * out in more than one PATCH: a replace with the first members, then
     * adds with the rest.
     */
    @Test
    void aChangedSyncSendsALargeGroupInPatchesOfTheBatchSize() {
        var externalIds = java.util.List.of(
            stubScimUserCreateOkFor("cb-a"), stubScimUserCreateOkFor("cb-b"), stubScimUserCreateOkFor("cb-c"));
        stubScimGroupCreateOk();
        stubScimGroupPatchOk();
        var r = newRealmWithScimAndLdapAndConfig(cfg -> {
            cfg.putSingle("sync-export", "true");
            cfg.putSingle("groups-enabled", "true");
            cfg.putSingle("groups-patch-batch-size", "2");
        });
        var userIds = java.util.stream.Stream.of("cb-a", "cb-b", "cb-c")
            .map(name -> createAdminUser(r.realm(), name, name + "@test.local")).toList();
        String groupId = createGroup(r.realm(), "cb-team");
        changedSync(r);
        userIds.forEach(id -> r.realm().users().get(id).joinGroup(groupId));
        int before = groupRequests();

        changedSync(r);

        assertEquals(before + 2, groupRequests(), "three members with a batch size of 2 go out in two requests");
        assertEquals(1, wireMock.countRequestsMatching(patchRequestedFor(urlPathMatching("/Groups/.*"))
            .withRequestBody(matchingJsonPath(
                "$.Operations[?(@.path == 'members' && @.op == 'replace' && @.value.length() == 2)]"))
            .build()).getCount(), "the first request replaces the members with the first two");
        assertEquals(1, wireMock.countRequestsMatching(patchRequestedFor(urlPathMatching("/Groups/.*"))
            .withRequestBody(matchingJsonPath(
                "$.Operations[?(@.path == 'members' && @.op == 'add' && @.value.length() == 1)]"))
            .build()).getCount(), "the second request adds the last member");
        externalIds.forEach(id -> assertEquals(1, wireMock.countRequestsMatching(
            patchRequestedFor(urlPathMatching("/Groups/.*"))
                .withRequestBody(matchingJsonPath("$.Operations[*].value[?(@.value == '" + id + "')]"))
                .build()).getCount(), "each member is sent once"));

        changedSync(r);
        assertEquals(before + 2, groupRequests(), "the hash is written, so the next sync sends nothing");
    }

    /** A failed second PATCH keeps the old group hash, so the next sync sends the group again. */
    @Test
    void aFailedLaterPatchMakesTheNextSyncSendTheGroupAgain() {
        stubScimUserCreateOkFor("cf-a");
        stubScimUserCreateOkFor("cf-b");
        stubScimGroupCreateOk();
        stubScimGroupPatchOk();
        var r = newRealmWithScimAndLdapAndConfig(cfg -> {
            cfg.putSingle("sync-export", "true");
            cfg.putSingle("groups-enabled", "true");
            cfg.putSingle("groups-patch-batch-size", "1");
        });
        var userIds = java.util.stream.Stream.of("cf-a", "cf-b")
            .map(name -> createAdminUser(r.realm(), name, name + "@test.local")).toList();
        String groupId = createGroup(r.realm(), "cf-team");
        changedSync(r);
        userIds.forEach(id -> r.realm().users().get(id).joinGroup(groupId));
        var failing = wireMock.stubFor(com.github.tomakehurst.wiremock.client.WireMock.patch(urlPathMatching("/Groups/.*"))
            .withRequestBody(matchingJsonPath("$.Operations[?(@.op == 'add')]"))
            .willReturn(aResponse().withStatus(400)));
        try {
            changedSync(r);
        } finally {
            wireMock.removeStub(failing);
        }
        int before = groupRequests();

        changedSync(r);

        assertEquals(before + 2, groupRequests(), "the next sync sends the group again, in two requests");
    }

    @Test
    void aChangedSyncWithChangedGroupsOffSendsNoGroup() {
        stubScimUserCreateOk();
        stubScimGroupCreateOk();
        var r = newRealmWithScimAndLdapAndConfig(cfg -> {
            cfg.putSingle("sync-export", "true");
            cfg.putSingle("groups-enabled", "true");
            cfg.putSingle("sync-export-changed-groups", "false");
        });
        createGroup(r.realm(), "cg-off");

        changedSync(r);

        assertEquals(0, groupRequests(), "the setting is off, so the changed sync sends no group");
    }

    @Test
    void aChangedSyncSendsOnlyNewAndChangedUsers() {
        stubScimUserCreateOk();
        stubScimUserUpdateOk();
        var r = newRealmWithScimAndLdapAndConfig(cfg -> cfg.putSingle("sync-export", "true"));
        String aId = createAdminUser(r.realm(), "cs-a", "cs-a@test.local");
        createAdminUser(r.realm(), "cs-b", "cs-b@test.local");

        changedSync(r);
        assertEquals(1, postsFor("cs-a"), "the changed sync creates a new user");
        assertEquals(1, postsFor("cs-b"), "the changed sync creates a new user");

        changedSync(r);
        assertEquals(0, putsFor("cs-a") + putsFor("cs-b"),
            "the create stored the hash, so an unchanged user is not sent again");

        update(r, aId, u -> u.setFirstName("Changed"));
        changedSync(r);
        assertEquals(1, putsFor("cs-a"), "a changed user is sent once");
        assertEquals(0, putsFor("cs-b"), "an unchanged user is not sent");

        sync(r, "triggerFullSync");
        assertEquals(2, putsFor("cs-a"), "the full sync sends every user");
        assertEquals(1, putsFor("cs-b"), "the full sync sends every user");
    }

    @Test
    void aUserDisabledWithoutAnEventIsSentOnceAsInactive() {
        stubScimUserCreateOk();
        stubScimUserUpdateOk();
        var r = newRealmWithScimAndLdapAndConfig(cfg -> cfg.putSingle("sync-export", "true"));
        String dId = createAdminUser(r.realm(), "cs-d", "cs-d@test.local");
        String eId = createAdminUser(r.realm(), "cs-e", "cs-e@test.local");
        update(r, eId, u -> u.setEnabled(false));

        changedSync(r);
        assertEquals(1, postsFor("cs-d"));
        assertEquals(0, postsFor("cs-e"), "a disabled user with no mapping is never created");

        update(r, dId, u -> u.setEnabled(false));
        changedSync(r);
        assertEquals(1, wireMock.countRequestsMatching(putRequestedFor(urlPathMatching("/Users/.*"))
            .withRequestBody(matchingJsonPath("$.userName", equalTo("cs-d")))
            .withRequestBody(matchingJsonPath("$.active", equalTo("false"))).build()).getCount(),
            "the disabled mapped user is sent with active=false");

        changedSync(r);
        assertEquals(1, putsFor("cs-d"), "the next changed sync does not send it again");
    }
}
