package sh.libre.scim.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.patch;
import static com.github.tomakehurst.wiremock.client.WireMock.urlMatching;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import dasniko.testcontainers.keycloak.KeycloakContainer;
import org.junit.jupiter.api.Test;
import org.keycloak.representations.idm.RealmRepresentation;

/**
 * Concurrent admin requests that add users to one group must not wait for
 * each other. Each request sends the membership PATCH inside its
 * transaction, and the SCIM server holds each PATCH for PATCH_DELAY_MS. A
 * write to the group's mapping row in that transaction would lock the row
 * until the commit, and the requests would run one after another (about
 * REQUESTS x PATCH_DELAY_MS). On Postgres, as in production.
 */
class ScimGroupLockIT extends IntegrationTestBase {

    private static final int REQUESTS = 4;
    private static final int PATCH_DELAY_MS = 2000;

    @Test
    void concurrentJoinsToOneGroupDoNotWaitForEachOther() throws Exception {
        var postgres = new org.testcontainers.containers.GenericContainer<>("postgres:16-alpine")
            .withNetwork(network)
            .withNetworkAliases("lock-db")
            .withEnv("POSTGRES_DB", "keycloak")
            .withEnv("POSTGRES_USER", "keycloak")
            .withEnv("POSTGRES_PASSWORD", "keycloak")
            .waitingFor(org.testcontainers.containers.wait.strategy.Wait.forLogMessage(
                ".*database system is ready to accept connections.*", 2));
        postgres.start();
        var node = new KeycloakContainer(KEYCLOAK_IMAGE)
            .withNetwork(network)
            .withEnv("KC_DB", "postgres")
            .withEnv("KC_DB_URL", "jdbc:postgresql://lock-db:5432/keycloak")
            .withEnv("KC_DB_USERNAME", "keycloak")
            .withEnv("KC_DB_PASSWORD", "keycloak");
        node.start();
        try (var admin = AdminClients.forContainer(node)) {
            stubScimUserCreateOk();
            stubScimUserUpdateOk();
            stubScimGroupCreateOk();
            stubScimGroupUpdateOk();
            wireMock.stubFor(patch(urlMatching("/Groups/.*")).willReturn(aResponse()
                .withStatus(200)
                .withFixedDelay(PATCH_DELAY_MS)
                .withHeader("Content-Type", "application/scim+json")
                .withBody("{\"id\":\"ext-patched\",\"displayName\":\"g\","
                    + "\"schemas\":[\"urn:ietf:params:scim:schemas:core:2.0:Group\"]}")));

            String name = "lock-" + UUID.randomUUID().toString().substring(0, 8);
            var rep = new RealmRepresentation();
            rep.setRealm(name);
            rep.setEnabled(true);
            admin.realms().create(rep);
            var realm = admin.realm(name);
            addScimStorageProvider(realm, cfg -> cfg.putSingle("groups-enabled", "true"));
            enableScimEventListener(realm);

            var userIds = new ArrayList<String>();
            for (int i = 0; i < REQUESTS; i++) {
                userIds.add(createAdminUser(realm, "lock-u" + i, "lock-u" + i + "@test.local"));
                awaitUserPostFor("lock-u" + i);
            }
            String groupId = createGroup(realm, "lock-group");
            awaitGroupPostFor("lock-group");

            var pool = Executors.newFixedThreadPool(REQUESTS);
            var go = new CountDownLatch(1);
            var results = new ArrayList<Future<Long>>();
            for (String userId : userIds) {
                results.add(pool.submit(() -> {
                    try (var own = AdminClients.forContainer(node)) {
                        var user = own.realm(name).users().get(userId);
                        user.toRepresentation(); // warm the client and the token
                        go.await();
                        long start = System.nanoTime();
                        user.joinGroup(groupId);
                        return (System.nanoTime() - start) / 1_000_000;
                    }
                }));
            }
            long start = System.nanoTime();
            go.countDown();
            List<Long> each = new ArrayList<>();
            for (var f : results) {
                each.add(f.get(120, TimeUnit.SECONDS));
            }
            long total = (System.nanoTime() - start) / 1_000_000;
            pool.shutdown();
            // In parallel: about one delay. One after another: REQUESTS delays (8 s).
            assertTrue(total < 2L * PATCH_DELAY_MS + 1000,
                "the joins ran one after another: total " + total + " ms, each " + each);
        } finally {
            node.stop();
            postgres.stop();
        }
    }
}
