package sh.libre.scim.wire;

/**
 * A SCIM response as the transport read it.
 *
 * @param body the body, or null when the response had none
 */
public record WireResponse(int status, String body) {}
