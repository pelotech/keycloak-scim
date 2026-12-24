package sh.libre.scim.integration;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.common.util.MultivaluedHashMap;
import org.keycloak.representations.idm.ClientRepresentation;
import org.keycloak.representations.idm.ClientScopeRepresentation;
import org.keycloak.representations.idm.ComponentRepresentation;
import org.keycloak.representations.idm.RealmRepresentation;

import java.net.URL;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * End-to-end integration tests for the CLIENT_CREDENTIALS auth mode.
 *
 * <p>The scaffold sets up a real Keycloak service-account client in the
 * test realm. The SCIM provider component is configured to use that
 * client's credentials to obtain tokens from Keycloak's own token
 * endpoint. WireMock acts as the SCIM sink and captures outbound
 * requests including the Authorization header.
 *
 * <p>Scaffold and sanity check: {@link #harnessLoadsAndComponentConfiguresCleanly}.
 * <p>JWT verification happy path: {@link #clientCredentialsHappyPath_jwtMintedAndVerifiable}.
 * <p>Token cache reused across subsequent events: {@link #cachedAcrossSubsequentEvents}.
 * <p>Bulk-import workers share the token cache: {@link #cachedAcrossAsyncWorkers}.
 * <p>Token re-minted after expires_in elapses: {@link #expiryTriggersRefresh}.
 * <p>SCIM 401 triggers cache invalidation and retry: {@link #scim401TriggersRefreshAndRetry}.
 * <p>Token endpoint outage fails the operation, plugin survives: {@link #tokenEndpointDown_eventFailsButPluginSurvives}.
 * <p>oauth-scope round-trips into the JWT scope claim: {@link #scopeForwardedToTokenEndpoint}.
 * <p>The issuer URL finds the token endpoint by discovery: {@link #issuerUrlFindsTheTokenEndpointByDiscovery}.
 * <p>client_secret_post gets a token: {@link #clientSecretPostGetsAToken}.
 */
class ScimOidcAuthIT extends IntegrationTestBase {

    // Stable identifiers for the service-account client created in each test's realm.
    private static final String SA_CLIENT_ID = "scim-pusher";
    private static final String SA_CLIENT_SECRET = "test-fixture-secret";

    // Per-test state set up in @BeforeEach.
    private String realmName;
    private RealmResource realm;
    private String scimComponentId;

    // Lazily loaded once per test method; cleared in @BeforeEach via the field reset.
    private JWKSet cachedJwkSet;

    @BeforeEach
    void setUpRealmAndComponent() {
        realmName = "oidc-" + UUID.randomUUID().toString().substring(0, 8);
        var realmRep = new RealmRepresentation();
        realmRep.setRealm(realmName);
        realmRep.setEnabled(true);
        admin().realms().create(realmRep);
        realm = admin().realm(realmName);

        createServiceAccountClient(realm);

        scimComponentId = addScimClientCredentialsProvider(realm, internalTokenEndpoint());
        enableScimEventListener(realm);
        cachedJwkSet = null;
    }

    /**
     * Sanity check: the scaffold's realm, service-account client, and
     * SCIM provider component all configure cleanly.
     */
    @Test
    void harnessLoadsAndComponentConfiguresCleanly() {
        // SCIM provider component has oauth-client-credentials auth-method and correct client-id.
        var componentRep = realm.components().component(scimComponentId).toRepresentation();
        assertThat(componentRep.getConfig().getFirst("auth-method")).isEqualTo("oauth-client-credentials");
        assertThat(componentRep.getConfig().getFirst("auth-oauth-client-id")).isEqualTo(SA_CLIENT_ID);

        // Service-account client exists in the realm with the right config.
        List<ClientRepresentation> clients = realm.clients().findByClientId(SA_CLIENT_ID);
        assertThat(clients).hasSize(1);
        ClientRepresentation saClient = clients.get(0);
        assertThat(saClient.isServiceAccountsEnabled()).isTrue();
        assertThat(saClient.getClientAuthenticatorType()).isEqualTo("client-secret");
    }

    /**
     * Happy-path: Keycloak mints a real JWT for the service-account client,
     * the plugin forwards it as the Bearer header on the SCIM POST, and we
     * verify the JWT's signature against the realm's JWKS plus key claims.
     *
     * <p>This closes the live-Keycloak-token-endpoint gap: a JWT minted here
     * would be accepted by any downstream JWKS-verifying receiver configured
     * with the same realm's public keys.
     */
    @Test
    void clientCredentialsHappyPath_jwtMintedAndVerifiable() throws Exception {
        // Stub the SCIM /Users endpoint to accept creates.
        wireMock.stubFor(post(urlPathEqualTo("/Users"))
            .willReturn(aResponse()
                .withStatus(201)
                .withHeader("Content-Type", "application/scim+json")
                .withBody("""
                    {
                      "id": "%s",
                      "userName": "placeholder",
                      "displayName": "placeholder",
                      "active": true,
                      "schemas": ["urn:ietf:params:scim:schemas:core:2.0:User"]
                    }""".formatted(UUID.randomUUID()))));

        // Trigger an admin user create — the SCIM event listener will fire
        // and the plugin will call the token endpoint, then POST to WireMock.
        createAdminUser(realm, "alice-jwt", "alice-jwt@test.local");

        // Wait until WireMock sees the SCIM POST for this user.
        awaitUserPostFor("alice-jwt");

        // Pull the Authorization header from the captured SCIM request.
        var scimRequests = wireMock.findAll(
            postRequestedFor(urlPathEqualTo("/Users"))
                .withRequestBody(matchingJsonPath("$.userName", equalTo("alice-jwt"))));
        assertThat(scimRequests).isNotEmpty();
        String authHeader = scimRequests.get(0).getHeader("Authorization");
        assertThat(authHeader).startsWith("Bearer ");
        String jwt = authHeader.substring("Bearer ".length());

        // Fetch the realm's JWKS from the external (test-JVM-accessible) URL.
        // keycloak().getAuthServerUrl() is the externally-mapped URL the test JVM uses.
        var claims = verifyJwtAgainstRealmJwks(jwt);

        // Verify key claims that a downstream receiver would check.
        assertThat(claims.getStringClaim("azp")).isEqualTo(SA_CLIENT_ID);
        // The issuer in the JWT is derived from the URL the plugin used when
        // calling the token endpoint (http://localhost:8080/realms/{realm}).
        // We assert structural correctness rather than a hard-coded base URL,
        // since Keycloak in dev mode reflects the Host header as the issuer.
        assertThat(claims.getIssuer()).endsWith("/realms/" + realmName);
        // Require at least 10s of remaining lifetime — catches any accidental
        // misconfiguration of the token lifespan (Keycloak default is 5 min).
        assertThat(claims.getExpirationTime())
            .isAfter(new Date(System.currentTimeMillis() + 10_000));
    }

    /**
     * Token cache is reused across subsequent SCIM events.
     *
     * <p>With a WireMock token endpoint returning a long-lived token,
     * two sequential admin-user creates must share the same bearer —
     * exactly one token POST, two SCIM POSTs carrying identical auth headers.
     */
    @Test
    void cachedAcrossSubsequentEvents() {
        String stubPath = "/oauth/token-cached";
        wireMock.stubFor(post(urlEqualTo(stubPath)).willReturn(okJson(
            "{\"access_token\":\"eyJ.cached\",\"token_type\":\"Bearer\",\"expires_in\":300}")));
        useWireMockTokenEndpoint(stubPath);

        // Stub the SCIM sink.
        stubScimUserCreateOk();

        createAdminUser(realm, "bob-1", "bob1@test.local");
        awaitUserPostFor("bob-1");
        createAdminUser(realm, "bob-2", "bob2@test.local");
        awaitUserPostFor("bob-2");

        // Exactly one /token POST; both /Users POSTs share the cached bearer.
        wireMock.verify(1, postRequestedFor(urlEqualTo(stubPath)));
        wireMock.verify(2, postRequestedFor(urlPathMatching("/Users.*"))
            .withHeader("Authorization", equalTo("Bearer eyJ.cached")));
    }

    /**
     * Concurrent async workers from LDAP full sync share the token cache.
     *
     * <p>With N=2 LDAP users (the seed file has alice + bob), triggering a full
     * sync fans out via {@code ScimDispatcher.runAsync}. Despite concurrent dispatch,
     * only one token POST should happen because the per-componentId lock in
     * {@code OAuthClientCredentialsTokenSource} serializes mints.
     */
    @Test
    void cachedAcrossAsyncWorkers() throws Exception {
        String stubPath = "/oauth/token-async";
        wireMock.stubFor(post(urlEqualTo(stubPath)).willReturn(okJson(
            "{\"access_token\":\"eyJ.async\",\"token_type\":\"Bearer\",\"expires_in\":300}")));
        useWireMockTokenEndpoint(stubPath);

        // Stub the SCIM sink.
        stubScimUserCreateOk();

        // Add LDAP federation (seed has alice + bob = 2 users).
        String ldapId = addLdapFederation(realm);
        addLdapAttributeMapper(realm, ldapId, "email", "email", "mail");
        addLdapAttributeMapper(realm, ldapId, "firstName", "firstName", "givenName");
        addLdapAttributeMapper(realm, ldapId, "lastName", "lastName", "sn");
        attachScimMapper(realm, ldapId);

        // Trigger full sync; the async dispatcher fans out one task per user.
        triggerFullSync(realm, ldapId);

        // Wait for both SCIM POSTs.
        awaitScimPostCount(2);

        // One token mint despite two concurrent SCIM POSTs.
        wireMock.verify(1, postRequestedFor(urlEqualTo(stubPath)));
        wireMock.verify(2, postRequestedFor(urlPathMatching("/Users.*"))
            .withHeader("Authorization", equalTo("Bearer eyJ.async")));
    }

    /**
     * Token is re-minted after {@code expires_in} elapses.
     *
     * <p>With {@code expires_in=1}, the skew logic computes
     * {@code refreshAt = now + max(0, 1 - 30) = now}, so every call to
     * {@code currentAuthorizationHeader()} mints a fresh token (the cache never
     * hits). Contrast with the cached case ({@link #cachedAcrossSubsequentEvents}):
     * {@code expires_in=300} yields exactly 1 token POST for 2 user creates.
     * Here we assert at-least 2 — one per user-create event — proving re-mint
     * behaviour. (The actual count can be higher because {@code ScimClient} calls
     * {@code currentAuthorizationHeader()} both in its constructor and in
     * {@code sendWithAuthRefresh}, so each event may trigger more than one mint.)
     */
    @Test
    void expiryTriggersRefresh() throws Exception {
        String stubPath = "/oauth/token-fast-expiry";
        wireMock.stubFor(post(urlEqualTo(stubPath)).willReturn(okJson(
            "{\"access_token\":\"eyJ.first\",\"token_type\":\"Bearer\",\"expires_in\":1}")));
        useWireMockTokenEndpoint(stubPath);

        // Stub the SCIM sink.
        stubScimUserCreateOk();

        createAdminUser(realm, "exp-user-1", "exp1@test.local");
        awaitUserPostFor("exp-user-1");

        // Small jitter to advance the wall clock past the minted instant;
        // refreshAt = now-at-mint, so any subsequent now is >= refreshAt.
        Thread.sleep(100);

        createAdminUser(realm, "exp-user-2", "exp2@test.local");
        awaitUserPostFor("exp-user-2");

        // At least 2 token POSTs (one per event minimum), confirming re-mint
        // on every call — not the cached 1-for-all behaviour.
        int tokenPosts = wireMock.findAll(postRequestedFor(urlEqualTo(stubPath))).size();
        assertThat(tokenPosts).isGreaterThanOrEqualTo(2);
    }

    /**
     * SCIM 401 triggers cache invalidation and a retry with a re-minted token.
     *
     * <p>The WireMock SCIM sink returns 401 on the first POST and 201 on the second.
     * {@code sendWithAuthRefresh} in {@code ScimClient} calls {@code invalidate()} on
     * the token source and retries. The end-to-end invariants are:
     * <ul>
     *   <li>Exactly 2 SCIM POSTs happen (initial attempt + retry).</li>
     *   <li>Both carry a valid Keycloak-signed JWT (not a stale or fabricated bearer).</li>
     *   <li>The retry (second POST) receives a 201 and the user create completes.</li>
     * </ul>
     *
     * <p>Note: Keycloak may return the same token for both calls if the token
     * is still within its validity window, so this test does not assert that the
     * two JWTs are distinct — that is covered at the unit-test level.
     */
    @Test
    void scim401TriggersRefreshAndRetry() throws Exception {
        String scenarioName = "scim-401-then-201-" + java.util.UUID.randomUUID();
        wireMock.stubFor(post(urlPathMatching("/Users.*"))
            .inScenario(scenarioName)
            .whenScenarioStateIs(STARTED)
            .willReturn(aResponse().withStatus(401).withBody("{\"detail\":\"token rejected\"}"))
            .willSetStateTo("after-401"));
        wireMock.stubFor(post(urlPathMatching("/Users.*"))
            .inScenario(scenarioName)
            .whenScenarioStateIs("after-401")
            .willReturn(aResponse()
                .withStatus(201)
                .withHeader("Content-Type", "application/scim+json")
                .withBody("""
                    {
                      "id": "%s",
                      "userName": "carol",
                      "displayName": "carol",
                      "active": true,
                      "schemas": ["urn:ietf:params:scim:schemas:core:2.0:User"]
                    }""".formatted(UUID.randomUUID()))));

        createAdminUser(realm, "carol", "carol@test.local");

        // Wait for both SCIM POSTs: the 401 attempt and the successful retry.
        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() -> {
            var requests = wireMock.findAll(postRequestedFor(urlPathMatching("/Users.*")));
            assertThat(requests).hasSize(2);
        });

        // Both POSTs must carry a real Keycloak-signed JWT.
        var requests = wireMock.findAll(postRequestedFor(urlPathMatching("/Users.*")));
        String jwt1 = stripBearer(requests.get(0).getHeader("Authorization"));
        String jwt2 = stripBearer(requests.get(1).getHeader("Authorization"));

        verifyJwtAgainstRealmJwks(jwt1);
        verifyJwtAgainstRealmJwks(jwt2);
    }

    /**
     * A token endpoint outage causes the operation to fail fail-open,
     * but the plugin survives and processes subsequent events once the endpoint recovers.
     */
    @Test
    void tokenEndpointDown_eventFailsButPluginSurvives() throws Exception {
        String stubPath = "/oauth/token-down";
        wireMock.stubFor(post(urlEqualTo(stubPath))
            .willReturn(aResponse().withStatus(503).withBody("service unavailable")));
        useWireMockTokenEndpoint(stubPath);

        // Stub SCIM sink.
        stubScimUserCreateOk();

        // First event: token endpoint is down — mint fails, SCIM POST never happens.
        createAdminUser(realm, "dave", "dave@test.local");

        // Wait until the async dispatcher has retried the mint. The retry
        // policy (maxAttempts 3) means a persistent outage produces multiple
        // token POSTs before giving up — at least two confirms retry fired.
        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() -> {
            int attempts = wireMock.findAll(postRequestedFor(urlEqualTo(stubPath))).size();
            assertThat(attempts).isGreaterThanOrEqualTo(2);
        });

        // Now we can assert: no SCIM POST happened for dave (the 503 short-circuited it).
        wireMock.verify(0, postRequestedFor(urlPathMatching("/Users.*"))
            .withRequestBody(matchingJsonPath("$.userName", equalTo("dave"))));

        // Bring the token endpoint back up with a valid response.
        wireMock.stubFor(post(urlEqualTo(stubPath)).willReturn(okJson(
            "{\"access_token\":\"eyJ.recovered\",\"token_type\":\"Bearer\",\"expires_in\":300}")));

        // Next event: plugin recovers and successfully POSTs to SCIM.
        createAdminUser(realm, "erin", "erin@test.local");
        awaitUserPostFor("erin");

        // erin's SCIM POST used the recovered bearer.
        wireMock.verify(1, postRequestedFor(urlPathMatching("/Users.*"))
            .withRequestBody(matchingJsonPath("$.userName", equalTo("erin")))
            .withHeader("Authorization", equalTo("Bearer eyJ.recovered")));
    }

    /**
     * A transient token-endpoint failure (a 503 then a clean token) is retried
     * under the mint lock, so the SCIM operation eventually succeeds rather than
     * failing fail-open. Proves the resilience4j wiring in
     * {@code OAuthClientCredentialsTokenSource} end-to-end.
     */
    @Test
    void tokenEndpointTransientErrorIsRetried() throws Exception {
        String stubPath = "/oauth/token-transient";
        wireMock.stubFor(post(urlEqualTo(stubPath))
            .inScenario("token-transient-retry")
            .whenScenarioStateIs(STARTED)
            .willReturn(aResponse().withStatus(503).withBody("service unavailable"))
            .willSetStateTo("token-recovered"));
        wireMock.stubFor(post(urlEqualTo(stubPath))
            .inScenario("token-transient-retry")
            .whenScenarioStateIs("token-recovered")
            .willReturn(okJson(
                "{\"access_token\":\"eyJ.retried\",\"token_type\":\"Bearer\",\"expires_in\":300}")));
        useWireMockTokenEndpoint(stubPath);

        stubScimUserCreateOk();

        // The first mint hits the 503; the retry gets the clean token, so
        // frank's SCIM POST goes through instead of being dropped.
        createAdminUser(realm, "frank", "frank@test.local");
        awaitUserPostFor("frank");

        // Token endpoint hit at least twice: one 503 + one success.
        assertThat(wireMock.findAll(postRequestedFor(urlEqualTo(stubPath))).size())
            .isGreaterThanOrEqualTo(2);
        // frank's SCIM POST carried the bearer minted on the retry.
        wireMock.verify(1, postRequestedFor(urlPathMatching("/Users.*"))
            .withRequestBody(matchingJsonPath("$.userName", equalTo("frank")))
            .withHeader("Authorization", equalTo("Bearer eyJ.retried")));
    }

    /**
     * The {@code oauth-scope} component config is forwarded to the token
     * endpoint and round-trips into the JWT's {@code scope} claim.
     *
     * <p>A {@code scim:write} client scope is created in the realm, attached as
     * optional to the SA client, and configured on the SCIM component. The minted
     * JWT must contain {@code scim:write} in its {@code scope} claim.
     */
    @Test
    void scopeForwardedToTokenEndpoint() throws Exception {
        // Create and attach the scim:write client scope.
        createClientScope(realm, "scim:write");
        attachOptionalClientScope(realm, SA_CLIENT_ID, "scim:write");

        // Set oauth-scope on the SCIM provider component.
        var componentRes = realm.components().component(scimComponentId);
        var rep = componentRes.toRepresentation();
        rep.getConfig().putSingle("auth-oauth-scope", "scim:write");
        componentRes.update(rep);

        // Stub the SCIM sink.
        stubScimUserCreateOk();

        createAdminUser(realm, "scoped-user", "scoped@test.local");
        awaitUserPostFor("scoped-user");

        // Extract the JWT and verify the scope claim.
        var requests = wireMock.findAll(postRequestedFor(urlPathMatching("/Users.*")));
        assertThat(requests).isNotEmpty();
        String jwt = stripBearer(requests.get(requests.size() - 1).getHeader("Authorization"));
        var claims = verifyJwtAgainstRealmJwks(jwt);
        assertThat(claims.getStringClaim("scope")).contains("scim:write");
    }

    /**
     * With only the issuer URL set, the plugin finds the token endpoint of
     * the test realm by OpenID Connect discovery.
     */
    @Test
    void issuerUrlFindsTheTokenEndpointByDiscovery() throws Exception {
        updateComponent(Map.of(
            "auth-oauth-token-url", "",
            "auth-oauth-issuer-url", "http://localhost:8080/realms/" + realmName));
        stubScimUserCreateOk();

        createAdminUser(realm, "issuer-user", "issuer@test.local");
        awaitUserPostFor("issuer-user");

        verifyJwtAgainstRealmJwks(lastScimBearer());
    }

    /** With client_secret_post, Keycloak accepts the client ID and secret in the form body. */
    @Test
    void clientSecretPostGetsAToken() throws Exception {
        updateComponent(Map.of("auth-oauth-client-auth", "post"));
        stubScimUserCreateOk();

        createAdminUser(realm, "post-user", "post@test.local");
        awaitUserPostFor("post-user");

        var claims = verifyJwtAgainstRealmJwks(lastScimBearer());
        assertThat(claims.getStringClaim("azp")).isEqualTo(SA_CLIENT_ID);
    }

    // ---------- helpers ----------

    private void updateComponent(Map<String, String> settings) {
        var componentResource = realm.components().component(scimComponentId);
        var rep = componentResource.toRepresentation();
        settings.forEach(rep.getConfig()::putSingle);
        componentResource.update(rep);
    }

    private String lastScimBearer() {
        var requests = wireMock.findAll(postRequestedFor(urlPathMatching("/Users.*")));
        assertThat(requests).isNotEmpty();
        return stripBearer(requests.get(requests.size() - 1).getHeader("Authorization"));
    }

    /**
     * Returns the Keycloak token endpoint URL as seen from inside the Keycloak
     * container. Port 8080 is Keycloak's internal HTTP port (not a mapped one).
     */
    private String internalTokenEndpoint() {
        return "http://localhost:8080/realms/" + realmName + "/protocol/openid-connect/token";
    }

    /**
     * Reconfigures the SCIM provider component's {@code oauth-token-endpoint}
     * to point at a WireMock stub instead of Keycloak. The factory's
     * {@code onUpdate} hook automatically invalidates the token cache.
     *
     * <p>Uses {@code host.testcontainers.internal} because Keycloak runs inside
     * Docker and must reach WireMock on the host via that alias.
     */
    protected void useWireMockTokenEndpoint(String stubPath) {
        var componentResource = realm.components().component(scimComponentId);
        var rep = componentResource.toRepresentation();
        rep.getConfig().putSingle("auth-oauth-token-url",
            "http://host.testcontainers.internal:" + wireMock.port() + stubPath);
        componentResource.update(rep);
    }

    /**
     * Strips the "Bearer " prefix from an Authorization header value.
     */
    private String stripBearer(String authorizationHeader) {
        assertThat(authorizationHeader).startsWith("Bearer ");
        return authorizationHeader.substring("Bearer ".length());
    }

    /**
     * Verifies a JWT's signature against the realm's JWKS endpoint and returns
     * the validated claims set. Fetches JWKS once per test (lazy + cached).
     */
    private JWTClaimsSet verifyJwtAgainstRealmJwks(String jwt) throws Exception {
        if (cachedJwkSet == null) {
            String externalBaseUrl = keycloak().getAuthServerUrl();
            URL jwksUrl = java.net.URI.create(
                externalBaseUrl + "/realms/" + realmName + "/protocol/openid-connect/certs"
            ).toURL();
            cachedJwkSet = JWKSet.load(jwksUrl);
        }
        var parsedJwt = SignedJWT.parse(jwt);
        JWSAlgorithm alg = parsedJwt.getHeader().getAlgorithm();
        var keySource = new ImmutableJWKSet<SecurityContext>(cachedJwkSet);
        var keySelector = new JWSVerificationKeySelector<SecurityContext>(alg, keySource);
        var processor = new DefaultJWTProcessor<SecurityContext>();
        processor.setJWSKeySelector(keySelector);
        return processor.process(jwt, null);
    }

    /**
     * Polls WireMock until at least {@code expectedCount} POSTs to /Users have been recorded.
     */
    private void awaitScimPostCount(int expectedCount) {
        await().atMost(30, TimeUnit.SECONDS).untilAsserted(() -> {
            int count = wireMock.countRequestsMatching(
                postRequestedFor(urlPathMatching("/Users.*")).build()
            ).getCount();
            assertThat(count).isGreaterThanOrEqualTo(expectedCount);
        });
    }

    /**
     * Creates a client scope with the given name and openid-connect protocol.
     */
    private void createClientScope(RealmResource targetRealm, String name) {
        var rep = new ClientScopeRepresentation();
        rep.setName(name);
        rep.setProtocol("openid-connect");
        try (Response r = targetRealm.clientScopes().create(rep)) {
            if (r.getStatus() >= 400) {
                throw new IllegalStateException(
                    "client scope create failed for '" + name + "': " + r.getStatus());
            }
        }
    }

    /**
     * Attaches the named client scope as an optional scope to the named client.
     */
    private void attachOptionalClientScope(RealmResource targetRealm,
                                            String clientId, String scopeName) {
        var client = targetRealm.clients().findByClientId(clientId).get(0);
        var scopeRep = targetRealm.clientScopes().findAll().stream()
            .filter(s -> scopeName.equals(s.getName()))
            .findFirst()
            .orElseThrow(() -> new IllegalStateException(
                "client scope not found: " + scopeName));
        targetRealm.clients().get(client.getId()).addOptionalClientScope(scopeRep.getId());
    }

    /**
     * Creates a service-account (client_credentials) client in the given realm.
     */
    private void createServiceAccountClient(RealmResource targetRealm) {
        var client = new ClientRepresentation();
        client.setClientId(SA_CLIENT_ID);
        client.setSecret(SA_CLIENT_SECRET);
        client.setServiceAccountsEnabled(true);
        client.setClientAuthenticatorType("client-secret");
        client.setPublicClient(false);
        client.setStandardFlowEnabled(false);
        client.setDirectAccessGrantsEnabled(false);
        client.setEnabled(true);
        try (Response r = targetRealm.clients().create(client)) {
            if (r.getStatus() >= 400) {
                throw new IllegalStateException(
                    "service-account client create failed: " + r.getStatus());
            }
        }
    }

    /**
     * Creates a SCIM storage provider component configured with CLIENT_CREDENTIALS
     * auth mode and returns its component ID (extracted from the Location header).
     */
    private String addScimClientCredentialsProvider(RealmResource targetRealm,
                                                    String tokenEndpoint) {
        var scim = new ComponentRepresentation();
        scim.setName("test-scim-cc");
        scim.setProviderType("org.keycloak.storage.UserStorageProvider");
        scim.setProviderId("scim");
        var cfg = new MultivaluedHashMap<String, String>();
        cfg.putSingle("endpoint",
            "http://host.testcontainers.internal:" + wireMock.port());
        cfg.putSingle("auth-method", "oauth-client-credentials");
        cfg.putSingle("auth-oauth-client-id", SA_CLIENT_ID);
        cfg.putSingle("auth-oauth-client-secret", SA_CLIENT_SECRET);
        cfg.putSingle("auth-oauth-token-url", tokenEndpoint);
        cfg.putSingle("content-type", "application/scim+json");
        cfg.putSingle("users-enabled", "true");
        cfg.putSingle("groups-enabled", "false");
        cfg.putSingle("enabled", "true");
        scim.setConfig(cfg);
        try (Response r = targetRealm.components().add(scim)) {
            if (r.getStatus() >= 400) {
                throw new IllegalStateException(
                    "SCIM provider create (CLIENT_CREDENTIALS) failed: " + r.getStatus());
            }
            String location = r.getLocation().getPath();
            return location.substring(location.lastIndexOf('/') + 1);
        }
    }
}
