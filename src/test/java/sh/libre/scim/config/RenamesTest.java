package sh.libre.scim.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.keycloak.common.util.MultivaluedHashMap;
import sh.libre.scim.storage.ScimStorageProviderFactory;

class RenamesTest {

    static MultivaluedHashMap<String, String> cfg(Map<String, String> m) {
        var c = new MultivaluedHashMap<String, String>();
        m.forEach(c::putSingle);
        return c;
    }

    static Stream<Arguments> rows() {
        return Stream.of(
            Arguments.of(Map.of("auth-mode", "NONE"), "auth-method", "none"),
            Arguments.of(Map.of("auth-mode", "BASIC_AUTH"), "auth-method", "basic"),
            Arguments.of(Map.of("auth-mode", "BEARER"), "auth-method", "bearer"),
            Arguments.of(Map.of("auth-mode", "CLIENT_CREDENTIALS"), "auth-method", "oauth-client-credentials"),
            Arguments.of(Map.of("auth-mode", "bogus"), "auth-method", "none"),
            // auth-mode was matched exactly (ScimAuthHeaders.java:44), so lower case is unknown.
            Arguments.of(Map.of("auth-mode", "bearer"), "auth-method", "none"),
            Arguments.of(Map.of("auth-user", "u"), "auth-basic-username", "u"),
            Arguments.of(Map.of("auth-mode", "BASIC_AUTH", "auth-pass", "p"), "auth-basic-password", "p"),
            Arguments.of(Map.of("auth-mode", "BEARER", "auth-pass", "t"), "auth-bearer-token", "t"),
            Arguments.of(Map.of("oauth-token-endpoint", "https://x/t"), "auth-oauth-token-url", "https://x/t"),
            Arguments.of(Map.of("oauth-client-id", "c"), "auth-oauth-client-id", "c"),
            Arguments.of(Map.of("oauth-client-secret", "s"), "auth-oauth-client-secret", "s"),
            Arguments.of(Map.of("oauth-scope", "a b"), "auth-oauth-scope", "a b"),
            Arguments.of(Map.of("propagation-user", "TRUE"), "users-enabled", "true"),
            Arguments.of(Map.of("propagation-user", "false"), "users-enabled", "false"),
            Arguments.of(Map.of("propagation-role", "r"), "users-required-role", "r"),
            Arguments.of(Map.of("username-source", "email"), "users-username-source", "email"),
            Arguments.of(Map.of("user-patchOp", "true"), "users-update-method", "patch"),
            Arguments.of(Map.of("user-patchOp", "false"), "users-update-method", "put"),
            Arguments.of(Map.of("user-patchOp", "TRUE"), "users-update-method", "patch"),
            Arguments.of(Map.of("user-provision-on-update", "true"), "users-create-on-update", "true"),
            Arguments.of(Map.of("delete-mode", "delete"), "users-removal", "delete"),
            Arguments.of(Map.of("bulk-enabled", "true"), "users-bulk-create", "true"),
            Arguments.of(Map.of("propagation-group", "true"), "groups-enabled", "true"),
            Arguments.of(Map.of("group-filter", "eng.*"), "groups-name-regex", "eng.*"),
            Arguments.of(Map.of("group-subgroup-of", "/c"), "groups-under", "/c"),
            Arguments.of(Map.of("group-patchOp", "true"), "groups-update-method", "patch"),
            Arguments.of(Map.of("group-patchOp", "false"), "groups-update-method", "put"),
            Arguments.of(Map.of("group-patchOp", "True"), "groups-update-method", "patch"),
            Arguments.of(Map.of("group-patchOp", "FALSE"), "groups-update-method", "put"),
            Arguments.of(Map.of("group-patchOp", "yes"), "groups-update-method", "put"),
            Arguments.of(Map.of("rollback-strategy", "never"), "admin-on-failure", "keep-change"),
            Arguments.of(Map.of("rollback-strategy", "always"), "admin-on-failure", "undo-change"),
            Arguments.of(Map.of("rollback-strategy", "critical-only"), "admin-on-failure", "undo-if-temporary"),
            Arguments.of(Map.of("rollback-strategy", "bogus"), "admin-on-failure", "keep-change"),
            Arguments.of(Map.of("rollback-strategy", "ALWAYS"), "admin-on-failure", "keep-change"),
            Arguments.of(Map.of("sync-import", "false", "sync-import-action", "CREATE_LOCAL"), "sync-import-mode", "off"),
            Arguments.of(Map.of("sync-import", "true", "sync-import-action", "NOTHING"), "sync-import-mode", "match-only"),
            Arguments.of(Map.of("sync-import", "true", "sync-import-action", "CREATE_LOCAL"), "sync-import-mode", "create-local"),
            Arguments.of(Map.of("sync-import", "true", "sync-import-action", "DELETE_REMOTE"), "sync-import-mode", "delete-remote"),
            Arguments.of(Map.of("sync-import", "true"), "sync-import-mode", "match-only"),
            Arguments.of(Map.of("sync-refresh", "true"), "sync-export", "true"),
            Arguments.of(Map.of("sync-page-size", "7"), "sync-export-page-size", "7"),
            Arguments.of(Map.of("sync-page-max-seconds", "9"), "sync-export-page-max-seconds", "9"),
            Arguments.of(Map.of("sync-on-error", "stop"), "sync-on-failure", "stop"),
            Arguments.of(Map.of("reconciler-enabled", "true"), "ldap-reconciler-enabled", "true"),
            Arguments.of(Map.of("reconciler-interval-seconds", "60"), "ldap-reconciler-interval-seconds", "60"),
            Arguments.of(Map.of("reconciler-stale-threshold-seconds", "99"), "ldap-reconciler-stale-threshold-seconds", "99"));
    }

    @ParameterizedTest
    @MethodSource("rows")
    void oldValueMapsToNewValue(Map<String, String> old, String newKey, String expected) {
        var c = cfg(old);
        // auth-pass depends on the moved auth-method
        Renames.forKey("auth-method").ifPresent(r -> { var v = r.toNew(c); if (v != null) c.put("auth-method", v); });
        var rename = Renames.forKey(newKey).orElseThrow();
        assertThat(rename.applies(c)).isTrue();
        assertThat(rename.toNew(c)).containsExactly(expected);
    }

    @Test
    void extensionAttributesKeepAllRows() {
        var c = new MultivaluedHashMap<String, String>();
        c.put("user-extension-mappings", List.of("a = urn:x:a", "b = urn:x:b"));
        assertThat(Renames.forKey("users-extension-attributes").orElseThrow().toNew(c))
            .containsExactly("a = urn:x:a", "b = urn:x:b");
    }

    @Test
    void authPassMovesOnlyForItsMethod() {
        var c = cfg(Map.of("auth-method", "oauth-client-credentials", "auth-pass", "p"));
        assertThat(Renames.forKey("auth-basic-password").orElseThrow().applies(c)).isFalse();
        assertThat(Renames.forKey("auth-bearer-token").orElseThrow().applies(c)).isFalse();
    }

    @Test
    void writeOldRoundTrips() {
        for (var rename : Renames.ALL) {
            for (var value : rename.validNewValues()) {
                var c = new MultivaluedHashMap<String, String>();
                c.putSingle("auth-method", "basic");
                rename.writeOld(c, value);
                assertThat(rename.toNew(c)).as(rename.newKey() + "=" + value).isEqualTo(value);
            }
        }
    }

    @Test
    void emptyListCountsAsNotSet() {
        for (var rename : Renames.ALL) {
            var c = new MultivaluedHashMap<String, String>();
            rename.oldKeys().forEach(k -> c.put(k, new java.util.ArrayList<>()));
            assertThat(rename.toNew(c)).as(rename.newKey()).isNull();
        }
    }

    @Test
    void emptyValueIsLeftAlone() {
        for (var rename : Renames.ALL) {
            var c = new MultivaluedHashMap<String, String>();
            rename.writeOld(c, List.of());
            assertThat(c).as(rename.newKey()).isEmpty();
            assertThat(rename.normalize(List.of())).as(rename.newKey()).isEmpty();
        }
    }

    @Test
    void toNewGivesMutableLists() {
        var c = cfg(Map.of("auth-mode", "BASIC_AUTH", "propagation-user", "true", "sync-import", "true"));
        c.put("user-extension-mappings", new java.util.ArrayList<>(List.of("a = b")));
        for (var rename : Renames.ALL) {
            var v = rename.toNew(c);
            if (v != null) {
                v.add("more");
            }
        }
    }

    @Test
    void unmovedComponent_authPassFollowsOldAuthMode() {
        var c = cfg(Map.of("auth-mode", "BEARER", "auth-pass", "t"));
        assertThat(Renames.forKey("auth-bearer-token").orElseThrow().applies(c)).isTrue();
        assertThat(Renames.forKey("auth-basic-password").orElseThrow().applies(c)).isFalse();
    }

    @Test
    void normalize_makesCaseVariantsCanonical() {
        assertThat(Renames.forKey("users-enabled").orElseThrow().normalize(List.of("TRUE"))).containsExactly("true");
        assertThat(Renames.forKey("users-update-method").orElseThrow().normalize(List.of("PATCH"))).containsExactly("patch");
        assertThat(Renames.forKey("users-update-method").orElseThrow().normalize(List.of("bogus"))).containsExactly("bogus");
    }

    @Test
    void everyFormSettingWithAnOldKeyIsInTheTable() {
        // Keys that keep their name and value format have no rename.
        var noOldKey = Set.of("endpoint", "content-type", "sync-import-page-size", "users-bulk-batch-size", "users-bulk-replace", "users-bulk-delete",
            "sync-export-changed-groups", "auth-oauth-issuer-url", "auth-oauth-client-auth",
            "groups-coalesce-seconds", "groups-patch-batch-size", "users-adopt-on-conflict",
            "groups-adopt-on-conflict", "ldap-reconciler-max-removal-percent", "drift-check-interval-seconds", "replace-if-match", "patch-if-match", "users-patch-changed-only", "groups-bulk-delete");
        for (var key : ScimStorageProviderFactory.formKeys()) {
            if (!noOldKey.contains(key)) {
                assertThat(Renames.forKey(key)).as(key).isPresent();
            }
        }
    }
}
