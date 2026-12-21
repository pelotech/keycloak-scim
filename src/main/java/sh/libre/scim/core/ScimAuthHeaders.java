package sh.libre.scim.core;

import sh.libre.scim.config.ScimSettings;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;

import org.keycloak.component.ComponentModel;
import org.keycloak.connections.httpclient.HttpClientProvider;
import org.keycloak.models.KeycloakSession;

import com.google.common.net.HttpHeaders;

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
        this(model, buildTokenSourceFromModel(model, session));
    }

    // package-private for tests: inject an explicit token source (stub minter)
    // so unit tests avoid real HTTP.
    ScimAuthHeaders(ComponentModel model, OAuthClientCredentialsTokenSource tokenSource) {
        this.tokenSource = tokenSource;
        var s = ScimSettings.of(model);

        if (tokenSource != null) {
            defaultHeaders.put(HttpHeaders.AUTHORIZATION, tokenSource.currentAuthorizationHeader());
        } else {
            switch (s.authMethod()) {
                case BEARER -> defaultHeaders.put(HttpHeaders.AUTHORIZATION,
                    BearerAuthentication(s.bearerToken()));
                case BASIC -> defaultHeaders.put(HttpHeaders.AUTHORIZATION,
                    BasicAuthentication(s.basicUsername(), s.basicPassword()));
                default -> { }
            }
        }

        defaultHeaders.put(HttpHeaders.CONTENT_TYPE, s.contentType());
    }

    private static OAuthClientCredentialsTokenSource buildTokenSourceFromModel(ComponentModel model,
            KeycloakSession session) {
        if (ScimSettings.of(model).authMethod() == ScimSettings.AuthMethod.OAUTH_CLIENT_CREDENTIALS) {
            return new OAuthClientCredentialsTokenSource(
                model.getId(),
                OAuthConfig.from(model),
                new OAuthClientCredentialsTokenSource.HttpTokenMinter(model.getId(),
                    () -> session.getProvider(HttpClientProvider.class).getHttpClient()));
        }
        return null;
    }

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
