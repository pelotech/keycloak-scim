package sh.libre.scim.integration;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Without the query parameter, a reconcile pass uses the component's
 * ldap-reconciler-stale-threshold-seconds, as the timed pass does. Before
 * 2.0 it used a fixed 48 hours.
 */
class ScimReconcileThresholdIT extends IntegrationTestBase {

    private static final long SEVEN_DAYS = 7 * 24 * 3600L;

    @Test
    void withoutTheParameterTheComponentThresholdKeepsAUserSeenThreeDaysAgo() throws Exception {
        stubScimUserCreateOk();
        stubScimUserUpdateOk();
        var r = newRealmWithScimAndLdapAndConfig(cfg ->
            cfg.putSingle("ldap-reconciler-stale-threshold-seconds", String.valueOf(SEVEN_DAYS)));
        String componentId = scimComponent(r.realm()).getId();

        r.realm().users().search("alice", 0, 10);
        awaitUserPostFor("alice");
        setLastSeen(r, "alice", Instant.now().minus(Duration.ofDays(3)));

        var kept = postReconcile(r.name(), componentId, null);
        assertEquals(200, kept.statusCode(), "reconcile should succeed; body was: " + kept.body());
        assertTrue(kept.body().contains("\"usersRemoved\":0")
                && kept.body().contains("\"staleThresholdSeconds\":" + SEVEN_DAYS),
            "a user seen 3 days ago is fresh under a 7-day threshold, got: " + kept.body());

        // The parameter replaces the setting. At 48 hours the same user is stale.
        var removed = postReconcile(r.name(), componentId, FORTY_EIGHT_HOURS);
        assertEquals(200, removed.statusCode(), "reconcile should succeed; body was: " + removed.body());
        assertTrue(removed.body().contains("\"usersRemoved\":1"),
            "a user seen 3 days ago is stale under a 48-hour threshold, got: " + removed.body());
    }

    /**
     * The test LDAP provider is read only, so Keycloak refuses attribute
     * changes on its users. Unsynced mode keeps such changes in the database.
     */
    private void setLastSeen(TestRealm r, String username, Instant seenAt) {
        var ldap = r.realm().components().component(r.ldapId()).toRepresentation();
        ldap.getConfig().putSingle("editMode", "UNSYNCED");
        r.realm().components().component(r.ldapId()).update(ldap);
        enableUnmanagedUserAttributes(r.realm());

        var user = r.realm().users().search(username, true).get(0);
        var attributes = new HashMap<String, List<String>>(
            user.getAttributes() == null ? java.util.Map.of() : user.getAttributes());
        attributes.put("ldap-federation-last-seen", new ArrayList<>(List.of(seenAt.toString())));
        user.setAttributes(attributes);
        r.realm().users().get(user.getId()).update(user);

        var stored = r.realm().users().get(user.getId()).toRepresentation().getAttributes();
        assertEquals(List.of(seenAt.toString()), stored.get("ldap-federation-last-seen"),
            "the test must store the last-seen time it sets");
    }
}
