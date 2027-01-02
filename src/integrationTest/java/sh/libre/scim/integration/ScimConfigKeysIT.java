package sh.libre.scim.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.UUID;

import jakarta.ws.rs.BadRequestException;

import org.junit.jupiter.api.Test;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.common.util.MultivaluedHashMap;
import org.keycloak.representations.idm.ComponentExportRepresentation;
import org.keycloak.representations.idm.ComponentRepresentation;
import org.keycloak.representations.idm.RealmRepresentation;

/**
 * The setting keys, seen through the admin REST API, a partial export, and a
 * realm import. 3.0 does not read the keys from before 2.0.
 */
class ScimConfigKeysIT extends IntegrationTestBase {

    private static final String MASK = "**********";
    private static final String USER_STORAGE = "org.keycloak.storage.UserStorageProvider";

    private RealmResource newRealm() {
        String name = "it-" + UUID.randomUUID().toString().substring(0, 8);
        var rep = new RealmRepresentation();
        rep.setRealm(name);
        rep.setEnabled(true);
        admin().realms().create(rep);
        return admin().realm(name);
    }

    /** A component with a bearer token. Groups are off. Users are on only when usersEnabled is true. */
    private RealmResource realmWithToken(boolean usersEnabled) {
        var realm = newRealm();
        addScimStorageProvider(realm, cfg -> {
            cfg.putSingle("users-enabled", Boolean.toString(usersEnabled));
            cfg.putSingle("groups-update-method", "put");
            cfg.putSingle("auth-method", "bearer");
            cfg.putSingle("auth-bearer-token", "t");
        });
        return realm;
    }

    @Test
    void keysFromBefore2_0_areNotMoved() {
        var realm = newRealm();
        addScimStorageProvider(realm, cfg -> {
            cfg.remove("users-enabled");
            cfg.remove("groups-enabled");
            cfg.putSingle("group-patchOp", "false");
            cfg.putSingle("auth-pass", "t");
        });
        var cfg = scimComponent(realm).getConfig();
        assertEquals("none", cfg.getFirst("auth-method"));
        assertEquals("true", cfg.getFirst("users-enabled"), "a create stores the switch as the form shows it");
        assertEquals("true", cfg.getFirst("groups-enabled"));
        assertFalse(cfg.containsKey("groups-update-method"), "the old key is not moved");
        assertFalse(cfg.containsKey("auth-bearer-token"), "the old secret is not moved");
        assertFalse(cfg.containsKey("group-patchOp"), "an undeclared key is removed from the GET");
    }

    @Test
    void theFormRoundTripKeepsValuesAndTheSecret() {
        stubScimUserCreateOk();
        var realm = realmWithToken(true);
        enableScimEventListener(realm);
        var before = scimComponent(realm);
        var beforeCfg = new MultivaluedHashMap<>(before.getConfig());

        before.getConfig().putSingle("sync-export-page-size", "7");
        realm.components().component(before.getId()).update(before);

        var afterCfg = scimComponent(realm).getConfig();
        assertEquals("7", afterCfg.getFirst("sync-export-page-size"));
        afterCfg.remove("sync-export-page-size");
        assertEquals(beforeCfg, afterCfg, "the save changes no other value");

        createAdminUser(realm, "ck-user", "ck-user@test.local");
        await().atMost(20, SECONDS).untilAsserted(() ->
            wireMock.verify(postRequestedFor(urlPathEqualTo("/Users"))
                .withRequestBody(matchingJsonPath("$.userName", equalTo("ck-user")))
                .withHeader("Authorization", equalTo("Bearer t"))));
    }

    @Test
    void secretsAreMaskedAndNotExported() {
        var realm = realmWithToken(false);
        assertEquals(MASK, scimComponent(realm).getConfig().getFirst("auth-bearer-token"));

        var exported = realm.partialExport(false, false).getComponents().get(USER_STORAGE);
        assertNotNull(exported);
        var scim = exported.stream().filter(c -> "scim".equals(c.getProviderId())).toList();
        assertEquals(1, scim.size());
        var cfg = scim.get(0).getConfig();
        assertTrue(cfg.values().stream().flatMap(List::stream).noneMatch("t"::equals),
            "no exported value is the clear secret");
    }

    @Test
    void aRealmImportKeepsTheKeysAndTheSecret() {
        String name = "it-" + UUID.randomUUID().toString().substring(0, 8);
        var cfg = new MultivaluedHashMap<String, String>();
        cfg.putSingle("endpoint", "http://host.testcontainers.internal:" + wireMock.port());
        cfg.putSingle("auth-method", "bearer");
        cfg.putSingle("auth-bearer-token", "t");
        cfg.putSingle("groups-update-method", "put");
        cfg.putSingle("users-enabled", "true");
        var component = new ComponentExportRepresentation();
        component.setName("imported-scim");
        component.setProviderId("scim");
        component.setConfig(cfg);
        var components = new MultivaluedHashMap<String, ComponentExportRepresentation>();
        components.add(USER_STORAGE, component);
        var rep = new RealmRepresentation();
        rep.setRealm(name);
        rep.setEnabled(true);
        rep.setComponents(components);
        admin().realms().create(rep);

        var stored = scimComponent(admin().realm(name)).getConfig();
        assertEquals("bearer", stored.getFirst("auth-method"));
        assertEquals("true", stored.getFirst("users-enabled"));
        assertEquals("put", stored.getFirst("groups-update-method"));
        assertEquals(MASK, stored.getFirst("auth-bearer-token"));
    }

    @Test
    void clearingAValueKeepsItCleared() {
        var realm = realmWithToken(false);
        var c = scimComponent(realm);
        c.getConfig().putSingle("sync-export-page-size", "7");
        realm.components().component(c.getId()).update(c);

        // Keycloak removes a blank key.
        var cleared = scimComponent(realm);
        cleared.getConfig().putSingle("sync-export-page-size", "");
        realm.components().component(cleared.getId()).update(cleared);

        assertFalse(scimComponent(realm).getConfig().containsKey("sync-export-page-size"),
            "a cleared value stays cleared");
    }

    @Test
    void theRequiredRoleMustExist() {
        var realm = realmWithToken(false);
        ComponentRepresentation c = scimComponent(realm);
        c.getConfig().putSingle("users-required-role", "missing-role");
        var e = assertThrows(BadRequestException.class,
            () -> realm.components().component(c.getId()).update(c));
        String body = e.getResponse().readEntity(String.class);
        assertTrue(body.contains("users-required-role"), body);
    }
}
