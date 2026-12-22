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
    void groupsUpdateMethod_readsNewThenOldThenDefault() {
        assertThat(settings(Map.of("groups-update-method", "put", "group-patchOp", "true"))
            .groupsUpdateMethod()).isEqualTo(ScimSettings.UpdateMethod.PUT);
        assertThat(settings(Map.of("group-patchOp", "false")).groupsUpdateMethod())
            .isEqualTo(ScimSettings.UpdateMethod.PUT);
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
        assertThat(settings(Map.of("propagation-user", "True")).usersEnabled()).isTrue();
    }

    @Test
    void enabled_defaultsToTrue() {
        assertThat(settings(Map.of()).enabled()).isTrue();
        var model = new ComponentModel();
        model.put("enabled", "false");
        assertThat(ScimSettings.of(model).enabled()).isFalse();
    }

    @Test
    void newKeyWinsOverOldKey() {
        assertThat(settings(Map.of("sync-export-page-size", "7", "sync-page-size", "9"))
            .syncExportPageSize()).isEqualTo(7);
        assertThat(settings(Map.of("sync-page-size", "9")).syncExportPageSize()).isEqualTo(9);
        assertThat(settings(Map.of()).syncExportPageSize()).isEqualTo(50);
        assertThat(settings(Map.of()).syncExportPageMaxSeconds()).isEqualTo(45);
        assertThat(settings(Map.of()).syncImportPageSize()).isEqualTo(100);
    }

    @Test
    void usersBulkBatchSize_readsSettingThenOldPropertyThenDefault() {
        assertThat(settings(Map.of("users-bulk-batch-size", "7")).usersBulkBatchSize()).isEqualTo(7);
        assertThat(settings(Map.of()).usersBulkBatchSize()).isEqualTo(20);
        System.setProperty("scim.dispatch.bulkBatchSize", "30");
        try {
            assertThat(settings(Map.of()).usersBulkBatchSize()).isEqualTo(30);
            assertThat(settings(Map.of("users-bulk-batch-size", "7")).usersBulkBatchSize()).isEqualTo(7);
        } finally {
            System.clearProperty("scim.dispatch.bulkBatchSize");
        }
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
    @CsvSource({"keep-change,KEEP_CHANGE", "undo-change,UNDO_CHANGE", "undo-if-temporary,UNDO_IF_TEMPORARY",
        "bogus,KEEP_CHANGE"})
    void adminOnFailure_readsEachValue(String value, ScimSettings.AdminOnFailure expected) {
        assertThat(settings(Map.of("admin-on-failure", value)).adminOnFailure()).isEqualTo(expected);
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
    void oldKeysStillRead() {
        var s = settings(Map.of("auth-mode", "CLIENT_CREDENTIALS", "rollback-strategy", "critical-only",
            "sync-import", "true", "sync-import-action", "CREATE_LOCAL"));
        assertThat(s.authMethod()).isEqualTo(ScimSettings.AuthMethod.OAUTH_CLIENT_CREDENTIALS);
        assertThat(s.adminOnFailure()).isEqualTo(ScimSettings.AdminOnFailure.UNDO_IF_TEMPORARY);
        assertThat(s.syncImportMode()).isEqualTo(ScimSettings.SyncImportMode.CREATE_LOCAL);
    }

    @Test
    void usersRemoval_onlyExactDeleteDeletes() {
        assertThat(settings(Map.of("users-removal", "delete")).usersRemoval()).isEqualTo("delete");
        assertThat(settings(Map.of("delete-mode", "delete")).usersRemoval()).isEqualTo("delete");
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
    void extensionAttributes_newThenOldThenEmpty() {
        var model = new ComponentModel();
        model.getConfig().put("user-extension-mappings", List.of("a = urn:x:a"));
        assertThat(ScimSettings.of(model).usersExtensionAttributes()).containsExactly("a = urn:x:a");
        model.getConfig().put("users-extension-attributes", List.of("b = urn:x:b"));
        assertThat(ScimSettings.of(model).usersExtensionAttributes()).containsExactly("b = urn:x:b");
        model.getConfig().put("users-extension-attributes", List.of());
        assertThat(ScimSettings.of(model).usersExtensionAttributes()).containsExactly("a = urn:x:a");
        assertThat(settings(Map.of()).usersExtensionAttributes()).isEmpty();
    }

    @Test
    void emptyNewList_countsAsAbsentForSingleValues() {
        var model = new ComponentModel();
        model.getConfig().put("sync-page-size", List.of("9"));
        model.getConfig().put("sync-export-page-size", List.of());
        assertThat(ScimSettings.of(model).syncExportPageSize()).isEqualTo(9);
    }

    @Test
    void unmovedBearerComponent_stillSendsItsToken() {
        var s = settings(Map.of("auth-mode", "BEARER", "auth-pass", "t"));
        assertThat(s.authMethod()).isEqualTo(ScimSettings.AuthMethod.BEARER);
        assertThat(s.bearerToken()).isEqualTo("t");
        assertThat(s.basicPassword()).isNull();
    }

    @Test
    void unmovedBasicComponent_stillSendsItsPassword() {
        var s = settings(Map.of("auth-mode", "BASIC_AUTH", "auth-user", "u", "auth-pass", "p"));
        assertThat(s.basicUsername()).isEqualTo("u");
        assertThat(s.basicPassword()).isEqualTo("p");
    }
}
