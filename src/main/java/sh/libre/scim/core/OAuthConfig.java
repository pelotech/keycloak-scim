package sh.libre.scim.core;

import org.keycloak.component.ComponentModel;
import sh.libre.scim.config.ScimSettings;
import sh.libre.scim.config.ScimSettings.OAuthClientAuth;

/**
 * OAuth settings. {@code clientSecret} is the stored value: a vault reference stays unresolved here.
 * When {@code tokenEndpoint} is blank, the minter finds it from {@code issuerUrl} by discovery.
 */
public record OAuthConfig(String tokenEndpoint, String clientId, String clientSecret, String scope,
        String issuerUrl, OAuthClientAuth clientAuth) {
    public static OAuthConfig from(ComponentModel model) {
        var s = ScimSettings.of(model);
        return new OAuthConfig(s.oauthTokenUrl(), s.oauthClientId(), s.oauthClientSecret(), s.oauthScope(),
            s.oauthIssuerUrl(), s.oauthClientAuth());
    }

    /** A fixed token endpoint and client_secret_basic. */
    OAuthConfig(String tokenEndpoint, String clientId, String clientSecret, String scope) {
        this(tokenEndpoint, clientId, clientSecret, scope, null, OAuthClientAuth.BASIC);
    }

    public OAuthConfig withClientSecret(String secret) {
        return new OAuthConfig(tokenEndpoint, clientId, secret, scope, issuerUrl, clientAuth);
    }
}
