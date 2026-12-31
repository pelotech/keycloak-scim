package sh.libre.scim.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import dasniko.testcontainers.keycloak.KeycloakContainer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.representations.idm.RealmRepresentation;
import org.testcontainers.Testcontainers;
import org.testcontainers.images.builder.Transferable;
import sh.libre.scim.config.ScimSettings;

/**
 * The plugin sends through Keycloak's HTTP client, so it uses Keycloak's
 * truststore and host name check. This class runs its own Keycloak, which
 * trusts two test certificates, and three HTTPS servers:
 * <ul>
 *   <li>a trusted certificate for the right host name,</li>
 *   <li>a trusted certificate for another host name,</li>
 *   <li>a certificate that Keycloak does not trust.</li>
 * </ul>
 */
class ScimTlsIT extends IntegrationTestBase {

    private static final String HOST = "host.testcontainers.internal";
    private static final String PASSWORD = "changeit";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @TempDir
    static Path dir;

    private static WireMockServer trusted;
    private static WireMockServer wrongName;
    private static WireMockServer untrusted;
    private static KeycloakContainer tlsKeycloak;
    private static Keycloak tlsAdmin;

    /** Makes a self-signed certificate for a host name with keytool, and returns its keystore. */
    private static Path keystore(String alias, String hostName) throws Exception {
        Path store = dir.resolve(alias + ".p12");
        run("-genkeypair", "-alias", alias, "-keyalg", "RSA", "-keysize", "2048", "-validity", "2",
            "-dname", "CN=" + hostName, "-ext", "SAN=dns:" + hostName,
            "-keystore", store.toString(), "-storetype", "PKCS12", "-storepass", PASSWORD, "-keypass", PASSWORD);
        return store;
    }

    private static byte[] certificatePem(String alias) throws Exception {
        Path pem = dir.resolve(alias + ".pem");
        run("-exportcert", "-rfc", "-alias", alias, "-keystore", dir.resolve(alias + ".p12").toString(),
            "-storepass", PASSWORD, "-file", pem.toString());
        return Files.readAllBytes(pem);
    }

    private static void run(String... args) throws Exception {
        var command = new java.util.ArrayList<String>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
        command.addAll(List.of(args));
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String out = new String(process.getInputStream().readAllBytes());
        assertEquals(0, process.waitFor(), "keytool " + String.join(" ", args) + ": " + out);
    }

    private static WireMockServer httpsServer(Path keystore) {
        var server = new WireMockServer(options()
            .httpDisabled(true)
            .dynamicHttpsPort()
            .keystorePath(keystore.toString())
            .keystoreType("PKCS12")
            .keystorePassword(PASSWORD)
            .keyManagerPassword(PASSWORD));
        server.start();
        server.stubFor(get(urlPathEqualTo("/ServiceProviderConfig")).willReturn(aResponse()
            .withStatus(200)
            .withHeader("Content-Type", "application/scim+json")
            .withBody("{\"schemas\": [\"urn:ietf:params:scim:schemas:core:2.0:ServiceProviderConfig\"]}")));
        server.stubFor(get(urlPathEqualTo("/Users")).willReturn(aResponse()
            .withStatus(200)
            .withHeader("Content-Type", "application/scim+json")
            .withBody("{\"schemas\": [\"urn:ietf:params:scim:api:messages:2.0:ListResponse\"], "
                + "\"totalResults\": 0, \"Resources\": []}")));
        server.stubFor(post(urlPathEqualTo("/Users")).willReturn(aResponse()
            .withStatus(201)
            .withHeader("Content-Type", "application/scim+json")
            .withBody("{\"schemas\": [\"urn:ietf:params:scim:schemas:core:2.0:User\"], "
                + "\"id\": \"" + UUID.randomUUID() + "\", \"userName\": \"tls\"}")));
        // Must run before the Keycloak container starts.
        Testcontainers.exposeHostPorts(server.httpsPort());
        return server;
    }

    @BeforeAll
    static void startServers() throws Exception {
        trusted = httpsServer(keystore("trusted", HOST));
        wrongName = httpsServer(keystore("wrong-name", "other-host.invalid"));
        untrusted = httpsServer(keystore("untrusted", HOST));
        String trustedPem = "/opt/keycloak/conf/scim-trusted.pem";
        String wrongNamePem = "/opt/keycloak/conf/scim-wrong-name.pem";
        tlsKeycloak = newKeycloak()
            .withCopyToContainer(Transferable.of(certificatePem("trusted")), trustedPem)
            .withCopyToContainer(Transferable.of(certificatePem("wrong-name")), wrongNamePem)
            .withEnv("KC_TRUSTSTORE_PATHS", trustedPem + "," + wrongNamePem);
        tlsKeycloak.start();
        tlsAdmin = AdminClients.forContainer(tlsKeycloak);
    }

    @AfterAll
    static void stopServers() {
        if (tlsAdmin != null) {
            tlsAdmin.close();
        }
        if (tlsKeycloak != null) {
            tlsKeycloak.stop();
        }
        for (var server : new WireMockServer[] {trusted, wrongName, untrusted}) {
            if (server != null) {
                server.stop();
            }
        }
    }

    private record Tenant(String name, RealmResource realm, String componentId) {}

    private Tenant newTenant(WireMockServer server) {
        String name = "tls-" + UUID.randomUUID().toString().substring(0, 8);
        var rep = new RealmRepresentation();
        rep.setRealm(name);
        rep.setEnabled(true);
        tlsAdmin.realms().create(rep);
        RealmResource realm = tlsAdmin.realm(name);
        addScimStorageProvider(realm, cfg ->
            cfg.putSingle(ScimSettings.ENDPOINT, "https://" + HOST + ":" + server.httpsPort()));
        enableScimEventListener(realm);
        return new Tenant(name, realm, scimComponent(realm).getId());
    }

    private JsonNode testConnection(Tenant t) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(tlsKeycloak.getAuthServerUrl() + "/admin/realms/"
                + t.name() + "/scim/components/" + t.componentId() + "/test-connection"))
            .POST(HttpRequest.BodyPublishers.noBody())
            .header("Authorization", "Bearer " + tlsAdmin.tokenManager().getAccessTokenString())
            .build();
        var response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), "test-connection body was: " + response.body());
        return JSON.readTree(response.body());
    }

    @Test
    void aTrustedCertificateForTheHostPassesAndTheUserIsSent() throws Exception {
        var t = newTenant(trusted);

        var test = testConnection(t);
        assertTrue(test.path("ok").asBoolean(), "got: " + test);

        createAdminUser(t.realm(), "tls-ok", "tls-ok@test.local");
        await().atMost(20, SECONDS).untilAsserted(() ->
            trusted.verify(postRequestedFor(urlPathEqualTo("/Users"))));
    }

    @Test
    void aTrustedCertificateForAnotherHostIsATlsProblem() throws Exception {
        var t = newTenant(wrongName);

        var test = testConnection(t);

        assertEquals("tls", test.path("problem").asText(), "the host name check fails, got: " + test);
    }

    @Test
    void anUntrustedCertificateIsATlsProblem() throws Exception {
        var t = newTenant(untrusted);

        var test = testConnection(t);

        assertEquals("tls", test.path("problem").asText(), "got: " + test);
        assertEquals(0, untrusted.getAllServeEvents().size(), "no request gets past the handshake");
    }
}
