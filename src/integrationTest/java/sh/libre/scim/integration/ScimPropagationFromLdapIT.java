package sh.libre.scim.integration;

import org.junit.jupiter.api.Test;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.deleteRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end propagation scenarios for users — LDAP federation paths
 * (lazy import, change sync, full sync, sink failure) and the admin-REST
 * event-listener path (create/update/delete, users-username-source). Plus the
 * deletion-reconciler integration tests (endpoint and scheduled timer).
 *
 * <p>Group propagation lives in {@code ScimGroupPropagationIT}; resilience
 * concerns (auth modes, retry behavior) live in {@code ScimResilienceIT}.
 *
 * <p>Each test creates a fresh realm so realmId/componentId-scoped state
 * (mappings, federation links) does not leak between scenarios.
 */
class ScimPropagationFromLdapIT extends IntegrationTestBase {

    @Test
    void lazyImportTriggersScimPost() {
        stubScimUserCreateOk();
        var r = newRealmWithScimAndLdap();

        r.realm().users().search("alice", 0, 10);

        awaitUserPostFor("alice");
    }

    @Test
    void unverifiedEmailUserPropagatesOnCreate() {
        // Propagation does not depend on email verification: a user created
        // with an unconfirmed email still triggers a SCIM POST.
        stubScimUserCreateOk();
        var r = newRealmWithScimAndLdap();
        enableScimEventListener(r.realm());

        var user = new org.keycloak.representations.idm.UserRepresentation();
        user.setUsername("unverified");
        user.setEmail("unverified@test.local");
        user.setEmailVerified(false);
        user.setEnabled(true);
        try (var resp = r.realm().users().create(user)) {
            if (resp.getStatus() >= 400) {
                throw new IllegalStateException("create failed: " + resp.getStatus());
            }
        }

        awaitUserPostFor("unverified");
    }

    @Test
    void propagationRoleGatesUserPropagationOnSync() {
        // With users-required-role set, only users holding that realm role propagate.
        // Checked on the sync path: a role-holder is pushed, a non-holder is not.
        stubScimUserCreateOk();
        stubScimUserUpdateOk();
        var r = newRealmWithScimAndLdapAndConfig(cfg -> {
            cfg.putSingle("users-required-role", "scim-push");
            cfg.putSingle("sync-export", "true");
        });
        enableScimEventListener(r.realm());

        var roleRep = r.realm().roles().get("scim-push").toRepresentation();

        String withId = createAdminUser(r.realm(), "has-role", "has-role@test.local");
        createAdminUser(r.realm(), "no-role", "no-role@test.local");
        r.realm().users().get(withId).roles().realmLevel().add(java.util.List.of(roleRep));

        // The gate excludes both at create time (no role yet), so nothing has
        // propagated. A sync re-evaluates and pushes only the role-holder.
        var scimComponentId = r.realm().components()
            .query(null, "org.keycloak.storage.UserStorageProvider")
            .stream().filter(c -> "scim".equals(c.getProviderId()))
            .findFirst().orElseThrow().getId();
        r.realm().userStorage().syncUsers(scimComponentId, "triggerFullSync");

        awaitUserPostFor("has-role");
        awaitScimIdle();
        int noRolePosts = wireMock.countRequestsMatching(
            postRequestedFor(urlPathEqualTo("/Users"))
                .withRequestBody(matchingJsonPath("$.userName", equalTo("no-role"))).build()).getCount();
        assertEquals(0, noRolePosts,
            "user without users-required-role must not be propagated, got " + noRolePosts + " POSTs");
    }

    @Test
    void scimSkipAttributeOptsUserOutOfPropagation() {
        // scim-skip=true is a per-user opt-out: the event still fires, but
        // UserAdapter sets adapter.skip and ScimClient short-circuits. No POST
        // should reach the sink for the opted-out user.
        stubScimUserCreateOk();
        var r = newRealmWithScimAndLdap();
        enableScimEventListener(r.realm());
        enableUnmanagedUserAttributes(r.realm());

        createAdminUser(r.realm(), "ref-user", "ref-user@test.local");
        awaitUserPostFor("ref-user");
        int beforeOptOut = wireMock.countRequestsMatching(
            postRequestedFor(urlPathEqualTo("/Users")).build()).getCount();

        var optedOut = new org.keycloak.representations.idm.UserRepresentation();
        optedOut.setUsername("opted-out");
        optedOut.setEmail("opted-out@test.local");
        optedOut.setEmailVerified(true);
        optedOut.setEnabled(true);
        optedOut.setAttributes(java.util.Map.of("scim-skip", java.util.List.of("true")));
        try (var resp = r.realm().users().create(optedOut)) {
            if (resp.getStatus() >= 400) {
                throw new IllegalStateException("create opted-out failed: " + resp.getStatus());
            }
        }

        awaitScimIdle();
        int afterOptOut = wireMock.countRequestsMatching(
            postRequestedFor(urlPathEqualTo("/Users")).build()).getCount();
        assertEquals(beforeOptOut, afterOptOut,
            "scim-skip=true must prevent SCIM POST for the opted-out user "
            + "(was " + beforeOptOut + " before, now " + afterOptOut + ")");
    }

    @Test
    void lazyImportIsIdempotent() {
        stubScimUserCreateOk();
        var r = newRealmWithScimAndLdap();

        r.realm().users().search("alice", 0, 10);
        awaitUserPostFor("alice");

        // Second search after the user is already imported should NOT
        // produce another POST — ScimClient.create skips when a mapping exists.
        r.realm().users().search("alice", 0, 10);

        // Wait until no SCIM work is left, so stray async propagation would
        // have occurred. Then assert the total count is still 1.
        awaitScimIdle();
        int posts = wireMock.countRequestsMatching(
            postRequestedFor(urlPathEqualTo("/Users")).build()
        ).getCount();
        assertEquals(1, posts, "second lazy import must not create a duplicate SCIM resource");
    }

    @Test
    void ldapModificationTriggersScimPutViaChangedUsersSync() throws Exception {
        // Design-doc scenario 2: modify a user in LDAP, run triggerChangedUsersSync,
        // expect a SCIM PUT via the isCreate=false code path.
        stubScimUserCreateOk();
        stubScimUserUpdateOk();
        var r = newRealmWithScimAndLdap();

        // Initial import: POST path.
        r.realm().users().search("alice", 0, 10);
        awaitUserPostFor("alice");

        try {
            // Bump alice's modifyTimestamp so changedUsersSync picks her up.
            modifyLdapAttribute("uid=alice,ou=users,dc=test,dc=local", "sn", "Anderson-Modified");

            r.realm().userStorage().syncUsers(r.ldapId(), "triggerChangedUsersSync");

            await().atMost(20, SECONDS).untilAsserted(() -> {
                int puts = wireMock.countRequestsMatching(
                    putRequestedFor(urlPathMatching("/Users/.*")).build()
                ).getCount();
                assertTrue(puts >= 1,
                    "expected at least one SCIM PUT after LDAP modify + changedUsersSync, got " + puts);
            });
        } finally {
            // Restore alice's sn so later tests see the original state.
            modifyLdapAttribute("uid=alice,ou=users,dc=test,dc=local", "sn", "Anderson");
        }
    }

    @Test
    void ldapSyncAloneDoesNotPropagateDeletion() throws Exception {
        // Baseline of the upstream gap (Keycloak #35235): triggerFullSync
        // alone does not propagate LDAP deletions — Keycloak doesn't remove
        // the local UserModel, no admin USER/DELETE event fires, and the
        // event-listener path sees nothing. This pins the gap's existence;
        // the reconciler closes it.
        stubScimUserCreateOk();
        stubScimUserDeleteOk();
        var r = newRealmWithScimAndLdap();

        r.realm().users().search("alice", 0, 10);
        awaitUserPostFor("alice");

        deleteLdapEntry("uid=alice,ou=users,dc=test,dc=local");
        try {
            r.realm().userStorage().syncUsers(r.ldapId(), "triggerFullSync");
            awaitScimIdle();
            int deletes = wireMock.countRequestsMatching(
                deleteRequestedFor(urlPathMatching("/Users/.*")).build()
            ).getCount();
            assertEquals(0, deletes,
                "baseline: LDAP sync alone must not propagate deletion "
                + "(upstream Keycloak #35235). The reconciler closes this.");
        } finally {
            reAddAlice();
        }
    }

    /**
     * When Keycloak reads a user whose LDAP entry is gone, it removes the
     * local copy. That path fires only {@code UserRemovedEvent}, and no admin
     * event. The plugin sends the delete.
     */
    @Test
    void anInvalidLdapUserThatKeycloakRemovesIsDeleted() throws Exception {
        stubScimUserCreateOk();
        stubScimUserDeleteOk();
        // This test checks the DELETE path, not the default.
        var r = newRealmWithScimAndLdapAndConfig(cfg -> cfg.putSingle("users-removal", "delete"));
        enableScimEventListener(r.realm());

        String aliceId = r.realm().users().search("alice", 0, 10).get(0).getId();
        awaitUserPostFor("alice");

        deleteLdapEntry("uid=alice,ou=users,dc=test,dc=local");
        try {
            r.realm().clearUserCache();
            // The read validates alice against LDAP, finds no entry, and
            // removes her local copy.
            assertThrows(jakarta.ws.rs.NotFoundException.class,
                () -> r.realm().users().get(aliceId).toRepresentation());
            await().atMost(20, SECONDS).untilAsserted(() -> assertEquals(1,
                wireMock.countRequestsMatching(deleteRequestedFor(urlPathMatching("/Users/.*")).build()).getCount(),
                "one SCIM DELETE for the removed user"));
        } finally {
            reAddAlice();
        }
    }

    @Test
    void reconcilerDeletesScimResourcesForMissingLdapUsers() throws Exception {
        // Closes the scenario-4 gap via the reconciler endpoint.
        stubScimUserCreateOk();
        stubScimUserDeleteOk();
        // This test checks the DELETE path, not the default.
        var r = newRealmWithScimAndLdapAndConfig(cfg -> cfg.putSingle("users-removal", "delete"));

        // Lazy-import alice; this stamps ldap-federation-last-seen and creates
        // her SCIM mapping via onImportUserFromLDAP.
        r.realm().users().search("alice", 0, 10);
        awaitUserPostFor("alice");

        deleteLdapEntry("uid=alice,ou=users,dc=test,dc=local");
        try {
            // Re-run the admin search: Keycloak's federation enumeration drops
            // alice (she's no longer in LDAP). Our SCIM mapping persists,
            // which is exactly the gap condition the reconciler targets —
            // a local ScimResource row with no corresponding federation user.
            r.realm().users().search("alice", 0, 10);

            var scimComponentId = r.realm().components()
                .query(null, "org.keycloak.storage.UserStorageProvider")
                .stream()
                .filter(c -> "scim".equals(c.getProviderId()))
                .findFirst()
                .orElseThrow()
                .getId();

            var resp = postReconcileAllStale(r.name(), scimComponentId);
            assertEquals(200, resp.statusCode(),
                "reconciler endpoint should succeed; body was: " + resp.body());
            assertTrue(resp.body().contains("\"usersRemoved\":1"),
                "expected usersRemoved=1 in reconciler response, got: " + resp.body());

            await().atMost(20, SECONDS).untilAsserted(() -> {
                int deletes = wireMock.countRequestsMatching(
                    deleteRequestedFor(urlPathMatching("/Users/.*")).build()
                ).getCount();
                assertTrue(deletes >= 1,
                    "expected at least one SCIM DELETE from reconciler, got " + deletes);
            });
        } finally {
            reAddAlice();
        }
    }

    @Test
    void scheduledReconcilerFiresOnItsOwn() throws Exception {
        // Configures the reconciler on the SCIM component with short but
        // validator-compliant timings and lets the scheduled timer drive
        // the deletion — no HTTP endpoint call. The orphan-mapping path
        // doesn't depend on the threshold; the timer just needs to fire.
        stubScimUserCreateOk();
        stubScimUserDeleteOk();
        var r = newRealmWithScimAndLdapAndConfig(cfg -> {
            // This test checks the DELETE path, not the default.
            cfg.putSingle("users-removal", "delete");
            cfg.putSingle("ldap-reconciler-enabled", "true");
            cfg.putSingle("ldap-reconciler-interval-seconds", "2");
            cfg.putSingle("ldap-reconciler-stale-threshold-seconds", "4");
        });

        r.realm().users().search("alice", 0, 10);
        awaitUserPostFor("alice");

        deleteLdapEntry("uid=alice,ou=users,dc=test,dc=local");
        try {
            r.realm().users().search("alice", 0, 10);

            await().atMost(15, SECONDS).untilAsserted(() -> {
                int deletes = wireMock.countRequestsMatching(
                    deleteRequestedFor(urlPathMatching("/Users/.*")).build()
                ).getCount();
                assertTrue(deletes >= 1,
                    "expected at least one SCIM DELETE from the scheduled reconciler, got " + deletes);
            });
        } finally {
            reAddAlice();
        }
    }

    @Test
    void ldapReimportsLeaveUnmappedUsersForScimRefresh() {
        // Leave Alice imported in Keycloak without a destination mapping: the
        // component does not send users during the first import, so the import
        // writes no create row. (A failed create would stay in the outbox and
        // be sent again.)
        var r = newRealmWithScimAndLdapAndConfig(cfg -> {
            cfg.putSingle("users-create-on-update", "true");
            cfg.putSingle("sync-export", "true");
            cfg.putSingle("users-enabled", "false");
        });
        r.realm().users().search("alice", 0, 10);
        assertFalse(r.realm().users().search("alice", 0, 10).isEmpty(), "alice is imported");
        var scim = r.realm().components().query(null, "org.keycloak.storage.UserStorageProvider")
            .stream().filter(c -> "scim".equals(c.getProviderId()))
            .findFirst().orElseThrow();
        scim.getConfig().putSingle("users-enabled", "true");
        r.realm().components().component(scim.getId()).update(scim);
        wireMock.resetRequests();
        stubScimUserCreateOk();
        stubScimUserUpdateOk();

        r.realm().userStorage().syncUsers(r.ldapId(), "triggerChangedUsersSync");
        var alice = postRequestedFor(urlPathEqualTo("/Users"))
            .withRequestBody(matchingJsonPath("$.userName", equalTo("alice")));
        await().during(2, SECONDS).atMost(5, SECONDS).untilAsserted(() -> wireMock.verify(0, alice));

        r.realm().userStorage().syncUsers(r.ldapId(), "triggerFullSync");
        await().during(2, SECONDS).atMost(5, SECONDS).untilAsserted(() -> wireMock.verify(0, alice));

        r.realm().userStorage().syncUsers(scim.getId(), "triggerFullSync");
        awaitUserPostFor("alice");
    }

    @Test
    void fullSyncPropagatesAllLdapUsers() {
        stubScimUserCreateOk();
        var r = newRealmWithScimAndLdap();

        r.realm().userStorage().syncUsers(r.ldapId(), "triggerFullSync");

        awaitUserPostFor("alice");
        awaitUserPostFor("bob");
    }

    @Test
    void adminCreatedUserFiresScimPostViaEventListener() {
        stubScimUserCreateOk();
        var r = newRealmWithScimAndLdap();
        enableScimEventListener(r.realm());

        createAdminUser(r.realm(), "charlie", "charlie@test.local");

        awaitUserPostFor("charlie");
    }

    @Test
    void adminUpdateOfUserFiresScimReplaceViaEventListener() {
        stubScimUserCreateOk();
        stubScimUserUpdateOk();
        var r = newRealmWithScimAndLdap();
        enableScimEventListener(r.realm());

        String userId = createAdminUser(r.realm(), "dana", "dana@test.local");
        awaitUserPostFor("dana");

        var updated = r.realm().users().get(userId).toRepresentation();
        updated.setLastName("Updated");
        r.realm().users().get(userId).update(updated);

        await().atMost(20, SECONDS).untilAsserted(() -> {
            int puts = wireMock.countRequestsMatching(
                putRequestedFor(urlPathMatching("/Users/.*")).build()
            ).getCount();
            assertTrue(puts >= 1, "expected SCIM PUT after admin update, got " + puts);
        });
    }

    @Test
    void usernameSourceEmailEmitsEmailAsScimUserName() {
        stubScimUserCreateOk();
        var r = newRealmWithScimAndLdapAndConfig(cfg ->
            cfg.putSingle("users-username-source", "email")
        );
        enableScimEventListener(r.realm());

        createAdminUser(r.realm(), "erin", "erin@test.local");

        await().atMost(20, SECONDS).untilAsserted(() -> {
            var posts = wireMock.getAllServeEvents().stream()
                .filter(e -> e.getRequest().getUrl().startsWith("/Users")
                    && "POST".equals(e.getRequest().getMethod().getName()))
                .toList();
            assertTrue(posts.size() >= 1, "expected a SCIM POST");
            String body = posts.get(0).getRequest().getBodyAsString();
            assertTrue(body.contains("\"userName\":\"erin@test.local\""),
                "userName must be email with users-username-source=email, body was: " + body);
        });
    }

    @Test
    void adminDeleteOfScimBackedUserFiresScimDelete() {
        // Verifies the fix to ScimEventListenerProvider's DELETE handler:
        // it no longer NPEs trying to re-fetch the deleted user.
        stubScimUserCreateOk();
        stubScimUserDeleteOk();
        // This test checks the DELETE path, not the default.
        var r = newRealmWithScimAndLdapAndConfig(cfg -> cfg.putSingle("users-removal", "delete"));
        enableScimEventListener(r.realm());

        String userId = createAdminUser(r.realm(), "frank", "frank@test.local");
        awaitUserPostFor("frank");

        r.realm().users().get(userId).remove();

        await().atMost(20, SECONDS).untilAsserted(() -> {
            int deletes = wireMock.countRequestsMatching(
                deleteRequestedFor(urlPathMatching("/Users/.*")).build()
            ).getCount();
            assertTrue(deletes >= 1,
                "expected at least one SCIM DELETE after admin user delete, got " + deletes);
        });
    }

    @Test
    void scimSinkFailureDoesNotBlockLdapImport() {
        // No POST stub — WireMock will return 404 for /Users.
        // ScimDispatcher.runOne catches exceptions from the SCIM call, so the
        // LDAP import path must still produce a local Keycloak UserModel.
        var r = newRealmWithScimAndLdap();

        var found = r.realm().users().search("alice", 0, 10);
        assertEquals(1, found.size(), "alice must be imported locally even when SCIM sink is unavailable");
        assertEquals("alice", found.get(0).getUsername());
    }
}
