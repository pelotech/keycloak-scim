package sh.libre.scim.wire;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import de.captaingoldfish.scim.sdk.common.request.BulkRequest;
import de.captaingoldfish.scim.sdk.common.request.PatchOpRequest;
import de.captaingoldfish.scim.sdk.common.resources.base.ScimObjectNode;
import de.captaingoldfish.scim.sdk.common.response.ErrorResponse;
import de.captaingoldfish.scim.sdk.common.response.ListResponse;
import de.captaingoldfish.scim.sdk.common.utils.JsonHelper;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.OptionalLong;
import java.util.function.Function;

/**
 * Builds SCIM requests and parses SCIM responses. Pure functions: no I/O,
 * no state. A {@link WireTransport} sends the requests.
 *
 * <p>{@code endpoint} is the resource endpoint without slashes, for example
 * {@code Users}. Ids go into the path as they are, as the SCIM SDK sends
 * them.
 */
public final class ScimWire {

    private ScimWire() {}

    public static WireRequest create(String endpoint, ScimObjectNode resource) {
        return new WireRequest(WireOp.CREATE, "/" + endpoint, resource.toString());
    }

    public static WireRequest replace(String endpoint, String id, ScimObjectNode resource) {
        return new WireRequest(WireOp.REPLACE, "/" + endpoint + "/" + id, resource.toString());
    }

    public static WireRequest patch(String endpoint, String id, PatchOpRequest patch) {
        return new WireRequest(WireOp.PATCH, "/" + endpoint + "/" + id, patch.toString());
    }

    public static WireRequest delete(String endpoint, String id) {
        return new WireRequest(WireOp.DELETE, "/" + endpoint + "/" + id, null);
    }

    public static WireRequest get(String endpoint, String id) {
        return new WireRequest(WireOp.GET, "/" + endpoint + "/" + id, null);
    }

    /** One page of a list. {@code startIndex} starts at 1, as in RFC 7644. */
    public static WireRequest list(String endpoint, long startIndex, int count) {
        return list(endpoint, startIndex, count, false);
    }

    /**
     * One page of a list. With {@code sorted}, the pages come in the order of
     * {@code id} (RFC 7644, section 3.4.2.3), so each page continues where the
     * last one stopped. Without a sort, RFC 7644 does not promise one order.
     */
    public static WireRequest list(String endpoint, long startIndex, int count, boolean sorted) {
        return new WireRequest(WireOp.LIST, "/" + endpoint + "?startIndex=" + startIndex + "&count=" + count
            + (sorted ? "&sortBy=id&sortOrder=ascending" : ""), null);
    }

    /**
     * A search for the resources whose {@code attribute} equals {@code value}
     * (RFC 7644, section 3.4.2.2). The value is a JSON string, so quotes and
     * backslashes are escaped. At most {@code count} resources come back.
     */
    public static WireRequest find(String endpoint, String attribute, String value, int count) {
        String filter = attribute + " eq " + new TextNode(value);
        // URLEncoder writes a space as "+"; a query string needs "%20" to be safe on every server.
        String encoded = URLEncoder.encode(filter, StandardCharsets.UTF_8).replace("+", "%20");
        return new WireRequest(WireOp.LIST, "/" + endpoint + "?filter=" + encoded + "&count=" + count, null);
    }

    /** The server's /ServiceProviderConfig document (RFC 7644, section 4). */
    public static WireRequest serviceProviderConfig() {
        return new WireRequest(WireOp.GET, "/ServiceProviderConfig", null);
    }

    public static WireRequest bulk(BulkRequest bulk) {
        return new WireRequest(WireOp.BULK, "/Bulk", bulk.toString());
    }

    /** Parses a response to {@code request} into a resource of {@code type}. */
    public static <T extends ObjectNode> WireResult<T> parse(WireRequest request, WireResponse response,
            Class<T> type) {
        return parse(request, response, body -> JsonHelper.readJsonDocument(body, type));
    }

    /** Parses a response to a {@link #list} request. The listed resources have {@code type}. */
    public static <T extends ScimObjectNode> WireResult<ListResponse<T>> parseList(WireRequest request,
            WireResponse response, Class<T> type) {
        return parse(request, response, body -> {
            var page = new ListResponse<>(type);
            page.setAll(JsonHelper.readJsonDocument(body, ObjectNode.class));
            return page;
        });
    }

    /**
     * The start index of the page after {@code page}, or empty when
     * {@code page} is the last one. Counts the resources the page holds,
     * because some servers report a wrong {@code itemsPerPage}.
     *
     * @param startIndex the start index that the request for {@code page} used
     */
    public static OptionalLong nextStartIndex(long startIndex, ListResponse<?> page) {
        int size = page.getListedResources().size();
        long next = startIndex + size;
        return size == 0 || next > page.getTotalResults() ? OptionalLong.empty() : OptionalLong.of(next);
    }

    private static <T> WireResult<T> parse(WireRequest request, WireResponse response, Function<String, T> reader) {
        int status = response.status();
        String body = response.body() == null || response.body().isBlank() ? null : response.body();
        if (!request.op().expects(status)) {
            return new WireResult.Rejected<>(status, errorOf(body), body, response.retryAfter());
        }
        if (body == null) {
            return new WireResult.Ok<>(status, null);
        }
        if (!JsonHelper.isValidJson(body)) {
            return new WireResult.Invalid<>(status, "the body is not JSON", body);
        }
        try {
            return new WireResult.Ok<>(status, reader.apply(body));
        } catch (RuntimeException e) {
            return new WireResult.Invalid<>(status, "the body does not parse: " + e.getMessage(), body);
        }
    }

    private static ErrorResponse errorOf(String body) {
        if (body == null || !JsonHelper.isValidJson(body)) {
            return null;
        }
        try {
            return JsonHelper.readJsonDocument(body, ErrorResponse.class);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
