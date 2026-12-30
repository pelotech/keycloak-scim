package sh.libre.scim.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class ScimClientVersionTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void theVersionIsReadFromMeta() throws Exception {
        assertThat(ScimClient.versionOf(JSON.readTree("{\"meta\":{\"version\":\"W/\\\"3\\\"\"}}")))
            .isEqualTo("W/\"3\"");
    }

    @Test
    void aMissingOrBlankVersionIsNull() throws Exception {
        assertThat(ScimClient.versionOf(null)).isNull();
        assertThat(ScimClient.versionOf(JSON.readTree("{}"))).isNull();
        assertThat(ScimClient.versionOf(JSON.readTree("{\"meta\":{\"version\":\" \"}}"))).isNull();
        assertThat(ScimClient.versionOf(JSON.readTree("{\"meta\":{\"version\":3}}"))).isNull();
    }
}
