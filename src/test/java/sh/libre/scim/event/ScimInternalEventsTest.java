package sh.libre.scim.event;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.keycloak.models.GroupModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakTransactionManager;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;

class ScimInternalEventsTest {

    private final KeycloakSession session = mock(KeycloakSession.class);
    private final GroupModel group = mock(GroupModel.class);
    private final UserModel user = mock(UserModel.class);

    ScimInternalEventsTest() {
        when(session.getTransactionManager()).thenReturn(mock(KeycloakTransactionManager.class));
        when(group.getId()).thenReturn("g1");
        when(group.getRoleMappingsStream()).thenAnswer(i -> Stream.empty());
        when(user.getId()).thenReturn("u1");
    }

    private static RealmModel realm(String... listeners) {
        var realm = mock(RealmModel.class);
        when(realm.getId()).thenReturn("realm-1");
        when(realm.getEventsListenersStream()).thenAnswer(i -> Stream.of(listeners));
        when(realm.getComponentsStream()).thenAnswer(i -> Stream.empty());
        return realm;
    }

    @Test
    void aRealmWithTheScimListenerRecordsTheChange() {
        ScimInternalEvents.onMembership(session, realm("jboss-logging", "scim"), group, user, true);

        verify(session).setAttribute(anyString(), any());
    }

    @Test
    void aRealmWithoutTheScimListenerRecordsNothing() {
        ScimInternalEvents.onMembership(session, realm("jboss-logging"), group, user, true);

        verify(session, never()).setAttribute(anyString(), any());
    }

    @Test
    void aSessionWithoutARealmRecordsNothing() {
        ScimInternalEvents.onMembership(session, null, group, user, true);

        verify(session, never()).setAttribute(anyString(), any());
    }

    @Test
    void anEventWithoutAUserRecordsNothing() {
        ScimInternalEvents.onMembership(session, realm("scim"), group, null, true);

        verify(session, never()).setAttribute(anyString(), any());
    }
}
