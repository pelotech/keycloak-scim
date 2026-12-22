package sh.libre.scim.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.keycloak.common.util.MultivaluedHashMap;

class KeyMoveTest {

    static MultivaluedHashMap<String, String> cfg(Map<String, String> m) {
        var c = new MultivaluedHashMap<String, String>();
        m.forEach(c::putSingle);
        return c;
    }

    @Test
    void onlyOldKey_isCopiedAndReported() {
        var in = cfg(Map.of("group-patchOp", "false"));
        var moved = KeyMove.apply(in, null);
        assertThat(in.getFirst("groups-update-method")).isEqualTo("put");
        assertThat(in.getFirst("group-patchOp")).isEqualTo("false");
        assertThat(moved).contains("group-patchOp");
    }

    @Test
    void onlyNewKey_writesOldKey() {
        var in = cfg(Map.of("groups-update-method", "put"));
        KeyMove.apply(in, null);
        assertThat(in.getFirst("group-patchOp")).isEqualTo("false");
    }

    @Test
    void onlyOldChanged_oldWins() {
        var stored = cfg(Map.of("group-patchOp", "true", "groups-update-method", "patch"));
        var in = cfg(Map.of("group-patchOp", "false", "groups-update-method", "patch"));
        KeyMove.apply(in, stored);
        assertThat(in.getFirst("groups-update-method")).isEqualTo("put");
    }

    @Test
    void onlyNewChanged_newWins() {
        var stored = cfg(Map.of("group-patchOp", "true", "groups-update-method", "patch"));
        var in = cfg(Map.of("group-patchOp", "true", "groups-update-method", "put"));
        KeyMove.apply(in, stored);
        assertThat(in.getFirst("group-patchOp")).isEqualTo("false");
    }

    @Test
    void bothChangedAndDiffer_newWins() {
        var stored = cfg(Map.of("group-patchOp", "true", "groups-update-method", "put"));
        var in = cfg(Map.of("group-patchOp", "false", "groups-update-method", "patch"));
        KeyMove.apply(in, stored);
        assertThat(in.getFirst("group-patchOp")).isEqualTo("true");
        assertThat(in.getFirst("groups-update-method")).isEqualTo("patch");
    }

    @Test
    void neitherChangedAndDiffer_oldWins() {
        // An old node saved only the old key.
        var stored = cfg(Map.of("group-patchOp", "false", "groups-update-method", "patch"));
        var in = cfg(Map.of("group-patchOp", "false", "groups-update-method", "patch"));
        KeyMove.apply(in, stored);
        assertThat(in.getFirst("groups-update-method")).isEqualTo("put");
    }

    @Test
    void createWithBothKeysDiffering_newWins() {
        var in = cfg(Map.of("group-patchOp", "true", "groups-update-method", "put"));
        KeyMove.apply(in, null);
        assertThat(in.getFirst("group-patchOp")).isEqualTo("false");
    }

    @Test
    void legacyComponentWithoutSwitches_isPinnedOff() {
        var in = cfg(Map.of("endpoint", "https://x", "auth-mode", "NONE"));
        KeyMove.apply(in, null);
        assertThat(in.getFirst("users-enabled")).isEqualTo("false");
        assertThat(in.getFirst("groups-enabled")).isEqualTo("false");
        assertThat(in.getFirst("propagation-user")).isEqualTo("false");
    }

    @Test
    void storedComponentWithOnlyKeptKeys_isPinnedOff() {
        var stored = cfg(Map.of("endpoint", "https://x", "content-type", "application/scim+json"));
        KeyMove.apply(stored, stored);
        assertThat(stored.getFirst("users-enabled")).isEqualTo("false");
        assertThat(stored.getFirst("groups-enabled")).isEqualTo("false");
        assertThat(KeyMove.needsMove(stored)).isFalse();
    }

    @Test
    void updateWithoutSwitch_keepsStoredValue() {
        var stored = cfg(Map.of("endpoint", "https://x", "users-enabled", "true", "groups-enabled", "false"));
        var in = cfg(Map.of("endpoint", "https://y"));
        KeyMove.apply(in, stored);
        assertThat(in.getFirst("users-enabled")).isEqualTo("true");
        assertThat(in.getFirst("groups-enabled")).isEqualTo("false");
    }

    @Test
    void newComponentWithoutSwitches_getsNewDefaultOn() {
        var in = cfg(Map.of("endpoint", "https://x", "auth-method", "none"));
        KeyMove.apply(in, null);
        assertThat(in.getFirst("users-enabled")).isEqualTo("true");
        assertThat(in.getFirst("groups-enabled")).isEqualTo("true");
    }

    @Test
    void secondRun_changesNothing() {
        var in = cfg(Map.of("group-patchOp", "false", "auth-mode", "BEARER", "auth-pass", "t"));
        KeyMove.apply(in, null);
        var after = new MultivaluedHashMap<String, String>(in);
        var moved = KeyMove.apply(in, after);
        assertThat(in).isEqualTo(after);
        assertThat(moved).isEmpty();
    }

    @Test
    void bearerAuthPass_movesToBearerToken() {
        var in = cfg(Map.of("auth-mode", "BEARER", "auth-pass", "t"));
        KeyMove.apply(in, null);
        assertThat(in.getFirst("auth-method")).isEqualTo("bearer");
        assertThat(in.getFirst("auth-bearer-token")).isEqualTo("t");
        assertThat(in.containsKey("auth-basic-password")).isFalse();
    }

    @Test
    void switchingAuthMethodBack_keepsEachSecretInItsOwnKey() {
        // Stored: basic password P, and auth-pass = bearer token T from an
        // earlier switch to bearer. The admin switches back to basic and
        // does not retype the password; Keycloak drops the mask, so P stays.
        var stored = cfg(Map.of("auth-method", "bearer", "auth-mode", "BEARER",
            "auth-basic-password", "P", "auth-bearer-token", "T", "auth-pass", "T"));
        var in = cfg(Map.of("auth-method", "basic", "auth-mode", "BEARER",
            "auth-basic-password", "P", "auth-bearer-token", "T", "auth-pass", "T"));
        KeyMove.apply(in, stored);
        assertThat(in.getFirst("auth-basic-password")).isEqualTo("P");
        assertThat(in.getFirst("auth-bearer-token")).isEqualTo("T");
        assertThat(in.getFirst("auth-pass")).isEqualTo("P");
        assertThat(in.getFirst("auth-mode")).isEqualTo("BASIC_AUTH");
    }

    @Test
    void keptMaskedSecret_countsAsNotChanged() {
        // Keycloak drops "**********" before validateConfiguration, so the
        // incoming value is the stored one.
        var stored = cfg(Map.of("auth-method", "bearer", "auth-bearer-token", "T", "auth-pass", "T"));
        var in = cfg(Map.of("auth-method", "bearer", "auth-bearer-token", "T", "auth-pass", "T",
            "sync-export-page-size", "7"));
        var moved = KeyMove.apply(in, stored);
        assertThat(in.getFirst("auth-bearer-token")).isEqualTo("T");
        assertThat(moved).isEmpty();
    }

    @Test
    void caseVariantNewValue_isStoredCanonical_andStable() {
        var in = cfg(Map.of("users-enabled", "TRUE", "users-update-method", "PATCH"));
        KeyMove.apply(in, null);
        assertThat(in.getFirst("users-enabled")).isEqualTo("true");
        assertThat(in.getFirst("users-update-method")).isEqualTo("patch");
        var after = new MultivaluedHashMap<String, String>(in);
        KeyMove.apply(in, after);
        assertThat(in).isEqualTo(after);
    }

    @Test
    void needsMove_isTrueOnlyWhenANewKeyOrSwitchIsMissing() {
        var in = cfg(Map.of("group-patchOp", "false"));
        assertThat(KeyMove.needsMove(in)).isTrue();
        KeyMove.apply(in, null);
        assertThat(KeyMove.needsMove(in)).isFalse();
    }

    @Test
    void emptyNewKeyList_countsAsAbsent() {
        var in = cfg(Map.of("group-patchOp", "false"));
        in.put("groups-update-method", new java.util.ArrayList<>());
        KeyMove.apply(in, null);
        assertThat(in.getFirst("groups-update-method")).isEqualTo("put");
    }

    @Test
    void basicToBearer_doesNotCopyBasicPasswordToBearerToken() {
        var stored = cfg(Map.of("auth-method", "basic", "auth-mode", "BASIC_AUTH",
            "auth-basic-password", "P", "auth-pass", "P"));
        var in = cfg(Map.of("auth-method", "bearer", "auth-mode", "BASIC_AUTH",
            "auth-basic-password", "P", "auth-pass", "P"));
        KeyMove.apply(in, stored);
        assertThat(in.containsKey("auth-bearer-token")).isFalse();
    }

    @Test
    void bearerToBasic_doesNotCopyBearerTokenToBasicPassword() {
        var stored = cfg(Map.of("auth-method", "bearer", "auth-mode", "BEARER",
            "auth-bearer-token", "T", "auth-pass", "T"));
        var in = cfg(Map.of("auth-method", "basic", "auth-mode", "BEARER", "auth-pass", "T"));
        KeyMove.apply(in, stored);
        assertThat(in.containsKey("auth-basic-password")).isFalse();
    }

    @Test
    void clearedValue_staysCleared() {
        // Keycloak removed the blank new key and kept the old key.
        var raw = cfg(Map.of("users-required-role", "sales", "propagation-role", "sales"));
        var in = cfg(Map.of("propagation-role", "sales"));
        var stored = new MultivaluedHashMap<String, String>(raw);
        KeyMove.apply(stored, stored);
        KeyMove.markCleared(in, raw);
        KeyMove.apply(in, stored);
        assertThat(in.get("users-required-role")).isNullOrEmpty();
        assertThat(in.get("propagation-role")).isNullOrEmpty();
    }

    @Test
    void firstSaveAfterUpgrade_isNotAClear() {
        var raw = cfg(Map.of("propagation-role", "sales"));
        var in = cfg(Map.of("propagation-role", "sales"));
        var stored = new MultivaluedHashMap<String, String>(raw);
        KeyMove.apply(stored, stored);
        KeyMove.markCleared(in, raw);
        KeyMove.apply(in, stored);
        assertThat(in.getFirst("users-required-role")).isEqualTo("sales");
    }

    @Test
    void emptyListWithStoredValue_clearsNewAndOldKeys() {
        var stored = new MultivaluedHashMap<String, String>();
        stored.put("users-extension-attributes", new java.util.ArrayList<>(java.util.List.of("a", "b")));
        stored.put("user-extension-mappings", new java.util.ArrayList<>(java.util.List.of("a", "b")));
        var in = new MultivaluedHashMap<String, String>();
        in.put("users-extension-attributes", new java.util.ArrayList<>());
        in.put("user-extension-mappings", new java.util.ArrayList<>(java.util.List.of("a", "b")));
        KeyMove.apply(in, stored);
        assertThat(in.get("users-extension-attributes")).isNullOrEmpty();
        assertThat(in.get("user-extension-mappings")).isNullOrEmpty();
        var again = new MultivaluedHashMap<String, String>(in);
        KeyMove.apply(in, again);
        assertThat(in.get("users-extension-attributes")).isNullOrEmpty();
        assertThat(in.get("user-extension-mappings")).isNullOrEmpty();
    }

    @Test
    void unknownNewValue_isLeftInPlace() {
        var in = cfg(Map.of("users-update-method", "bogus"));
        KeyMove.apply(in, null);
        assertThat(in.getFirst("users-update-method")).isEqualTo("bogus");
    }

    @Test
    void needsMove_treatsEmptyNewKeyListAsAbsent() {
        var in = cfg(Map.of("group-patchOp", "false", "users-enabled", "true", "groups-enabled", "true"));
        in.put("groups-update-method", new java.util.ArrayList<>());
        assertThat(KeyMove.needsMove(in)).isTrue();
    }
}
