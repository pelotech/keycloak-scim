package sh.libre.scim.storage;

import org.junit.jupiter.api.Test;
import sh.libre.scim.config.ScimSettings;
import org.keycloak.component.ComponentModel;
import org.keycloak.component.ComponentValidationException;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;

import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ScimStorageProviderFactoryTest {

    @Test
    void usersCreateOnUpdate_isBooleanAndDefaultsOff() {
        var property = new ScimStorageProviderFactory().getConfigProperties().stream()
            .filter(p -> ScimSettings.USERS_CREATE_ON_UPDATE.equals(p.getName()))
            .findFirst().orElseThrow();
        assertThat(property.getType()).isEqualTo(org.keycloak.provider.ProviderConfigProperty.BOOLEAN_TYPE);
        assertThat(property.getDefaultValue()).isEqualTo("false");
    }

    // ---------------------------------------------------------------------------
    // Task 12 — config schema
    // ---------------------------------------------------------------------------

    @Test
    void authModeOptions_includesClientCredentials() {
        var factory = new ScimStorageProviderFactory();
        var authMode = factory.getConfigProperties().stream()
            .filter(p -> ScimSettings.AUTH_METHOD.equals(p.getName()))
            .findFirst().orElseThrow();
        assertThat(authMode.getOptions()).contains("oauth-client-credentials");
    }

    @Test
    void configProperties_includeOauthFields() {
        var factory = new ScimStorageProviderFactory();
        var names = factory.getConfigProperties().stream()
            .map(p -> p.getName())
            .toList();
        assertThat(names).contains(
            ScimSettings.AUTH_OAUTH_CLIENT_ID,
            ScimSettings.AUTH_OAUTH_CLIENT_SECRET,
            ScimSettings.AUTH_OAUTH_TOKEN_URL,
            ScimSettings.AUTH_OAUTH_SCOPE);
    }

    // ---------------------------------------------------------------------------
    // Task 13 — validation
    // ---------------------------------------------------------------------------

    /** ComponentModel with the given auth-method and extras; ldap-reconciler-enabled=false suppresses ReconcilerConfigValidator. */
    private static ComponentModel componentWithAuthMethod(String authMethod, Map<String, String> extra) {
        var m = new ComponentModel();
        m.put(ScimSettings.ENDPOINT, "https://scim.example.com/scim/v2");
        m.put(ScimSettings.AUTH_METHOD, authMethod);
        m.put(ScimSettings.LDAP_RECONCILER_ENABLED, "false");
        extra.forEach(m::put);
        return m;
    }

    /** The same with the old auth-mode key, as an old release saved it. The save moves it. */
    private static ComponentModel componentWithAuthMode(String authMode, Map<String, String> extra) {
        var m = new ComponentModel();
        m.put(ScimSettings.ENDPOINT, "https://scim.example.com/scim/v2");
        m.put("auth-mode", authMode);
        m.put("reconciler-enabled", "false");
        extra.forEach(m::put);
        return m;
    }

    /** Mock realm returning an empty getComponentsStream(). */
    private static RealmModel mockRealm() {
        var realm = mock(RealmModel.class);
        when(realm.getComponentsStream()).thenReturn(Stream.empty());
        return realm;
    }

    @Test
    void clientCredentials_missingClientId_rejected() {
        var factory = new ScimStorageProviderFactory();
        var model = componentWithAuthMethod("oauth-client-credentials", Map.of(
            "auth-oauth-client-secret", "s",
            "auth-oauth-token-url", "https://kc/token"));
        assertThatThrownBy(() ->
                factory.validateConfiguration(mock(KeycloakSession.class), mockRealm(), model))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining("auth-oauth-client-id");
    }

    @Test
    void clientCredentials_missingClientSecret_rejected() {
        var factory = new ScimStorageProviderFactory();
        var model = componentWithAuthMethod("oauth-client-credentials", Map.of(
            "auth-oauth-client-id", "id",
            "auth-oauth-token-url", "https://kc/token"));
        assertThatThrownBy(() ->
                factory.validateConfiguration(mock(KeycloakSession.class), mockRealm(), model))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining("auth-oauth-client-secret");
    }

    @Test
    void clientCredentials_missingTokenEndpoint_rejected() {
        var factory = new ScimStorageProviderFactory();
        var model = componentWithAuthMethod("oauth-client-credentials", Map.of(
            "auth-oauth-client-id", "id",
            "auth-oauth-client-secret", "s"));
        assertThatThrownBy(() ->
                factory.validateConfiguration(mock(KeycloakSession.class), mockRealm(), model))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining("auth-oauth-token-url")
            .hasMessageContaining("auth-oauth-issuer-url");
    }

    @Test
    void clientCredentials_malformedTokenEndpoint_rejected() {
        var factory = new ScimStorageProviderFactory();
        var model = componentWithAuthMethod("oauth-client-credentials", Map.of(
            "auth-oauth-client-id", "id",
            "auth-oauth-client-secret", "s",
            "auth-oauth-token-url", "not-a-url"));
        assertThatThrownBy(() ->
                factory.validateConfiguration(mock(KeycloakSession.class), mockRealm(), model))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining("auth-oauth-token-url");
    }

    @Test
    void clientCredentials_allFieldsPresent_accepted() {
        var factory = new ScimStorageProviderFactory();
        var model = componentWithAuthMethod("oauth-client-credentials", Map.of(
            "auth-oauth-client-id", "id",
            "auth-oauth-client-secret", "s",
            "auth-oauth-token-url", "https://kc/token"));
        assertThatCode(() ->
                factory.validateConfiguration(mock(KeycloakSession.class), mockRealm(), model))
            .doesNotThrowAnyException();
    }

    @Test
    void clientCredentials_issuerUrlInsteadOfTokenUrl_accepted() {
        var factory = new ScimStorageProviderFactory();
        var model = componentWithAuthMethod("oauth-client-credentials", Map.of(
            "auth-oauth-client-id", "id",
            "auth-oauth-client-secret", "s",
            "auth-oauth-issuer-url", "https://kc/realms/main",
            "auth-oauth-client-auth", "post"));
        assertThatCode(() ->
                factory.validateConfiguration(mock(KeycloakSession.class), mockRealm(), model))
            .doesNotThrowAnyException();
    }

    @Test
    void clientCredentials_malformedIssuerUrl_rejected() {
        var factory = new ScimStorageProviderFactory();
        var model = componentWithAuthMethod("oauth-client-credentials", Map.of(
            "auth-oauth-client-id", "id",
            "auth-oauth-client-secret", "s",
            "auth-oauth-issuer-url", "not-a-url"));
        assertThatThrownBy(() ->
                factory.validateConfiguration(mock(KeycloakSession.class), mockRealm(), model))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining("auth-oauth-issuer-url");
    }

    @Test
    void clientCredentials_uppercaseScheme_accepted() {
        var factory = new ScimStorageProviderFactory();
        var model = componentWithAuthMethod("oauth-client-credentials", Map.of(
            "auth-oauth-client-id", "id",
            "auth-oauth-client-secret", "s",
            "auth-oauth-token-url", "HTTPS://kc/token"));
        assertThatCode(() ->
                factory.validateConfiguration(mock(KeycloakSession.class), mockRealm(), model))
            .doesNotThrowAnyException();
    }

    @Test
    void clientCredentials_noHost_rejected() {
        var factory = new ScimStorageProviderFactory();
        var model = componentWithAuthMethod("oauth-client-credentials", Map.of(
            "auth-oauth-client-id", "id",
            "auth-oauth-client-secret", "s",
            "auth-oauth-token-url", "https:///path"));
        assertThatThrownBy(() ->
                factory.validateConfiguration(mock(KeycloakSession.class), mockRealm(), model))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining("auth-oauth-token-url");
    }

    @Test
    void legacyAuthMode_withJunkOauthFields_unaffected() {
        var factory = new ScimStorageProviderFactory();
        var model = componentWithAuthMode("BEARER", Map.of(
            "auth-pass", "t",
            // oauth-* fields are ignored when auth-mode != CLIENT_CREDENTIALS
            "oauth-token-endpoint", "not-a-url",
            "oauth-client-id", ""));
        assertThatCode(() ->
                factory.validateConfiguration(mock(KeycloakSession.class), mockRealm(), model))
            .doesNotThrowAnyException();
    }

    // ---------------------------------------------------------------------------
    // Task 4.2 — sync-on-error config property
    // ---------------------------------------------------------------------------

    @Test
    void syncOnErrorProperty_presentWithDefaultAuto() {
        var factory = new ScimStorageProviderFactory();
        var syncOnError = factory.getConfigProperties().stream()
            .filter(p -> ScimSettings.SYNC_ON_FAILURE.equals(p.getName()))
            .findFirst()
            .orElseThrow(() -> new AssertionError("sync-on-failure property not found"));
        assertThat(syncOnError.getDefaultValue()).isEqualTo("auto");
        assertThat(syncOnError.getOptions()).contains("auto", "continue", "stop");
    }

    @Test
    void everyFormPropertyHasALabelAndHelpText() {
        var byName = new ScimStorageProviderFactory().getConfigProperties().stream()
            .collect(java.util.stream.Collectors.toMap(p -> p.getName(), p -> p));
        for (var key : ScimStorageProviderFactory.formKeys()) {
            assertThat(byName.get(key).getLabel()).as(key + " label").isNotBlank();
            assertThat(byName.get(key).getHelpText()).as(key + " help text").isNotBlank();
        }
    }

    @Test
    void theSecretFieldsAreMasked() {
        var secret = java.util.Set.of(ScimSettings.AUTH_BASIC_PASSWORD, ScimSettings.AUTH_BEARER_TOKEN,
            ScimSettings.AUTH_OAUTH_CLIENT_SECRET);
        for (var p : new ScimStorageProviderFactory().getConfigProperties()) {
            assertThat(p.isSecret()).as(p.getName()).isEqualTo(secret.contains(p.getName()));
        }
    }

    @Test
    void legacyAuthModes_unchanged() {
        var factory = new ScimStorageProviderFactory();
        var none = componentWithAuthMode("NONE", Map.of());
        var bearer = componentWithAuthMode("BEARER", Map.of("auth-pass", "t"));
        var basic = componentWithAuthMode("BASIC_AUTH", Map.of("auth-user", "u", "auth-pass", "p"));

        assertThatCode(() ->
                factory.validateConfiguration(mock(KeycloakSession.class), mockRealm(), none))
            .doesNotThrowAnyException();
        assertThatCode(() ->
                factory.validateConfiguration(mock(KeycloakSession.class), mockRealm(), bearer))
            .doesNotThrowAnyException();
        assertThatCode(() ->
                factory.validateConfiguration(mock(KeycloakSession.class), mockRealm(), basic))
            .doesNotThrowAnyException();
    }

    // --- users-patch-changed-only: when the stored PATCH states are cleared ---

    private static ComponentModel diffModel(boolean changedOnly, String method, String endpoint) {
        var m = new ComponentModel();
        m.put(ScimSettings.ENDPOINT, endpoint);
        m.put(ScimSettings.USERS_PATCH_CHANGED_ONLY, String.valueOf(changedOnly));
        m.put(ScimSettings.USERS_UPDATE_METHOD, method);
        return m;
    }

    @Test
    void turningTheDiffOnClearsTheStates() {
        assertThat(ScimStorageProviderFactory.patchStatesAreStale(
            diffModel(false, "patch", "https://a"), diffModel(true, "patch", "https://a"))).isTrue();
        assertThat(ScimStorageProviderFactory.patchStatesAreStale(
            diffModel(true, "put", "https://a"), diffModel(true, "patch", "https://a"))).isTrue();
    }

    @Test
    void aNewEndpointClearsTheStates() {
        assertThat(ScimStorageProviderFactory.patchStatesAreStale(
            diffModel(true, "patch", "https://a"), diffModel(true, "patch", "https://b"))).isTrue();
    }

    @Test
    void anotherSaveKeepsTheStates() {
        assertThat(ScimStorageProviderFactory.patchStatesAreStale(
            diffModel(true, "patch", "https://a"), diffModel(true, "patch", "https://a"))).isFalse();
        assertThat(ScimStorageProviderFactory.patchStatesAreStale(
            diffModel(true, "patch", "https://a"), diffModel(false, "patch", "https://a"))).isFalse();
    }
}
