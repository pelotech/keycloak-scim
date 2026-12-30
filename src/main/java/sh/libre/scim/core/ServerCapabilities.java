package sh.libre.scim.core;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * What a SCIM server says in its /ServiceProviderConfig (RFC 7643, section
 * 5). The plugin reads the document once per component per node, and keeps
 * the result for {@link #TTL}. A change of the base URL reads it again.
 *
 * <p>A null flag or a 0 limit means that the document does not say, or that
 * the node option {@code service-provider-config-ignore} names the field.
 * Then the component settings decide, as without the document.
 *
 * @param tryBulk false when the server says it has no /Bulk
 * @param maxOperations {@code bulk.maxOperations}, or 0
 * @param maxPayloadSize {@code bulk.maxPayloadSize} in bytes, or 0
 * @param patch {@code patch.supported}, or null
 * @param filter {@code filter.supported}, or null
 * @param filterMaxResults {@code filter.maxResults}, or 0
 * @param etag {@code etag.supported}, or null
 * @param sort {@code sort.supported}, or null
 */
record ServerCapabilities(boolean tryBulk, int maxOperations, int maxPayloadSize,
        Boolean patch, Boolean filter, int filterMaxResults, Boolean etag, Boolean sort) {

    /** No document, or nothing in it: the component settings decide, and the plugin tries /Bulk. */
    static final ServerCapabilities UNKNOWN = new ServerCapabilities(true, 0);
    /** The server says it has no /Bulk, and nothing else. */
    static final ServerCapabilities NONE = new ServerCapabilities(false, 0);

    /** Only the /Bulk part is known. */
    ServerCapabilities(boolean tryBulk, int maxOperations) {
        this(tryBulk, maxOperations, 0, null, null, 0, null, null);
    }

    static final Duration TTL = Duration.ofHours(1);
    /** Each component has one entry. This only bounds the map if components come and go. */
    static final int MAX_ENTRIES = 1024;

    private record Entry(String baseUrl, ServerCapabilities capability, Instant expires) {}

    private static final ConcurrentHashMap<String, Entry> CACHE = new ConcurrentHashMap<>();
    private static volatile Clock clock = Clock.systemUTC();

    /**
     * The cached capability of the component, or the result of {@code fetch}.
     * The cache keeps a failed fetch ({@link #UNKNOWN}) too, so a failure
     * costs one request and one log line per {@link #TTL}.
     */
    static ServerCapabilities of(String componentId, String baseUrl, Supplier<ServerCapabilities> fetch) {
        Entry entry = CACHE.get(componentId);
        if (entry != null && entry.baseUrl().equals(baseUrl) && clock.instant().isBefore(entry.expires())) {
            return entry.capability();
        }
        ServerCapabilities fetched = fetch.get();
        put(componentId, baseUrl, fetched);
        return fetched;
    }

    /**
     * The fields that this node read from the component's
     * {@code /ServiceProviderConfig}, by their document names, or null if
     * the node has no fresh entry. Sends no request. A field that the
     * document did not give is left out.
     */
    static Map<String, Object> cachedFields(String componentId) {
        Entry entry = CACHE.get(componentId);
        if (entry == null || !clock.instant().isBefore(entry.expires())) {
            return null;
        }
        var fields = entry.capability().fields();
        fields.put("expiresAt", entry.expires().toString());
        return fields;
    }

    /**
     * The fields by their document names. A field that the document did not
     * give is left out.
     */
    Map<String, Object> fields() {
        var c = this;
        var fields = new LinkedHashMap<String, Object>();
        // tryBulk is true unless the document says bulk.supported=false or /Bulk answered 404, 405 or 501.
        fields.put("bulk.tried", c.tryBulk());
        putIfGiven(fields, "bulk.maxOperations", c.maxOperations() > 0 ? c.maxOperations() : null);
        putIfGiven(fields, "bulk.maxPayloadSize", c.maxPayloadSize() > 0 ? c.maxPayloadSize() : null);
        putIfGiven(fields, "patch.supported", c.patch());
        putIfGiven(fields, "filter.supported", c.filter());
        putIfGiven(fields, "filter.maxResults", c.filterMaxResults() > 0 ? c.filterMaxResults() : null);
        putIfGiven(fields, "etag.supported", c.etag());
        putIfGiven(fields, "sort.supported", c.sort());
        return fields;
    }

    // Keycloak's JSON writer leaves out null properties; do the same in the map.
    private static void putIfGiven(Map<String, Object> fields, String name, Object value) {
        if (value != null) {
            fields.put(name, value);
        }
    }

    /** Remembers that /Bulk of this component got 404, 405 or 501, so the next batches skip it. */
    static void markNone(String componentId, String baseUrl) {
        Entry entry = CACHE.get(componentId);
        var known = entry != null && entry.baseUrl().equals(baseUrl) ? entry.capability() : UNKNOWN;
        put(componentId, baseUrl, new ServerCapabilities(false, 0, 0,
            known.patch(), known.filter(), known.filterMaxResults(), known.etag(), known.sort()));
    }

    private static void put(String componentId, String baseUrl, ServerCapabilities capability) {
        if (CACHE.size() >= MAX_ENTRIES && !CACHE.containsKey(componentId)) {
            CACHE.clear();
        }
        CACHE.put(componentId, new Entry(baseUrl, capability, clock.instant().plus(TTL)));
    }

    /** True for a status that means the server has no /Bulk endpoint. */
    static boolean meansNoBulk(int status) {
        return status == 404 || status == 405 || status == 501;
    }

    /** Reads a /ServiceProviderConfig document, with no field ignored. */
    static ServerCapabilities parse(JsonNode document) {
        return parse(document, java.util.Set.of());
    }

    /**
     * Reads a /ServiceProviderConfig document (RFC 7643, section 5). A field
     * in {@code ignored} counts as absent.
     */
    static ServerCapabilities parse(JsonNode document, java.util.Set<String> ignored) {
        if (document == null) {
            return UNKNOWN;
        }
        Boolean bulk = flag(document, "bulk", "supported", ignored);
        boolean tryBulk = !Boolean.FALSE.equals(bulk);
        // The limits count only when the server says that it has /Bulk.
        boolean bulkKnown = Boolean.TRUE.equals(bulk);
        return new ServerCapabilities(tryBulk,
            bulkKnown ? limit(document, "bulk", "maxOperations", ignored) : 0,
            bulkKnown ? limit(document, "bulk", "maxPayloadSize", ignored) : 0,
            flag(document, "patch", "supported", ignored),
            flag(document, "filter", "supported", ignored),
            limit(document, "filter", "maxResults", ignored),
            flag(document, "etag", "supported", ignored),
            flag(document, "sort", "supported", ignored));
    }

    private static Boolean flag(JsonNode document, String part, String field, java.util.Set<String> ignored) {
        JsonNode node = document.path(part).path(field);
        return ignored.contains(part + "." + field) || !node.isBoolean() ? null : node.asBoolean();
    }

    private static int limit(JsonNode document, String part, String field, java.util.Set<String> ignored) {
        JsonNode node = document.path(part).path(field);
        return ignored.contains(part + "." + field) || !node.canConvertToInt() ? 0 : Math.max(0, node.asInt());
    }

    /** False only when the server says it has no PATCH. */
    boolean allowsPatch() {
        return !Boolean.FALSE.equals(patch);
    }

    /** False only when the server says it has no filter. */
    /** Only an explicit {@code patch.supported=true}. {@link #allowsPatch} also allows an unknown value. */
    boolean supportsPatch() {
        return Boolean.TRUE.equals(patch);
    }

    /** Only an explicit {@code etag.supported=true}: an If-Match to a server without ETags fails each PUT. */
    boolean supportsEtag() {
        return Boolean.TRUE.equals(etag);
    }

    boolean allowsFilter() {
        return !Boolean.FALSE.equals(filter);
    }

    /** True only when the server says that it sorts. Without that, a list sends no sortBy. */
    boolean sorts() {
        return Boolean.TRUE.equals(sort);
    }

    /** The count of a lookup: {@code wanted}, capped at filter.maxResults when the server gave it. */
    int findCount(int wanted) {
        return filterMaxResults > 0 ? Math.min(wanted, filterMaxResults) : wanted;
    }

    /** Room for the parts of a /Bulk request around its operations: the schema, the keys, the method and the path. */
    static final int BULK_OVERHEAD_BYTES = 512;
    /** Room for the method, the bulkId and the path of one operation. */
    static final int OPERATION_OVERHEAD_BYTES = 256;

    /**
     * Splits {@code items} into runs whose /Bulk request stays under
     * {@code bulk.maxPayloadSize}. {@code bytes} gives the size of the body of
     * one item. An item that is too large alone goes in a run of its own, and
     * the server can refuse it with 413.
     */
    <T> java.util.List<java.util.List<T>> payloadParts(java.util.List<T> items,
            java.util.function.ToIntFunction<T> bytes) {
        if (maxPayloadSize <= 0 || items.size() <= 1) {
            return java.util.List.of(items);
        }
        var parts = new java.util.ArrayList<java.util.List<T>>();
        int from = 0;
        long size = BULK_OVERHEAD_BYTES;
        for (int i = 0; i < items.size(); i++) {
            long item = (long) bytes.applyAsInt(items.get(i)) + OPERATION_OVERHEAD_BYTES;
            if (i > from && size + item > maxPayloadSize) {
                parts.add(items.subList(from, i));
                from = i;
                size = BULK_OVERHEAD_BYTES;
            }
            size += item;
        }
        parts.add(items.subList(from, items.size()));
        return parts;
    }

    /** The UTF-8 size of a body. */
    static int bytes(String body) {
        return body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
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
