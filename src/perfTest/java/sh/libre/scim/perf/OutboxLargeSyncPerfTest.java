package sh.libre.scim.perf;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.urlMatching;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import dasniko.testcontainers.keycloak.KeycloakContainer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.representations.idm.RealmRepresentation;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import sh.libre.scim.integration.AdminClients;

/**
 * Measures the outbox under a large LDAP sync while the SCIM server fails,
 * on Postgres. The design asks for it: see the Tests section of
 * docs/design/2026-12-31-transactional-outbox-design.md.
 *
 * <p>The test seeds N LDAP users once. Each sync uses a new realm, so each
 * one imports all N users. The runs, in order:
 * <ol>
 *   <li>{@code none}: a realm with LDAP only, no SCIM component. The sync time
 *       of Keycloak alone.</li>
 *   <li>{@code up}: SCIM and LDAP, the server answers. The sync time, then the
 *       time until the outbox is empty.</li>
 *   <li>{@code down}: SCIM and LDAP, the server answers 503 to all requests.
 *       The sync time, the outbox inserts per second, and the table size.
 *       The admin latency is read with an empty outbox and during the
 *       backlog. Then the server answers again. The test measures the time
 *       until the outbox is empty, the admin latency during that time, and
 *       the table size after the drain and after VACUUM.</li>
 *   <li>{@code none} again, to show the drift of the sync time.</li>
 * </ol>
 *
 * <p>Run: {@code ./gradlew performanceTest --tests
 * 'sh.libre.scim.perf.OutboxLargeSyncPerfTest'}. Set the size with
 * {@code -Dperf.userCount=N} (default 10000).
 */
class OutboxLargeSyncPerfTest extends PerfTestBase {

    private static final int N = Integer.getInteger("perf.userCount", 10_000);
    private static final Duration DRAIN_LIMIT = Duration.ofMinutes(30);
    private static final PerfReport report = new PerfReport("OutboxLargeSyncPerfTest");

    private static GenericContainer<?> postgres;
    private static KeycloakContainer node;
    private static Keycloak adminClient;

    @BeforeAll
    static void startNode() {
        postgres = new GenericContainer<>("postgres:16-alpine")
            .withNetwork(network)
            .withNetworkAliases("outbox-db")
            .withEnv("POSTGRES_DB", "keycloak")
            .withEnv("POSTGRES_USER", "keycloak")
            .withEnv("POSTGRES_PASSWORD", "keycloak")
            .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2));
        postgres.start();
        // start-dev, not --optimized: the test image is built for dev-file.
        node = new KeycloakContainer(KEYCLOAK_IMAGE)
            .withNetwork(network)
            .withEnabledMetrics()
            .withEnv("KC_DB", "postgres")
            .withEnv("KC_DB_URL", "jdbc:postgresql://outbox-db:5432/keycloak")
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

    @Test
    void largeSyncWithTheServerDown() throws Exception {
        List<String> seeded = seedLdapUsers("ob", N);
        try {
            long none1 = syncNoPlugin("none-first");
            runUp();
            runDown();
            long none2 = syncNoPlugin("none-last");
            System.out.println("[outbox] none: first " + none1 + " ms, last " + none2 + " ms");
        } finally {
            cleanupLdapEntries(seeded.stream().map(PerfTestBase::ldapUserDn).toList());
            report.write();
        }
    }

    private long syncNoPlugin(String label) {
        RealmResource realm = newRealm();
        String ldapId = addLdap(realm);
        long ms = timeSync(realm, ldapId);
        var notes = new LinkedHashMap<String, String>();
        notes.put("syncMs", String.valueOf(ms));
        report.record(new PerfReport.Sample("outboxLargeSync", label, Duration.ofMillis(ms), N, notes));
        System.out.println("[outbox] " + label + ": " + notes);
        return ms;
    }

    private void runUp() {
        stubServerUp();
        RealmResource realm = newRealm();
        addScimStorageProvider(realm, cfg -> {});
        String componentId = scimComponent(realm).getId();
        String ldapId = addLdap(realm);
        attachScimMapper(realm, ldapId);
        long start = System.nanoTime();
        long syncMs = timeSync(realm, ldapId);
        long rowsAfterSync = rows(componentId, "");
        awaitEmpty(componentId);
        long emptyMs = (System.nanoTime() - start) / 1_000_000;
        var notes = new LinkedHashMap<String, String>();
        notes.put("syncMs", String.valueOf(syncMs));
        notes.put("rowsAfterSync", String.valueOf(rowsAfterSync));
        notes.put("emptyAfterSyncStartMs", String.valueOf(emptyMs));
        notes.put("userPosts", String.valueOf(userPosts()));
        report.record(new PerfReport.Sample("outboxLargeSync", "up", Duration.ofMillis(emptyMs), N, notes));
        System.out.println("[outbox] up: " + notes);
    }

    private void runDown() throws Exception {
        stubServerUp();
        RealmResource realm = newRealm();
        addScimStorageProvider(realm, cfg -> {});
        enableScimEventListener(realm);
        String componentId = scimComponent(realm).getId();
        String probeId = createAdminUser(realm, "outbox-probe", "outbox-probe@test.local");
        String ldapId = addLdap(realm);
        attachScimMapper(realm, ldapId);
        awaitEmpty(componentId);
        var notes = new LinkedHashMap<String, String>();
        notes.put("adminIdle", latency(probeUpdates(realm, probeId, 40)));

        // The server stops: each request fails with 503.
        wireMock.resetAll();
        wireMock.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(503)));
        long outageStart = System.nanoTime();
        var heapMax = new AtomicLong();
        var counts = new CopyOnWriteArrayList<Long>();
        var sampler = Executors.newSingleThreadScheduledExecutor();
        sampler.scheduleAtFixedRate(() -> {
            heapMax.accumulateAndGet(heapUsed(node), Math::max);
            try {
                counts.add(rows(componentId, ""));
            } catch (RuntimeException e) {
                // A missed sample; the next one counts.
            }
        }, 0, 1, TimeUnit.SECONDS);
        var memory = new ContainerMemorySampler(node);
        memory.start();

        long syncMs = timeSync(realm, ldapId);
        long rowsAfterSync = rows(componentId, "");
        notes.put("syncMs", String.valueOf(syncMs));
        notes.put("rowsAfterSync", String.valueOf(rowsAfterSync));
        notes.put("insertsPerSecondMean", String.valueOf(rowsAfterSync * 1000 / Math.max(1, syncMs)));
        notes.put("insertsPerSecondPeak", String.valueOf(peakDelta(counts)));
        notes.put("sizeAfterSync", size());
        notes.put("adminDuringBacklog", latency(probeUpdates(realm, probeId, 40)));
        notes.put("failedRequestsDuringOutage", String.valueOf(wireMock.getServeEventsNow().size()));

        // The server starts. Admin requests go on while the outbox drains.
        notes.put("maxAttemptsAtStart", psql("SELECT max(attempts) FROM scim_outbox WHERE component_id = '"
            + componentId + "'"));
        notes.put("maxWaitAtStartMs", psql("SELECT max(next_at) - (extract(epoch FROM now()) * 1000)::bigint"
            + " FROM scim_outbox WHERE component_id = '" + componentId + "'"));
        notes.put("outageMs", String.valueOf((System.nanoTime() - outageStart) / 1_000_000));
        wireMock.resetAll();
        stubServerUp();
        long start = System.nanoTime();
        var drainLatencies = new ArrayList<Long>();
        var stop = new AtomicBoolean();
        var probe = Executors.newSingleThreadExecutor();
        var probeDone = probe.submit(() -> {
            while (!stop.get()) {
                drainLatencies.addAll(probeUpdates(realm, probeId, 1));
                sleepMillis(250);
            }
        });
        awaitEmpty(componentId);
        long drainMs = (System.nanoTime() - start) / 1_000_000;
        stop.set(true);
        probeDone.get();
        probe.shutdown();
        sampler.shutdownNow();
        memory.stop();
        notes.put("drainMs", String.valueOf(drainMs));
        notes.put("drainRowsPerSecond", String.valueOf(rowsAfterSync * 1000 / Math.max(1, drainMs)));
        notes.put("adminDuringDrain", latency(drainLatencies));
        notes.put("failedRows", String.valueOf(rows(componentId, " AND state = 'failed'")));
        notes.put("userPostsAfterStart", String.valueOf(userPosts()));
        notes.put("heapUsedMaxMiB", String.valueOf(heapMax.get() >> 20));
        notes.put("heapUsedAfterMiB", String.valueOf(heapUsed(node) >> 20));
        notes.put("containerPeakMiB", String.valueOf(memory.maxMiB()));
        notes.put("outboxWarnLines", String.valueOf(node.getLogs().lines()
            .filter(l -> l.contains(" WARN ") && l.contains("SCIM outbox:")).count()));
        notes.put("sizeAfterDrain", size());
        psql("VACUUM scim_outbox");
        notes.put("sizeAfterVacuum", size());
        report.record(new PerfReport.Sample("outboxLargeSync", "down", Duration.ofMillis(syncMs + drainMs), N, notes));
        System.out.println("[outbox] down: " + notes);
        assertEquals(0, rows(componentId, ""), "the outbox is empty after the drain");
    }

    private RealmResource newRealm() {
        String name = "ob-" + UUID.randomUUID().toString().substring(0, 8);
        var rep = new RealmRepresentation();
        rep.setRealm(name);
        rep.setEnabled(true);
        adminClient.realms().create(rep);
        return adminClient.realm(name);
    }

    private String addLdap(RealmResource realm) {
        String ldapId = addLdapFederation(realm);
        addLdapAttributeMapper(realm, ldapId, "email", "email", "mail");
        addLdapAttributeMapper(realm, ldapId, "firstName", "firstName", "givenName");
        addLdapAttributeMapper(realm, ldapId, "lastName", "lastName", "sn");
        return ldapId;
    }

    private long timeSync(RealmResource realm, String ldapId) {
        long start = System.nanoTime();
        triggerFullSync(realm, ldapId);
        return (System.nanoTime() - start) / 1_000_000;
    }

    /** Updates the probe user {@code count} times. Each update adds an outbox row. Gives the latencies in ns. */
    private static List<Long> probeUpdates(RealmResource realm, String userId, int count) {
        var result = new ArrayList<Long>();
        var user = realm.users().get(userId);
        for (int i = 0; i < count; i++) {
            var rep = user.toRepresentation();
            rep.setFirstName("probe" + System.nanoTime());
            long t = System.nanoTime();
            user.update(rep);
            result.add(System.nanoTime() - t);
        }
        return result;
    }

    private static String latency(List<Long> ns) {
        if (ns.isEmpty()) {
            return "none";
        }
        long[] sorted = ns.stream().mapToLong(Long::longValue).sorted().toArray();
        return "n=" + sorted.length + " p50=" + sorted[sorted.length / 2] / 1_000_000 + "ms p95="
            + sorted[Math.min(sorted.length - 1, sorted.length * 95 / 100)] / 1_000_000 + "ms max="
            + sorted[sorted.length - 1] / 1_000_000 + "ms mean=" + Arrays.stream(sorted).sum() / sorted.length / 1_000_000
            + "ms";
    }

    private static long peakDelta(List<Long> counts) {
        long peak = 0;
        for (int i = 1; i < counts.size(); i++) {
            peak = Math.max(peak, counts.get(i) - counts.get(i - 1));
        }
        return peak;
    }

    private static void awaitEmpty(String componentId) {
        await().atMost(DRAIN_LIMIT).pollInterval(500, TimeUnit.MILLISECONDS)
            .until(() -> rows(componentId, " AND state = 'ready'") == 0);
    }

    private static long rows(String componentId, String where) {
        String out = psql("SELECT count(*) FROM scim_outbox WHERE component_id = '" + componentId + "'" + where);
        return out.isEmpty() ? -1 : Long.parseLong(out);
    }

    /** The total, heap, and index size of the table, with its row and dead row counts. */
    private static String size() {
        psql("ANALYZE scim_outbox");
        return psql("SELECT 'total=' || pg_size_pretty(pg_total_relation_size('scim_outbox'))"
            + " || ' table=' || pg_size_pretty(pg_relation_size('scim_outbox'))"
            + " || ' indexes=' || pg_size_pretty(pg_indexes_size('scim_outbox'))"
            + " || ' live=' || n_live_tup || ' dead=' || n_dead_tup"
            + " FROM pg_stat_user_tables WHERE relname = 'scim_outbox'");
    }

    private static String psql(String sql) {
        try {
            var result = postgres.execInContainer("psql", "-U", "keycloak", "-d", "keycloak", "-tAc", sql);
            if (result.getExitCode() != 0) {
                throw new IllegalStateException("psql failed: " + result.getStderr());
            }
            return result.getStdout().trim();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static int userPosts() {
        return (int) wireMock.getServeEventsNow().stream()
            .filter(e -> e.getRequest().getUrl().equals("/Users") && e.getRequest().getMethod().getName().equals("POST"))
            .count();
    }

    private static void sleepMillis(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** A SCIM server that accepts user creates and replaces. A user's remote id is its userName. */
    private static void stubServerUp() {
        wireMock.stubFor(post(urlPathEqualTo("/Users")).willReturn(aResponse().withStatus(201)
            .withHeader("Content-Type", "application/scim+json")
            .withTransformers("response-template")
            .withBody("""
                {"id": "{{jsonPath request.body '$.userName'}}",
                 "userName": "{{jsonPath request.body '$.userName'}}",
                 "active": true, "schemas": ["urn:ietf:params:scim:schemas:core:2.0:User"]}""")));
        wireMock.stubFor(put(urlMatching("/Users/.*")).willReturn(aResponse().withStatus(200)
            .withHeader("Content-Type", "application/scim+json")
            .withTransformers("response-template")
            .withBody("""
                {"id": "{{jsonPath request.body '$.userName'}}",
                 "userName": "{{jsonPath request.body '$.userName'}}",
                 "active": true, "schemas": ["urn:ietf:params:scim:schemas:core:2.0:User"]}""")));
    }
}
