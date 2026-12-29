package sh.libre.scim.wire;

import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;

/**
 * A SCIM response as the transport read it.
 *
 * @param body the body, or null when the response had none
 * @param retryAfter the wait that the {@code Retry-After} header asks for, or null without one
 */
public record WireResponse(int status, String body, Duration retryAfter) {

    public WireResponse(int status, String body) {
        this(status, body, null);
    }

    /**
     * The wait in a {@code Retry-After} header: a number of seconds, or an
     * HTTP date (RFC 9110). Null for a missing or bad value. A date in the
     * past gives zero.
     */
    public static Duration parseRetryAfter(String header, Instant now) {
        if (header == null || header.isBlank()) {
            return null;
        }
        String value = header.trim();
        try {
            long seconds = Long.parseLong(value);
            return seconds < 0 ? null : Duration.ofSeconds(seconds);
        } catch (NumberFormatException notSeconds) {
            try {
                Duration wait = Duration.between(now,
                    ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant());
                return wait.isNegative() ? Duration.ZERO : wait;
            } catch (DateTimeParseException notADate) {
                return null;
            }
        }
    }
}
