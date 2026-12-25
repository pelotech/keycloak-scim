package sh.libre.scim.event;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.keycloak.events.EventListenerProvider;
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

    /** Join and leave events clear the group hash, also without the scim listener. */
    @Test
    void joinAndLeaveEventsClearTheGroupHash() {
        var realm = realm();
        var join = mock(GroupModel.GroupMemberJoinEvent.class);
        when(join.getKeycloakSession()).thenReturn(session);
        when(join.getRealm()).thenReturn(realm);
        when(join.getGroup()).thenReturn(group);
        var leave = mock(GroupModel.GroupMemberLeaveEvent.class);
        when(leave.getKeycloakSession()).thenReturn(session);
        when(leave.getRealm()).thenReturn(realm);
        when(leave.getGroup()).thenReturn(group);

        ScimInternalEvents.onEvent(join);
        ScimInternalEvents.onEvent(leave);

        verify(session, times(2)).setAttribute(contains(".cleared.realm-1"), any());
    }

    /** A session that keeps its attributes and returns {@code listener} as the scim listener. */
    private static KeycloakSession deleteSession(ScimEventListenerProvider listener) {
        Map<String, Object> attributes = new HashMap<>();
        var s = mock(KeycloakSession.class);
        when(s.getAttribute(anyString())).thenAnswer(i -> attributes.get(i.<String>getArgument(0)));
        doAnswer(i -> attributes.put(i.getArgument(0), i.getArgument(1))).when(s).setAttribute(anyString(), any());
        when(s.getProvider(EventListenerProvider.class, "scim")).thenReturn(listener);
        return s;
    }

    @Test
    void aDeleteThatFiresBothEventsIsSentOnce() {
        var listener = mock(ScimEventListenerProvider.class);
        var s = deleteSession(listener);
        var realm = realm("scim");

        ScimInternalEvents.onUserRemoved(s, realm, user);
        ScimInternalEvents.onUserRemoved(s, realm, user);

        verify(listener, times(1)).deleteUser(realm, "u1");
    }

    @Test
    void aDeleteInARealmWithoutTheScimListenerSendsNothing() {
        var listener = mock(ScimEventListenerProvider.class);

        ScimInternalEvents.onUserRemoved(deleteSession(listener), realm("jboss-logging"), user);

        verify(listener, never()).deleteUser(any(), any());
    }

    /** Stands in for Keycloak's workflow ResourceType. */
    enum FakeResourceType { USERS, CLIENTS }

    @Test
    void aRoleChangeInAScimRealmRecordsTheUser() {
        ScimInternalEvents.onRoleChange(session, realm("scim"), user);

        verify(session).setAttribute(anyString(), any());
    }

    @Test
    void aRoleChangeWithoutARealmOrOutsideAScimRealmRecordsNothing() {
        ScimInternalEvents.onRoleChange(session, null, user);
        ScimInternalEvents.onRoleChange(session, realm("jboss-logging"), user);
        ScimInternalEvents.onRoleChange(session, realm("scim"), null);

        verify(session, never()).setAttribute(anyString(), any());
    }

    @Test
    void aWorkflowStepOnAUserReachesTheSend() {
        var realm = realm("scim");

        ScimInternalEvents.onWorkflowStep(session, realm, FakeResourceType.USERS, "u1", "set-user-attribute");

        // The send reads the realm's components first; this realm has none.
        verify(realm).getComponentsStream();
    }

    @Test
    void aWorkflowStepThatFiresItsOwnEventOrIsNotOnAUserSendsNothing() {
        var realm = realm("scim");

        for (String step : ScimInternalEvents.STEPS_WITH_OWN_EVENTS) {
            ScimInternalEvents.onWorkflowStep(session, realm, FakeResourceType.USERS, "u1", step);
        }
        ScimInternalEvents.onWorkflowStep(session, realm, FakeResourceType.CLIENTS, "c1", "notify-user");
        ScimInternalEvents.onWorkflowStep(session, realm, "USERS", "u1", "set-user-attribute");
        ScimInternalEvents.onWorkflowStep(session, realm("jboss-logging"), FakeResourceType.USERS, "u1",
            "set-user-attribute");

        verify(realm, never()).getComponentsStream();
    }
}
