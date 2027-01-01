package sh.libre.scim.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.keycloak.common.util.MultivaluedHashMap;

class StartupWarningsTest {

    @ParameterizedTest
    @CsvSource({
        "admin-on-failure, undo-change, true",
        "admin-on-failure, undo-if-temporary, true",
        "admin-on-failure, keep-change, false",
        "rollback-strategy, always, true",
        "rollback-strategy, critical-only, true",
        "rollback-strategy, never, false",
        "other-key, undo-change, false"
    })
    void aStoredUndoValueWarns(String key, String value, boolean warns) {
        var cfg = new MultivaluedHashMap<String, String>();
        cfg.putSingle(key, value);
        assertThat(StartupWarnings.warnRemovedUndo("c1", cfg)).isEqualTo(warns);
    }

    @Test
    void theNewKeyWinsOverTheOldKey() {
        var cfg = new MultivaluedHashMap<String, String>();
        cfg.putSingle("admin-on-failure", "keep-change");
        cfg.putSingle("rollback-strategy", "always");
        assertThat(StartupWarnings.warnRemovedUndo("c1", cfg)).isFalse();
    }

    @Test
    void aComponentWithoutBothSwitchesWarns() {
        var cfg = new MultivaluedHashMap<String, String>();
        cfg.putSingle("propagation-user", "true"); // a key from before 2.0
        assertThat(StartupWarnings.warnOldKeys("c1", cfg)).isTrue();
        cfg.putSingle(ScimSettings.USERS_ENABLED, "true");
        assertThat(StartupWarnings.warnOldKeys("c1", cfg)).isTrue();
        cfg.putSingle(ScimSettings.GROUPS_ENABLED, "false");
        assertThat(StartupWarnings.warnOldKeys("c1", cfg)).isFalse();
    }
}
