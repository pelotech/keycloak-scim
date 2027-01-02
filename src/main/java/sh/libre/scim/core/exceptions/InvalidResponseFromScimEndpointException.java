package sh.libre.scim.core.exceptions;

import java.time.Duration;

/**
 * A non-2xx HTTP response (after retries) or a transport-level failure.
 * Transient iff the status is 429 or a 5xx other than 501, or the failure is transport-level
 * (httpStatus == 0). Throttled iff the status is exactly 429.
 */
public class InvalidResponseFromScimEndpointException extends ScimPropagationException {

    private final int httpStatus;
    private final Duration retryAfter;

    public InvalidResponseFromScimEndpointException(int httpStatus, String message) {
        this(httpStatus, message, null);
    }

    /** @param retryAfter the wait in the {@code Retry-After} header of the response, or null */
    public InvalidResponseFromScimEndpointException(int httpStatus, String message, Duration retryAfter) {
        super("SCIM endpoint returned HTTP " + httpStatus + ": " + message);
        this.httpStatus = httpStatus;
        this.retryAfter = retryAfter;
    }

    private InvalidResponseFromScimEndpointException(String message, Throwable cause) {
        super("SCIM endpoint transport failure: " + message, cause);
        this.httpStatus = 0;
        this.retryAfter = null;
    }

    /** Transport-level failure (connection refused, timeout) — always transient. */
    public static InvalidResponseFromScimEndpointException transport(String message, Throwable cause) {
        return new InvalidResponseFromScimEndpointException(message, cause);
    }

    public int httpStatus() { return httpStatus; }

    /** The wait in the {@code Retry-After} header of the last response, or null without one. */
    public Duration retryAfter() { return retryAfter; }

    @Override
    public boolean isTransient() {
        return httpStatus == 0 || httpStatus == 429 || (httpStatus >= 500 && httpStatus != 501);
    }

    @Override
    public boolean isThrottled() {
        return httpStatus == 429;
    }
}
