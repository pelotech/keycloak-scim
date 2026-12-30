package sh.libre.scim.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import sh.libre.scim.config.ScimSettings;

/**
 * With {@code users-bulk-delete} on, the reconciler sends its user removals
 * in /Bulk requests of at most {@code users-bulk-batch-size} operations.
 */
class ScimBulkDeleteIT extends IntegrationTestBase {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int BATCH = 2;

    /** The operations of each /Bulk request, in the order the server got them. */
    private List<JsonNode> bulkRequests() throws Exception {
        var requests = new ArrayList<JsonNode>();
        for (var e : wireMock.findAll(postRequestedFor(urlPathEqualTo("/Bulk")))) {
            requests.add(JSON.readTree(e.getBodyAsString()).get("Operations"));
        }
        return requests;
    }

    private int singleUserRemovals() {
        return wireMock.findAll(anyRequestedFor(urlPathMatching("/Users/.*"))).stream()
            .filter(r -> List.of("DELETE", "PATCH").contains(r.getMethod().getName()))
            .toList().size();
    }

    @ParameterizedTest
    @ValueSource(strings = {"delete", "deactivate"})
    void aReconcileRemovesTheStaleUsersInBulkRequests(String removal) throws Exception {
        stubScimUserCreateOk();
        stubScimUserDeleteOk();
        stubScimBulkOk();
        var r = newRealmWithScimAndLdapAndConfig(cfg -> {
            cfg.putSingle(ScimSettings.USERS_REMOVAL, removal);
            cfg.putSingle(ScimSettings.USERS_UPDATE_METHOD, "patch");
            cfg.putSingle(ScimSettings.USERS_BULK_DELETE, "true");
            cfg.putSingle(ScimSettings.USERS_BULK_BATCH_SIZE, String.valueOf(BATCH));
        });
        String componentId = scimComponent(r.realm()).getId();
        // The seed has two users. Three more make more than one batch.
        var seeded = seedLdapUsers("bulkrm-" + removal, 3);
        try {
            removeInBulk(r, componentId, removal);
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

    private void removeInBulk(TestRealm r, String componentId, String removal) throws Exception {
        triggerFullSync(r);
        awaitScimIdle();
        int mapped = perUserPostCount();
        assertTrue(mapped > BATCH, "the directory has more users than one batch: " + mapped);

        var response = postReconcileAllStale(r.name(), componentId);
        assertEquals(200, response.statusCode(), "reconcile failed: " + response.body());
        awaitScimIdle();

        var requests = bulkRequests();
        String method = "delete".equals(removal) ? "DELETE" : "PATCH";
        int operations = 0;
        for (var ops : requests) {
            assertTrue(ops.size() <= BATCH, "a request has at most the batch size: " + ops.size());
            for (var op : ops) {
                assertEquals(method, op.get("method").asText());
                operations++;
            }
        }
        assertEquals(mapped, operations, "each mapped user is removed once, in a /Bulk request");
        assertEquals(0, singleUserRemovals(), "no user is removed with a single request");

        postReconcileAllStale(r.name(), componentId);
        awaitScimIdle();
        assertEquals(requests.size(), bulkRequests().size(),
            "the removed users lost or flagged their mappings, so the next reconcile sends nothing");
    }

    @Test
    void aReconcileRemovesTheStaleGroupsInBulkRequests() throws Exception {
        stubScimGroupCreateOk();
        stubScimBulkOk();
        var r = newRealmWithScimAndLdapAndConfig(cfg -> {
            cfg.putSingle(ScimSettings.GROUPS_ENABLED, "true");
            cfg.putSingle(ScimSettings.GROUPS_BULK_DELETE, "true");
            cfg.putSingle(ScimSettings.USERS_BULK_BATCH_SIZE, String.valueOf(BATCH));
        });
        enableScimEventListener(r.realm());
        String componentId = scimComponent(r.realm()).getId();
        // A group with no members is stale for the reconciler.
        for (String name : List.of("bulk-g1", "bulk-g2", "bulk-g3")) {
            createGroup(r.realm(), name);
            awaitGroupPostFor(name);
        }
        awaitScimIdle();

        var response = postReconcileAllStale(r.name(), componentId);
        assertEquals(200, response.statusCode(), "reconcile failed: " + response.body());
        awaitScimIdle();

        int operations = 0;
        for (var ops : bulkRequests()) {
            assertTrue(ops.size() <= BATCH, "a request has at most the batch size: " + ops.size());
            for (var op : ops) {
                assertEquals("DELETE", op.get("method").asText());
                assertTrue(op.get("path").asText().startsWith("/Groups/"), op.toString());
                operations++;
            }
        }
        assertEquals(3, operations, "each stale group is removed once, in a /Bulk request");
        assertEquals(0, wireMock.findAll(anyRequestedFor(urlPathMatching("/Groups/.*"))).stream()
            .filter(e -> "DELETE".equals(e.getMethod().getName())).count(), "no single group DELETE");
    }
}
