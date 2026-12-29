package sh.libre.scim.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The node-wide cache of what a SCIM server says about /Bulk. */
class ServerCapabilitiesTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private final AtomicInteger fetches = new AtomicInteger();
    private Instant now = Instant.parse("2026-12-24T00:00:00Z");

    @BeforeEach
    void setUp() {
        ServerCapabilities.resetForTests();
        ServerCapabilities.setClockForTests(new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return now; }
        });
    }

    @AfterEach
    void tearDown() {
        ServerCapabilities.resetForTests();
    }

    private Supplier<ServerCapabilities> fetch(ServerCapabilities result) {
        return () -> {
            fetches.incrementAndGet();
            return result;
        };
    }

    @Test
    void aSecondLookupUsesTheCache() {
        var bulk = new ServerCapabilities(true, 50);
        assertThat(ServerCapabilities.of("c1", "https://a", fetch(bulk))).isEqualTo(bulk);
        assertThat(ServerCapabilities.of("c1", "https://a", fetch(bulk))).isEqualTo(bulk);
        assertThat(fetches).hasValue(1);
    }

    @Test
    void anEntryEndsAfterTheTtl() {
        ServerCapabilities.of("c1", "https://a", fetch(ServerCapabilities.NONE));
        now = now.plus(ServerCapabilities.TTL).minusSeconds(1);
        ServerCapabilities.of("c1", "https://a", fetch(ServerCapabilities.NONE));
        assertThat(fetches).hasValue(1);
        now = now.plusSeconds(1);
        ServerCapabilities.of("c1", "https://a", fetch(ServerCapabilities.NONE));
        assertThat(fetches).hasValue(2);
    }

    @Test
    void aNewBaseUrlOrComponentReadsTheDocumentAgain() {
        ServerCapabilities.of("c1", "https://a", fetch(ServerCapabilities.NONE));
        assertThat(ServerCapabilities.of("c1", "https://b", fetch(ServerCapabilities.UNKNOWN)))
            .isEqualTo(ServerCapabilities.UNKNOWN);
        ServerCapabilities.of("c2", "https://b", fetch(ServerCapabilities.UNKNOWN));
        assertThat(fetches).hasValue(3);
    }

    @Test
    void aFailedFetchIsCachedSoItCostsOneRequestPerPeriod() {
        ServerCapabilities.of("c1", "https://a", fetch(ServerCapabilities.UNKNOWN));
        assertThat(ServerCapabilities.of("c1", "https://a", fetch(ServerCapabilities.UNKNOWN)))
            .isEqualTo(ServerCapabilities.UNKNOWN);
        assertThat(fetches).hasValue(1);
    }

    @Test
    void markNoneOverridesTheCachedEntry() {
        ServerCapabilities.of("c1", "https://a", fetch(ServerCapabilities.UNKNOWN));
        ServerCapabilities.markNone("c1", "https://a");
        assertThat(ServerCapabilities.of("c1", "https://a", fetch(ServerCapabilities.UNKNOWN)).tryBulk()).isFalse();
        assertThat(fetches).hasValue(1);
    }

    @Test
    void theCacheStaysBounded() {
        for (int i = 0; i <= ServerCapabilities.MAX_ENTRIES; i++) {
            ServerCapabilities.markNone("c" + i, "https://a");
        }
        // The map was cleared when it was full, so an early entry is read again.
        ServerCapabilities.of("c0", "https://a", fetch(ServerCapabilities.UNKNOWN));
        assertThat(fetches).hasValue(1);
    }

    @Test
    void theDocumentGivesSupportAndMaxOperations() throws Exception {
        assertThat(ServerCapabilities.parse(JSON.readTree("{\"bulk\":{\"supported\":true,\"maxOperations\":7}}")))
            .isEqualTo(new ServerCapabilities(true, 7));
        assertThat(ServerCapabilities.parse(JSON.readTree("{\"bulk\":{\"supported\":false,\"maxOperations\":7}}")))
            .isEqualTo(ServerCapabilities.NONE);
        assertThat(ServerCapabilities.parse(JSON.readTree("{\"bulk\":{\"maxOperations\":7}}")))
            .as("no supported flag").isEqualTo(ServerCapabilities.UNKNOWN);
        assertThat(ServerCapabilities.parse(JSON.readTree("{\"patch\":{\"supported\":true}}")))
            .as("no bulk part").extracting(ServerCapabilities::tryBulk, ServerCapabilities::maxOperations)
            .containsExactly(true, 0);
        assertThat(ServerCapabilities.parse(JSON.readTree("{\"bulk\":{\"supported\":true,\"maxOperations\":-1}}")))
            .isEqualTo(new ServerCapabilities(true, 0));
    }

    @Test
    void theDocumentGivesTheOtherFields() throws Exception {
        var document = JSON.readTree("""
            {"bulk":{"supported":true,"maxOperations":7,"maxPayloadSize":1048576},
             "patch":{"supported":false},"filter":{"supported":true,"maxResults":1},
             "etag":{"supported":true},"sort":{"supported":true}}""");

        assertThat(ServerCapabilities.parse(document))
            .isEqualTo(new ServerCapabilities(true, 7, 1048576, false, true, 1, true, true));
        var caps = ServerCapabilities.parse(document);
        assertThat(caps.allowsPatch()).isFalse();
        assertThat(caps.allowsFilter()).isTrue();
        assertThat(caps.findCount(2)).isEqualTo(1);
        assertThat(caps.sorts()).isTrue();
        assertThat(ServerCapabilities.UNKNOWN.sorts()).as("sort only when the server says so").isFalse();
        assertThat(ServerCapabilities.UNKNOWN.allowsPatch()).isTrue();
        assertThat(ServerCapabilities.UNKNOWN.findCount(2)).isEqualTo(2);
    }

    @Test
    void anIgnoredFieldCountsAsAbsent() throws Exception {
        var document = JSON.readTree("""
            {"bulk":{"supported":false},"patch":{"supported":false},"filter":{"supported":false,"maxResults":1}}""");

        var caps = ServerCapabilities.parse(document, java.util.Set.of("bulk.supported", "patch.supported",
            "filter.maxResults"));

        assertThat(caps.tryBulk()).isTrue();
        assertThat(caps.allowsPatch()).isTrue();
        assertThat(caps.allowsFilter()).as("not ignored").isFalse();
        assertThat(caps.findCount(2)).isEqualTo(2);
    }

    @Test
    void aNoBulkMarkKeepsTheOtherFields() {
        ServerCapabilities.of("c1", "https://a", fetch(new ServerCapabilities(true, 5, 0, false, null, 0, null, null)));

        ServerCapabilities.markNone("c1", "https://a");

        var caps = ServerCapabilities.of("c1", "https://a", fetch(ServerCapabilities.UNKNOWN));
        assertThat(caps.tryBulk()).isFalse();
        assertThat(caps.allowsPatch()).isFalse();
    }

    @Test
    void maxPayloadSizeSplitsTheOperations() {
        int item = 1000;
        int each = item + ServerCapabilities.OPERATION_OVERHEAD_BYTES;
        // Room for two operations, not three.
        var caps = new ServerCapabilities(true, 0, ServerCapabilities.BULK_OVERHEAD_BYTES + 2 * each + 10,
            null, null, 0, null, null);

        var parts = caps.payloadParts(java.util.List.of(1, 2, 3, 4, 5), i -> item);

        assertThat(parts).containsExactly(java.util.List.of(1, 2), java.util.List.of(3, 4), java.util.List.of(5));
        assertThat(ServerCapabilities.UNKNOWN.payloadParts(java.util.List.of(1, 2, 3), i -> item)).hasSize(1);
        assertThat(caps.payloadParts(java.util.List.of(1, 2), i -> 1_000_000))
            .as("an operation that is too large alone goes alone").hasSize(2);
    }

    @Test
    void maxOperationsCapsTheBatchSize() {
        assertThat(new ServerCapabilities(true, 5).batchSize(20)).isEqualTo(5);
        assertThat(new ServerCapabilities(true, 50).batchSize(20)).isEqualTo(20);
        assertThat(ServerCapabilities.UNKNOWN.batchSize(20)).isEqualTo(20);
    }

    @Test
    void onlyNotFoundMethodNotAllowedAndNotImplementedMeanNoBulk() {
        assertThat(ServerCapabilities.meansNoBulk(404)).isTrue();
        assertThat(ServerCapabilities.meansNoBulk(405)).isTrue();
        assertThat(ServerCapabilities.meansNoBulk(501)).isTrue();
        assertThat(ServerCapabilities.meansNoBulk(413)).isFalse();
        assertThat(ServerCapabilities.meansNoBulk(400)).isFalse();
    }
}
