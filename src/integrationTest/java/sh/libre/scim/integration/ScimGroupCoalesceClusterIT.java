package sh.libre.scim.integration;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.http.Request;
import dasniko.testcontainers.keycloak.KeycloakContainer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.representations.idm.RealmRepresentation;
import org.keycloak.representations.idm.UserRepresentation;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

/**
 * Group coalescing on two clustered Keycloak nodes that share one database
 * and one SCIM server. Both nodes write their changes to the outbox, and the
 * node that holds the component's outbox lease sends them all. The test
 * sends opposite membership changes for the same users to both nodes at the
 * same time. The final server state must equal Keycloak's state, with no
 * changed sync.
 *
 * <p>The sink applies each group request to a model of the server state, in
 * the order it applies them. Before it applies a request, it waits a random
 * time, as a slow network would. At the end, the test tries the order race
 * of 2.x on purpose: the sink holds node A's add, and node B removes the
 * user while the add is held. With the outbox, B's remove is sent only after
 * A's add, so the server still ends with Keycloak's members.
 */
class ScimGroupCoalesceClusterIT extends IntegrationTestBase {

    private static final int USERS = 6;
    private static final int ROUNDS = 4;
    private static final int STEPS = 12;
    private static final int NETWORK_DELAY_MAX_MS = 1000;
    private static final ObjectMapper JSON = new ObjectMapper();

    private static GenericContainer<?> postgres;
    private static KeycloakContainer nodeA;
    private static KeycloakContainer nodeB;
    private static Keycloak adminA;
    private static Keycloak adminB;

    /** The members of the group on the SCIM server, as remote user ids. */
    private static final Set<String> serverMembers = new HashSet<>();
    private static final AtomicInteger groupRequests = new AtomicInteger();
    /** The remote id of a user whose add the sink holds back until another request is applied, or null. */
    private static volatile String heldMember;
    /** Opens when the sink gets the request that it holds back. */
    private static volatile CountDownLatch heldArrived;
    /** Opens when the sink has applied a request that it did not hold back. */
    private static volatile CountDownLatch otherApplied;

    @BeforeAll
    static void startCluster() {
        wireMock.addMockServiceRequestListener((request, response) -> applyToModel(request));
        postgres = new GenericContainer<>("postgres:16-alpine")
            .withNetwork(network)
            .withNetworkAliases("cluster-db")
            .withEnv("POSTGRES_DB", "keycloak")
            .withEnv("POSTGRES_USER", "keycloak")
            .withEnv("POSTGRES_PASSWORD", "keycloak")
            .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2));
        postgres.start();
        // One node at a time: the first one creates the schema and the admin user.
        nodeA = clusterNode();
        nodeA.start();
        nodeB = clusterNode();
        nodeB.start();
        // The cluster view line names both nodes: "ISPN000094: Received new cluster view ... (2) [...]".
        await().atMost(Duration.ofSeconds(60)).until(() ->
            Pattern.compile("ISPN000094.*\\(2\\)").matcher(nodeB.getLogs()).find());
        adminA = AdminClients.forContainer(nodeA);
        adminB = AdminClients.forContainer(nodeB);
    }

    private static KeycloakContainer clusterNode() {
        // The test image already holds the plugin. start-dev, not --optimized,
        // because the image is built for dev-file and the nodes use Postgres.
        return new KeycloakContainer(KEYCLOAK_IMAGE)
            .withNetwork(network)
            .withEnabledMetrics()
            // The default cache stack is jdbc-ping: the nodes find each other through the database.
            .withEnv("KC_CACHE", "ispn")
            .withEnv("KC_DB", "postgres")
            .withEnv("KC_DB_URL", "jdbc:postgresql://cluster-db:5432/keycloak")
            .withEnv("KC_DB_USERNAME", "keycloak")
            .withEnv("KC_DB_PASSWORD", "keycloak");
    }

    @AfterAll
    static void stopCluster() {
        for (var c : new java.lang.AutoCloseable[] {adminA, adminB, nodeB, nodeA, postgres}) {
            try {
                if (c != null) {
                    c.close();
                }
            } catch (Exception e) {
                // Ryuk removes what is left.
            }
        }
    }

    /**
     * Applies one group request to {@link #serverMembers}, after a random
     * network delay. A request that sends {@link #heldMember} as a member
     * waits instead until another request is applied. WireMock calls this
     * before it sends the response, so the next request of the same worker
     * always comes later.
     */
    private static void applyToModel(Request request) {
        String method = request.getMethod().getName();
        if (!request.getUrl().startsWith("/Groups/") || !("PATCH".equals(method) || "PUT".equals(method))) {
            return;
        }
        groupRequests.incrementAndGet();
        try {
            JsonNode body = JSON.readTree(request.getBodyAsString());
            String held = heldMember;
            boolean hold = held != null && (body.path("members").toString().contains(held)
                || body.path("Operations").findValues("value").toString().contains(held));
            if (hold) {
                heldArrived.countDown();
                // With the outbox, no other request of the group comes while this one is held.
                otherApplied.await(5, TimeUnit.SECONDS);
            } else {
                sleepMillis(ThreadLocalRandom.current().nextInt(NETWORK_DELAY_MAX_MS));
            }
            applyBody(method, body);
            if (!hold && held != null) {
                otherApplied.countDown();
            }
        } catch (Exception e) {
            throw new IllegalStateException("unreadable group request: " + request.getBodyAsString(), e);
        }
    }

    private static void applyBody(String method, JsonNode body) {
        synchronized (serverMembers) {
            if ("PUT".equals(method)) {
                serverMembers.clear();
                body.path("members").forEach(m -> serverMembers.add(m.path("value").asText()));
                return;
            }
            for (JsonNode op : body.path("Operations")) {
                String kind = op.path("op").asText().toLowerCase();
                String path = op.path("path").asText();
                if (path.equals("members")) {
                    if (!kind.equals("add")) {
                        serverMembers.clear();
                    }
                    op.path("value").forEach(m -> serverMembers.add(m.path("value").asText()));
                } else if (path.startsWith("members[value eq \"") && kind.equals("remove")) {
                    serverMembers.remove(path.substring(18, path.length() - 2));
                }
            }
        }
    }

    private static Set<String> serverMembers() {
        synchronized (serverMembers) {
            return new HashSet<>(serverMembers);
        }
    }

    private static void sleepMillis(int millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"patch", "put"})
    void opposingChangesOnTwoNodesConverge(String method) {
        stubScimUserUpdateOk();
        stubScimGroupCreateOk();
        stubScimGroupPatchOk();
        stubScimGroupUpdateOk();
        String realmName = "cl-" + UUID.randomUUID().toString().substring(0, 8);
        var rep = new RealmRepresentation();
        rep.setRealm(realmName);
        rep.setEnabled(true);
        adminA.realms().create(rep);
        RealmResource realmA = adminA.realm(realmName);
        addScimStorageProvider(realmA, cfg -> {
            cfg.putSingle("sync-export", "true");
            cfg.putSingle("groups-enabled", "true");
            cfg.putSingle("groups-update-method", method);
            cfg.putSingle("groups-coalesce-seconds", "1");
        });
        enableScimEventListener(realmA);
        String componentId = scimComponent(realmA).getId();

        var remoteIds = new HashMap<String, String>();
        var userIds = new ArrayList<String>();
        for (int i = 0; i < USERS; i++) {
            String name = realmName + "-u" + i;
            String remoteId = stubScimUserCreateOkFor(name);
            String id = createAdminUser(realmA, name, name + "@test.local");
            remoteIds.put(id, remoteId);
            userIds.add(id);
            awaitUserPostFor(name);
        }
        String groupId = createGroup(realmA, realmName + "-g");
        awaitGroupPostFor(realmName + "-g");
        awaitScimIdle(nodeA);
        synchronized (serverMembers) {
            serverMembers.clear();
        }
        groupRequests.set(0);

        var random = new Random(42);
        int changes = 0;
        int races = 0;
        int requests = 0;
        for (int round = 1; round <= ROUNDS; round++) {
            var plan = new ArrayList<Map.Entry<String, Boolean>>();
            for (int step = 0; step < STEPS; step++) {
                plan.add(Map.entry(userIds.get(random.nextInt(USERS)), random.nextInt(10) < 6));
            }
            // Node A runs the plan. Node B runs the opposite change for the same user, a little later.
            int before = groupRequests.get();
            var a = CompletableFuture.runAsync(() -> run(adminA.realm(realmName), groupId, plan, false, 0));
            var b = CompletableFuture.runAsync(() -> run(adminB.realm(realmName), groupId, plan, true, 100));
            CompletableFuture.allOf(a, b).join();
            changes += 2 * STEPS;
            awaitScimIdle(nodeA);
            awaitScimIdle(nodeB);
            requests += groupRequests.get() - before;

            if (!convergesOrIsRepaired(realmA, groupId, componentId, remoteIds, method + " round " + round)) {
                races++;
            }
        }
        assertEquals(0, races, "one sender for the group sends the changes in order, so no round needs a sync");
        assertTrue(requests * 3 <= changes,
            "coalescing sends far fewer group requests than changes: " + requests + " for " + changes);

        // The 2.x race on purpose: the sink holds node A's add of u, and node B removes u
        // meanwhile. The outbox sends B's remove only after the add, from the state then.
        String u = userIds.get(0);
        adminA.realm(realmName).users().get(u).leaveGroup(groupId);
        awaitScimIdle(nodeA);
        // A changed sync stores the group hash, with u not a member.
        realmA.userStorage().syncUsers(componentId, "triggerChangedUsersSync");
        assertEquals(keycloakMembers(realmA, groupId, remoteIds), serverMembers(), "the sync before the race");
        heldArrived = new CountDownLatch(1);
        otherApplied = new CountDownLatch(1);
        heldMember = remoteIds.get(u);
        try {
            adminA.realm(realmName).users().get(u).joinGroup(groupId);
            await().atMost(Duration.ofSeconds(30)).until(() -> heldArrived.getCount() == 0);
            adminB.realm(realmName).users().get(u).leaveGroup(groupId);
            awaitScimIdle(nodeA);
            awaitScimIdle(nodeB);
        } finally {
            heldMember = null;
            otherApplied.countDown();
        }
        assertEquals(keycloakMembers(realmA, groupId, remoteIds), serverMembers(),
            "the remove came after the held add, so the server has Keycloak's members");
        System.out.println("CLUSTER " + KEYCLOAK_IMAGE + " " + method + ": " + changes + " membership changes, "
            + requests + " group requests from events; no round and not the held add needed a changed sync");
    }

    /**
     * Checks that the server has Keycloak's members. If not, runs a changed
     * sync, and then they must be equal.
     *
     * @return true when the members were equal before the sync
     */
    private boolean convergesOrIsRepaired(RealmResource realm, String groupId, String componentId,
            Map<String, String> remoteIds, String label) {
        Set<String> expected = keycloakMembers(realm, groupId, remoteIds);
        // The idle wait does not see membership rows that wait for the coalesce time, so wait for them here.
        try {
            await().atMost(10, java.util.concurrent.TimeUnit.SECONDS).until(() -> expected.equals(serverMembers()));
            return true;
        } catch (org.awaitility.core.ConditionTimeoutException e) {
            // not converged: the changed sync below must repair it
        }
        realm.userStorage().syncUsers(componentId, "triggerChangedUsersSync");
        assertEquals(expected, serverMembers(), label + ": the changed sync gives the server Keycloak's members");
        return false;
    }

    /** Runs the plan on one node. With {@code opposite}, each join becomes a leave and each leave a join. */
    private static void run(RealmResource realm, String groupId, List<Map.Entry<String, Boolean>> plan,
            boolean opposite, int startMillis) {
        sleepMillis(startMillis);
        for (var step : plan) {
            var user = realm.users().get(step.getKey());
            try {
                if (step.getValue() != opposite) {
                    user.joinGroup(groupId);
                } else {
                    user.leaveGroup(groupId);
                }
            } catch (RuntimeException e) {
                // A join and a leave of one user on two nodes can collide. Keycloak's state stays the truth.
            }
            sleepMillis(ThreadLocalRandom.current().nextInt(200));
        }
    }

    private static Set<String> keycloakMembers(RealmResource realm, String groupId, Map<String, String> remoteIds) {
        var result = new HashSet<String>();
        for (UserRepresentation u : realm.groups().group(groupId).members(0, 1000)) {
            result.add(remoteIds.get(u.getId()));
        }
        return result;
    }
}
