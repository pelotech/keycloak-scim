package sh.libre.scim.wire;

import de.captaingoldfish.scim.sdk.common.response.ErrorResponse;
import java.time.Duration;

/** The result of one SCIM request. */
public sealed interface WireResult<T> {

    int status();

    /** True for an {@link Ok}. */
    default boolean isOk() {
        return this instanceof Ok;
    }

    /** The resource of an {@link Ok}, or null. */
    default T resource() {
        return null;
    }

    /** The wait that the server asked for in {@code Retry-After}, or null. */
    default Duration retryAfter() {
        return null;
    }

    /** Text for a log or an error: the reason and the body of a failure, or "" for an {@link Ok}. */
    default String detail() {
        return switch (this) {
            case Ok<T> ok -> "";
            case Rejected<T> r -> r.body();
            case Invalid<T> i -> i.reason() + ": " + i.body();
        };
    }

    /** The status is the expected one, and the body is empty or parses. */
    record Ok<T>(int status, T resource) implements WireResult<T> {}

    /**
     * The status is not the expected one.
     *
     * @param error the SCIM error body, or null if the body is not one
     * @param body the raw body, for logs
     * @param retryAfter the wait in the {@code Retry-After} header, or null
     */
    record Rejected<T>(int status, ErrorResponse error, String body, Duration retryAfter) implements WireResult<T> {

        public Rejected(int status, ErrorResponse error, String body) {
            this(status, error, body, null);
        }
    }

    /** The status is the expected one, but the body is not JSON. */
    record Invalid<T>(int status, String reason, String body) implements WireResult<T> {}
}
