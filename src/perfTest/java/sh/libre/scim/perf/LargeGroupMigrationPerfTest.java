package sh.libre.scim.perf;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.patch;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.urlMatching;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntFunction;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.http.Request;
import com.github.tomakehurst.wiremock.http.Response;
import dasniko.testcontainers.keycloak.KeycloakContainer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.representations.idm.RealmRepresentation;
import org.keycloak.representations.idm.RoleRepresentation;
import org.keycloak.representations.idm.UserRepresentation;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import sh.libre.scim.integration.AdminClients;

/**
 * Rehearses a large group migration. An operator adds N existing users to
 * one group through the admin API, one request per user, with a few
 * requests in parallel. The test measures the admin latency, the SCIM
 * requests, and the final member set on the SCIM server.
 *
 * <p>Keycloak runs on Postgres. The SCIM sink keeps a model of the group's
 * members: it applies each group PATCH and PUT in arrival order. Each user's
 * remote id is its userName, so the test can compare the model with
 * Keycloak's member list.
 *
 * <p>Runs: {@code off} ({@code groups-coalesce-seconds=0}, the default),
 * {@code coalesce} ({@code groups-coalesce-seconds=2}), and {@code role}
 * (coalescing off; each user has a SCIM role directly, and the group gives
 * the same role, so each join sends a user PUT too).
 *
 * <p>Run: {@code ./gradlew performanceTest --tests
 * 'sh.libre.scim.perf.LargeGroupMigrationPerfTest'}. Settings:
 * {@code -Dperf.migration.users=N} (default 4500),
 * {@code -Dperf.migration.concurrency=C} (default 8, at most 10: the admin
 * client pool size), {@code -Dperf.migration.patchDelayMs=D} (default 50,
 * the delay of the sink on each group and user write, from the start of the
 * migration; the setup runs with no delay),
 * {@code -Dperf.migration.coalesceSeconds=S} (default 2, for the {@code coalesce} run),
 * {@code -Dperf.migration.runs=off,coalesce,role} (default all).
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class LargeGroupMigrationPerfTest extends PerfTestBase {

    private static final int N = Integer.getInteger("perf.migration.users", 4500);
    private static final int CONCURRENCY = Integer.getInteger("perf.migration.concurrency", 8);
    private static final int WRITE_DELAY_MS = Integer.getInteger("perf.migration.patchDelayMs", 50);
    private static final Set<String> RUNS =
        Set.of(System.getProperty("perf.migration.runs", "off,coalesce,role").split(","));
    private static final int COALESCE_SECONDS = Integer.getInteger("perf.migration.coalesceSeconds", 2);
    private static final String REFRESH_LINE = "SCIM role refresh of component";
    private static final Duration IDLE_LIMIT = Duration.ofMinutes(20);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final PerfReport report = new PerfReport("LargeGroupMigrationPerfTest");

    private static GenericContainer<?> postgres;
    private static KeycloakContainer node;
    private static Keycloak adminClient;
    private static final Sink sink = new Sink();

    @BeforeAll
    static void startNode() {
        wireMock.addMockServiceRequestListener(sink::apply);
        postgres = new GenericContainer<>("postgres:16-alpine")
            .withNetwork(network)
            .withNetworkAliases("migration-db")
            .withEnv("POSTGRES_DB", "keycloak")
            .withEnv("POSTGRES_USER", "keycloak")
            .withEnv("POSTGRES_PASSWORD", "keycloak")
            .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2));
        postgres.start();
        // The test image already holds the plugin. start-dev, not --optimized,
        // because the image is built for dev-file and this node uses Postgres.
        node = new KeycloakContainer(KEYCLOAK_IMAGE)
            .withNetwork(network)
            .withEnabledMetrics()
            // The group role grant of the role run requests a role refresh. A short
            // delay lets it end in the setup, before the measured part.
            .withEnv("KC_SPI_EVENTS_LISTENER_SCIM_ROLE_REFRESH_DELAY_SECONDS", "1")
            .withEnv("KC_DB", "postgres")
            .withEnv("KC_DB_URL", "jdbc:postgresql://migration-db:5432/keycloak")
            .withEnv("KC_DB_USERNAME", "keycloak")
            .withEnv("KC_DB_PASSWORD", "keycloak");
        node.start();
        adminClient = AdminClients.forContainer(node);
    }

    @AfterAll
    static void stopNode() {
        for (AutoCloseable c : new AutoCloseable[] {adminClient, node, postgres}) {
            try {
                if (c != null) {
                    c.close();
                }
            } catch (Exception e) {
                // Ryuk removes what is left.
            }
        }
    }

    @AfterEach
    void writeReport() {
        try { report.write(); } catch (Exception e) { e.printStackTrace(); }
    }

    @Test
    @Order(1)
    void coalesceOff() throws Exception {
        assumeTrue(RUNS.contains("off"));
        run("off", 0, false);
    }

    @Test
    @Order(2)
    void coalesceTwoSeconds() throws Exception {
        assumeTrue(RUNS.contains("coalesce"));
        run("coalesce", COALESCE_SECONDS, false);
    }

    @Test
    @Order(3)
    void groupGivesRole() throws Exception {
        assumeTrue(RUNS.contains("role"));
        run("role", 0, true);
    }

    private void run(String label, int coalesceSeconds, boolean withRole) throws Exception {
        wireMock.resetAll();
        // No delay in the setup, so it ends fast.
        stubSink(0);
        sink.reset();

        String realmName = "mig-" + label;
        var rep = new RealmRepresentation();
        rep.setRealm(realmName);
        rep.setEnabled(true);
        adminClient.realms().create(rep);
        RealmResource realm = adminClient.realm(realmName);
        addScimStorageProvider(realm, cfg -> {
            cfg.putSingle("groups-enabled", "true");
            cfg.putSingle("sync-export", "true");
            cfg.putSingle("groups-coalesce-seconds", String.valueOf(coalesceSeconds));
        });
        enableScimEventListener(realm);
        String componentId = scimComponent(realm).getId();

        // Setup, not measured.
        long seedStart = System.nanoTime();
        String setupWrites;
        String[] userIds = parallel(N, i ->
            createAdminUser(realm, label + "-u" + i, label + "-u" + i + "@test.local"));
        awaitIdle();
        assertEquals(N, sink.userPost.get(), "every user has a SCIM create");
        RoleRepresentation role = null;
        if (withRole) {
            role = new RoleRepresentation("mig-role", null, false);
            role.setAttributes(Map.of("scim", List.of("true")));
            int refreshes = countLog(REFRESH_LINE);
            realm.roles().create(role);
            role = realm.roles().get("mig-role").toRepresentation();
            var direct = List.of(role);
            parallel(N, i -> {
                realm.users().get(userIds[i]).roles().realmLevel().add(direct);
                return null;
            });
            // The new scim role requests a role refresh.
            awaitRefreshesEnd(refreshes);
        }
        String groupId = createGroup(realm, label + "-group");
        // A live system has run syncs before, so its users have a body hash.
        // Without it, the role refresh and the changed sync below would send every user.
        changedSync(realm, componentId);
        if (withRole) {
            int refreshes = countLog(REFRESH_LINE);
            realm.groups().group(groupId).roles().realmLevel().add(List.of(role));
            awaitRefreshesEnd(refreshes);
        }
        long seedSeconds = (System.nanoTime() - seedStart) / 1_000_000_000L;
        assertEquals(1, sink.groupPost.get(), "the group has a SCIM create");
        setupWrites = sink.snapshot();
        wireMock.resetMappings();
        stubSink(WRITE_DELAY_MS);
        sink.resetCounts();
        int logMark = node.getLogs().length();

        // The migration.
        var latencies = new long[N];
        var heapMax = new AtomicLong();
        var sampler = Executors.newSingleThreadScheduledExecutor();
        sampler.scheduleAtFixedRate(() -> heapMax.accumulateAndGet(heapUsed(), Math::max), 0, 1, TimeUnit.SECONDS);
        long start = System.nanoTime();
        var adminErrors = new AtomicInteger();
        parallel(N, i -> {
            long t = System.nanoTime();
            try {
                realm.users().get(userIds[i]).joinGroup(groupId);
            } catch (RuntimeException e) {
                adminErrors.incrementAndGet();
            }
            latencies[i] = System.nanoTime() - t;
            return null;
        });
        long adminMs = (System.nanoTime() - start) / 1_000_000;
        awaitIdle();
        long idleMs = (System.nanoTime() - start) / 1_000_000;
        sampler.shutdownNow();
        long finalMs = sink.lastGroupWrite.get() == 0 ? -1 : (sink.lastGroupWrite.get() - start) / 1_000_000;
        var migration = sink.snapshot();
        Set<String> expected = keycloakMembers(realm, groupId);
        Set<String> server = sink.members();
        String diff = diff(expected, server);
        long heapAfter = heapUsed();

        // One changed users sync, then compare again.
        sink.resetCounts();
        long syncStart = System.nanoTime();
        changedSync(realm, componentId);
        long syncMs = (System.nanoTime() - syncStart) / 1_000_000;
        var sync = sink.snapshot();
        String diffAfterSync = diff(keycloakMembers(realm, groupId), sink.members());

        Arrays.sort(latencies);
        var notes = new LinkedHashMap<String, String>();
        notes.put("N", String.valueOf(N));
        notes.put("concurrency", String.valueOf(CONCURRENCY));
        notes.put("sinkWriteDelayMs", String.valueOf(WRITE_DELAY_MS));
        notes.put("groups-coalesce-seconds", String.valueOf(coalesceSeconds));
        notes.put("groupGivesScimRole", String.valueOf(withRole));
        notes.put("seedSeconds", String.valueOf(seedSeconds));
        notes.put("setup", setupWrites);
        notes.put("adminWallMs", String.valueOf(adminMs));
        notes.put("lastGroupWriteMs", String.valueOf(finalMs));
        notes.put("idleMs", String.valueOf(idleMs));
        notes.put("adminMeanMs", String.valueOf(Arrays.stream(latencies).sum() / N / 1_000_000));
        notes.put("adminP50Ms", String.valueOf(percentileMs(latencies, 50)));
        notes.put("adminP95Ms", String.valueOf(percentileMs(latencies, 95)));
        notes.put("adminP99Ms", String.valueOf(percentileMs(latencies, 99)));
        notes.put("adminMaxMs", String.valueOf(latencies[N - 1] / 1_000_000));
        notes.put("adminErrors", String.valueOf(adminErrors.get()));
        notes.put("migration", migration);
        notes.put("members", diff);
        notes.put("heapUsedAfterMiB", String.valueOf(heapAfter >> 20));
        notes.put("heapUsedMaxMiB", String.valueOf(heapMax.get() >> 20));
        notes.put("changedSyncMs", String.valueOf(syncMs));
        notes.put("changedSync", sync);
        notes.put("membersAfterSync", diffAfterSync);
        notes.put("log", logSummary(node.getLogs().substring(logMark)));
        report.record(new PerfReport.Sample("largeGroupMigration", label,
            Duration.ofMillis(idleMs), N, notes));
        System.out.println("[migration] " + label + ": " + notes);

        assertEquals("equal", diff, "after the migration, the server has Keycloak's members");
        assertEquals("equal", diffAfterSync, "after the changed sync, the server has Keycloak's members");
    }

    /** Stubs a SCIM server. A user's remote id is its userName. */
    private static void stubSink(int writeDelayMs) {
        wireMock.stubFor(post(urlPathEqualTo("/Users")).willReturn(aResponse().withStatus(201)
            .withHeader("Content-Type", "application/scim+json")
            .withTransformers("response-template")
            .withBody("""
                {"id": "{{jsonPath request.body '$.userName'}}",
                 "userName": "{{jsonPath request.body '$.userName'}}",
                 "displayName": "placeholder", "active": true,
                 "schemas": ["urn:ietf:params:scim:schemas:core:2.0:User"]}""")));
        wireMock.stubFor(put(urlMatching("/Users/.*")).willReturn(aResponse().withStatus(200)
            .withFixedDelay(writeDelayMs)
            .withHeader("Content-Type", "application/scim+json")
            .withBody("""
                {"id": "ext-updated", "userName": "placeholder",
                 "schemas": ["urn:ietf:params:scim:schemas:core:2.0:User"]}""")));
        wireMock.stubFor(post(urlPathEqualTo("/Groups")).willReturn(aResponse().withStatus(201)
            .withHeader("Content-Type", "application/scim+json")
            .withBody("""
                {"id": "%s", "displayName": "placeholder",
                 "schemas": ["urn:ietf:params:scim:schemas:core:2.0:Group"]}"""
                .formatted(java.util.UUID.randomUUID()))));
        for (var method : List.of(patch(urlMatching("/Groups/.*")), put(urlMatching("/Groups/.*")))) {
            wireMock.stubFor(method.willReturn(aResponse().withStatus(200)
                .withFixedDelay(writeDelayMs)
                .withHeader("Content-Type", "application/scim+json")
                .withBody("""
                    {"id": "ext-group", "displayName": "placeholder",
                     "schemas": ["urn:ietf:params:scim:schemas:core:2.0:Group"]}""")));
        }
    }

    /** Runs {@code task} for 0..n-1 on CONCURRENCY threads, as an operator script would. */
    private static String[] parallel(int n, IntFunction<String> task) throws InterruptedException {
        var results = new String[n];
        var failures = new ConcurrentHashMap<String, Integer>();
        try (var pool = Executors.newFixedThreadPool(CONCURRENCY)) {
            for (int i = 0; i < n; i++) {
                int index = i;
                pool.submit(() -> {
                    try {
                        results[index] = task.apply(index);
                    } catch (RuntimeException e) {
                        failures.merge(String.valueOf(e), 1, Integer::sum);
                    }
                });
            }
        }
        if (!failures.isEmpty()) {
            throw new IllegalStateException("setup requests failed: " + failures);
        }
        return results;
    }

    /** Waits until the node has no SCIM work queued or running: two zero reads, 500 ms apart. */
    private static void awaitIdle() {
        int[] zeros = {0};
        await().atMost(IDLE_LIMIT).pollInterval(500, TimeUnit.MILLISECONDS).until(() -> {
            Double pending = scimMetrics(node).get("keycloak_scim_async_pending");
            zeros[0] = pending != null && pending == 0 ? zeros[0] + 1 : 0;
            return zeros[0] >= 2;
        });
    }

    /** Runs a changed users sync. A role refresh can hold the lease, so it tries again until the sync runs. */
    private static void changedSync(RealmResource realm, String componentId) throws InterruptedException {
        while (realm.userStorage().syncUsers(componentId, "triggerChangedUsersSync").isIgnored()) {
            Thread.sleep(2000);
        }
        awaitIdle();
    }

    /**
     * Waits until a role refresh after {@code before} ran, and no other refresh
     * ended for 10 seconds. The refresh is not in the pending gauge.
     */
    private static void awaitRefreshesEnd(int before) {
        int[] last = {before};
        long[] since = {System.nanoTime()};
        await().atMost(IDLE_LIMIT).pollInterval(1, TimeUnit.SECONDS).until(() -> {
            int now = countLog(REFRESH_LINE);
            if (now != last[0]) {
                last[0] = now;
                since[0] = System.nanoTime();
            }
            return now > before && System.nanoTime() - since[0] > 10_000_000_000L;
        });
        awaitIdle();
    }

    private static int countLog(String fragment) {
        return (int) node.getLogs().lines().filter(l -> l.contains(fragment)).count();
    }

    private static Set<String> keycloakMembers(RealmResource realm, String groupId) {
        var result = new HashSet<String>();
        for (int first = 0; ; first += 1000) {
            List<UserRepresentation> page = realm.groups().group(groupId).members(first, 1000, true);
            page.forEach(u -> result.add(u.getUsername()));
            if (page.size() < 1000) {
                return result;
            }
        }
    }

    private static String diff(Set<String> expected, Set<String> server) {
        if (expected.equals(server)) {
            return "equal";
        }
        var missing = new HashSet<>(expected);
        missing.removeAll(server);
        var extra = new HashSet<>(server);
        extra.removeAll(expected);
        return "keycloak " + expected.size() + ", server " + server.size() + ", missing " + missing.size()
            + " " + missing.stream().limit(5).toList() + ", extra " + extra.size() + " "
            + extra.stream().limit(5).toList();
    }

    private static long percentileMs(long[] sorted, int percentile) {
        return sorted[Math.min(sorted.length - 1, sorted.length * percentile / 100)] / 1_000_000;
    }

    /** The used heap of the node, from /metrics. 0 when it cannot be read. */
    private static long heapUsed() {
        try {
            String body = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(node.getMgmtServerUrl() + "/metrics")).GET().build(),
                HttpResponse.BodyHandlers.ofString()).body();
            return (long) body.lines()
                .filter(l -> l.startsWith("jvm_memory_used_bytes{") && l.contains("area=\"heap\""))
                .mapToDouble(l -> Double.parseDouble(l.substring(l.lastIndexOf(' ') + 1)))
                .sum();
        } catch (Exception e) {
            return 0;
        }
    }

    /** Counts the WARN and ERROR lines of the log by message, with numbers and ids made equal. */
    private static String logSummary(String log) {
        var counts = new TreeMap<String, Integer>();
        log.lines().filter(l -> l.contains(" WARN ") || l.contains(" ERROR ")).forEach(l -> {
            int level = Math.max(l.indexOf(" WARN "), l.indexOf(" ERROR "));
            String message = l.substring(level).replaceAll("\\([^)]*\\)", "")
                .replaceAll("[0-9a-f]{8}-[0-9a-f-]{27}", "<id>").replaceAll("\\d+", "#").trim();
            counts.merge(message.length() > 200 ? message.substring(0, 200) : message, 1, Integer::sum);
        });
        if (counts.isEmpty()) {
            return "no WARN or ERROR";
        }
        return counts.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
            .limit(5).map(e -> e.getValue() + "x " + e.getKey()).collect(Collectors.joining(" | "));
    }

    /** The SCIM server state and request counts, fed by every request that WireMock serves. */
    private static final class Sink {
        private final Set<String> members = new HashSet<>();
        final AtomicInteger userPost = new AtomicInteger();
        final AtomicInteger userPut = new AtomicInteger();
        final AtomicInteger groupPost = new AtomicInteger();
        final AtomicInteger groupPatch = new AtomicInteger();
        final AtomicInteger groupPut = new AtomicInteger();
        final AtomicLong opsSum = new AtomicLong();
        final AtomicInteger opsMax = new AtomicInteger();
        final AtomicLong lastGroupWrite = new AtomicLong();
        final Map<String, Integer> errors = new ConcurrentHashMap<>();

        void reset() {
            synchronized (members) {
                members.clear();
            }
            resetCounts();
        }

        void resetCounts() {
            for (var c : List.of(userPost, userPut, groupPost, groupPatch, groupPut, opsMax)) {
                c.set(0);
            }
            opsSum.set(0);
            lastGroupWrite.set(0);
            errors.clear();
        }

        Set<String> members() {
            synchronized (members) {
                return new HashSet<>(members);
            }
        }

        String snapshot() {
            int patches = groupPatch.get();
            return "userPost=" + userPost + " userPut=" + userPut + " groupPatch=" + patches
                + " groupPut=" + groupPut + " membersPerPatchMax=" + opsMax + " membersPerPatchMean="
                + (patches == 0 ? 0 : String.format("%.1f", (double) opsSum.get() / patches))
                + " errors=" + (errors.isEmpty() ? "none" : errors);
        }

        void apply(Request request, Response response) {
            String method = request.getMethod().getName();
            String url = request.getUrl();
            if (response.getStatus() >= 400) {
                errors.merge(method + " " + url.replaceAll("/[^/]+$", "/*") + " " + response.getStatus(),
                    1, Integer::sum);
            }
            if (url.startsWith("/Users")) {
                (switch (method) {
                    case "POST" -> userPost;
                    case "PUT" -> userPut;
                    default -> new AtomicInteger();
                }).incrementAndGet();
                return;
            }
            if (url.equals("/Groups") && method.equals("POST")) {
                groupPost.incrementAndGet();
                return;
            }
            if (!url.startsWith("/Groups/") || !(method.equals("PATCH") || method.equals("PUT"))) {
                return;
            }
            try {
                applyGroupWrite(method, JSON.readTree(request.getBodyAsString()));
            } catch (Exception e) {
                errors.merge("unreadable group body: " + e, 1, Integer::sum);
            }
        }

        private void applyGroupWrite(String method, JsonNode body) {
            int memberCount = 0;
            synchronized (members) {
                if (method.equals("PUT")) {
                    groupPut.incrementAndGet();
                    members.clear();
                    body.path("members").forEach(m -> members.add(m.path("value").asText()));
                } else {
                    groupPatch.incrementAndGet();
                    for (JsonNode op : body.path("Operations")) {
                        String kind = op.path("op").asText().toLowerCase();
                        String path = op.path("path").asText();
                        if (path.equals("members")) {
                            if (!kind.equals("add")) {
                                members.clear();
                            }
                            op.path("value").forEach(m -> members.add(m.path("value").asText()));
                            memberCount += op.path("value").size();
                        } else if (path.startsWith("members[value eq \"") && kind.equals("remove")) {
                            members.remove(path.substring(18, path.length() - 2));
                            memberCount++;
                        } else if (path.startsWith("members")) {
                            errors.merge("unknown group op " + kind + " " + path, 1, Integer::sum);
                        }
                    }
                    opsSum.addAndGet(memberCount);
                    int count = memberCount;
                    opsMax.accumulateAndGet(count, Math::max);
                }
                lastGroupWrite.set(System.nanoTime());
            }
        }
    }
}
