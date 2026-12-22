package sh.libre.scim.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import dasniko.testcontainers.keycloak.KeycloakContainer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.common.util.MultivaluedHashMap;
import org.keycloak.representations.idm.RealmRepresentation;
import org.testcontainers.images.builder.Transferable;
import sh.libre.scim.config.ScimSettings;

/**
 * The secret settings accept a Keycloak vault reference. This class runs its
 * own Keycloak with the file vault on. The file vault reads the file
 * {@code <realm>_<key>} in the vault directory, with each {@code _} in the
 * realm and the key written as {@code __}. It reads the file on each lookup,
 * so a test can add a file after the container starts.
 */
class ScimVaultIT extends IntegrationTestBase {

    private static final String VAULT_DIR = "/opt/keycloak/vault";

    private static KeycloakContainer vaultKeycloak;
    private static Keycloak vaultAdmin;

    @BeforeAll
    static void startVaultKeycloak() {
        vaultKeycloak = new KeycloakContainer(KEYCLOAK_IMAGE)
            .withProviderLibsFrom(List.of(PLUGIN_JAR))
            .withNetwork(network)
            .withEnv("KC_VAULT", "file")
            .withEnv("KC_VAULT_DIR", VAULT_DIR)
            // The file vault stops startup when its directory does not exist.
            .withCopyToContainer(Transferable.of("unused"), VAULT_DIR + "/unused");
        vaultKeycloak.start();
        vaultAdmin = AdminClients.forContainer(vaultKeycloak);
    }

    @AfterAll
    static void stopVaultKeycloak() {
        if (vaultAdmin != null) {
            vaultAdmin.close();
        }
        if (vaultKeycloak != null) {
            vaultKeycloak.stop();
        }
    }

    /** A realm whose name has an underscore, so the file name needs the escape. */
    private RealmResource newRealm(Consumer<MultivaluedHashMap<String, String>> scimConfig) {
        String name = "vault_" + UUID.randomUUID().toString().substring(0, 8);
        var rep = new RealmRepresentation();
        rep.setRealm(name);
        rep.setEnabled(true);
        vaultAdmin.realms().create(rep);
        RealmResource realm = vaultAdmin.realm(name);
        addScimStorageProvider(realm, scimConfig);
        enableScimEventListener(realm);
        return realm;
    }

    private static void putVaultSecret(RealmResource realm, String key, String secret) {
        String file = realm.toRepresentation().getRealm().replace("_", "__") + "_" + key.replace("_", "__");
        vaultKeycloak.copyFileToContainer(
            Transferable.of(secret.getBytes(StandardCharsets.UTF_8)), VAULT_DIR + "/" + file);
    }

    @Test
    void aBearerTokenReferenceSendsTheVaultValue() {
        stubScimUserCreateOk();
        var realm = newRealm(cfg -> {
            cfg.putSingle(ScimSettings.AUTH_METHOD, "bearer");
            cfg.putSingle(ScimSettings.AUTH_BEARER_TOKEN, "${vault.scim_token}");
        });
        putVaultSecret(realm, "scim_token", "token-from-vault");

        createAdminUser(realm, "vault-bearer", "vault-bearer@test.local");

        await().atMost(20, SECONDS).untilAsserted(() ->
            wireMock.verify(postRequestedFor(urlPathEqualTo("/Users"))
                .withRequestBody(matchingJsonPath("$.userName", equalTo("vault-bearer")))
                .withHeader("Authorization", equalTo("Bearer token-from-vault"))));
    }

    @Test
    void anOAuthClientSecretReferenceSendsTheVaultValueToTheTokenEndpoint() {
        stubScimUserCreateOk();
        wireMock.stubFor(post(urlPathEqualTo("/token")).willReturn(aResponse()
            .withStatus(200)
            .withHeader("Content-Type", "application/json")
            .withBody("{\"access_token\":\"minted\",\"token_type\":\"Bearer\",\"expires_in\":300}")));
        var realm = newRealm(cfg -> {
            cfg.putSingle(ScimSettings.AUTH_METHOD, "oauth-client-credentials");
            cfg.putSingle(ScimSettings.AUTH_OAUTH_TOKEN_URL,
                "http://host.testcontainers.internal:" + wireMock.port() + "/token");
            cfg.putSingle(ScimSettings.AUTH_OAUTH_CLIENT_ID, "scim-client");
            cfg.putSingle(ScimSettings.AUTH_OAUTH_CLIENT_SECRET, "${vault.oauth-secret}");
        });
        putVaultSecret(realm, "oauth-secret", "secret-from-vault");

        createAdminUser(realm, "vault-oauth", "vault-oauth@test.local");

        String basic = "Basic " + Base64.getEncoder()
            .encodeToString("scim-client:secret-from-vault".getBytes(StandardCharsets.UTF_8));
        await().atMost(20, SECONDS).untilAsserted(() -> {
            wireMock.verify(postRequestedFor(urlPathEqualTo("/token"))
                .withHeader("Authorization", equalTo(basic)));
            wireMock.verify(postRequestedFor(urlPathEqualTo("/Users"))
                .withRequestBody(matchingJsonPath("$.userName", equalTo("vault-oauth")))
                .withHeader("Authorization", equalTo("Bearer minted")));
        });
    }

    @Test
    void aMissingVaultKeyFailsWithTheSettingKeyAndSendsNothing() {
        stubScimUserCreateOk();
        var realm = newRealm(cfg -> {
            cfg.putSingle(ScimSettings.AUTH_METHOD, "bearer");
            cfg.putSingle(ScimSettings.AUTH_BEARER_TOKEN, "${vault.not-there}");
        });

        createAdminUser(realm, "vault-missing", "vault-missing@test.local");

        await().atMost(20, SECONDS).untilAsserted(() -> assertTrue(
            vaultKeycloak.getLogs().contains(
                "auth-bearer-token: the Keycloak vault has no value for the reference ${vault.not-there}"),
            "expected the error that names the setting"));
        assertFalse(wireMock.getAllServeEvents().stream()
                .anyMatch(e -> e.getRequest().getBodyAsString().contains("vault-missing")),
            "no request may carry the reference as a credential");
    }
}
