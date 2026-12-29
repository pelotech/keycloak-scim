package sh.libre.scim.wire;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class WireResponseTest {

    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    void readsSeconds() {
        assertThat(WireResponse.parseRetryAfter(" 30 ", NOW)).isEqualTo(Duration.ofSeconds(30));
    }

    @Test
    void readsAnHttpDate() {
        assertThat(WireResponse.parseRetryAfter("Thu, 01 Jan 2026 00:00:45 GMT", NOW))
            .isEqualTo(Duration.ofSeconds(45));
    }

    @Test
    void aDateInThePastGivesZero() {
        assertThat(WireResponse.parseRetryAfter("Wed, 31 Dec 2025 23:00:00 GMT", NOW)).isEqualTo(Duration.ZERO);
    }

    @Test
    void aMissingOrBadValueGivesNull() {
        assertThat(WireResponse.parseRetryAfter(null, NOW)).isNull();
        assertThat(WireResponse.parseRetryAfter("", NOW)).isNull();
        assertThat(WireResponse.parseRetryAfter("-5", NOW)).isNull();
        assertThat(WireResponse.parseRetryAfter("soon", NOW)).isNull();
    }
}
