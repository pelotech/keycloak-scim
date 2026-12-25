package sh.libre.scim.integration;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.representations.idm.ClientRepresentation;
import org.keycloak.representations.idm.CredentialRepresentation;
import org.keycloak.representations.idm.IdentityProviderMapperRepresentation;
import org.keycloak.representations.idm.IdentityProviderRepresentation;
import org.keycloak.representations.idm.MembershipType;
import org.keycloak.representations.idm.OrganizationDomainRepresentation;
import org.keycloak.representations.idm.OrganizationRepresentation;
import org.keycloak.representations.idm.ProtocolMapperRepresentation;
import org.keycloak.representations.idm.RealmRepresentation;
import org.keycloak.representations.idm.RoleRepresentation;
import org.keycloak.representations.idm.UserRepresentation;


import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A user that an identity provider's first login creates reaches the SCIM
 * server, with the attributes and groups that the IdP mappers set.
 *
 * <p>A second realm on the same Keycloak acts as the OIDC identity provider.
 * The test drives the browser flow with a plain HTTP client: it follows the
 * redirects and posts the identity provider's login form.
 */
class ScimBrokeredLoginIT extends IntegrationTestBase {

    private static final String ENTERPRISE_URN =
        "urn:ietf:params:scim:schemas:extension:enterprise:2.0:User";
    private static final String IDP_ALIAS = "upstream";
    private static final String CLIENT_SECRET = "broker-secret";
    private static final Pattern FORM_ACTION =
        Pattern.compile("<form[^>]*id=\"kc-form-login\"[^>]*action=\"([^\"]+)\"");
    private static final Pattern REQUIRED_ACTION_FORM =
        Pattern.compile("<form[^>]*action=\"([^\"]*required-action[^\"]*)\"");

    @Test
    void aFirstBrokeredLoginSendsTheUserWithItsMappedAttributeAndGroup() throws Exception {
        stubScimUserCreateOk();
        stubScimGroupCreateOk();
        stubScimGroupPatchOk();

        String idpRealm = newIdentityProviderRealm("alice", "alice@test.local");
        RealmResource realm = newBrokeringRealm(idpRealm);

        // The group must exist on the SCIM server before the login, so that
        // the membership has a group mapping to patch.
        createGroup(realm, "brokered");
        awaitGroupPostFor("brokered");
        int memberAddsBefore = memberAddPatchCount();

        brokeredLogin(realm.toRepresentation().getRealm(), "alice", "password");

        await().atMost(20, SECONDS).untilAsserted(() ->
            wireMock.verify(postRequestedFor(urlPathEqualTo("/Users"))
                .withRequestBody(matchingJsonPath("$.userName", equalTo("alice")))
                .withRequestBody(matchingJsonPath(
                    "$['" + ENTERPRISE_URN + "'].department", equalTo("Research")))));
        awaitMemberAddPatchCount(memberAddsBefore + 1);
    }

    /**
     * A returning login whose IdP claim moves the user to another group sends
     * one membership remove and one membership add. The FORCE mapper changes
     * the membership inside Keycloak, with no admin event, so this needs the
     * membership events, which name the user from Keycloak 26.4.
     */
    @Test
    void aReturningLoginThatMovesTheUserSendsTheMembershipChanges() throws Exception {
        assumeMembershipEventsNameTheUser();
        stubScimUserCreateOk();
        stubScimUserUpdateOk();
        stubScimGroupCreateOk();
        stubScimGroupPatchOk();

        String idpRealm = newIdentityProviderRealm("bob", "bob@test.local");
        setIdpUserAttribute(idpRealm, "bob", "team", "alpha");
        RealmResource realm = newBrokeringRealm(idpRealm);
        String realmName = realm.toRepresentation().getRealm();
        addTeamMapper(realm, "alpha");
        addTeamMapper(realm, "beta");
        for (String group : List.of("brokered", "alpha", "beta")) {
            createGroup(realm, group);
            awaitGroupPostFor(group);
        }

        brokeredLogin(realmName, "bob", "password");
        awaitUserPostFor("bob");
        awaitScimIdle();
        int addsBefore = memberAddPatchCount();
        int removesBefore = memberRemovePatchCount();

        setIdpUserAttribute(idpRealm, "bob", "team", "beta");
        brokeredLogin(realmName, "bob", "password");
        awaitScimIdle();

        assertEquals(addsBefore + 1, memberAddPatchCount(), "one membership add, for beta");
        assertEquals(removesBefore + 1, memberRemovePatchCount(), "one membership remove, for alpha");
    }

    /**
     * Every brokered login can change the user, because the identity provider
     * syncs in FORCE mode. The plugin sends the user only when its SCIM body
     * changed, so an unchanged login sends nothing.
     */
    @Test
    void aReturningLoginSendsTheUserOnlyWhenItChanged() throws Exception {
        stubScimUserCreateOk();
        stubScimUserUpdateOk();
        stubScimGroupCreateOk();
        stubScimGroupPatchOk();

        String idpRealm = newIdentityProviderRealm("carol", "carol@test.local");
        RealmResource realm = newBrokeringRealm(idpRealm);
        String realmName = realm.toRepresentation().getRealm();
        createGroup(realm, "brokered");
        awaitGroupPostFor("brokered");

        brokeredLogin(realmName, "carol", "password");
        awaitUserPostFor("carol");
        // The create stores no body hash. The first returning login sends the
        // user once and stores the hash.
        brokeredLogin(realmName, "carol", "password");
        awaitScimIdle();
        int putsBefore = userPutCount();

        brokeredLogin(realmName, "carol", "password");
        awaitScimIdle();
        assertEquals(putsBefore, userPutCount(), "an unchanged login sends nothing");

        var users = admin().realm(idpRealm).users();
        var idpUser = users.search("carol", true).get(0);
        idpUser.setFirstName("Caroline");
        users.get(idpUser.getId()).update(idpUser);
        brokeredLogin(realmName, "carol", "password");
        awaitScimIdle();
        assertEquals(putsBefore + 1, userPutCount(), "a changed login sends the user once");
        wireMock.verify(putRequestedFor(urlPathMatching("/Users/.*"))
            .withRequestBody(matchingJsonPath("$.name.givenName", equalTo("Caroline"))));
    }

    /**
     * A login that stops on a required action fires its LOGIN event later, in
     * the request that completes the action. That event still names the
     * identity provider, so the plugin still sends the changed user once.
     */
    @Test
    void aLoginDelayedByARequiredActionStillSendsTheChangedUser() throws Exception {
        stubScimUserCreateOk();
        stubScimUserUpdateOk();
        stubScimGroupCreateOk();
        stubScimGroupPatchOk();

        String idpRealm = newIdentityProviderRealm("dave", "dave@test.local");
        RealmResource realm = newBrokeringRealm(idpRealm);
        String realmName = realm.toRepresentation().getRealm();
        createGroup(realm, "brokered");
        awaitGroupPostFor("brokered");
        var terms = realm.flows().getRequiredAction("TERMS_AND_CONDITIONS");
        terms.setEnabled(true);
        realm.flows().updateRequiredAction("TERMS_AND_CONDITIONS", terms);

        brokeredLogin(realmName, "dave", "password");
        awaitUserPostFor("dave");
        var brokered = realm.users().search("dave", true).get(0);
        brokered.setRequiredActions(List.of("TERMS_AND_CONDITIONS"));
        realm.users().get(brokered.getId()).update(brokered);
        awaitScimIdle();
        int putsBefore = userPutCount();

        var users = admin().realm(idpRealm).users();
        var idpUser = users.search("dave", true).get(0);
        idpUser.setFirstName("David");
        users.get(idpUser.getId()).update(idpUser);
        brokeredLogin(realmName, "dave", "password", true);
        awaitScimIdle();

        assertEquals(putsBefore + 1, userPutCount(), "the delayed login sends the user once");
        wireMock.verify(putRequestedFor(urlPathMatching("/Users/.*"))
            .withRequestBody(matchingJsonPath("$.name.givenName", equalTo("David"))));
    }

    /**
     * An identity provider mapper grants a role at a returning login. The role
     * event and the LOGIN event both record the user, and the plugin sends it
     * once, with the role.
     */
    @Test
    void aRoleThatAnIdpMapperGrantsAtLoginIsSentOnce() throws Exception {
        assumeMembershipEventsNameTheUser();
        stubScimUserCreateOk();
        stubScimUserUpdateOk();
        stubScimGroupCreateOk();
        stubScimGroupPatchOk();

        String idpRealm = newIdentityProviderRealm("erin", "erin@test.local");
        RealmResource realm = newBrokeringRealm(idpRealm);
        String realmName = realm.toRepresentation().getRealm();
        createGroup(realm, "brokered");
        awaitGroupPostFor("brokered");
        var role = new RoleRepresentation();
        role.setName("scim-reviewer");
        role.setAttributes(Map.of("scim", List.of("true")));
        realm.roles().create(role);
        addIdpMapper(realm, "reviewer", "oidc-role-idp-mapper", Map.of(
            "claim", "team", "claim.value", "reviewers", "role", "scim-reviewer", "syncMode", "FORCE"));

        brokeredLogin(realmName, "erin", "password");
        awaitUserPostFor("erin");
        awaitScimIdle();
        int putsBefore = userPutCount();

        setIdpUserAttribute(idpRealm, "erin", "team", "reviewers");
        brokeredLogin(realmName, "erin", "password");
        awaitScimIdle();

        assertEquals(putsBefore + 1, userPutCount(), "the login sends the user once");
        wireMock.verify(putRequestedFor(urlPathMatching("/Users/.*"))
            .withRequestBody(matchingJsonPath("$.roles[0].value", equalTo("scim-reviewer"))));
    }

    /**
     * Removing a managed member from an organization deletes the user. That
     * delete fires no admin USER event, so it reaches the plugin only through
     * Keycloak's internal user removal events.
     */
    @Test
    void removingAManagedOrganizationMemberDeletesTheUser() throws Exception {
        stubScimUserCreateOk();
        stubScimUserDeleteOk();
        stubScimGroupCreateOk();
        stubScimGroupPatchOk();

        String idpRealm = newIdentityProviderRealm("frank", "frank@acme.test");
        RealmResource realm = newBrokeringRealm(idpRealm);
        String realmName = realm.toRepresentation().getRealm();
        createGroup(realm, "brokered");
        awaitGroupPostFor("brokered");
        var scim = scimComponent(realm);
        scim.getConfig().putSingle("users-removal", "delete");
        realm.components().component(scim.getId()).update(scim);
        var realmRep = realm.toRepresentation();
        realmRep.setOrganizationsEnabled(true);
        realm.update(realmRep);
        var org = new OrganizationRepresentation();
        org.setName("acme");
        org.addDomain(new OrganizationDomainRepresentation("acme.test"));
        String orgId;
        try (var created = realm.organizations().create(org)) {
            assertEquals(201, created.getStatus(), "organization create");
            String location = created.getLocation().toString();
            orgId = location.substring(location.lastIndexOf('/') + 1);
        }
        try (var linked = realm.organizations().get(orgId).identityProviders().addIdentityProvider(IDP_ALIAS)) {
            assertEquals(204, linked.getStatus(), "identity provider link");
        }
        makeLinkedMembersManaged(realmName, orgId);

        brokeredLogin(realmName, "frank", "password");
        awaitUserPostFor("frank");
        awaitScimIdle();
        String userId = realm.users().search("frank", true).get(0).getId();
        var member = realm.organizations().get(orgId).members().member(userId);
        assertEquals(MembershipType.MANAGED, member.toRepresentation().getMembershipType(),
            "the brokered login makes a managed member");
        int deletesBefore = userDeleteCount();

        try (var removed = member.delete()) {
            assertEquals(204, removed.getStatus(), "member removal");
        }
        assertTrue(realm.users().search("frank", true).isEmpty(), "Keycloak deleted the managed member");
        await().atMost(20, SECONDS).untilAsserted(() ->
            assertEquals(deletesBefore + 1, userDeleteCount(), "one SCIM delete"));
    }

    /**
     * From some 26.x version, the link between an organization and an
     * identity provider sets the membership type, and the default is
     * unmanaged. Older versions have no such setting: a brokered member is
     * always managed, and the endpoint answers 405.
     */
    private void makeLinkedMembersManaged(String realm, String orgId) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(keycloak().getAuthServerUrl() + "/admin/realms/" + realm
                + "/organizations/" + orgId + "/identity-providers/" + IDP_ALIAS))
            .header("Authorization", "Bearer " + masterAdminToken())
            .header("Content-Type", "application/json")
            .PUT(HttpRequest.BodyPublishers.ofString("{\"membershipType\": \"MANAGED\", \"autoMembership\": true}"))
            .build();
        int status = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build().send(request, HttpResponse.BodyHandlers.ofString()).statusCode();
        assertTrue(status / 100 == 2 || status == 405, "organization link update: " + status);
    }

    private int userPutCount() {
        return wireMock.countRequestsMatching(putRequestedFor(urlPathMatching("/Users/.*")).build()).getCount();
    }

    /** Membership events name the user from Keycloak 26.4. Older versions skip the test. */
    private static void assumeMembershipEventsNameTheUser() {
        String version = admin().serverInfo().getInfo().getSystemInfo().getVersion();
        String[] parts = version.split("[.-]");
        int major = Integer.parseInt(parts[0]);
        int minor = Integer.parseInt(parts[1]);
        assumeTrue(major > 26 || (major == 26 && minor >= 4),
            "membership events name the user only from Keycloak 26.4; this is " + version);
    }

    private void setIdpUserAttribute(String idpRealm, String username, String name, String value) {
        var users = admin().realm(idpRealm).users();
        var user = users.search(username, true).get(0);
        var attributes = user.getAttributes() == null
            ? new java.util.HashMap<String, List<String>>() : new java.util.HashMap<>(user.getAttributes());
        attributes.put(name, List.of(value));
        user.setAttributes(attributes);
        users.get(user.getId()).update(user);
    }

    /** Puts the user into {@code /team} when the IdP's {@code team} claim equals {@code team}. FORCE mode. */
    private void addTeamMapper(RealmResource realm, String team) {
        addIdpMapper(realm, "team-" + team, "oidc-advanced-group-idp-mapper", Map.of(
            "claims", "[{\"key\":\"team\",\"value\":\"" + team + "\"}]",
            "group", "/" + team,
            "syncMode", "FORCE"));
    }

    /** A realm with one confidential client and one user, to act as the identity provider. */
    private String newIdentityProviderRealm(String username, String email) {
        String name = "it-idp-" + UUID.randomUUID().toString().substring(0, 8);
        var rep = new RealmRepresentation();
        rep.setRealm(name);
        rep.setEnabled(true);
        admin().realms().create(rep);
        RealmResource idp = admin().realm(name);

        var client = new ClientRepresentation();
        client.setClientId("downstream");
        client.setSecret(CLIENT_SECRET);
        client.setPublicClient(false);
        client.setStandardFlowEnabled(true);
        client.setRedirectUris(List.of("*"));
        idp.clients().create(client).close();
        enableUnmanagedUserAttributes(idp);
        var teamClaim = new ProtocolMapperRepresentation();
        teamClaim.setName("team");
        teamClaim.setProtocol("openid-connect");
        teamClaim.setProtocolMapper("oidc-usermodel-attribute-mapper");
        teamClaim.setConfig(new java.util.HashMap<>(Map.of(
            "user.attribute", "team",
            "claim.name", "team",
            "jsonType.label", "String",
            "id.token.claim", "true",
            "access.token.claim", "true")));
        String clientUuid = idp.clients().findByClientId("downstream").get(0).getId();
        idp.clients().get(clientUuid).getProtocolMappers().createMapper(teamClaim).close();

        var user = new UserRepresentation();
        user.setUsername(username);
        user.setEmail(email);
        user.setEmailVerified(true);
        user.setFirstName("Alice");
        user.setLastName("Example");
        user.setEnabled(true);
        var password = new CredentialRepresentation();
        password.setType(CredentialRepresentation.PASSWORD);
        password.setValue("password");
        password.setTemporary(false);
        user.setCredentials(List.of(password));
        idp.users().create(user).close();
        return name;
    }

    /**
     * The realm under test: a SCIM provider, an OIDC identity provider that
     * points at {@code idpRealm}, a hardcoded-attribute mapper and a
     * hardcoded-group mapper, and a public client to start the login.
     */
    private RealmResource newBrokeringRealm(String idpRealm) {
        String name = "it-" + UUID.randomUUID().toString().substring(0, 8);
        var rep = new RealmRepresentation();
        rep.setRealm(name);
        rep.setEnabled(true);
        admin().realms().create(rep);
        RealmResource realm = admin().realm(name);

        addScimStorageProvider(realm, cfg -> {
            cfg.putSingle("groups-enabled", "true");
            cfg.put("users-extension-attributes", List.of("kcDept = " + ENTERPRISE_URN + ":department"));
        });
        enableScimEventListener(realm);
        enableUnmanagedUserAttributes(realm);

        var app = new ClientRepresentation();
        app.setClientId("app");
        app.setPublicClient(true);
        app.setStandardFlowEnabled(true);
        app.setRedirectUris(List.of("*"));
        realm.clients().create(app).close();

        // The browser reaches Keycloak through the mapped port. Keycloak calls
        // its own token endpoint on the port inside the container.
        String browserBase = keycloak().getAuthServerUrl() + "/realms/" + idpRealm + "/protocol/openid-connect";
        String internalBase = "http://localhost:8080/realms/" + idpRealm + "/protocol/openid-connect";
        var idp = new IdentityProviderRepresentation();
        idp.setAlias(IDP_ALIAS);
        idp.setProviderId("oidc");
        idp.setEnabled(true);
        idp.setTrustEmail(true);
        idp.setConfig(new java.util.HashMap<>(Map.of(
            "clientId", "downstream",
            "clientSecret", CLIENT_SECRET,
            "clientAuthMethod", "client_secret_post",
            "authorizationUrl", browserBase + "/auth",
            "tokenUrl", internalBase + "/token",
            "disableUserInfo", "true",
            "validateSignature", "false",
            "defaultScope", "openid email profile",
            "syncMode", "FORCE")));
        realm.identityProviders().create(idp).close();

        addIdpMapper(realm, "dept", "hardcoded-attribute-idp-mapper",
            Map.of("attribute", "kcDept", "attribute.value", "Research", "syncMode", "INHERIT"));
        addIdpMapper(realm, "group", "oidc-hardcoded-group-idp-mapper",
            Map.of("group", "/brokered", "syncMode", "INHERIT"));
        return realm;
    }

    private void addIdpMapper(RealmResource realm, String name, String type, Map<String, String> config) {
        var mapper = new IdentityProviderMapperRepresentation();
        mapper.setName(name);
        mapper.setIdentityProviderAlias(IDP_ALIAS);
        mapper.setIdentityProviderMapper(type);
        mapper.setConfig(new java.util.HashMap<>(config));
        realm.identityProviders().get(IDP_ALIAS).addMapper(mapper).close();
    }

    /**
     * Logs in to {@code realm} through the identity provider, as a browser
     * would. Fails if the flow stops on a page other than the identity
     * provider's login form.
     */
    private void brokeredLogin(String realm, String username, String password) throws Exception {
        brokeredLogin(realm, username, password, false);
    }

    /**
     * Logs in as {@link #brokeredLogin(String, String, String)} does. With
     * {@code acceptTerms}, the flow must stop on the terms page, and the test
     * accepts the terms to finish the login.
     */
    private void brokeredLogin(String realm, String username, String password, boolean acceptTerms)
            throws Exception {
        var http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        var jar = new CookieJar();
        String redirectUri = "http://app.invalid/callback";
        String start = keycloak().getAuthServerUrl() + "/realms/" + realm
            + "/protocol/openid-connect/auth?client_id=app&response_type=code&scope=openid"
            + "&kc_idp_hint=" + IDP_ALIAS
            + "&redirect_uri=" + URLEncoder.encode(redirectUri, StandardCharsets.UTF_8);

        HttpResponse<String> page = follow(http, jar, URI.create(start), null, redirectUri);
        var form = FORM_ACTION.matcher(page.body());
        assertTrue(form.find(), "expected the identity provider's login form, got: " + snippet(page));
        String action = form.group(1).replace("&amp;", "&");
        String body = "username=" + URLEncoder.encode(username, StandardCharsets.UTF_8)
            + "&password=" + URLEncoder.encode(password, StandardCharsets.UTF_8);
        HttpResponse<String> end = follow(http, jar, URI.create(action), body, redirectUri);
        if (acceptTerms) {
            var terms = REQUIRED_ACTION_FORM.matcher(end.body());
            assertTrue(terms.find(), "expected the terms page, got: " + snippet(end));
            end = follow(http, jar, URI.create(terms.group(1).replace("&amp;", "&")), "accept=Accept", redirectUri);
        }
        assertTrue(end.statusCode() == 302
                && end.headers().firstValue("Location").orElse("").startsWith(redirectUri),
            "expected a redirect back to the client, got: " + snippet(end));
    }

    /**
     * Sends one request, then follows redirects until a page loads or the
     * redirect leaves for {@code stopAt}. A non-null {@code form} is posted.
     */
    private static HttpResponse<String> follow(HttpClient http, CookieJar jar, URI uri, String form,
            String stopAt) throws Exception {
        HttpResponse<String> response = jar.send(http, uri, form);
        for (int hops = 0; hops < 20; hops++) {
            if (response.statusCode() / 100 != 3) {
                return response;
            }
            String location = response.headers().firstValue("Location").orElseThrow();
            if (location.startsWith(stopAt)) {
                return response;
            }
            response = jar.send(http, response.uri().resolve(location), null);
        }
        throw new IllegalStateException("too many redirects, last: " + response.uri());
    }

    /**
     * A minimal cookie store for one host. Keycloak marks its cookies
     * {@code Secure}, and {@link java.net.CookieManager} does not send those
     * over plain HTTP. Both realms use the same cookie names on different
     * paths, so the store keys on name and path.
     */
    private static final class CookieJar {
        private final Map<String, String[]> cookies = new java.util.LinkedHashMap<>();

        HttpResponse<String> send(HttpClient http, URI uri, String form) throws Exception {
            var request = HttpRequest.newBuilder(uri);
            String header = cookies.values().stream()
                .filter(c -> uri.getPath().startsWith(c[1]))
                .map(c -> c[0])
                .collect(java.util.stream.Collectors.joining("; "));
            if (!header.isEmpty()) {
                request.header("Cookie", header);
            }
            if (form != null) {
                request.header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form));
            }
            HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            for (String setCookie : response.headers().allValues("Set-Cookie")) {
                String[] parts = setCookie.split(";");
                String pair = parts[0].trim();
                String name = pair.substring(0, pair.indexOf('='));
                String path = "/";
                for (String attribute : parts) {
                    if (attribute.trim().toLowerCase().startsWith("path=")) {
                        path = attribute.trim().substring(5);
                    }
                }
                String key = name + "@" + path;
                if (pair.endsWith("=") || setCookie.toLowerCase().contains("max-age=0")) {
                    cookies.remove(key);
                } else {
                    cookies.put(key, new String[] {pair, path});
                }
            }
            return response;
        }
    }

    private static String snippet(HttpResponse<String> response) {
        String body = response.body() == null ? "" : response.body();
        return response.statusCode() + " " + response.uri() + " "
            + response.headers().firstValue("Location").orElse("")
            + " " + body.substring(0, Math.min(body.length(), 600));
    }
}
