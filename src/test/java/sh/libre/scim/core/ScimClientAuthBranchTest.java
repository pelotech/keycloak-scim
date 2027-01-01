package sh.libre.scim.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.common.net.HttpHeaders;
import de.captaingoldfish.scim.sdk.common.resources.User;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.common.util.MultivaluedHashMap;
import org.keycloak.component.ComponentModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.vault.VaultStringSecret;
import org.keycloak.vault.VaultTranscriber;
import sh.libre.scim.wire.WireResult;

class ScimClientAuthBranchTest {

    @BeforeEach
    void setUp() {
        OAuthClientCredentialsTokenSource.resetCacheForTests();
    }

    @Test
    void clientCredentials_seedsBearerAuthHeaderFromTokenSource() {
        var model = componentModelFor("oauth-client-credentials");
        // Pre-seed the JVM-wide CACHE so construction does not attempt real HTTP.
        var preSeeded = new OAuthClientCredentialsTokenSource(
            model.getId(),
            OAuthConfig.from(model),
            cfg -> new OAuthClientCredentialsTokenSource.MintResult("Bearer eyJ.test", 300));
        // Calling currentAuthorizationHeader() populates the cache; ScimClient's own
        // OAuthClientCredentialsTokenSource will hit it instead of HttpTokenMinter.
        preSeeded.currentAuthorizationHeader();

        var client = new ScimClient(model, mock(KeycloakSession.class));

        assertThat(client.auth.headers().get(HttpHeaders.AUTHORIZATION)).isEqualTo("Bearer eyJ.test");
        assertThat(client.auth.tokenSource).isNotNull();
    }

    @Test
    void bearer_doesNotConstructTokenSource() {
        var model = new ComponentModel();
        var config = new MultivaluedHashMap<String, String>();
        config.putSingle("auth-method", "bearer");
        config.putSingle("auth-bearer-token", "static-token");
        config.putSingle("endpoint", "https://scim.example/scim/v2");
        config.putSingle("content-type", "application/scim+json");
        model.setConfig(config);
        model.setId("comp-bearer");

        var client = new ScimClient(model, sessionWithVault(Map.of()));

        assertThat(client.auth.headers().get(HttpHeaders.AUTHORIZATION)).isEqualTo("Bearer static-token");
        assertThat(client.auth.tokenSource).isNull();
    }

    @Test
    void basicAuth_buildsHeaderFromConfiguredCredentials() {
        var model = new ComponentModel();
        var config = new MultivaluedHashMap<String, String>();
        config.putSingle("auth-method", "basic");
        config.putSingle("auth-basic-username", "scim-user");
        config.putSingle("auth-basic-password", "s3cr3t");
        config.putSingle("endpoint", "https://scim.example/scim/v2");
        config.putSingle("content-type", "application/scim+json");
        model.setConfig(config);
        model.setId("comp-basic");

        var client = new ScimClient(model, sessionWithVault(Map.of()));

        String expected = "Basic " + Base64.getEncoder()
            .encodeToString("scim-user:s3cr3t".getBytes(StandardCharsets.UTF_8));
        assertThat(client.auth.headers().get(HttpHeaders.AUTHORIZATION)).isEqualTo(expected);
    }

    /** The literal header the SCIM SDK's BasicAuth sent for these credentials: UTF-8, then Base64. */
    @Test
    void basicAuth_matchesTheHeaderTheSdkSentForNonAsciiCredentials() {
        var model = new ComponentModel();
        var config = new MultivaluedHashMap<String, String>();
        config.putSingle("auth-method", "basic");
        config.putSingle("auth-basic-username", "jos\u00e9");
        config.putSingle("auth-basic-password", "p\u00e4ss:w\u00f6rd");
        config.putSingle("endpoint", "https://scim.example/scim/v2");
        config.putSingle("content-type", "application/scim+json");
        model.setConfig(config);
        model.setId("comp-basic-utf8");

        var client = new ScimClient(model, sessionWithVault(Map.of()));

        assertThat(client.auth.headers().get(HttpHeaders.AUTHORIZATION))
            .isEqualTo("Basic am9zw6k6cMOkc3M6d8O2cmQ=");
    }

    @Test
    @SuppressWarnings("unchecked")
    void sendWithAuthRefresh_retriesOnceOn401() {
        OAuthClientCredentialsTokenSource.resetCacheForTests();
        var model = componentModelFor("oauth-client-credentials");

        // Use a counting minter injected directly — no HTTP calls.
        var callCount = new AtomicInteger();
        var ts = new OAuthClientCredentialsTokenSource(
            model.getId(),
            OAuthConfig.from(model),
            cfg -> {
                int n = callCount.incrementAndGet();
                return n == 1
                    ? new OAuthClientCredentialsTokenSource.MintResult("Bearer eyJ.first", 300)
                    : new OAuthClientCredentialsTokenSource.MintResult("Bearer eyJ.second", 300);
            });

        // Use the test constructor to inject the stub token source directly.
        var client = new ScimClient(model, mock(KeycloakSession.class), ts);

        var attempts = new AtomicInteger();

        WireResult<User> r401 = new WireResult.Rejected<>(401, null, "");
        WireResult<User> r201 = new WireResult.Rejected<>(201, null, "");

        Supplier<WireResult<User>> op = () -> {
            int n = attempts.incrementAndGet();
            return n == 1 ? r401 : r201;
        };

        var result = client.auth.sendWithAuthRefresh(op, WireResult::status);

        assertThat(attempts.get()).isEqualTo(2);
        assertThat(result.status()).isEqualTo(201);
    }

    @Test
    @SuppressWarnings("unchecked")
    void sendWithAuthRefresh_retriesOnceOn403() {
        OAuthClientCredentialsTokenSource.resetCacheForTests();
        var model = componentModelFor("oauth-client-credentials");

        var callCount = new AtomicInteger();
        var ts = new OAuthClientCredentialsTokenSource(
            model.getId(),
            OAuthConfig.from(model),
            cfg -> {
                int n = callCount.incrementAndGet();
                return n == 1
                    ? new OAuthClientCredentialsTokenSource.MintResult("Bearer eyJ.first", 300)
                    : new OAuthClientCredentialsTokenSource.MintResult("Bearer eyJ.second", 300);
            });

        var client = new ScimClient(model, mock(KeycloakSession.class), ts);

        var attempts = new AtomicInteger();

        WireResult<User> r403 = new WireResult.Rejected<>(403, null, "");
        WireResult<User> r201 = new WireResult.Rejected<>(201, null, "");

        Supplier<WireResult<User>> op = () -> {
            int n = attempts.incrementAndGet();
            return n == 1 ? r403 : r201;
        };

        var result = client.auth.sendWithAuthRefresh(op, WireResult::status);

        assertThat(attempts.get()).isEqualTo(2);
        assertThat(result.status()).isEqualTo(201);
    }

    @Test
    @SuppressWarnings("unchecked")
    void sendWithAuthRefresh_noTokenSource_doesNotRetry() {
        var model = new ComponentModel();
        var config = new MultivaluedHashMap<String, String>();
        config.putSingle("auth-method", "bearer");
        config.putSingle("auth-bearer-token", "tok");
        config.putSingle("endpoint", "https://scim.example/scim/v2");
        config.putSingle("content-type", "application/scim+json");
        model.setConfig(config);
        model.setId("comp-bearer2");

        var client = new ScimClient(model, sessionWithVault(Map.of()));

        var attempts = new AtomicInteger();
        WireResult<User> r401 = new WireResult.Rejected<>(401, null, "");

        Supplier<WireResult<User>> op = () -> {
            attempts.incrementAndGet();
            return r401;
        };

        var result = client.auth.sendWithAuthRefresh(op, WireResult::status);

        // Without a token source, no retry — exactly one invocation.
        assertThat(attempts.get()).isEqualTo(1);
        assertThat(result.status()).isEqualTo(401);
    }

    @Test
    void bearer_vaultReference_sendsTheVaultValue() {
        var model = bearerModel("${vault.scim-token}");

        var client = new ScimClient(model, sessionWithVault(Map.of("scim-token", "from-vault")));

        assertThat(client.auth.headers().get(HttpHeaders.AUTHORIZATION)).isEqualTo("Bearer from-vault");
    }

    @Test
    void basic_vaultReference_sendsTheVaultValue() {
        var model = new ComponentModel();
        var config = new MultivaluedHashMap<String, String>();
        config.putSingle("auth-method", "basic");
        config.putSingle("auth-basic-username", "scim-user");
        config.putSingle("auth-basic-password", "${vault.scim-pass}");
        config.putSingle("endpoint", "https://scim.example/scim/v2");
        model.setConfig(config);
        model.setId("comp-basic-vault");

        var client = new ScimClient(model, sessionWithVault(Map.of("scim-pass", "pw")));

        String expected = "Basic " + Base64.getEncoder()
            .encodeToString("scim-user:pw".getBytes(StandardCharsets.UTF_8));
        assertThat(client.auth.headers().get(HttpHeaders.AUTHORIZATION)).isEqualTo(expected);
    }

    @Test
    void bearer_missingVaultKey_failsWithTheSettingKeyAndNoSecret() {
        var model = bearerModel("${vault.missing}");
        var session = sessionWithVault(Map.of("other", "hunter2"));

        assertThatThrownBy(() -> new ScimClient(model, session))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("auth-bearer-token")
            .hasMessageContaining("${vault.missing}")
            .hasMessageNotContaining("hunter2");
    }

    @Test
    void resolveSecret_plainValueComesBackUnchanged() {
        var session = sessionWithVault(Map.of());
        assertThat(ScimAuthHeaders.resolveSecret(session, "auth-bearer-token", "plain")).isEqualTo("plain");
        assertThat(ScimAuthHeaders.resolveSecret(session, "auth-bearer-token", null)).isNull();
    }

    @Test
    void resolveSecret_closesTheVaultSecret() {
        var closed = new AtomicInteger();
        var session = mock(KeycloakSession.class);
        var vault = mock(VaultTranscriber.class);
        when(session.vault()).thenReturn(vault);
        when(vault.getStringSecret(any())).thenReturn(new VaultStringSecret() {
            @Override public Optional<String> get() { return Optional.of("v"); }
            @Override public void close() { closed.incrementAndGet(); }
        });

        ScimAuthHeaders.resolveSecret(session, "auth-bearer-token", "${vault.k}");

        assertThat(closed.get()).isEqualTo(1);
    }

    @Test
    void oauth_resolvesTheClientSecretForEachMintAndDoesNotKeepIt() {
        var vault = new HashMap<String, String>(Map.of("oauth-secret", "first"));
        var session = sessionWithVault(vault);
        var seen = new ArrayList<String>();
        var cfg = new OAuthConfig("https://idp.example/token", "id", "${vault.oauth-secret}", null);
        var ts = new OAuthClientCredentialsTokenSource("comp-oauth-vault", cfg,
            ScimAuthHeaders.resolvingClientSecret(session, c -> {
                seen.add(c.clientSecret());
                return new OAuthClientCredentialsTokenSource.MintResult("Bearer t" + seen.size(), 300);
            }));

        ts.currentAuthorizationHeader();
        ts.currentAuthorizationHeader(); // cached token: no new mint
        vault.put("oauth-secret", "second");
        ts.invalidate();
        ts.currentAuthorizationHeader();

        assertThat(seen).containsExactly("first", "second");
    }

    @Test
    void oauth_missingVaultKey_failsTheMintWithTheSettingKey() {
        var session = sessionWithVault(Map.of());
        var cfg = new OAuthConfig("https://idp.example/token", "id", "${vault.gone}", null);
        var ts = new OAuthClientCredentialsTokenSource("comp-oauth-missing", cfg,
            ScimAuthHeaders.resolvingClientSecret(session,
                c -> new OAuthClientCredentialsTokenSource.MintResult("Bearer x", 300)));

        assertThatThrownBy(ts::currentAuthorizationHeader)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("auth-oauth-client-secret");
    }

    static ComponentModel bearerModel(String token) {
        var model = new ComponentModel();
        var config = new MultivaluedHashMap<String, String>();
        config.putSingle("auth-method", "bearer");
        config.putSingle("auth-bearer-token", token);
        config.putSingle("endpoint", "https://scim.example/scim/v2");
        model.setConfig(config);
        model.setId("comp-bearer-vault");
        return model;
    }

    /** A session whose vault acts like Keycloak's: a reference is looked up, any other value comes back as is. */
    static KeycloakSession sessionWithVault(Map<String, String> entries) {
        var session = mock(KeycloakSession.class);
        var vault = mock(VaultTranscriber.class);
        when(session.vault()).thenReturn(vault);
        when(vault.getStringSecret(any())).thenAnswer(inv -> {
            String value = inv.getArgument(0);
            var m = java.util.regex.Pattern.compile("^\\$\\{vault\\.(.+?)}$").matcher(value);
            Optional<String> v = m.matches() ? Optional.ofNullable(entries.get(m.group(1))) : Optional.of(value);
            return new VaultStringSecret() {
                @Override public Optional<String> get() { return v; }
                @Override public void close() { }
            };
        });
        return session;
    }

    static ComponentModel componentModelFor(String authMethod) {
        var m = new ComponentModel();
        var config = new MultivaluedHashMap<String, String>();
        config.putSingle("auth-method", authMethod);
        config.putSingle("auth-oauth-client-id", "id");
        config.putSingle("auth-oauth-client-secret", "secret");
        config.putSingle("auth-oauth-token-url", "https://kc.example/realms/main/protocol/openid-connect/token");
        config.putSingle("endpoint", "https://scim.example/scim/v2");
        config.putSingle("content-type", "application/scim+json");
        m.setConfig(config);
        m.setId("comp-1");
        return m;
    }
}
