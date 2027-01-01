package sh.libre.scim.integration;

import com.github.tomakehurst.wiremock.WireMockServer;
import dasniko.testcontainers.keycloak.KeycloakContainer;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.common.util.MultivaluedHashMap;
import org.keycloak.representations.idm.ClientRepresentation;
import org.keycloak.representations.idm.ComponentRepresentation;
import org.keycloak.representations.idm.GroupRepresentation;
import org.keycloak.representations.idm.RealmRepresentation;
import org.keycloak.representations.idm.UserRepresentation;
import org.testcontainers.Testcontainers;
import org.testcontainers.containers.BindMode;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;

import javax.naming.Context;
import javax.naming.NamingException;
import javax.naming.directory.BasicAttribute;
import javax.naming.directory.BasicAttributes;
import javax.naming.directory.DirContext;
import javax.naming.directory.InitialDirContext;
import javax.naming.directory.ModificationItem;
import sh.libre.scim.config.ScimSettings;
import java.io.File;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Hashtable;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.delete;
import static com.github.tomakehurst.wiremock.client.WireMock.deleteRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.patch;
import static com.github.tomakehurst.wiremock.client.WireMock.patchRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlMatching;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Shared scaffolding for end-to-end integration tests against the full stack:
 * Keycloak 26.5.7 + osixia/openldap + an embedded WireMock SCIM sink.
 *
 * <p>Lifecycle: WireMock starts once per test class. Each container starts on
 * first use instead, through {@link #keycloak()}, {@link #admin()} and
 * {@link #openldap()}. A class that never reaches a directory helper never
 * starts the directory server, and a class that brings its own Keycloak never
 * starts the shared one. Nothing needs to be declared for this to hold.
 * WireMock stubs are reset before every test method.
 *
 * <p>Containers stop after the class. The gradle task forks a JVM per class,
 * so the fields also reset. Teardown clears them anyway, so a shared JVM would
 * still give each class its own containers.
 *
 * <p>Subclasses inherit the container accessors, the admin client, and a
 * library of helpers covering realm/component setup, LDAP manipulation,
 * SCIM stub creation, and convenience assertions.
 *
 * <p>Known constraint of the LDAP import path: when our mapper's
 * onImportUserFromLDAP fires during the initial lazy import, the user's
 * email/firstName/lastName attributes are not yet populated on the
 * UserModel — those attribute mappers run as part of the same iteration.
 * Tests that need a fully-populated UserModel use the admin-REST
 * create/update path, which goes through ScimEventListenerProvider rather
 * than our mapper.
 */
public abstract class IntegrationTestBase {

    protected static final File PLUGIN_JAR = new File(
        System.getProperty(
            "keycloak.plugin.jar",
            "build/docker/keycloak-scim.jar"
        )
    );

    protected static final Network network = Network.newNetwork();

    /**
     * The Keycloak image with the plugin installed and the Keycloak build step
     * done. The Gradle task integrationTestImage builds it from
     * {@code -Dkeycloak.image}, so CI can run a matrix across Keycloak versions.
     */
    protected static final String KEYCLOAK_IMAGE = Objects.requireNonNull(
        System.getProperty("it.keycloak.image"), "run the tests with Gradle, which builds the image");

    /**
     * Role-refresh delay for the shared Keycloak. Long by default, so a role
     * refresh that one test schedules never fires inside a later test. The
     * perf task sets it short. A test class that checks role refreshes runs
     * its own container.
     */
    protected static final String ROLE_REFRESH_DELAY_SECONDS =
        System.getProperty("it.roles.refreshDelaySeconds", "86400");

    /**
     * When true, the shared Keycloak stays up for the life of the test JVM,
     * and each class deletes its realms at the end instead of stopping the
     * container. The build sets it, and then runs several classes in one
     * JVM. {@code -PitSharedKeycloak=false} gives each class its own
     * Keycloak and JVM. The directory server and the SCIM
     * sink still start once per class: they start in about a second, and a
     * fresh copy keeps directory edits from leaking into the next class.
     */
    private static final boolean SHARED_KEYCLOAK = Boolean.getBoolean("it.sharedKeycloak");

    /** The SCIM sink. It runs in this JVM, so every class can afford it. */
    protected static ScimSink wireMock;

    /**
     * The outbox sends admin changes after the commit. So each read of the
     * received requests first waits until the outbox has no due rows. A test
     * that holds a request open waits at most 10 seconds, and then reads what
     * is there.
     */
    protected static final class ScimSink extends WireMockServer {
        ScimSink(com.github.tomakehurst.wiremock.core.Options options) {
            super(options);
        }

        private static void settle() {
            var node = keycloak;
            if (node == null || !node.isRunning()) {
                return;
            }
            try {
                awaitScimIdle(node, 10);
            } catch (org.awaitility.core.ConditionTimeoutException e) {
                // A held request: read what is there.
            }
        }

        @Override
        public void verify(com.github.tomakehurst.wiremock.matching.RequestPatternBuilder b) {
            settle();
            super.verify(b);
        }

        @Override
        public void verify(int count, com.github.tomakehurst.wiremock.matching.RequestPatternBuilder b) {
            settle();
            super.verify(count, b);
        }

        @Override
        public void verify(com.github.tomakehurst.wiremock.client.CountMatchingStrategy strategy,
                com.github.tomakehurst.wiremock.matching.RequestPatternBuilder b) {
            settle();
            super.verify(strategy, b);
        }

        @Override
        public List<com.github.tomakehurst.wiremock.verification.LoggedRequest> findAll(
                com.github.tomakehurst.wiremock.matching.RequestPatternBuilder b) {
            settle();
            return super.findAll(b);
        }

        @Override
        public com.github.tomakehurst.wiremock.verification.VerificationResult countRequestsMatching(
                com.github.tomakehurst.wiremock.matching.RequestPattern pattern) {
            settle();
            return super.countRequestsMatching(pattern);
        }

        @Override
        public List<com.github.tomakehurst.wiremock.stubbing.ServeEvent> getAllServeEvents() {
            settle();
            return super.getAllServeEvents();
        }

        /** The requests so far, with no wait for the outbox. For a poll while a send is open. */
        public List<com.github.tomakehurst.wiremock.stubbing.ServeEvent> getServeEventsNow() {
            return super.getAllServeEvents();
        }

        @Override
        public void resetRequests() {
            settle();
            super.resetRequests();
        }

        @Override
        public void resetAll() {
            settle();
            super.resetAll();
        }
    }

    private static GenericContainer<?> openldap;
    private static KeycloakContainer keycloak;
    private static Keycloak admin;

    // One lock per container, so a caller starting the directory does not
    // block a caller starting Keycloak. The realm factories rely on that.
    private static final Object KEYCLOAK_LOCK = new Object();
    private static final Object OPENLDAP_LOCK = new Object();

    @BeforeAll
    static void setUpInfra() {
        // Register the /Bulk response transformer globally at construction time.
        // It is stateless and applies only to stubs that reference it by name
        // ("scim-bulk"), so it does not affect other (per-op) stubs.
        wireMock = new ScimSink(options()
            .dynamicPort()
            .extensions(new ScimBulkResponseTransformer()));
        wireMock.start();
        // Must run before any container starts, so containers can reach the
        // sink at host.testcontainers.internal.
        Testcontainers.exposeHostPorts(wireMock.port());
    }

    @AfterAll
    static void tearDownInfra() {
        if (!(SHARED_KEYCLOAK && keycloak != null && removeRealmsQuietly())) {
            if (admin != null) {
                admin.close();
                admin = null;
            }
            if (keycloak != null) {
                keycloak.stop();
                keycloak = null;
            }
        }
        if (openldap != null) {
            openldap.stop();
            openldap = null;
        }
        if (wireMock != null) {
            wireMock.stop();
            wireMock = null;
        }
    }

    /**
     * Readies the shared Keycloak for the next class: waits for this class's
     * SCIM work to end while its sink is still up, then deletes every realm
     * but master. Returns false when that fails; the caller then stops the
     * container, so the next class starts on a fresh one.
     */
    private static boolean removeRealmsQuietly() {
        try {
            awaitScimIdle();
            for (var realm : admin().realms().findAll()) {
                if (!"master".equals(realm.getRealm())) {
                    admin().realm(realm.getRealm()).remove();
                }
            }
            awaitScimIdle();
            return true;
        } catch (RuntimeException e) {
            System.err.println("Could not ready the shared Keycloak for the next class, so it stops: " + e);
            return false;
        }
    }

    // ---------- containers, started on first use ----------

    /**
     * The shared Keycloak, with the plugin JAR installed. Starts on first call.
     * A class that runs its own Keycloak never calls this and never pays for
     * the shared one.
     */
    protected static KeycloakContainer keycloak() {
        synchronized (KEYCLOAK_LOCK) {
            if (keycloak == null) {
                keycloak = newKeycloak()
                    .withEnabledMetrics()
                    // Each class starts a new directory under the same name. Without this, the
                    // shared Keycloak can keep the old address, which another container may now have.
                    .withEnv("JAVA_OPTS_APPEND", "-Dsun.net.inetaddr.ttl=0")
                    .withEnv("KC_SPI_EVENTS_LISTENER_SCIM_ROLE_REFRESH_DELAY_SECONDS", String.valueOf(ROLE_REFRESH_DELAY_SECONDS));
                keycloak.start();
            }
            return keycloak;
        }
    }

    /**
     * A new Keycloak container on the test image. The image has the build step
     * done, so the container starts with "start --optimized". The env sets the
     * runtime defaults that start-dev used to give.
     */
    protected static KeycloakContainer newKeycloak() {
        return new KeycloakContainer(KEYCLOAK_IMAGE)
            .withOptimizedFlag()
            .withNetwork(network)
            .withEnv("KC_HTTP_ENABLED", "true")
            .withEnv("KC_HOSTNAME_STRICT", "false")
            .withEnv("KC_CACHE", "local")
            // In production mode, newer Keycloak versions report "started"
            // before the bootstrap ends, and answer 503 until then.
            .waitingFor(Wait.forHttp("/health/ready").forPort(9000)
                .withStartupTimeout(Duration.ofMinutes(2)));
    }

    /** Admin client for the shared Keycloak. Starts that container if needed. */
    protected static Keycloak admin() {
        synchronized (KEYCLOAK_LOCK) {
            if (admin == null) {
                admin = AdminClients.forContainer(keycloak());
            }
            return admin;
        }
    }

    /**
     * The seeded directory server. Starts on first call, which is either a
     * direct LDAP helper or {@link #addLdapFederation}. A class that touches
     * neither never pays for it.
     */
    protected static GenericContainer<?> openldap() {
        synchronized (OPENLDAP_LOCK) {
            if (openldap == null) {
                openldap = new GenericContainer<>("osixia/openldap:1.5.0")
                    .withEnv("LDAP_ORGANISATION", "Test")
                    .withEnv("LDAP_DOMAIN", "test.local")
                    .withEnv("LDAP_ADMIN_PASSWORD", "adminpassword")
                    .withClasspathResourceMapping(
                        "seed.ldif",
                        "/container/service/slapd/assets/config/bootstrap/ldif/custom/seed.ldif",
                        BindMode.READ_ONLY)
                    .withExposedPorts(389)
                    .withNetwork(network)
                    .withNetworkAliases("openldap")
                    // The image serves on port 389 while it loads the seed file,
                    // then stops that server and starts the one that stays up.
                    // Waiting on the port alone can therefore return during the
                    // gap, and the next client gets a refused connection. This
                    // line appears once, from the server that stays up.
                    .waitingFor(Wait.forLogMessage(".*slapd starting.*", 1));
                openldap.start();
                awaitSeedEntries();
            }
            return openldap;
        }
    }

    /** Reads a seeded entry, to prove the server answers queries. */
    private static void awaitSeedEntries() {
        // The last entry in the seed file, so reading it proves the whole
        // file loaded.
        String lastSeeded = "cn=directory-role,ou=roles,dc=test,dc=local";
        await().atMost(60, SECONDS)
            .pollInterval(200, java.util.concurrent.TimeUnit.MILLISECONDS)
            .ignoreExceptions()
            .untilAsserted(() -> {
                var ctx = new InitialDirContext(ldapEnv());
                try {
                    assertNotNull(ctx.getAttributes(lastSeeded),
                        "seeded directory entry should be readable");
                } finally {
                    ctx.close();
                }
            });
    }

    /**
     * Starts the directory on another thread. Callers that also need Keycloak
     * use this, so the two containers start together and the class waits for
     * the slower one instead of for both in turn.
     */
    private static CompletableFuture<Void> startOpenldapAsync() {
        return CompletableFuture.runAsync(IntegrationTestBase::openldap);
    }

    @BeforeEach
    void resetStubs() {
        wireMock.resetAll();
    }

    // ---------- realm + component setup ----------

    /** Bundle of identifiers a test typically needs from a freshly-set-up realm. */
    protected record TestRealm(String name, String ldapId, RealmResource realm) {}

    protected TestRealm newRealmWithScimAndLdap() {
        return newRealmWithScimAndLdapAndConfig(cfg -> {});
    }

    protected TestRealm newRealmWithScimAndLdapAndConfig(
            Consumer<MultivaluedHashMap<String, String>> scimCfgCustomizer) {
        var directory = startOpenldapAsync();
        String realmName = "it-" + UUID.randomUUID().toString().substring(0, 8);
        var realmRep = new RealmRepresentation();
        realmRep.setRealm(realmName);
        realmRep.setEnabled(true);
        admin().realms().create(realmRep);
        RealmResource realm = admin().realm(realmName);

        addScimStorageProvider(realm, scimCfgCustomizer);
        // Fail here, rather than later inside Keycloak, if the directory
        // did not come up.
        directory.join();
        String ldapId = addLdapFederation(realm);
        // Order matters: attribute mappers must run before our scim-ldap-sync
        // mapper so the UserModel has email/firstName/lastName set by the
        // time onImportUserFromLDAP fires on us. (Note: in practice the
        // initial lazy-import iteration still doesn't honor this; tests
        // requiring a fully-populated UserModel use the admin-REST path.)
        addLdapAttributeMapper(realm, ldapId, "email", "email", "mail");
        addLdapAttributeMapper(realm, ldapId, "firstName", "firstName", "givenName");
        addLdapAttributeMapper(realm, ldapId, "lastName", "lastName", "sn");
        attachScimMapper(realm, ldapId);
        return new TestRealm(realmName, ldapId, realm);
    }

    /**
     * Like {@link #newRealmWithScimAndLdapAndConfig}, but additionally attaches
     * a group-ldap-mapper to the LDAP provider so an LDAP user's group
     * memberships (seeded as {@code groupOfNames} entries under
     * {@code ou=groups,dc=test,dc=local}) materialize onto the imported
     * Keycloak UserModel via {@code getGroupsStream()}.
     */
    protected TestRealm newRealmWithScimAndLdapGroups(
            Consumer<MultivaluedHashMap<String, String>> scimCfgCustomizer) {
        return newRealmWithScimAndLdapGroups(scimCfgCustomizer, "READ_ONLY");
    }

    /** @param mode the mode of the LDAP group mapper: IMPORT, READ_ONLY or LDAP_ONLY */
    protected TestRealm newRealmWithScimAndLdapGroups(
            Consumer<MultivaluedHashMap<String, String>> scimCfgCustomizer, String mode) {
        TestRealm r = newRealmWithScimAndLdapAndConfig(scimCfgCustomizer);
        addLdapGroupMapper(r.realm(), r.ldapId(), mode);
        return r;
    }

    protected void addLdapGroupMapper(RealmResource realm, String ldapId) {
        addLdapGroupMapper(realm, ldapId, "READ_ONLY");
    }

    protected void addLdapGroupMapper(RealmResource realm, String ldapId, String mode) {
        var mapper = new ComponentRepresentation();
        mapper.setName("groups");
        mapper.setProviderType("org.keycloak.storage.ldap.mappers.LDAPStorageMapper");
        mapper.setProviderId("group-ldap-mapper");
        mapper.setParentId(ldapId);
        var cfg = new MultivaluedHashMap<String, String>();
        cfg.putSingle("groups.dn", "ou=groups,dc=test,dc=local");
        cfg.putSingle("membership.ldap.attribute", "member");
        cfg.putSingle("membership.attribute.type", "DN");
        cfg.putSingle("group.name.ldap.attribute", "cn");
        cfg.putSingle("group.object.classes", "groupOfNames");
        cfg.putSingle("mode", mode);
        cfg.putSingle("preserve.group.inheritance", "false");
        cfg.putSingle("membership.user.ldap.attribute", "uid");
        cfg.putSingle("groups.path", "/");
        cfg.putSingle("user.roles.retrieve.strategy", "LOAD_GROUPS_BY_MEMBER_ATTRIBUTE");
        mapper.setConfig(cfg);
        try (Response r = realm.components().add(mapper)) {
            if (r.getStatus() >= 400) {
                throw new IllegalStateException("LDAP group mapper create failed: " + r.getStatus());
            }
        }
    }

    /**
     * LDAP-only realm with no SCIM provider and no scim-ldap-sync mapper —
     * used by perf tests to measure Keycloak's pure federation-import cost
     * as a baseline, isolating plugin overhead.
     */
    protected TestRealm newRealmWithLdapOnly() {
        var directory = startOpenldapAsync();
        String realmName = "it-" + UUID.randomUUID().toString().substring(0, 8);
        var realmRep = new RealmRepresentation();
        realmRep.setRealm(realmName);
        realmRep.setEnabled(true);
        admin().realms().create(realmRep);
        RealmResource realm = admin().realm(realmName);

        directory.join();
        String ldapId = addLdapFederation(realm);
        addLdapAttributeMapper(realm, ldapId, "email", "email", "mail");
        addLdapAttributeMapper(realm, ldapId, "firstName", "firstName", "givenName");
        addLdapAttributeMapper(realm, ldapId, "lastName", "lastName", "sn");
        return new TestRealm(realmName, ldapId, realm);
    }

    protected void addScimStorageProvider(
            RealmResource realm,
            Consumer<MultivaluedHashMap<String, String>> customizer) {
        var scim = new ComponentRepresentation();
        scim.setName("test-scim");
        scim.setProviderType("org.keycloak.storage.UserStorageProvider");
        scim.setProviderId("scim");
        var cfg = new MultivaluedHashMap<String, String>();
        cfg.putSingle(ScimSettings.ENDPOINT, "http://host.testcontainers.internal:" + wireMock.port());
        cfg.putSingle(ScimSettings.AUTH_METHOD, "none");
        cfg.putSingle("content-type", "application/scim+json");
        cfg.putSingle("users-enabled", "true");
        cfg.putSingle("groups-enabled", "false");
        cfg.putSingle("enabled", "true");
        customizer.accept(cfg);
        // The save check needs the required role to exist before the component does.
        var requiredRole = cfg.getFirst(ScimSettings.USERS_REQUIRED_ROLE);
        if (requiredRole != null) {
            realm.roles().create(new org.keycloak.representations.idm.RoleRepresentation(requiredRole, null, false));
        }
        scim.setConfig(cfg);
        try (Response r = realm.components().add(scim)) {
            if (r.getStatus() >= 400) {
                throw new IllegalStateException("SCIM provider create failed: " + r.getStatus());
            }
        }
    }

    /** Creates the SCIM component with the old setting keys, to test the move to the new keys. */
    protected void createScimComponentWithOldKeys(
            RealmResource realm,
            Consumer<MultivaluedHashMap<String, String>> customizer) {
        var scim = new ComponentRepresentation();
        scim.setName("test-scim");
        scim.setProviderType("org.keycloak.storage.UserStorageProvider");
        scim.setProviderId("scim");
        var cfg = new MultivaluedHashMap<String, String>();
        cfg.putSingle("endpoint", "http://host.testcontainers.internal:" + wireMock.port());
        cfg.putSingle("auth-mode", "NONE");
        cfg.putSingle("content-type", "application/scim+json");
        cfg.putSingle("propagation-user", "true");
        cfg.putSingle("propagation-group", "false");
        cfg.putSingle("enabled", "true");
        customizer.accept(cfg);
        scim.setConfig(cfg);
        try (Response r = realm.components().add(scim)) {
            if (r.getStatus() >= 400) {
                throw new IllegalStateException("SCIM provider create failed: " + r.getStatus());
            }
        }
    }

    /** Fetches the realm's SCIM provider component representation. */
    protected ComponentRepresentation scimComponent(RealmResource realm) {
        return realm.components()
            .query(null, "org.keycloak.storage.UserStorageProvider").stream()
            .filter(c -> "scim".equals(c.getProviderId()))
            .findFirst().orElseThrow();
    }

    protected String addLdapFederation(RealmResource realm) {
        // Keycloak queries the directory as soon as a test touches the realm,
        // so the server has to be up before the component exists.
        openldap();
        var ldap = new ComponentRepresentation();
        ldap.setName("test-ldap");
        ldap.setProviderType("org.keycloak.storage.UserStorageProvider");
        ldap.setProviderId("ldap");
        var cfg = new MultivaluedHashMap<String, String>();
        cfg.putSingle("connectionUrl", "ldap://openldap:389");
        cfg.putSingle("bindDn", "cn=admin,dc=test,dc=local");
        cfg.putSingle("bindCredential", "adminpassword");
        cfg.putSingle("usersDn", "ou=users,dc=test,dc=local");
        cfg.putSingle("userObjectClasses", "inetOrgPerson, organizationalPerson");
        cfg.putSingle("rdnLDAPAttribute", "uid");
        cfg.putSingle("uuidLDAPAttribute", "entryUUID");
        cfg.putSingle("usernameLDAPAttribute", "uid");
        cfg.putSingle("editMode", "READ_ONLY");
        cfg.putSingle("importEnabled", "true");
        cfg.putSingle("syncRegistrations", "false");
        cfg.putSingle("vendor", "other");
        cfg.putSingle("authType", "simple");
        cfg.putSingle("searchScope", "1");
        ldap.setConfig(cfg);
        try (Response r = realm.components().add(ldap)) {
            if (r.getStatus() >= 400) {
                throw new IllegalStateException("LDAP federation create failed: " + r.getStatus());
            }
            var location = r.getLocation();
            assertNotNull(location, "expected Location header after LDAP component create");
            String path = location.getPath();
            return path.substring(path.lastIndexOf('/') + 1);
        }
    }

    protected void addLdapAttributeMapper(
            RealmResource realm, String ldapId, String name, String userAttr, String ldapAttr) {
        var mapper = new ComponentRepresentation();
        mapper.setName(name);
        mapper.setProviderType("org.keycloak.storage.ldap.mappers.LDAPStorageMapper");
        mapper.setProviderId("user-attribute-ldap-mapper");
        mapper.setParentId(ldapId);
        var cfg = new MultivaluedHashMap<String, String>();
        cfg.putSingle("user.model.attribute", userAttr);
        cfg.putSingle("ldap.attribute", ldapAttr);
        cfg.putSingle("read.only", "true");
        cfg.putSingle("always.read.value.from.ldap", "true");
        cfg.putSingle("is.mandatory.in.ldap", "false");
        mapper.setConfig(cfg);
        try (Response r = realm.components().add(mapper)) {
            if (r.getStatus() >= 400) {
                throw new IllegalStateException("LDAP attr mapper " + name + " failed: " + r.getStatus());
            }
        }
    }

    protected void attachScimMapper(RealmResource realm, String ldapId) {
        var mapper = new ComponentRepresentation();
        mapper.setName("test-scim-mapper");
        mapper.setProviderType("org.keycloak.storage.ldap.mappers.LDAPStorageMapper");
        mapper.setProviderId("scim-ldap-sync");
        mapper.setParentId(ldapId);
        try (Response r = realm.components().add(mapper)) {
            if (r.getStatus() >= 400) {
                throw new IllegalStateException("Mapper create failed: " + r.getStatus());
            }
        }
    }

    protected String createAdminUser(RealmResource realm, String username, String email) {
        var user = new UserRepresentation();
        user.setUsername(username);
        user.setEmail(email);
        user.setEmailVerified(true);
        user.setEnabled(true);
        try (Response resp = realm.users().create(user)) {
            if (resp.getStatus() >= 400) {
                throw new IllegalStateException("admin user create for " + username
                    + " failed: " + resp.getStatus() + " " + resp.readEntity(String.class));
            }
            String path = resp.getLocation().getPath();
            return path.substring(path.lastIndexOf('/') + 1);
        }
    }

    /**
     * Allow arbitrary user attributes (e.g. extension-mapped attributes) to be set via
     * admin REST. Keycloak 25's declarative user profile rejects unknown
     * attributes by default; setting unmanagedAttributePolicy=ENABLED is the
     * standard way operators turn that gate off when running plugins that
     * use custom attributes. Tests of attribute-driven plugin behavior need
     * the same.
     */
    protected void enableUnmanagedUserAttributes(RealmResource realm) {
        var profile = realm.users().userProfile();
        var cfg = profile.getConfiguration();
        cfg.setUnmanagedAttributePolicy(
            org.keycloak.representations.userprofile.config.UPConfig.UnmanagedAttributePolicy.ENABLED);
        profile.update(cfg);
    }

    protected void enableScimEventListener(RealmResource realm) {
        var rep = realm.toRepresentation();
        var listeners = new ArrayList<String>();
        if (rep.getEventsListeners() != null) {
            listeners.addAll(rep.getEventsListeners());
        }
        if (!listeners.contains("scim")) {
            listeners.add("scim");
        }
        rep.setEventsListeners(listeners);
        realm.update(rep);
    }

    // ---------- WireMock stubs ----------

    protected void stubScimUserCreateOk() {
        stubScimUserCreateOk(0);
    }

    /**
     * Stubs {@code POST /Bulk} to return HTTP 200 with a SCIM BulkResponse whose
     * {@code Operations[]} echo each request op's {@code bulkId} (the KC-generated
     * user id) with {@code status:201} and a fresh {@code id}/{@code location}.
     *
     * <p>The response body is generated dynamically from the request body by
     * {@link ScimBulkResponseTransformer}, because the kcUserIds are not known to
     * the test ahead of time. Crucially the per-op {@code "id"} field is what the
     * SDK's {@code BulkResponseOperation.getResourceId()} reads (it maps to the
     * RFC7643 {@code id} attribute, NOT {@code location}); the plugin only saves a
     * mapping when that resource id is present, so the stub emits an explicit
     * {@code "id"} per op.
     */
    protected void stubScimBulkOk() {
        stubScimBulkOk(0);
    }

    /**
     * Like {@link #stubScimBulkOk()} but the response carries a fixed per-request
     * delay, modelling a slow downstream SCIM sink. The delay is applied once per
     * {@code POST /Bulk} request — i.e. once per <em>batch</em> of up to K ops —
     * so it models the round-trip latency amortized across the batch, NOT any
     * per-op server processing cost. Used by the latency-sweep perf characterization.
     */
    protected void stubScimBulkOk(int delayMs) {
        var response = aResponse()
            .withStatus(200)
            .withHeader("Content-Type", "application/scim+json")
            .withTransformers(ScimBulkResponseTransformer.NAME);
        if (delayMs > 0) {
            response = response.withFixedDelay(delayMs);
        }
        wireMock.stubFor(post(urlPathEqualTo("/Bulk")).willReturn(response));
    }

    /**
     * Like {@link #stubScimUserCreateOk()} but every create waits a fixed time
     * before it answers. A run of many users then lasts long enough for a
     * test to act while it is still going.
     */
    protected void stubScimUserCreateOk(int delayMs) {
        // UserAdapter.apply(User) calls .get() on id/userName/displayName/active,
        // so all four must be present or the adapter throws and the mapping
        // never gets persisted. The id must fit in the SCIM_RESOURCE.EXTERNAL_ID
        // column (VARCHAR(36)); a bare UUID is exactly 36 characters.
        var response = aResponse()
            .withStatus(201)
            .withHeader("Content-Type", "application/scim+json")
            .withBody("""
                {
                  "id": "%s",
                  "userName": "placeholder",
                  "displayName": "placeholder",
                  "active": true,
                  "schemas": ["urn:ietf:params:scim:schemas:core:2.0:User"]
                }""".formatted(UUID.randomUUID()));
        if (delayMs > 0) {
            response = response.withFixedDelay(delayMs);
        }
        wireMock.stubFor(post(urlPathEqualTo("/Users")).willReturn(response));
    }

    /**
     * A 201 for one userName. Added after a catch-all, it takes precedence.
     *
     * @return the remote id that the stub gives the user
     */
    protected String stubScimUserCreateOkFor(String userName) {
        String id = UUID.randomUUID().toString();
        wireMock.stubFor(post(urlPathEqualTo("/Users"))
            .withRequestBody(matchingJsonPath("$.userName", equalTo(userName)))
            .willReturn(aResponse().withStatus(201)
                .withHeader("Content-Type", "application/scim+json")
                .withBody("""
                    {
                      "id": "%s",
                      "userName": "%s",
                      "displayName": "placeholder",
                      "active": true,
                      "schemas": ["urn:ietf:params:scim:schemas:core:2.0:User"]
                    }""".formatted(id, userName))));
        return id;
    }

    /** Current count of POST /Bulk requests WireMock has received. */
    protected int bulkPostCount() {
        return wireMock.countRequestsMatching(
            postRequestedFor(urlPathEqualTo("/Bulk")).build()).getCount();
    }

    /** Current count of per-op POST /Users requests WireMock has received. */
    protected int perUserPostCount() {
        return wireMock.countRequestsMatching(
            postRequestedFor(urlPathEqualTo("/Users")).build()).getCount();
    }

    /** Polls until WireMock has seen at least {@code atLeast} POST /Bulk requests. */
    protected void awaitBulkPostCount(int atLeast) {
        await().atMost(60, SECONDS).untilAsserted(() -> {
            int bulks = bulkPostCount();
            assertTrue(bulks >= atLeast,
                "expected at least " + atLeast + " POST /Bulk request(s), got " + bulks);
        });
    }

    /**
     * Blocks until the POST /Bulk count has stopped changing — i.e. the outbox
     * sender has sent the creates and all mappings are persisted. Polls the count and
     * returns once it has been stable across a short settle window. Used before
     * re-syncing so first-sync mapping persistence does not race the re-import.
     */
    protected void awaitBulkPostCountStable() {
        await().atMost(90, SECONDS).pollInterval(500, java.util.concurrent.TimeUnit.MILLISECONDS)
            .until(new java.util.concurrent.Callable<Boolean>() {
                private int last = -1;
                private int stableReads = 0;

                @Override
                public Boolean call() {
                    int now = bulkPostCount();
                    if (now == last) {
                        stableReads++;
                    } else {
                        stableReads = 0;
                        last = now;
                    }
                    // Require it to be non-zero and unchanged across a generous
                    // window: the outbox sends asynchronously and can have a
                    // mid-sync lull, so a short stability window can fire while a
                    // straggler op is still queued. ~6s of no change is safe.
                    return now > 0 && stableReads >= 12;
                }
            });
    }

    protected void stubScimUserUpdateOk() {
        wireMock.stubFor(put(urlMatching("/Users/.*"))
            .willReturn(aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/scim+json")
                .withBody("""
                    {
                      "id": "ext-updated",
                      "userName": "placeholder",
                      "schemas": ["urn:ietf:params:scim:schemas:core:2.0:User"]
                    }""")));
    }

    /** Stubs GET /Users/{extId} returning a minimal valid User with the given active state. */
    protected void stubScimUserGet(String extId, boolean active) {
        wireMock.stubFor(get(urlPathEqualTo("/Users/" + extId))
            .willReturn(aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/scim+json")
                .withBody("""
                    {
                      "id": "%s",
                      "userName": "placeholder",
                      "displayName": "placeholder",
                      "active": %s,
                      "schemas": ["urn:ietf:params:scim:schemas:core:2.0:User"]
                    }""".formatted(extId, active))));
    }

    /** Stubs GET /Users/{extId} as 404 (resource already gone downstream). */
    protected void stubScimUserGet404(String extId) {
        wireMock.stubFor(get(urlPathEqualTo("/Users/" + extId))
            .willReturn(aResponse().withStatus(404)));
    }

    /** Current count of PUT requests to /Users/{extId}. */
    protected int userPutCountFor(String extId) {
        return wireMock.countRequestsMatching(
            putRequestedFor(urlPathEqualTo("/Users/" + extId)).build()).getCount();
    }

    /** Current count of DELETE /Users/* requests. */
    protected int userDeleteCount() {
        return wireMock.countRequestsMatching(
            deleteRequestedFor(urlPathMatching("/Users/.*")).build()).getCount();
    }

    /** Like {@link #stubScimUserCreateOk()} but with a caller-chosen resource id,
     *  so tests can correlate later traffic. */
    protected void stubScimUserCreateOk(String extId) {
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
                    }""".formatted(extId))));
    }

    /** POST /Users returns HTTP 503, a transient endpoint failure. */
    protected void stubScimUserCreate503() {
        wireMock.stubFor(post(urlPathEqualTo("/Users"))
            .willReturn(aResponse()
                .withStatus(503)
                .withHeader("Content-Type", "application/scim+json")
                .withBody("{\"detail\":\"service unavailable\"}")));
    }

    protected void stubScimUserDeleteOk() {
        wireMock.stubFor(delete(urlPathMatching("/Users/.*"))
            .willReturn(aResponse().withStatus(204)));
    }

    protected void stubScimGroupCreateOk() {
        // GroupAdapter.apply(Group) calls .get() on id and displayName.
        // The id (used as our external-id in the mapping table) must fit
        // the VARCHAR(36) column.
        wireMock.stubFor(post(urlPathEqualTo("/Groups"))
            .willReturn(aResponse()
                .withStatus(201)
                .withHeader("Content-Type", "application/scim+json")
                .withBody("""
                    {
                      "id": "%s",
                      "displayName": "placeholder",
                      "schemas": ["urn:ietf:params:scim:schemas:core:2.0:Group"]
                    }""".formatted(UUID.randomUUID()))));
    }

    protected void stubScimGroupUpdateOk() {
        wireMock.stubFor(put(urlMatching("/Groups/.*"))
            .willReturn(aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/scim+json")
                .withBody("""
                    {
                      "id": "ext-updated",
                      "displayName": "placeholder",
                      "schemas": ["urn:ietf:params:scim:schemas:core:2.0:Group"]
                    }""")));
    }

    protected void stubScimGroupDeleteOk() {
        wireMock.stubFor(delete(urlPathMatching("/Groups/.*"))
            .willReturn(aResponse().withStatus(204)));
    }

    protected void stubScimGroupPatchOk() {
        wireMock.stubFor(patch(urlMatching("/Groups/.*"))
            .willReturn(aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/scim+json")
                .withBody("""
                    {
                      "id": "ext-patched",
                      "displayName": "placeholder",
                      "schemas": ["urn:ietf:params:scim:schemas:core:2.0:Group"]
                    }""")));
    }

    /** Polls until WireMock has seen at least one POST to /Users with the given userName. */
    protected void awaitUserPostFor(String userName) {
        await().atMost(20, SECONDS).untilAsserted(() ->
            wireMock.verify(postRequestedFor(urlPathEqualTo("/Users"))
                .withRequestBody(matchingJsonPath("$.userName", equalTo(userName))))
        );
    }

    /** Polls until WireMock has seen at least one POST to /Groups with the given displayName. */
    protected void awaitGroupPostFor(String displayName) {
        await().atMost(20, SECONDS).untilAsserted(() ->
            wireMock.verify(postRequestedFor(urlPathEqualTo("/Groups"))
                .withRequestBody(matchingJsonPath("$.displayName", equalTo(displayName))))
        );
    }

    /** Current count of single-member delta add PATCHes (op=add with a members body) to /Groups/*. */
    protected int memberAddPatchCount() {
        return wireMock.countRequestsMatching(
            patchRequestedFor(urlPathMatching("/Groups/.*"))
                .withRequestBody(containing("\"op\":\"add\""))
                .withRequestBody(containing("members"))
                .build()
        ).getCount();
    }

    /** Current count of single-member delta remove PATCHes (op=remove) to /Groups/*. */
    protected int memberRemovePatchCount() {
        return wireMock.countRequestsMatching(
            patchRequestedFor(urlPathMatching("/Groups/.*"))
                .withRequestBody(containing("\"op\":\"remove\""))
                .withRequestBody(containing("members"))
                .build()
        ).getCount();
    }

    /** Polls until WireMock has seen at least {@code atLeast} member-add PATCHes to /Groups/*. */
    protected void awaitMemberAddPatchCount(int atLeast) {
        await().atMost(30, SECONDS).untilAsserted(() -> {
            int memberAdds = memberAddPatchCount();
            assertTrue(memberAdds >= atLeast,
                "expected at least " + atLeast + " member-add PATCH(es) to /Groups/*, got " + memberAdds);
        });
    }

    /**
     * Looks up a top-level group by name via the admin API, returning its
     * representation or {@code null} if no such group exists. Used by reconciler
     * ITs to observe whether a federated group is materialized (or removed)
     * after a full LDAP sync.
     */
    protected GroupRepresentation findGroupByName(RealmResource realm, String name) {
        return realm.groups().groups().stream()
            .filter(g -> name.equals(g.getName()))
            .findFirst()
            .orElse(null);
    }

    protected String createGroup(RealmResource realm, String name) {
        var rep = new GroupRepresentation();
        rep.setName(name);
        try (Response resp = realm.groups().add(rep)) {
            if (resp.getStatus() >= 400) {
                throw new IllegalStateException("admin group create for " + name
                    + " failed: " + resp.getStatus());
            }
            String path = resp.getLocation().getPath();
            return path.substring(path.lastIndexOf('/') + 1);
        }
    }

    // ---------- LDAP manipulation ----------

    /**
     * Bulk-add N inetOrgPerson entries under {@code ou=users,dc=test,dc=local}.
     * Returns the list of usernames created (uid={@code prefix}<i>i</i>).
     */
    protected List<String> seedLdapUsers(String prefix, int count) throws NamingException {
        var ctx = new InitialDirContext(newLdapEnv());
        var created = new ArrayList<String>(count);
        try {
            for (int i = 0; i < count; i++) {
                String uid = prefix + i;
                var attrs = new BasicAttributes();
                var oc = new BasicAttribute("objectClass");
                oc.add("inetOrgPerson");
                oc.add("organizationalPerson");
                oc.add("person");
                oc.add("top");
                attrs.put(oc);
                attrs.put("cn", uid + " perf");
                attrs.put("sn", "perf");
                attrs.put("givenName", uid);
                attrs.put("uid", uid);
                attrs.put("mail", uid + "@perf.test");
                attrs.put("userPassword", "perfpass");
                ctx.createSubcontext("uid=" + uid + ",ou=users,dc=test,dc=local", attrs);
                created.add(uid);
            }
        } finally {
            ctx.close();
        }
        return created;
    }

    /** Convenience: build the LDAP DN for a uid under the seeded users OU. */
    protected static String ldapUserDn(String uid) {
        return "uid=" + uid + ",ou=users,dc=test,dc=local";
    }

    /** JNDI settings for the directory server. Starts it if it is not up yet. */
    protected Hashtable<String, String> newLdapEnv() {
        openldap();
        return ldapEnv();
    }

    /** Same settings, but for callers that already know the server is up. */
    private static Hashtable<String, String> ldapEnv() {
        var env = new Hashtable<String, String>();
        env.put(Context.INITIAL_CONTEXT_FACTORY, "com.sun.jndi.ldap.LdapCtxFactory");
        env.put(Context.PROVIDER_URL,
            "ldap://" + openldap.getHost() + ":" + openldap.getMappedPort(389));
        env.put(Context.SECURITY_AUTHENTICATION, "simple");
        env.put(Context.SECURITY_PRINCIPAL, "cn=admin,dc=test,dc=local");
        env.put(Context.SECURITY_CREDENTIALS, "adminpassword");
        return env;
    }

    protected void deleteLdapEntry(String dn) throws NamingException {
        var ctx = new InitialDirContext(newLdapEnv());
        try {
            ctx.destroySubcontext(dn);
        } finally {
            ctx.close();
        }
    }

    protected void modifyLdapAttribute(String dn, String attr, String value) throws NamingException {
        var ctx = new InitialDirContext(newLdapEnv());
        try {
            var mod = new ModificationItem(
                DirContext.REPLACE_ATTRIBUTE,
                new BasicAttribute(attr, value));
            ctx.modifyAttributes(dn, new ModificationItem[]{mod});
        } finally {
            ctx.close();
        }
    }

    /**
     * REPLACEs a multi-valued LDAP attribute with the given values. The OpenLDAP
     * container is shared across all test methods in a class and is NOT reset
     * between them, so a test that mutates shared LDAP state (e.g. a group's
     * {@code member} list) must restore it — otherwise later tests see the
     * mutation. Use this to reset a group's membership to its seeded set.
     */
    protected void setLdapAttribute(String dn, String attr, String... values) throws NamingException {
        var ctx = new InitialDirContext(newLdapEnv());
        try {
            var ba = new BasicAttribute(attr);
            for (String v : values) {
                ba.add(v);
            }
            ctx.modifyAttributes(dn, new ModificationItem[]{
                new ModificationItem(DirContext.REPLACE_ATTRIBUTE, ba)});
        } finally {
            ctx.close();
        }
    }

    /** Restores the seeded alice entry. Tests that delete alice should call this in a finally. */
    protected void reAddAlice() throws NamingException {
        var ctx = new InitialDirContext(newLdapEnv());
        try {
            var attrs = new BasicAttributes();
            var oc = new BasicAttribute("objectClass");
            oc.add("inetOrgPerson");
            oc.add("organizationalPerson");
            oc.add("person");
            oc.add("top");
            attrs.put(oc);
            attrs.put("cn", "Alice Anderson");
            attrs.put("sn", "Anderson");
            attrs.put("givenName", "Alice");
            attrs.put("uid", "alice");
            attrs.put("mail", "alice@test.local");
            attrs.put("userPassword", "alicepass");
            ctx.createSubcontext("uid=alice,ou=users,dc=test,dc=local", attrs);
        } finally {
            ctx.close();
        }
    }

    // ---------- Reconciler endpoint ----------

    /** Client id of the service-account client the reconcile helpers create per realm. */
    protected static final String RECONCILE_CLIENT_ID = "it-reconcile-admin";

    /** Secret shared by every service-account client these helpers create. */
    protected static final String SERVICE_ACCOUNT_SECRET = "it-service-account-secret";

    /** Realms that already have {@link #RECONCILE_CLIENT_ID} provisioned. */
    private static final Set<String> reconcileClientRealms = ConcurrentHashMap.newKeySet();

    /** Stale threshold of 48 hours, in seconds. */
    protected static final long FORTY_EIGHT_HOURS = 48 * 3600L;

    /**
     * Runs one reconcile pass. A null {@code staleThresholdSeconds} sends no
     * query parameter, so the pass uses the component setting.
     */
    protected HttpResponse<String> postReconcile(
            String realmName, String componentId, Long staleThresholdSeconds) throws Exception {
        return postReconcile(realmName, componentId, staleThresholdSeconds, reconcileToken(realmName));
    }

    /**
     * Runs one reconcile pass in which every federated user is stale. The
     * smallest threshold is 1 second, so the helper first waits a bit more
     * than 1 second. Then each last-seen time from before the call is stale.
     */
    protected HttpResponse<String> postReconcileAllStale(String realmName, String componentId) throws Exception {
        Thread.sleep(1100);
        return postReconcile(realmName, componentId, 1L);
    }

    /** Like {@link #postReconcileAllStale}, with more query parameters, for example {@code dryRun=true}. */
    protected HttpResponse<String> postReconcileAllStale(String realmName, String componentId, String query)
            throws Exception {
        Thread.sleep(1100);
        var http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        var request = HttpRequest.newBuilder(URI.create(
                keycloak().getAuthServerUrl() + "/admin/realms/" + realmName
                    + "/scim/components/" + componentId + "/reconcile?staleThresholdSeconds=1&" + query))
            .POST(HttpRequest.BodyPublishers.noBody())
            .header("Authorization", "Bearer " + reconcileToken(realmName));
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    /**
     * Same as {@link #postReconcile(String, String, Long)} but with a caller-supplied
     * bearer token. Pass null to send the request with no Authorization header.
     */
    protected HttpResponse<String> postReconcile(
            String realmName, String componentId, Long staleThresholdSeconds, String token) throws Exception {
        var http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        var request = HttpRequest.newBuilder(URI.create(
            keycloak().getAuthServerUrl() + "/admin/realms/" + realmName
                + "/scim/components/" + componentId + "/reconcile"
                + (staleThresholdSeconds == null ? "" : "?staleThresholdSeconds=" + staleThresholdSeconds)))
            .POST(HttpRequest.BodyPublishers.noBody());
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    /**
     * Returns a fresh access token of the given realm that may call the
     * reconcile route of that realm.
     *
     * <p>The first call for a realm creates a confidential client with a
     * service account and grants that account the realm-management
     * manage-users role; later calls reuse it and just mint a new token, which
     * keeps the helper safe for test classes that run longer than the realm's
     * access-token lifespan.
     */
    protected String reconcileToken(String realmName) throws Exception {
        if (reconcileClientRealms.add(realmName)) {
            createServiceAccountClient(realmName, RECONCILE_CLIENT_ID, true);
        }
        return serviceAccountToken(realmName, RECONCILE_CLIENT_ID);
    }

    /**
     * Creates a confidential client in the realm with service accounts enabled,
     * using {@link #SERVICE_ACCOUNT_SECRET} as its secret. When
     * {@code grantManageUsers} is set, the client's service-account user is
     * given the realm-management manage-users role. The client gets the
     * kc-admin-api client scope when the realm has it.
     */
    protected void createServiceAccountClient(
            String realmName, String clientId, boolean grantManageUsers) {
        RealmResource realm = admin().realm(realmName);

        var client = new ClientRepresentation();
        client.setClientId(clientId);
        client.setSecret(SERVICE_ACCOUNT_SECRET);
        client.setEnabled(true);
        client.setPublicClient(false);
        client.setServiceAccountsEnabled(true);
        client.setStandardFlowEnabled(false);
        client.setDirectAccessGrantsEnabled(false);
        try (Response r = realm.clients().create(client)) {
            if (r.getStatus() >= 400) {
                throw new IllegalStateException(
                    "service-account client create failed: " + r.getStatus());
            }
        }

        String clientUuid = realm.clients().findByClientId(clientId).get(0).getId();
        // Keycloak 26.8.2 and later accept an admin API token only with the
        // kc-admin-api scope. Older versions have no such scope.
        realm.clientScopes().findAll().stream()
            .filter(scope -> "kc-admin-api".equals(scope.getName()))
            .findFirst()
            .ifPresent(scope -> realm.clients().get(clientUuid).addDefaultClientScope(scope.getId()));

        if (!grantManageUsers) {
            return;
        }

        var serviceAccount = realm.clients().get(clientUuid).getServiceAccountUser();
        String realmManagementUuid = realm.clients().findByClientId("realm-management").get(0).getId();
        var manageUsers = realm.clients().get(realmManagementUuid)
            .roles().get("manage-users").toRepresentation();
        realm.users().get(serviceAccount.getId())
            .roles().clientLevel(realmManagementUuid).add(List.of(manageUsers));
    }

    /** Fetches a client_credentials access token for a client created by
     *  {@link #createServiceAccountClient}. */
    protected String serviceAccountToken(String realmName, String clientId) throws Exception {
        var form = "grant_type=client_credentials"
            + "&client_id=" + URLEncoder.encode(clientId, StandardCharsets.UTF_8)
            + "&client_secret=" + URLEncoder.encode(SERVICE_ACCOUNT_SECRET, StandardCharsets.UTF_8);
        var http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        var response = http.send(
            HttpRequest.newBuilder(URI.create(
                keycloak().getAuthServerUrl() + "/realms/" + realmName
                    + "/protocol/openid-connect/token"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form))
                .build(),
            HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IllegalStateException(
                "token request failed: " + response.statusCode() + " " + response.body());
        }
        return extractJsonString(response.body(), "access_token");
    }

    /** Access token for the container's master-realm admin, via the admin client. */
    protected static String masterAdminToken() {
        return admin().tokenManager().getAccessTokenString();
    }

    /** Minimal string-field reader, so the ITs don't need a JSON parser on the classpath. */
    private static String extractJsonString(String json, String field) {
        var matcher = java.util.regex.Pattern
            .compile("\"" + java.util.regex.Pattern.quote(field) + "\"\\s*:\\s*\"([^\"]*)\"")
            .matcher(json);
        if (!matcher.find()) {
            throw new IllegalStateException("no '" + field + "' in response: " + json);
        }
        return matcher.group(1);
    }

    // ---------- generic ----------

    /**
     * Triggers a full federation sync, tolerating the transient HTTP 400 /
     * {@code BindException: Cannot assign requested address} that Keycloak can
     * surface when its LDAP connection pool briefly cannot open a socket (an
     * environmental hiccup under ephemeral-port pressure, not a data error).
     * Retries with a generous backoff window.
     */
    protected void triggerFullSync(TestRealm r) {
        triggerFullSync(r.realm(), r.ldapId());
    }

    /**
     * Same tolerant retry as {@link #triggerFullSync(TestRealm)}, for a caller
     * that already holds a {@link RealmResource} and LDAP component id instead
     * of a {@link TestRealm}.
     */
    protected void triggerFullSync(RealmResource realm, String ldapId) {
        RuntimeException last = null;
        for (int attempt = 0; attempt < 15; attempt++) {
            try {
                realm.userStorage().syncUsers(ldapId, "triggerFullSync");
                return;
            } catch (RuntimeException e) {
                last = e;
                sleepQuietly(5);
            }
        }
        throw last;
    }

    /**
     * Reads the {@code keycloak_scim_*} series from {@code /metrics} on the
     * management port of the shared Keycloak. The key is the series name
     * with its labels, as Prometheus writes it.
     */
    protected static java.util.Map<String, Double> scimMetrics() throws Exception {
        return scimMetrics(keycloak());
    }

    /** Like {@link #scimMetrics()}, for any Keycloak container. */
    protected static java.util.Map<String, Double> scimMetrics(KeycloakContainer node) throws Exception {
        var response = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build().send(
            HttpRequest.newBuilder(URI.create(node.getMgmtServerUrl() + "/metrics")).GET().build(),
            HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IllegalStateException("unexpected /metrics response " + response.statusCode());
        }
        var series = new java.util.TreeMap<String, Double>();
        for (String line : response.body().split("\n")) {
            int space = line.lastIndexOf(' ');
            if (line.startsWith("keycloak_scim_") && space > 0) {
                series.put(line.substring(0, space), Double.parseDouble(line.substring(space + 1)));
            }
        }
        return series;
    }

    /**
     * Waits until the shared Keycloak has no async SCIM work queued or
     * running, for 30 seconds at most. Use it before a check that a SCIM
     * call did not occur: when the work is done, a call that did not occur
     * will not occur later. Two zero reads of
     * {@code keycloak_scim_async_pending} in a row are required, 100 ms apart.
     */
    protected static void awaitScimIdle() {
        awaitScimIdle(keycloak());
    }

    /** Like {@link #awaitScimIdle()}, for any Keycloak container. */
    protected static void awaitScimIdle(KeycloakContainer node) {
        awaitScimIdle(node, 30);
    }

    private static void awaitScimIdle(KeycloakContainer node, int seconds) {
        int[] zeros = {0};
        await().atMost(seconds, SECONDS).pollInterval(100, java.util.concurrent.TimeUnit.MILLISECONDS).until(() -> {
            Double pending = scimMetrics(node).get("keycloak_scim_async_pending");
            if (pending == null) {
                throw new IllegalStateException("/metrics has no keycloak_scim_async_pending");
            }
            zeros[0] = pending == 0 ? zeros[0] + 1 : 0;
            return zeros[0] >= 2;
        });
    }

    protected static void sleepQuietly(int seconds) {
        try {
            Thread.sleep(seconds * 1000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
