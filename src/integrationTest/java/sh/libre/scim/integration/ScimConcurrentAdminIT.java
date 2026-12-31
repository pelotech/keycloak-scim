package sh.libre.scim.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.urlMatching;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.representations.idm.RealmRepresentation;
import sh.libre.scim.config.ScimSettings;

/**
 * Admin changes that run at the same time on one component. The server is
 * scim2-server, which keeps state, so each test reads the end state back:
 * one server user for each Keycloak user, with the Keycloak values after a
 * changed-users sync.
 */
class ScimConcurrentAdminIT extends IntegrationTestBase {

    private static Scim2Server server;

    @BeforeAll
    static void startServer() {
        server = new Scim2Server(network, "scim2-concurrent");
    }

    @AfterAll
    static void stopServer() {
        if (server != null) {
            server.close();
        }
    }

    private record Tenant(String name, RealmResource realm, String componentId) {}

    private Tenant newTenant() {
        String name = "conc-" + UUID.randomUUID().toString().substring(0, 8);
        var rep = new RealmRepresentation();
        rep.setRealm(name);
        rep.setEnabled(true);
        admin().realms().create(rep);
        RealmResource realm = admin().realm(name);
        addScimStorageProvider(realm, cfg -> {
            cfg.putSingle(ScimSettings.ENDPOINT, server.endpoint(name));
            cfg.putSingle(ScimSettings.AUTH_METHOD, "bearer");
            cfg.putSingle(ScimSettings.AUTH_BEARER_TOKEN, Scim2Server.TOKEN);
            cfg.putSingle(ScimSettings.SYNC_EXPORT, "true");
        });
        enableScimEventListener(realm);
        return new Tenant(name, realm, scimComponent(realm).getId());
    }

    private static void setEmail(RealmResource realm, String userId, String email) {
        var user = realm.users().get(userId);
        var rep = user.toRepresentation();
        rep.setEmail(email);
        user.update(rep);
    }

    /** The server users, as userName to email, and checks that each userName is there once. */
    private static Map<String, String> serverEmails(String tenant) throws Exception {
        var emails = new TreeMap<String, String>();
        for (var user : server.all(tenant, "Users")) {
            String previous = emails.put(user.path("userName").asText(),
                user.path("emails").path(0).path("value").asText());
            assertEquals(null, previous, "one server user for " + user.path("userName").asText());
        }
        return emails;
    }

    private static Map<String, String> keycloakEmails(RealmResource realm) {
        var emails = new TreeMap<String, String>();
        realm.users().list(0, 1000).forEach(u -> emails.put(u.getUsername(), u.getEmail()));
        return emails;
    }

    @Test
    void aFullSyncWhileAdminsCreateAndUpdateUsersEndsWithTheKeycloakValues() throws Exception {
        var t = newTenant();
        var ids = new ArrayList<String>();
        for (int i = 0; i < 10; i++) {
            ids.add(createAdminUser(t.realm(), "conc-old" + i, "conc-old" + i + "@test.local"));
        }
        await().atMost(30, SECONDS).untilAsserted(() -> assertEquals(10, serverEmails(t.name()).size()));

        ExecutorService pool = Executors.newFixedThreadPool(4);
        var start = new CountDownLatch(1);
        var errors = new ConcurrentHashMap<String, Throwable>();
        List<CompletableFuture<?>> work = new ArrayList<>();
        Runnable sync = () -> t.realm().userStorage().syncUsers(t.componentId(), "triggerFullSync");
        work.add(run(pool, start, errors, "sync", () -> {
            sync.run();
            sync.run();
        }));
        for (int thread = 0; thread < 2; thread++) {
            int first = thread;
            work.add(run(pool, start, errors, "update" + thread, () -> {
                for (int round = 0; round < 3; round++) {
                    for (int i = first; i < ids.size(); i += 2) {
                        setEmail(t.realm(), ids.get(i), "conc-old" + i + "-" + round + "@test.local");
                    }
                }
            }));
        }
        work.add(run(pool, start, errors, "create", () -> {
            for (int i = 0; i < 10; i++) {
                createAdminUser(t.realm(), "conc-new" + i, "conc-new" + i + "@test.local");
            }
        }));
        start.countDown();
        CompletableFuture.allOf(work.toArray(CompletableFuture[]::new)).get(120, SECONDS);
        pool.shutdown();
        assertEquals(Map.of(), errors, "the admin calls did not fail");

        // Overlapping changes to one user can arrive out of order; the changed sync repairs them.
        awaitScimIdle();
        t.realm().userStorage().syncUsers(t.componentId(), "triggerChangedUsersSync");
        awaitScimIdle();
        await().atMost(30, SECONDS).untilAsserted(() ->
            assertEquals(keycloakEmails(t.realm()), serverEmails(t.name()), "the server has the Keycloak values"));
    }

    @Test
    void twoAdminsThatUpdateTheSameUserEndWithTheLastValue() throws Exception {
        var t = newTenant();
        String id = createAdminUser(t.realm(), "conc-same", "conc-same@test.local");
        server.awaitOne(t.name(), "Users", "externalId eq \"" + id + "\"");

        ExecutorService pool = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        var errors = new ConcurrentHashMap<String, Throwable>();
        List<CompletableFuture<?>> work = new ArrayList<>();
        for (int thread = 0; thread < 2; thread++) {
            int admin = thread;
            work.add(run(pool, start, errors, "admin" + admin, () -> {
                for (int round = 0; round < 10; round++) {
                    setEmail(t.realm(), id, "conc-same-" + admin + "-" + round + "@test.local");
                }
            }));
        }
        start.countDown();
        CompletableFuture.allOf(work.toArray(CompletableFuture[]::new)).get(120, SECONDS);
        pool.shutdown();
        assertEquals(Map.of(), errors, "the admin calls did not fail");

        // Overlapping changes to one user can arrive out of order; the changed sync repairs them.
        awaitScimIdle();
        t.realm().userStorage().syncUsers(t.componentId(), "triggerChangedUsersSync");
        awaitScimIdle();
        await().atMost(30, SECONDS).untilAsserted(() ->
            assertEquals(keycloakEmails(t.realm()), serverEmails(t.name()), "the server has the last value"));
    }

    /**
     * An admin update sends the PUT inside the request, before the commit.
     * When the PUT of the first admin is slow, the second admin sends and
     * commits first. Keycloak then keeps the value of the first admin, which
     * commits last, but the server got the value of the second admin last.
     * The event clears the body hash, so a changed sync sends the user again.
     */
    @Test
    void aSendThatOvertakesAnotherIsRepairedByTheChangedSync() throws Exception {
        stubScimUserCreateOk();
        stubScimUserUpdateOk();
        wireMock.stubFor(put(urlMatching("/Users/.*"))
            .withRequestBody(containing("conc-slow@"))
            .atPriority(1)
            .willReturn(aResponse()
                .withFixedDelay(3000)
                .withStatus(200)
                .withHeader("Content-Type", "application/scim+json")
                .withBody("{\"id\": \"ext-updated\", \"userName\": \"conc-race\", "
                    + "\"schemas\": [\"urn:ietf:params:scim:schemas:core:2.0:User\"]}")));
        var r = newRealmWithScimAndLdapAndConfig(cfg -> cfg.putSingle(ScimSettings.SYNC_EXPORT, "true"));
        enableScimEventListener(r.realm());
        String id = createAdminUser(r.realm(), "conc-race", "conc-race@test.local");
        awaitUserPostFor("conc-race");

        var slow = CompletableFuture.runAsync(() -> setEmail(r.realm(), id, "conc-slow@test.local"));
        await().atMost(10, SECONDS).until(() -> lastPutEmail() != null && lastPutEmail().startsWith("conc-slow@"));
        setEmail(r.realm(), id, "conc-fast@test.local");
        slow.get(30, SECONDS);

        assertEquals("conc-slow@test.local", r.realm().users().get(id).toRepresentation().getEmail(),
            "the slow admin commits last");
        assertEquals("conc-fast@test.local", lastPutEmail(), "the server got the older value last");

        r.realm().userStorage().syncUsers(scimComponent(r.realm()).getId(), "triggerChangedUsersSync");
        awaitScimIdle();
        assertEquals("conc-slow@test.local", lastPutEmail(), "the changed sync sent the Keycloak value");
    }

    /** The email of the PUT to /Users that WireMock got last, or null. */
    private static String lastPutEmail() {
        return wireMock.getAllServeEvents().stream()
            .filter(e -> "PUT".equals(e.getRequest().getMethod().getName())
                && e.getRequest().getUrl().startsWith("/Users/"))
            .max(java.util.Comparator.comparing(e -> e.getRequest().getLoggedDate()))
            .map(e -> {
                try {
                    return new com.fasterxml.jackson.databind.ObjectMapper()
                        .readTree(e.getRequest().getBodyAsString()).path("emails").path(0).path("value").asText();
                } catch (Exception ex) {
                    throw new IllegalStateException(ex);
                }
            })
            .orElse(null);
    }

    private static CompletableFuture<?> run(ExecutorService pool, CountDownLatch start,
            Map<String, Throwable> errors, String name, Runnable task) {
        return CompletableFuture.runAsync(() -> {
            try {
                start.await();
                task.run();
            } catch (Throwable e) {
                errors.put(name, e);
            }
        }, pool);
    }
}
