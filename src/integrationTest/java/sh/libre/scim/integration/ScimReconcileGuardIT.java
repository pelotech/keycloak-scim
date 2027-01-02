package sh.libre.scim.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * The mass-removal guard and the dry run of a reconcile. Every federated user
 * looks stale, as after an LDAP outage. The guard stops the pass, a dry run
 * lists what the pass would remove, and force=true runs it.
 */
class ScimReconcileGuardIT extends IntegrationTestBase {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Requests that change a user on the server: anything but a GET. */
    private int userChanges() {
        return (int) wireMock.findAll(anyRequestedFor(urlPathMatching("/Users/.*"))).stream()
            .filter(r -> !"GET".equals(r.getMethod().getName()))
            .count();
    }

    @Test
    void theGuardStopsAMassRemovalAndForceRunsIt() throws Exception {
        stubScimUserCreateOk();
        stubScimUserDeleteOk();
        var r = newRealmWithScimAndLdapAndConfig(cfg -> cfg.putSingle("users-removal", "delete"));
        String componentId = scimComponent(r.realm()).getId();
        // The seed has two users. Twelve more make the removals pass the floor of 10.
        List<String> seeded = seedLdapUsers("guard-", 12);
        try {
            triggerFullSync(r);
            awaitScimIdle();
            int mapped = perUserPostCount();
            assertTrue(mapped > 10, "more mapped users than the floor: " + mapped);

            var refused = postReconcileAllStale(r.name(), componentId, "");
            assertEquals(409, refused.statusCode(), refused.body());
            assertTrue(refused.body().contains("would remove " + mapped + " of " + mapped + " users"), refused.body());
            awaitScimIdle();
            assertEquals(0, userChanges(), "a stopped pass sends nothing");

            var dryRun = JSON.readTree(postReconcileAllStale(r.name(), componentId, "dryRun=true").body());
            assertTrue(dryRun.get("dryRun").asBoolean());
            assertNull(dryRun.get("usersToRemove"), "3.0 removed the full ID list");
            assertEquals(mapped, dryRun.get("usersToRemoveCount").asInt());
            var names = new java.util.ArrayList<String>();
            dryRun.get("users").forEach(u -> names.add(u.get("name").asText()));
            assertTrue(names.containsAll(seeded), "the dry run names the users: " + names);
            assertEquals(mapped, dryRun.get("usersChecked").asInt());
            assertEquals(10, dryRun.get("maxRemovalPercent").asInt());
            assertTrue(dryRun.get("guard").asText().contains("users"), dryRun.toString());
            awaitScimIdle();
            assertEquals(0, userChanges(), "a dry run sends nothing");

            var forced = postReconcileAllStale(r.name(), componentId, "force=true");
            assertEquals(200, forced.statusCode(), forced.body());
            assertEquals(mapped, JSON.readTree(forced.body()).get("usersRemoved").asInt());
            awaitScimIdle();
            assertEquals(mapped, userChanges(), "force=true removes each user once");
        } finally {
            for (var uid : seeded) {
                try {
                    deleteLdapEntry(ldapUserDn(uid));
                } catch (javax.naming.NamingException ignored) {
                    // already gone
                }
            }
        }
    }
}
