package sh.libre.scim.core;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.BinaryOperator;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;
import java.util.regex.Pattern;

import org.keycloak.component.ComponentModel;
import org.keycloak.connections.httpclient.HttpClientProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.vault.VaultStringSecret;

import com.google.common.net.HttpHeaders;
import sh.libre.scim.config.ScimSettings;

/**
 * Owns the outbound-auth concern for a {@link ScimClient}: the HTTP headers
 * for each SCIM request, and the token-refresh-on-401/403 retry for
 * {@code CLIENT_CREDENTIALS} mode.
 *
 * <p>{@link #headers()} returns the live map instance (NOT a copy): the
 * client's {@code KeycloakWireTransport} reads it on each request, and
 * {@link #refreshAuthHeader()} mutates that same instance so a re-minted token
 * is picked up on the retry. Returning a defensive copy here would silently
 * break token refresh.
 */
class ScimAuthHeaders {

    private final Map<String, String> defaultHeaders = new HashMap<>();
    final OAuthClientCredentialsTokenSource tokenSource;

    ScimAuthHeaders(ComponentModel model, KeycloakSession session) {
        this(model, buildTokenSourceFromModel(model, session),
            (key, value) -> resolveSecret(session, key, value));
    }

    // package-private for tests: inject an explicit token source (stub minter)
    // so unit tests avoid real HTTP. Secrets are used as stored.
    ScimAuthHeaders(ComponentModel model, OAuthClientCredentialsTokenSource tokenSource) {
        this(model, tokenSource, (key, value) -> value);
    }

    private ScimAuthHeaders(ComponentModel model, OAuthClientCredentialsTokenSource tokenSource,
            BinaryOperator<String> secret) {
        this.tokenSource = tokenSource;
        var s = ScimSettings.of(model);

        if (tokenSource != null) {
            defaultHeaders.put(HttpHeaders.AUTHORIZATION, tokenSource.currentAuthorizationHeader());
        } else {
            switch (s.authMethod()) {
                case BEARER -> defaultHeaders.put(HttpHeaders.AUTHORIZATION,
                    BearerAuthentication(secret.apply(ScimSettings.AUTH_BEARER_TOKEN, s.bearerToken())));
                case BASIC -> defaultHeaders.put(HttpHeaders.AUTHORIZATION,
                    BasicAuthentication(s.basicUsername(), secret.apply(ScimSettings.AUTH_BASIC_PASSWORD, s.basicPassword())));
                default -> { }
            }
        }

        defaultHeaders.put(HttpHeaders.CONTENT_TYPE, s.contentType());
    }

    private static OAuthClientCredentialsTokenSource buildTokenSourceFromModel(ComponentModel model,
            KeycloakSession session) {
        if (ScimSettings.of(model).authMethod() == ScimSettings.AuthMethod.OAUTH_CLIENT_CREDENTIALS) {
            var http = new OAuthClientCredentialsTokenSource.HttpTokenMinter(model.getId(),
                () -> session.getProvider(HttpClientProvider.class).getHttpClient());
            return new OAuthClientCredentialsTokenSource(model.getId(), OAuthConfig.from(model),
                resolvingClientSecret(session, http));
        }
        return null;
    }

    /**
     * Wraps {@code minter} so that each mint resolves the client secret. The
     * token source keeps the stored value, so it never holds a vault secret.
     */
    static OAuthClientCredentialsTokenSource.TokenMinter resolvingClientSecret(KeycloakSession session,
            OAuthClientCredentialsTokenSource.TokenMinter minter) {
        return cfg -> minter.mint(cfg.withClientSecret(
            resolveSecret(session, ScimSettings.AUTH_OAUTH_CLIENT_SECRET, cfg.clientSecret())));
    }

    /**
     * Returns the secret for a stored value. A vault reference such as
     * {@code ${vault.scim-token}} is read from the Keycloak vault. Any other
     * value comes back unchanged.
     *
     * @throws IllegalStateException when the value is a vault reference and the
     *     vault has no value for it. The message names the setting and the
     *     reference, never a secret.
     */
    static String resolveSecret(KeycloakSession session, String key, String value) {
        if (value == null) {
            return null;
        }
        try (VaultStringSecret s = session.vault().getStringSecret(value)) {
            Optional<String> v = s.get();
            if (v.isPresent()) {
                return v.get();
            }
        }
        // Keycloak's own callers send the raw value here. We do not: it would send the reference as a credential.
        if (VAULT_REFERENCE.matcher(value).matches()) {
            throw new IllegalStateException(
                key + ": the Keycloak vault has no value for the reference " + value);
        }
        return value;
    }

    // The same pattern as Keycloak's DefaultVaultTranscriber.
    private static final Pattern VAULT_REFERENCE = Pattern.compile("^\\$\\{vault\\.(.+?)}$");

    Map<String, String> headers() {
        return defaultHeaders;
    }

    // The same value the SCIM SDK sent: user:password in UTF-8, Base64.
    protected String BasicAuthentication(String username, String password) {
        return "Basic " + Base64.getEncoder()
            .encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    protected String BearerAuthentication(String token) {
        return "Bearer " + token;
    }

    private void refreshAuthHeader() {
        assert tokenSource != null;
        defaultHeaders.put(HttpHeaders.AUTHORIZATION, tokenSource.currentAuthorizationHeader());
    }

    /** Runs {@code op}. On a 401 or 403, gets a new token and runs it once more. */
    <R> R sendWithAuthRefresh(Supplier<R> op, ToIntFunction<R> statusOf) {
        if (tokenSource == null) {
            return op.get();
        }
        refreshAuthHeader();
        R r = op.get();
        int status = statusOf.applyAsInt(r);
        if (status == 401 || status == 403) {
            tokenSource.invalidate();
            refreshAuthHeader();
            r = op.get();
        }
        return r;
    }
}
