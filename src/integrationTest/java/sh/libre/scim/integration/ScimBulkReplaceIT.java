package sh.libre.scim.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.keycloak.representations.idm.SynchronizationResultRepresentation;

import sh.libre.scim.config.ScimSettings;

/**
 * With {@code users-bulk-replace} on, a SCIM sync sends its user replaces in
 * /Bulk requests of at most {@code users-bulk-batch-size} operations.
 */
class ScimBulkReplaceIT extends IntegrationTestBase {

    private static final int BATCH = 5;

    private TestRealm realm() {
        return newRealmWithScimAndLdapAndConfig(cfg -> {
            cfg.putSingle(ScimSettings.SYNC_EXPORT, "true");
            cfg.putSingle(ScimSettings.USERS_BULK_REPLACE, "true");
            cfg.putSingle(ScimSettings.USERS_BULK_BATCH_SIZE, String.valueOf(BATCH));
        });
    }

    private SynchronizationResultRepresentation sync(TestRealm r, String action) {
        return r.realm().userStorage().syncUsers(scimComponent(r.realm()).getId(), action);
    }

    private int userPuts() {
        return wireMock.countRequestsMatching(putRequestedFor(urlPathMatching("/Users/.*")).build()).getCount();
    }

    private List<String> bulkBodies() {
        var bodies = new ArrayList<String>();
        for (var e : wireMock.getAllServeEvents()) {
            var req = e.getRequest();
            if ("POST".equals(req.getMethod().getName()) && "/Bulk".equals(req.getUrl())) {
                bodies.add(req.getBodyAsString());
            }
        }
        return bodies;
    }

    /** Creates the users, and maps them with a changed sync. Returns the user ids. */
    private List<String> createMapped(TestRealm r, List<String> names) {
        var ids = new ArrayList<String>();
        for (var name : names) {
            ids.add(createAdminUser(r.realm(), name, name + "@test.local"));
        }
        sync(r, "triggerChangedUsersSync");
        assertEquals(names.size(), perUserPostCount(), "the changed sync maps every user");
        return ids;
    }

    private static List<String> names(String prefix, int count) {
        var names = new ArrayList<String>();
        for (int i = 0; i < count; i++) {
            names.add(prefix + "-" + i);
        }
        return names;
    }

    @Test
    void aFullSyncSendsTheReplacesInBulkRequestsAndNoPut() {
        stubScimUserCreateOk();
        stubScimUserUpdateOk();
        stubScimBulkOk();
        var r = realm();
        int mapped = createMapped(r, names("br", 12)).size();
        assertEquals(0, bulkBodies().size(), "creates do not use /Bulk without users-bulk-create");

        var result = sync(r, "triggerFullSync");

        assertEquals((mapped + BATCH - 1) / BATCH, bulkBodies().size(), "one /Bulk request per batch");
        assertTrue(bulkBodies().stream().allMatch(b -> b.split("\"bulkId\"").length - 1 <= BATCH),
            "no request holds more than the batch size");
        assertEquals(0, userPuts(), "no replace goes out as a single PUT");
        assertEquals(mapped, result.getUpdated());
        assertEquals(0, result.getFailed());
    }

    @Test
    void aFailedOperationIsTheOnlyUserTheNextChangedSyncSends() {
        stubScimUserCreateOk();
        stubScimBulkOk();
        var r = realm();
        var names = List.of("br-ok-a", ScimBulkResponseTransformer.FAIL_PREFIX + "-b", "br-ok-c");
        var ids = createMapped(r, names);
        int mapped = ids.size();
        // A change that no event sends, so the hash of each user differs from the stored one.
        for (var id : ids) {
            var resource = r.realm().users().get(id);
            var rep = resource.toRepresentation();
            rep.setFirstName("Changed");
            resource.update(rep);
        }

        var full = sync(r, "triggerFullSync");
        assertEquals(1, full.getFailed(), "the failed operation counts as one failure");
        assertEquals(mapped - 1, full.getUpdated(), "the other operations count as updated");
        int bulksAfterFull = bulkBodies().size();

        sync(r, "triggerChangedUsersSync");

        var bodies = bulkBodies();
        assertEquals(bulksAfterFull + 1, bodies.size(), "the changed sync sends one /Bulk request");
        String last = bodies.get(0); // WireMock lists the newest request first
        assertEquals(1, last.split("\"bulkId\"").length - 1, "it holds one operation: " + last);
        assertTrue(last.contains(ScimBulkResponseTransformer.FAIL_PREFIX + "-b"), "for the failed user: " + last);
    }

    @Test
    void aServerWithoutBulkGetsEachReplaceAsAPut() {
        stubScimUserCreateOk();
        stubScimUserUpdateOk();
        // No /Bulk stub, so the server answers 404 there.
        var r = realm();
        int mapped = createMapped(r, names("nb", 7)).size();

        var result = sync(r, "triggerFullSync");

        assertEquals(mapped, userPuts(), "each user goes out as one PUT");
        assertEquals(1, bulkBodies().size(), "the 404 marks no /Bulk, so the next batches skip it");
        assertEquals(mapped, result.getUpdated());
        assertEquals(0, result.getFailed());
    }

    @Test
    void aServerThatSaysNoBulkGetsNoBulkRequest() {
        stubScimUserCreateOk();
        stubScimUserUpdateOk();
        stubScimBulkOk();
        wireMock.stubFor(get(urlPathEqualTo("/ServiceProviderConfig")).willReturn(aResponse()
            .withStatus(200)
            .withHeader("Content-Type", "application/scim+json")
            .withBody("""
                {"schemas":["urn:ietf:params:scim:schemas:core:2.0:ServiceProviderConfig"],
                 "bulk":{"supported":false,"maxOperations":0,"maxPayloadSize":0}}""")));
        var r = realm();
        int mapped = createMapped(r, names("ns", 7)).size();

        var result = sync(r, "triggerFullSync");
        sync(r, "triggerFullSync");

        assertEquals(0, bulkBodies().size(), "no /Bulk request");
        assertEquals(2 * mapped, userPuts(), "each user goes out as one PUT in each sync");
        assertEquals(1, wireMock.countRequestsMatching(
            getRequestedFor(urlPathEqualTo("/ServiceProviderConfig")).build()).getCount(),
            "the document is read once");
        assertEquals(mapped, result.getUpdated());
    }

    @Test
    void maxPayloadSizeSplitsTheBatch() {
        int maxPayload = 2000;
        stubScimUserCreateOk();
        stubScimUserUpdateOk();
        stubScimBulkOk();
        wireMock.stubFor(get(urlPathEqualTo("/ServiceProviderConfig")).willReturn(aResponse()
            .withStatus(200)
            .withHeader("Content-Type", "application/scim+json")
            .withBody("""
                {"schemas":["urn:ietf:params:scim:schemas:core:2.0:ServiceProviderConfig"],
                 "bulk":{"supported":true,"maxOperations":100,"maxPayloadSize":%d}}""".formatted(maxPayload))));
        var r = realm();
        int mapped = createMapped(r, names("mp", 8)).size();

        var result = sync(r, "triggerFullSync");

        var bodies = bulkBodies();
        assertTrue(bodies.size() > (mapped + BATCH - 1) / BATCH,
            "the payload limit makes more requests than the batch size alone: " + bodies.size());
        for (var body : bodies) {
            assertTrue(body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= maxPayload,
                "each request stays under maxPayloadSize: " + body.length());
        }
        assertEquals(0, userPuts(), "no user falls back to a single PUT");
        assertEquals(mapped, result.getUpdated());
    }
}
