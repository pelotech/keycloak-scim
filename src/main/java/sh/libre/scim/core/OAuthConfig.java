package sh.libre.scim.core;

import sh.libre.scim.config.ScimSettings;
import org.keycloak.component.ComponentModel;

public record OAuthConfig(String tokenEndpoint, String clientId, String clientSecret, String scope) {
    public static OAuthConfig from(ComponentModel model) {
        var s = ScimSettings.of(model);
        return new OAuthConfig(
            s.oauthTokenUrl(), s.oauthClientId(), s.oauthClientSecret(), s.oauthScope());
    }
}
