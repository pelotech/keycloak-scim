package sh.libre.scim.integration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;

import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.deleteRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.patchRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end propagation scenarios for groups: create, update, delete, and
 * membership changes flow from Keycloak admin REST events through
 * {@code ScimEventListenerProvider} to the SCIM sink.
 *
 * <p>All tests configure the SCIM provider with {@code groups-enabled=true}
 * and enable the {@code scim} event listener on the realm. The event listener
 * fires the group adapter on GROUP_CREATE / GROUP_UPDATE / GROUP_DELETE
 * events, and on GROUP_MEMBERSHIP it always dispatches a group write, plus a
 * user replace only when the group confers a {@code scim="true"} role (a
 * plain group can't change a member's SCIM resource, so the replace is
 * skipped).
 */
class ScimGroupPropagationIT extends IntegrationTestBase {

    /**
     * Group PUT path: groups-update-method=put, so a group write is a full PUT.
     * See {@link #setupRealmWithGroupPatchOp} for the PATCH path, the default.
     */
    private TestRealm setupRealmWithGroupPropagation() {
        var r = newRealmWithScimAndLdapAndConfig(cfg -> {
            cfg.putSingle("groups-enabled", "true");
            cfg.putSingle("groups-update-method", "put");
        });
        enableScimEventListener(r.realm());
        return r;
    }

    @Test
    void adminCreatedGroupFiresScimPost() {
        stubScimGroupCreateOk();
        var r = setupRealmWithGroupPropagation();

        createGroup(r.realm(), "admins");

        awaitGroupPostFor("admins");
    }

    @Test
    void adminUpdatedGroupFiresScimPut() {
        stubScimGroupCreateOk();
        stubScimGroupUpdateOk();
        var r = setupRealmWithGroupPropagation();

        String groupId = createGroup(r.realm(), "admins");
        awaitGroupPostFor("admins");

        var rep = r.realm().groups().group(groupId).toRepresentation();
        rep.setName("admins-renamed");
        r.realm().groups().group(groupId).update(rep);

        await().atMost(20, SECONDS).untilAsserted(() -> {
            int puts = wireMock.countRequestsMatching(
                putRequestedFor(urlPathMatching("/Groups/.*")).build()
            ).getCount();
            assertTrue(puts >= 1,
                "expected SCIM PUT after group update, got " + puts);
        });
    }

    @Test
    void adminDeletedGroupFiresScimDelete() {
        stubScimGroupCreateOk();
        stubScimGroupDeleteOk();
        var r = setupRealmWithGroupPropagation();

        String groupId = createGroup(r.realm(), "admins");
        awaitGroupPostFor("admins");

        r.realm().groups().group(groupId).remove();

        await().atMost(20, SECONDS).untilAsserted(() -> {
            int deletes = wireMock.countRequestsMatching(
                deleteRequestedFor(urlPathMatching("/Groups/.*")).build()
            ).getCount();
            assertTrue(deletes >= 1,
                "expected SCIM DELETE after group remove, got " + deletes);
        });
    }

    @Test
    void addingUserToGroupFiresScimGroupReplace() {
        stubScimUserCreateOk();
        stubScimUserUpdateOk();
        stubScimGroupCreateOk();
        stubScimGroupUpdateOk();
        var r = setupRealmWithGroupPropagation();

        String userId = createAdminUser(r.realm(), "groupie", "groupie@test.local");
        awaitUserPostFor("groupie");

        String groupId = createGroup(r.realm(), "admins");
        awaitGroupPostFor("admins");

        // This plain group needs only a PUT with the current member list.
        r.realm().users().get(userId).joinGroup(groupId);

        await().atMost(20, SECONDS).untilAsserted(() -> {
            int groupPuts = wireMock.countRequestsMatching(
                putRequestedFor(urlPathMatching("/Groups/.*")).build()
            ).getCount();
            assertTrue(groupPuts >= 1,
                "expected SCIM PUT /Groups/* after membership add, got " + groupPuts);
        });
    }

    @Test
    void membershipChangeOnPlainGroupSkipsUserReplace() {
        stubScimUserCreateOk();
        stubScimUserUpdateOk();
        stubScimGroupCreateOk();
        stubScimGroupUpdateOk();
        stubScimGroupPatchOk();
        var r = setupRealmWithGroupPropagation();

        String userId = createAdminUser(r.realm(), "plain-mem", "plain-mem@test.local");
        awaitUserPostFor("plain-mem");
        String groupId = createGroup(r.realm(), "plain-group"); // confers no scim-marked role
        awaitGroupPostFor("plain-group");

        int userPutsBefore = wireMock.countRequestsMatching(
            putRequestedFor(urlPathMatching("/Users/.*")).build()).getCount();

        r.realm().users().get(userId).joinGroup(groupId);

        // The group write still fires; wait for it, then confirm no user PUT was added.
        await().atMost(20, SECONDS).untilAsserted(() -> assertTrue(
            wireMock.countRequestsMatching(putRequestedFor(urlPathMatching("/Groups/.*")).build())
                .getCount() >= 1,
            "expected a SCIM group write after membership add"));
        awaitScimIdle();

        int userPutsAfter = wireMock.countRequestsMatching(
            putRequestedFor(urlPathMatching("/Users/.*")).build()).getCount();
        assertEquals(userPutsBefore, userPutsAfter,
            "a plain group confers no scim-marked role, so no user replace should fire; "
                + "was " + userPutsBefore + ", now " + userPutsAfter);
    }

    @Test
    void membershipChangeOnScimRoleGroupFiresUserReplace() {
        stubScimUserCreateOk();
        stubScimUserUpdateOk();
        stubScimGroupCreateOk();
        stubScimGroupUpdateOk();
        var r = setupRealmWithGroupPropagation();

        String userId = createAdminUser(r.realm(), "role-mem", "role-mem@test.local");
        awaitUserPostFor("role-mem");
        String groupId = createGroup(r.realm(), "role-group");
        awaitGroupPostFor("role-group");

        grantScimRole(r, groupId);

        int userPutsBefore = wireMock.countRequestsMatching(
            putRequestedFor(urlPathMatching("/Users/.*")).build()).getCount();

        r.realm().users().get(userId).joinGroup(groupId);

        await().atMost(20, SECONDS).untilAsserted(() -> assertTrue(
            wireMock.countRequestsMatching(putRequestedFor(urlPathMatching("/Users/.*")).build())
                .getCount() > userPutsBefore,
            "group confers a scim-marked role, so a user replace should fire"));
    }

    private void grantScimRole(TestRealm r, String groupId) {
        // Mark a realm role scim=true and map it to the group.
        var role = new org.keycloak.representations.idm.RoleRepresentation();
        role.setName("scim-marked");
        role.setAttributes(java.util.Map.of("scim", java.util.List.of("true")));
        r.realm().roles().create(role);
        var roleRep = r.realm().roles().get("scim-marked").toRepresentation();
        r.realm().groups().group(groupId).roles().realmLevel().add(java.util.List.of(roleRep));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void membershipAddUsesRecoveredUserIdInGroupWrite(boolean patch) {
        stubScimUserCreateOk("recovered-member");
        stubScimUserUpdateOk();
        stubScimGroupCreateOk();
        stubScimGroupPatchOk();
        stubScimGroupUpdateOk();
        var r = newRealmWithScimAndLdapAndConfig(cfg -> {
            cfg.putSingle("groups-enabled", "true");
            cfg.putSingle("groups-update-method", (patch ? "patch" : "put"));
            cfg.putSingle("users-create-on-update", "true");
        });
        // Create the user before enabling the listener so only the group is mapped.
        var id = createAdminUser(r.realm(), "unmapped", "unmapped@test.local");
        enableScimEventListener(r.realm());
        var groupId = createGroup(r.realm(), "role-group");
        grantScimRole(r, groupId);
        var user = r.realm().users().get(id);

        user.joinGroup(groupId);

        wireMock.verify(1, postRequestedFor(urlPathEqualTo("/Users"))
            .withRequestBody(containing("scim-marked")));
        var groupPath = urlPathMatching("/Groups/.*");
        if (patch) {
            wireMock.verify(1, patchRequestedFor(groupPath)
                .withRequestBody(containing("\"op\":\"add\""))
                .withRequestBody(containing("recovered-member")));
        } else {
            wireMock.verify(1, putRequestedFor(groupPath)
                .withRequestBody(matchingJsonPath("$.members[0].value", equalTo("recovered-member"))));
        }

        wireMock.resetRequests();
        user.leaveGroup(groupId);
        wireMock.verify(1, putRequestedFor(urlPathEqualTo("/Users/recovered-member")));
        wireMock.verify(0, postRequestedFor(urlPathEqualTo("/Users")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"plain", "disabled", "user-propagation-off", "conflict"})
    void unmappedMembershipCannotSendAnInvalidPatchOrRecoverOnRemoval(String scenario) {
        stubScimGroupCreateOk();
        wireMock.stubFor(post(urlPathEqualTo("/Users")).willReturn(aResponse().withStatus(409)));
        var r = newRealmWithScimAndLdapAndConfig(cfg -> {
            cfg.putSingle("groups-enabled", "true");
            cfg.putSingle("groups-update-method", "patch");
            cfg.putSingle("users-enabled", Boolean.toString(!scenario.equals("user-propagation-off")));
            cfg.putSingle("users-create-on-update", Boolean.toString(!scenario.equals("disabled")));
        });
        var id = createAdminUser(r.realm(), "unmapped", "unmapped@test.local");
        enableScimEventListener(r.realm());
        var groupId = createGroup(r.realm(), "membership");
        if (!scenario.equals("plain")) grantScimRole(r, groupId);
        var user = r.realm().users().get(id);

        user.joinGroup(groupId);
        wireMock.verify(scenario.equals("conflict") ? 1 : 0, postRequestedFor(urlPathEqualTo("/Users")));
        wireMock.verify(0, patchRequestedFor(urlPathMatching("/Groups/.*")));

        wireMock.resetRequests();
        user.leaveGroup(groupId);
        wireMock.verify(0, postRequestedFor(urlPathEqualTo("/Users")));
        wireMock.verify(0, patchRequestedFor(urlPathMatching("/Groups/.*")));
    }

    @Test
    void recoveryCannotSupplyAnotherDestinationsMissingMemberId() {
        stubScimGroupCreateOk();
        var r = newRealmWithScimAndLdapAndConfig(cfg -> {
            cfg.putSingle("groups-enabled", "true");
            cfg.putSingle("users-enabled", "false");
            cfg.putSingle("groups-update-method", "patch");
            cfg.putSingle("users-create-on-update", "true");
        });
        var second = scimComponent(r.realm());
        second.setId(null);
        second.setName("users-only");
        second.getConfig().putSingle("endpoint", "http://host.testcontainers.internal:" + wireMock.port() + "/second");
        second.getConfig().putSingle("users-enabled", "true");
        second.getConfig().putSingle("groups-enabled", "false");
        try (var response = r.realm().components().add(second)) {
            assertEquals(201, response.getStatus());
        }
        wireMock.stubFor(post(urlPathEqualTo("/second/Users")).willReturn(aResponse().withStatus(201)
            .withHeader("Content-Type", "application/scim+json")
            .withBody("""
                {"schemas":["urn:ietf:params:scim:schemas:core:2.0:User"],"id":"second-id"}
                """)));
        var id = createAdminUser(r.realm(), "unmapped", "unmapped@test.local");
        enableScimEventListener(r.realm());
        var groupId = createGroup(r.realm(), "role-group");
        grantScimRole(r, groupId);

        r.realm().users().get(id).joinGroup(groupId);

        wireMock.verify(1, postRequestedFor(urlPathEqualTo("/Groups")));
        wireMock.verify(0, postRequestedFor(urlPathEqualTo("/second/Groups")));
        wireMock.verify(0, postRequestedFor(urlPathEqualTo("/Users")));
        wireMock.verify(1, postRequestedFor(urlPathEqualTo("/second/Users")));
        wireMock.verify(0, patchRequestedFor(urlPathMatching(".*/Groups/.*")));
    }

    private TestRealm setupRealmWithGroupPatchOp() {
        var r = newRealmWithScimAndLdapAndConfig(cfg -> {
            cfg.putSingle("groups-enabled", "true");
            cfg.putSingle("groups-update-method", "patch");
        });
        enableScimEventListener(r.realm());
        return r;
    }

    @Test
    void groupMembershipAddWithPatchOpSendsDeltaAdd() {
        stubScimUserCreateOk();
        stubScimUserUpdateOk();
        stubScimGroupCreateOk();
        stubScimGroupPatchOk();
        var r = setupRealmWithGroupPatchOp();

        String userId = createAdminUser(r.realm(), "groupie", "groupie@test.local");
        awaitUserPostFor("groupie");
        String groupId = createGroup(r.realm(), "admins");
        awaitGroupPostFor("admins");

        // With groups-update-method=patch, GROUP_MEMBERSHIP/CREATE dispatches a
        // single-member delta PATCH (op=add) rather than a full-list PUT.
        r.realm().users().get(userId).joinGroup(groupId);

        await().atMost(20, SECONDS).untilAsserted(() ->
            wireMock.verify(patchRequestedFor(urlPathMatching("/Groups/.*"))
                .withRequestBody(containing("\"op\":\"add\""))
                .withRequestBody(containing("members"))));
    }

    /**
     * A user created with groups gets one membership add per group. With
     * groups-update-method=patch a group replace carries no members, so the
     * memberships must not go out as a group replace.
     */
    @Test
    void userCreatedWithAGroupWithPatchOpSendsDeltaAdd() {
        stubScimUserCreateOk();
        stubScimGroupCreateOk();
        stubScimGroupPatchOk();
        var r = setupRealmWithGroupPatchOp();
        createGroup(r.realm(), "founders");
        awaitGroupPostFor("founders");
        int memberAddsBefore = memberAddPatchCount();

        var user = new org.keycloak.representations.idm.UserRepresentation();
        user.setUsername("founder");
        user.setEmail("founder@test.local");
        user.setEnabled(true);
        user.setGroups(java.util.List.of("/founders"));
        r.realm().users().create(user).close();

        awaitUserPostFor("founder");
        awaitMemberAddPatchCount(memberAddsBefore + 1);
    }

    /**
     * An admin membership add fires both the admin event and Keycloak's
     * internal membership event. The SCIM server gets exactly one PATCH.
     */
    @Test
    void anAdminMembershipAddSendsExactlyOnePatch() {
        stubScimUserCreateOk();
        stubScimGroupCreateOk();
        stubScimGroupPatchOk();
        var r = setupRealmWithGroupPatchOp();
        String userId = createAdminUser(r.realm(), "single", "single@test.local");
        awaitUserPostFor("single");
        String groupId = createGroup(r.realm(), "once");
        awaitGroupPostFor("once");
        awaitScimIdle();
        int before = memberAddPatchCount();

        r.realm().users().get(userId).joinGroup(groupId);
        awaitMemberAddPatchCount(before + 1);
        awaitScimIdle();

        assertEquals(before + 1, memberAddPatchCount());
    }

    @Test
    void groupMembershipRemoveWithPatchOpSendsDeltaRemove() {
        stubScimUserCreateOk();
        stubScimUserUpdateOk();
        stubScimGroupCreateOk();
        stubScimGroupPatchOk();
        var r = setupRealmWithGroupPatchOp();

        String userId = createAdminUser(r.realm(), "groupie", "groupie@test.local");
        awaitUserPostFor("groupie");
        String groupId = createGroup(r.realm(), "admins");
        awaitGroupPostFor("admins");

        r.realm().users().get(userId).joinGroup(groupId);
        await().atMost(20, SECONDS).until(() ->
            wireMock.countRequestsMatching(
                patchRequestedFor(urlPathMatching("/Groups/.*"))
                    .withRequestBody(containing("\"op\":\"add\"")).build()
            ).getCount() >= 1);

        // Removing fires GROUP_MEMBERSHIP/DELETE → delta PATCH op=remove with
        // the RFC 7644 filter path targeting just this member.
        r.realm().users().get(userId).leaveGroup(groupId);

        await().atMost(20, SECONDS).untilAsserted(() ->
            wireMock.verify(patchRequestedFor(urlPathMatching("/Groups/.*"))
                .withRequestBody(containing("\"op\":\"remove\""))
                .withRequestBody(containing("members[value eq"))));
    }

    @Test
    void removingUserFromGroupFiresScimGroupReplace() {
        stubScimUserCreateOk();
        stubScimUserUpdateOk();
        stubScimGroupCreateOk();
        stubScimGroupUpdateOk();
        var r = setupRealmWithGroupPropagation();

        String userId = createAdminUser(r.realm(), "groupie", "groupie@test.local");
        awaitUserPostFor("groupie");
        String groupId = createGroup(r.realm(), "admins");
        awaitGroupPostFor("admins");

        // Add, then count the resulting PUTs as a baseline.
        r.realm().users().get(userId).joinGroup(groupId);
        await().atMost(20, SECONDS).until(() ->
            wireMock.countRequestsMatching(
                putRequestedFor(urlPathMatching("/Groups/.*")).build()
            ).getCount() >= 1);
        int afterJoin = wireMock.countRequestsMatching(
            putRequestedFor(urlPathMatching("/Groups/.*")).build()
        ).getCount();

        // Remove. Expect another PUT (group replace with empty members).
        r.realm().users().get(userId).leaveGroup(groupId);

        await().atMost(20, SECONDS).untilAsserted(() -> {
            int afterLeave = wireMock.countRequestsMatching(
                putRequestedFor(urlPathMatching("/Groups/.*")).build()
            ).getCount();
            assertTrue(afterLeave > afterJoin,
                "expected another SCIM PUT after membership remove (" + afterJoin
                    + " before, " + afterLeave + " after)");
        });
    }
}
