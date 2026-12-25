package sh.libre.scim.core;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * What a SCIM server says about /Bulk in its /ServiceProviderConfig. The
 * plugin reads the document once per component per node, and keeps the
 * result for {@link #TTL}. A change of the base URL reads it again.
 */
record BulkCapability(boolean tryBulk, int maxOperations) {

    /** No document, or no bulk part in it: try /Bulk and fall back, as without the document. */
    static final BulkCapability UNKNOWN = new BulkCapability(true, 0);
    /** The server says it has no /Bulk, or a /Bulk request got 404, 405 or 501. */
    static final BulkCapability NONE = new BulkCapability(false, 0);

    static final Duration TTL = Duration.ofHours(1);
    /** Each component has one entry. This only bounds the map if components come and go. */
    static final int MAX_ENTRIES = 1024;

    private record Entry(String baseUrl, BulkCapability capability, Instant expires) {}

    private static final ConcurrentHashMap<String, Entry> CACHE = new ConcurrentHashMap<>();
    private static volatile Clock clock = Clock.systemUTC();

    /**
     * The cached capability of the component, or the result of {@code fetch}.
     * The cache keeps a failed fetch ({@link #UNKNOWN}) too, so a failure
     * costs one request and one log line per {@link #TTL}.
     */
    static BulkCapability of(String componentId, String baseUrl, Supplier<BulkCapability> fetch) {
        Entry entry = CACHE.get(componentId);
        if (entry != null && entry.baseUrl().equals(baseUrl) && clock.instant().isBefore(entry.expires())) {
            return entry.capability();
        }
        BulkCapability fetched = fetch.get();
        put(componentId, baseUrl, fetched);
        return fetched;
    }

    /** Remembers that /Bulk of this component got 404, 405 or 501, so the next batches skip it. */
    static void markNone(String componentId, String baseUrl) {
        put(componentId, baseUrl, NONE);
    }

    private static void put(String componentId, String baseUrl, BulkCapability capability) {
        if (CACHE.size() >= MAX_ENTRIES && !CACHE.containsKey(componentId)) {
            CACHE.clear();
        }
        CACHE.put(componentId, new Entry(baseUrl, capability, clock.instant().plus(TTL)));
    }

    /** True for a status that means the server has no /Bulk endpoint. */
    static boolean meansNoBulk(int status) {
        return status == 404 || status == 405 || status == 501;
    }

    /** Reads the bulk part of a /ServiceProviderConfig document (RFC 7643, section 5). */
    static BulkCapability parse(JsonNode document) {
        JsonNode bulk = document == null ? null : document.get("bulk");
        if (bulk == null || !bulk.isObject() || !bulk.path("supported").isBoolean()) {
            return UNKNOWN;
        }
        if (!bulk.get("supported").asBoolean()) {
            return NONE;
        }
        return new BulkCapability(true, Math.max(0, bulk.path("maxOperations").asInt(0)));
    }

    /** The batch size: {@code configured}, capped at the server's maxOperations when it gave one. */
    int batchSize(int configured) {
        return maxOperations > 0 ? Math.min(configured, maxOperations) : configured;
    }

    static void resetForTests() {
        CACHE.clear();
        clock = Clock.systemUTC();
    }

    static void setClockForTests(Clock c) {
        clock = c;
    }
}
