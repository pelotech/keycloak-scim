package sh.libre.scim.wire;

/**
 * A SCIM request, without the base URL and the headers. The transport adds
 * both.
 *
 * @param path the path after the base URL, starting with {@code /}
 * @param body the JSON body, or null
 */
public record WireRequest(WireOp op, String path, String body) {}
