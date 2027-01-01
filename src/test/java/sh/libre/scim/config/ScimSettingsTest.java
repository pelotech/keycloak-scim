package sh.libre.scim.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.keycloak.component.ComponentModel;

class ScimSettingsTest {

    static ScimSettings settings(Map<String, String> m) {
        var model = new ComponentModel();
        model.setId("c1");
        m.forEach(model::put);
        return ScimSettings.of(model);
    }

    @Test
    void groupsUpdateMethod_readsKeyThenDefault() {
        assertThat(settings(Map.of("groups-update-method", "put"))
            .groupsUpdateMethod()).isEqualTo(ScimSettings.UpdateMethod.PUT);
        assertThat(settings(Map.of()).groupsUpdateMethod()).isEqualTo(ScimSettings.UpdateMethod.PATCH);
    }

    @Test
    void usersEnabled_missingEverywhere_isOff() {
        assertThat(settings(Map.of()).usersEnabled()).isFalse();
        assertThat(settings(Map.of()).groupsEnabled()).isFalse();
    }

    @Test
    void booleans_areCaseInsensitive() {
        assertThat(settings(Map.of("users-enabled", "TRUE")).usersEnabled()).isTrue();
    }

    @Test
    void enabled_defaultsToTrue() {
        assertThat(settings(Map.of()).enabled()).isTrue();
        var model = new ComponentModel();
        model.put("enabled", "false");
        assertThat(ScimSettings.of(model).enabled()).isFalse();
    }

    @Test
    void pageSizes_readKeyThenDefault() {
        assertThat(settings(Map.of("sync-export-page-size", "7")).syncExportPageSize()).isEqualTo(7);
        assertThat(settings(Map.of()).syncExportPageSize()).isEqualTo(50);
        assertThat(settings(Map.of()).syncExportPageMaxSeconds()).isEqualTo(45);
        assertThat(settings(Map.of()).syncImportPageSize()).isEqualTo(100);
    }

    @Test
    void usersBulkBatchSize_readsSettingThenDefault() {
        assertThat(settings(Map.of("users-bulk-batch-size", "7")).usersBulkBatchSize()).isEqualTo(7);
        assertThat(settings(Map.of()).usersBulkBatchSize()).isEqualTo(20);
    }

    @ParameterizedTest
    @CsvSource({"0,50", "x,50", "5,5", "-1,50"})
    void positiveInt_fallsBackOnBadValue(String value, int expected) {
        assertThat(settings(Map.of("sync-export-page-size", value)).syncExportPageSize()).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({"none,NONE", "basic,BASIC", "bearer,BEARER", "oauth-client-credentials,OAUTH_CLIENT_CREDENTIALS",
        "bogus,NONE"})
    void authMethod_readsEachValue(String value, ScimSettings.AuthMethod expected) {
        assertThat(settings(Map.of("auth-method", value)).authMethod()).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({"off,OFF", "match-only,MATCH_ONLY", "create-local,CREATE_LOCAL", "delete-remote,DELETE_REMOTE",
        "bogus,OFF"})
    void syncImportMode_readsEachValue(String value, ScimSettings.SyncImportMode expected) {
        assertThat(settings(Map.of("sync-import-mode", value)).syncImportMode()).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({"put,PUT", "patch,PATCH", "bogus,PUT"})
    void usersUpdateMethod_readsEachValue(String value, ScimSettings.UpdateMethod expected) {
        assertThat(settings(Map.of("users-update-method", value)).usersUpdateMethod()).isEqualTo(expected);
    }

    @Test
    void keysFromBefore2_0_areNotRead() {
        var s = settings(Map.of("auth-mode", "BEARER", "auth-pass", "t", "propagation-user", "true",
            "sync-import", "true", "sync-import-action", "CREATE_LOCAL", "sync-page-size", "9"));
        assertThat(s.authMethod()).isEqualTo(ScimSettings.AuthMethod.NONE);
        assertThat(s.bearerToken()).isNull();
        assertThat(s.usersEnabled()).isFalse();
        assertThat(s.syncImportMode()).isEqualTo(settings(Map.of()).syncImportMode());
        assertThat(s.syncExportPageSize()).isEqualTo(50);
    }

    @Test
    void usersRemoval_onlyExactDeleteDeletes() {
        assertThat(settings(Map.of("users-removal", "delete")).usersRemoval()).isEqualTo("delete");
        assertThat(settings(Map.of()).usersRemoval()).isEqualTo("deactivate");
        assertThat(settings(Map.of("users-removal", "DELETE")).usersRemoval()).isEqualTo("deactivate");
        assertThat(settings(Map.of("users-removal", "bogus")).usersRemoval()).isEqualTo("deactivate");
    }

    @Test
    void contentType_defaultsToScimJson() {
        assertThat(settings(Map.of()).contentType()).isEqualTo("application/scim+json");
        assertThat(settings(Map.of("content-type", "application/json")).contentType())
            .isEqualTo("application/json");
    }

    @Test
    void extensionAttributes_keyThenEmpty() {
        var model = new ComponentModel();
        model.getConfig().put("users-extension-attributes", List.of("b = urn:x:b"));
        assertThat(ScimSettings.of(model).usersExtensionAttributes()).containsExactly("b = urn:x:b");
        model.getConfig().put("users-extension-attributes", List.of());
        assertThat(ScimSettings.of(model).usersExtensionAttributes()).isEmpty();
        assertThat(settings(Map.of()).usersExtensionAttributes()).isEmpty();
    }

    @Test
    void theSettingsThat3_0TurnedOn_areOnWhenUnset_andAStoredFalseWins() {
        var unset = settings(Map.of());
        assertThat(unset.ifMatch()).isTrue();
        assertThat(unset.usersPatchChangedOnly()).isTrue();
        assertThat(unset.usersBulkReplace()).isTrue();
        assertThat(unset.usersBulkDelete()).isTrue();
        assertThat(unset.groupsBulkDelete()).isTrue();
        var off = settings(Map.of("if-match", "false", "users-patch-changed-only", "false",
            "users-bulk-replace", "false", "users-bulk-delete", "false", "groups-bulk-delete", "false"));
        assertThat(off.ifMatch()).isFalse();
        assertThat(off.usersPatchChangedOnly()).isFalse();
        assertThat(off.usersBulkReplace()).isFalse();
        assertThat(off.usersBulkDelete()).isFalse();
        assertThat(off.groupsBulkDelete()).isFalse();
    }

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {
        // replace-if-match, patch-if-match, if-match, the read value, the stored if-match after the move
        "-,     -,     -,     true,  -",
        "false, -,     -,     false, false",
        "-,     false, -,     false, false",
        "false, false, -,     false, false",
        "true,  false, -,     true,  true",
        "false, TRUE,  -,     true,  true",
        "false, false, true,  true,  true",
        "true,  true,  false, false, false",
    })
    void theOldIfMatchKeys_areReadAndMoved(String replace, String patch, String ifMatch,
                                           boolean read, String afterMove) {
        var model = new ComponentModel();
        model.setId("c1");
        if (replace != null) model.put("replace-if-match", replace);
        if (patch != null) model.put("patch-if-match", patch);
        if (ifMatch != null) model.put("if-match", ifMatch);
        assertThat(ScimSettings.of(model).ifMatch()).isEqualTo(read);
        assertThat(ScimSettings.hasOldIfMatch(model.getConfig())).isEqualTo(replace != null || patch != null);

        ScimSettings.moveOldIfMatch(model.getConfig());

        assertThat(model.getConfig().getFirst("if-match")).isEqualTo(afterMove);
        assertThat(ScimSettings.hasOldIfMatch(model.getConfig())).isFalse();
        assertThat(ScimSettings.of(model).ifMatch()).isEqualTo(read);
    }
}
