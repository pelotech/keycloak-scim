package sh.libre.scim.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.keycloak.common.util.MultivaluedHashMap;
import org.keycloak.component.ComponentModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.KeycloakTransactionManager;
import org.keycloak.models.RealmModel;
import org.keycloak.models.RealmProvider;
import sh.libre.scim.storage.ScimStorageProviderFactory;

class StartupKeyMoveTest {

    private static ComponentModel component(String id, String providerId, boolean moved) {
        var m = new ComponentModel();
        m.setId(id);
        m.setProviderId(providerId);
        var config = new MultivaluedHashMap<String, String>();
        if (!moved) {
            config.putSingle("group-patchOp", "false"); // an old key, no switches
        } else {
            config.putSingle(ScimSettings.USERS_ENABLED, "true");
            config.putSingle(ScimSettings.GROUPS_ENABLED, "true");
        }
        m.setConfig(config);
        return m;
    }

    @Test
    void movesOnlyComponentsThatNeedIt_andOneFailureDoesNotStopTheRest() {
        var legacyA = component("a", ScimStorageProviderFactory.ID, false);
        var done = component("b", ScimStorageProviderFactory.ID, true);
        var legacyC = component("c", ScimStorageProviderFactory.ID, false);
        // Both switches are set, but a renamed key is not copied yet.
        var half = component("e", ScimStorageProviderFactory.ID, true);
        half.getConfig().putSingle("group-patchOp", "false");
        var other = component("d", "ldap", false);

        var realm = mock(RealmModel.class);
        when(realm.getId()).thenReturn("r");
        when(realm.getComponentsStream()).thenAnswer(i -> Stream.of(legacyA, done, legacyC, half, other));
        for (var c : new ComponentModel[] {legacyA, done, legacyC, half}) {
            when(realm.getComponent(c.getId())).thenReturn(c);
        }
        doThrow(new IllegalStateException("boom")).when(realm).updateComponent(legacyA);

        var realms = mock(RealmProvider.class);
        when(realms.getRealmsStream()).thenAnswer(i -> Stream.of(realm));
        when(realms.getRealm("r")).thenReturn(realm);
        var session = mock(KeycloakSession.class);
        when(session.getTransactionManager()).thenReturn(mock(KeycloakTransactionManager.class));
        when(session.realms()).thenReturn(realms);
        var factory = mock(KeycloakSessionFactory.class);
        when(factory.create()).thenReturn(session);

        StartupKeyMove.run(factory);

        verify(realm).updateComponent(legacyA);
        verify(realm).updateComponent(legacyC);
        verify(realm).updateComponent(half);
        verify(realm, never()).updateComponent(done);
        verify(realm, never()).updateComponent(other);
        verify(session, org.mockito.Mockito.times(3))
            .setAttribute(ScimStorageProviderFactory.KEY_MOVE_ATTRIBUTE, Boolean.TRUE);
    }

    @Test
    void skipsAComponentThatAnotherNodeMovedInTheMeantime() {
        var listed = component("a", ScimStorageProviderFactory.ID, false);
        var movedNow = component("a", ScimStorageProviderFactory.ID, true);
        var realm = mock(RealmModel.class);
        when(realm.getId()).thenReturn("r");
        when(realm.getComponentsStream()).thenAnswer(i -> Stream.of(listed));
        when(realm.getComponent("a")).thenReturn(movedNow);
        var realms = mock(RealmProvider.class);
        when(realms.getRealmsStream()).thenAnswer(i -> Stream.of(realm));
        when(realms.getRealm("r")).thenReturn(realm);
        var session = mock(KeycloakSession.class);
        when(session.getTransactionManager()).thenReturn(mock(KeycloakTransactionManager.class));
        when(session.realms()).thenReturn(realms);
        var factory = mock(KeycloakSessionFactory.class);
        when(factory.create()).thenReturn(session);

        StartupKeyMove.run(factory);

        verify(realm, never()).updateComponent(any());
    }

    @ParameterizedTest
    @CsvSource({
        "admin-on-failure, undo-change, true",
        "admin-on-failure, undo-if-temporary, true",
        "admin-on-failure, keep-change, false",
        "rollback-strategy, always, true",
        "rollback-strategy, critical-only, true",
        "rollback-strategy, never, false",
        "other-key, undo-change, false"
    })
    void aStoredUndoValueWarns(String key, String value, boolean warns) {
        var cfg = new MultivaluedHashMap<String, String>();
        cfg.putSingle(key, value);
        assertThat(StartupKeyMove.warnRemovedUndo("c1", cfg)).isEqualTo(warns);
    }

    @Test
    void theNewKeyWinsOverTheOldKey() {
        var cfg = new MultivaluedHashMap<String, String>();
        cfg.putSingle("admin-on-failure", "keep-change");
        cfg.putSingle("rollback-strategy", "always");
        assertThat(StartupKeyMove.warnRemovedUndo("c1", cfg)).isFalse();
    }
}
