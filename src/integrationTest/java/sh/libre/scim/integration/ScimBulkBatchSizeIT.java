package sh.libre.scim.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

import sh.libre.scim.config.ScimSettings;

/**
 * Two bulk components with different users-bulk-batch-size values. Each
 * component gets /Bulk requests of its own size. The lane drains one batch
 * for all components, so this proves the split by component.
 */
class ScimBulkBatchSizeIT extends IntegrationTestBase {

    private static final int USER_COUNT = 60;
    /** The seeded LDAP users alice and bob also import. */
    private static final int IMPORTED = USER_COUNT + 2;
    private static final Pattern BULK_ID = Pattern.compile("\"bulkId\"\\s*:\\s*\"([^\"]+)\"");

    @Test
    void eachComponentSendsBulkRequestsOfItsOwnSize() throws Exception {
        // A slow sink lets operations wait in the queue, so a drain takes many at once.
        wireMock.stubFor(post(urlPathMatching("/(a|b)/Bulk")).willReturn(aResponse()
            .withStatus(200)
            .withHeader("Content-Type", "application/scim+json")
            .withFixedDelay(1000)
            .withTransformers(ScimBulkResponseTransformer.NAME)));
        String base = "http://host.testcontainers.internal:" + wireMock.port();

        seedLdapUsers("batch", USER_COUNT);
        var r = newRealmWithScimAndLdapAndConfig(cfg -> {
            cfg.putSingle(ScimSettings.ENDPOINT, base + "/a");
            cfg.putSingle(ScimSettings.USERS_BULK_CREATE, "true");
            cfg.putSingle(ScimSettings.USERS_BULK_BATCH_SIZE, "5");
        });
        addScimStorageProvider(r.realm(), cfg -> {
            cfg.putSingle(ScimSettings.ENDPOINT, base + "/b");
            cfg.putSingle(ScimSettings.USERS_BULK_CREATE, "true");
            cfg.putSingle(ScimSettings.USERS_BULK_BATCH_SIZE, "10");
        });

        r.realm().userStorage().syncUsers(r.ldapId(), "triggerFullSync");
        awaitScimIdle();

        var sizesA = requestSizes("/a/Bulk");
        var sizesB = requestSizes("/b/Bulk");
        assertEquals(IMPORTED, distinctBulkIds("/a/Bulk"), "component a creates every user once");
        assertEquals(IMPORTED, distinctBulkIds("/b/Bulk"), "component b creates every user once");
        assertTrue(sizesA.stream().allMatch(n -> n <= 5), "component a sizes: " + sizesA);
        assertTrue(sizesB.stream().allMatch(n -> n <= 10), "component b sizes: " + sizesB);
        assertTrue(sizesA.contains(5), "component a sends full requests of 5: " + sizesA);
        assertTrue(sizesB.contains(10), "component b sends full requests of 10: " + sizesB);
    }

    private List<Integer> requestSizes(String path) {
        var sizes = new ArrayList<Integer>();
        for (var body : bodies(path)) {
            sizes.add((int) BULK_ID.matcher(body).results().count());
        }
        return sizes;
    }

    private int distinctBulkIds(String path) {
        Set<String> ids = new HashSet<>();
        for (var body : bodies(path)) {
            BULK_ID.matcher(body).results().forEach(m -> ids.add(m.group(1)));
        }
        return ids.size();
    }

    private List<String> bodies(String path) {
        return wireMock.getAllServeEvents().stream()
            .map(e -> e.getRequest())
            .filter(req -> "POST".equals(req.getMethod().getName()) && path.equals(req.getUrl()))
            .map(req -> req.getBodyAsString())
            .toList();
    }
}
