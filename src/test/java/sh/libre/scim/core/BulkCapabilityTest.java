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
class BulkCapabilityTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private final AtomicInteger fetches = new AtomicInteger();
    private Instant now = Instant.parse("2026-12-24T00:00:00Z");

    @BeforeEach
    void setUp() {
        BulkCapability.resetForTests();
        BulkCapability.setClockForTests(new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return now; }
        });
    }

    @AfterEach
    void tearDown() {
        BulkCapability.resetForTests();
    }

    private Supplier<BulkCapability> fetch(BulkCapability result) {
        return () -> {
            fetches.incrementAndGet();
            return result;
        };
    }

    @Test
    void aSecondLookupUsesTheCache() {
        var bulk = new BulkCapability(true, 50);
        assertThat(BulkCapability.of("c1", "https://a", fetch(bulk))).isEqualTo(bulk);
        assertThat(BulkCapability.of("c1", "https://a", fetch(bulk))).isEqualTo(bulk);
        assertThat(fetches).hasValue(1);
    }

    @Test
    void anEntryEndsAfterTheTtl() {
        BulkCapability.of("c1", "https://a", fetch(BulkCapability.NONE));
        now = now.plus(BulkCapability.TTL).minusSeconds(1);
        BulkCapability.of("c1", "https://a", fetch(BulkCapability.NONE));
        assertThat(fetches).hasValue(1);
        now = now.plusSeconds(1);
        BulkCapability.of("c1", "https://a", fetch(BulkCapability.NONE));
        assertThat(fetches).hasValue(2);
    }

    @Test
    void aNewBaseUrlOrComponentReadsTheDocumentAgain() {
        BulkCapability.of("c1", "https://a", fetch(BulkCapability.NONE));
        assertThat(BulkCapability.of("c1", "https://b", fetch(BulkCapability.UNKNOWN)))
            .isEqualTo(BulkCapability.UNKNOWN);
        BulkCapability.of("c2", "https://b", fetch(BulkCapability.UNKNOWN));
        assertThat(fetches).hasValue(3);
    }

    @Test
    void aFailedFetchIsCachedSoItCostsOneRequestPerPeriod() {
        BulkCapability.of("c1", "https://a", fetch(BulkCapability.UNKNOWN));
        assertThat(BulkCapability.of("c1", "https://a", fetch(BulkCapability.UNKNOWN)))
            .isEqualTo(BulkCapability.UNKNOWN);
        assertThat(fetches).hasValue(1);
    }

    @Test
    void markNoneOverridesTheCachedEntry() {
        BulkCapability.of("c1", "https://a", fetch(BulkCapability.UNKNOWN));
        BulkCapability.markNone("c1", "https://a");
        assertThat(BulkCapability.of("c1", "https://a", fetch(BulkCapability.UNKNOWN)).tryBulk()).isFalse();
        assertThat(fetches).hasValue(1);
    }

    @Test
    void theCacheStaysBounded() {
        for (int i = 0; i <= BulkCapability.MAX_ENTRIES; i++) {
            BulkCapability.markNone("c" + i, "https://a");
        }
        // The map was cleared when it was full, so an early entry is read again.
        BulkCapability.of("c0", "https://a", fetch(BulkCapability.UNKNOWN));
        assertThat(fetches).hasValue(1);
    }

    @Test
    void theDocumentGivesSupportAndMaxOperations() throws Exception {
        assertThat(BulkCapability.parse(JSON.readTree("{\"bulk\":{\"supported\":true,\"maxOperations\":7}}")))
            .isEqualTo(new BulkCapability(true, 7));
        assertThat(BulkCapability.parse(JSON.readTree("{\"bulk\":{\"supported\":false,\"maxOperations\":7}}")))
            .isEqualTo(BulkCapability.NONE);
        assertThat(BulkCapability.parse(JSON.readTree("{\"bulk\":{\"maxOperations\":7}}")))
            .as("no supported flag").isEqualTo(BulkCapability.UNKNOWN);
        assertThat(BulkCapability.parse(JSON.readTree("{\"patch\":{\"supported\":true}}")))
            .as("no bulk part").isEqualTo(BulkCapability.UNKNOWN);
        assertThat(BulkCapability.parse(JSON.readTree("{\"bulk\":{\"supported\":true,\"maxOperations\":-1}}")))
            .isEqualTo(new BulkCapability(true, 0));
    }

    @Test
    void maxOperationsCapsTheBatchSize() {
        assertThat(new BulkCapability(true, 5).batchSize(20)).isEqualTo(5);
        assertThat(new BulkCapability(true, 50).batchSize(20)).isEqualTo(20);
        assertThat(BulkCapability.UNKNOWN.batchSize(20)).isEqualTo(20);
    }

    @Test
    void onlyNotFoundMethodNotAllowedAndNotImplementedMeanNoBulk() {
        assertThat(BulkCapability.meansNoBulk(404)).isTrue();
        assertThat(BulkCapability.meansNoBulk(405)).isTrue();
        assertThat(BulkCapability.meansNoBulk(501)).isTrue();
        assertThat(BulkCapability.meansNoBulk(413)).isFalse();
        assertThat(BulkCapability.meansNoBulk(400)).isFalse();
    }
}
