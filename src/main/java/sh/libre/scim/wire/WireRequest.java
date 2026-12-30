package sh.libre.scim.wire;

/**
 * A SCIM request, without the base URL and the headers. The transport adds
 * both.
 *
 * @param path the path after the base URL, starting with {@code /}
 * @param body the JSON body, or null
 * @param ifMatch the value of an {@code If-Match} header, or null for none
 */
public record WireRequest(WireOp op, String path, String body, String ifMatch) {

    public WireRequest(WireOp op, String path, String body) {
        this(op, path, body, null);
    }

    /** This request with an {@code If-Match} header, or this request when {@code version} is null. */
    public WireRequest ifMatch(String version) {
        return version == null ? this : new WireRequest(op, path, body, version);
    }
}
