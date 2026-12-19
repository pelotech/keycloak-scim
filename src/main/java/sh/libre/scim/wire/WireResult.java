package sh.libre.scim.wire;

import de.captaingoldfish.scim.sdk.common.response.ErrorResponse;

/** The result of one SCIM request. */
public sealed interface WireResult<T> {

    int status();

    /** The status is the expected one, and the body is empty or parses. */
    record Ok<T>(int status, T resource) implements WireResult<T> {}

    /**
     * The status is not the expected one.
     *
     * @param error the SCIM error body, or null if the body is not one
     * @param body the raw body, for logs
     */
    record Rejected<T>(int status, ErrorResponse error, String body) implements WireResult<T> {}

    /** The status is the expected one, but the body is not JSON. */
    record Invalid<T>(int status, String reason, String body) implements WireResult<T> {}
}
