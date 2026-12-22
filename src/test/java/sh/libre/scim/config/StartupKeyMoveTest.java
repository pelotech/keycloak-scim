package sh.libre.scim.config;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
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
        if (moved) {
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
        var other = component("d", "ldap", false);

        var realm = mock(RealmModel.class);
        when(realm.getId()).thenReturn("r");
        when(realm.getComponentsStream()).thenAnswer(i -> Stream.of(legacyA, done, legacyC, other));
        for (var c : new ComponentModel[] {legacyA, done, legacyC}) {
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
        verify(realm, never()).updateComponent(done);
        verify(realm, never()).updateComponent(other);
        verify(session, org.mockito.Mockito.times(2))
            .setAttribute(ScimStorageProviderFactory.KEY_MOVE_ATTRIBUTE, Boolean.TRUE);
    }
}
