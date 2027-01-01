package sh.libre.scim.event;

import org.junit.jupiter.api.Test;
import org.keycloak.events.Details;
import org.keycloak.events.Event;
import org.keycloak.events.EventType;
import org.keycloak.events.admin.AdminEvent;
import org.keycloak.events.admin.OperationType;
import org.keycloak.events.admin.ResourceType;
import org.keycloak.models.GroupModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RoleModel;
import org.keycloak.models.UserModel;
import org.mockito.MockedStatic;

import sh.libre.scim.core.PendingChanges;
import sh.libre.scim.core.ScimDispatcher;
import sh.libre.scim.jpa.ScimOutboxRow;

import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ScimEventListenerProviderTest {

    private final ScimEventListenerProvider listener =
        new ScimEventListenerProvider(mock(KeycloakSession.class));

    private static RoleModel role(String scimAttr) {
        var r = mock(RoleModel.class);
        when(r.getFirstAttribute("scim")).thenReturn(scimAttr);
        return r;
    }

    @Test
    void confersScimRole_whenAnyMappedRoleIsMarked() {
        var plain = role(null);
        var marked = role("true");
        var group = mock(GroupModel.class);
        when(group.getRoleMappingsStream()).thenReturn(Stream.of(plain, marked));

        assertTrue(listener.groupConfersScimRole(group));
    }

    @Test
    void doesNotConfer_whenNoMappedRoleIsMarked() {
        var plain = role(null);
        var other = role("false");
        var group = mock(GroupModel.class);
        when(group.getRoleMappingsStream()).thenReturn(Stream.of(plain, other));

        assertFalse(listener.groupConfersScimRole(group));
    }

    @Test
    void doesNotConfer_whenGroupHasNoRoles() {
        var group = mock(GroupModel.class);
        when(group.getRoleMappingsStream()).thenReturn(Stream.empty());

        assertFalse(listener.groupConfersScimRole(group));
    }

    @Test
    void confersScimRole_throughAParentGroup() {
        var marked = role("true");
        var parent = mock(GroupModel.class);
        when(parent.getRoleMappingsStream()).thenAnswer(i -> Stream.of(marked));
        var child = mock(GroupModel.class);
        when(child.getRoleMappingsStream()).thenAnswer(i -> Stream.empty());
        when(child.getParent()).thenReturn(parent);

        assertTrue(listener.groupConfersScimRole(child));
    }

    @Test
    void confersScimRole_throughAComposite() {
        var marked = role("true");
        var composite = role(null);
        when(composite.isComposite()).thenReturn(true);
        when(composite.getCompositesStream()).thenAnswer(i -> Stream.of(marked));
        var group = mock(GroupModel.class);
        when(group.getRoleMappingsStream()).thenAnswer(i -> Stream.of(composite));

        assertTrue(listener.groupConfersScimRole(group));
    }

    private static AdminEvent event(ResourceType type, OperationType op, String path) {
        var e = new AdminEvent();
        e.setResourceType(type);
        e.setOperationType(op);
        e.setResourcePath(path);
        return e;
    }

    /** The dispatcher and the recorded changes of one routed event. Close it after the checks. */
    private record Routed(ScimDispatcher d, MockedStatic<PendingChanges> pending) implements AutoCloseable {
        void recordedUser(String userId, String op) {
            pending.verify(() -> PendingChanges.user(any(), any(), eq(userId), eq(op)));
        }

        void recordedGroup(String groupId, String op) {
            pending.verify(() -> PendingChanges.group(any(), any(), eq(groupId), eq(op)));
        }

        @Override
        public void close() {
            pending.close();
        }
    }

    private static Routed routed(KeycloakSession session, java.util.function.Consumer<ScimEventListenerProvider> fire) {
        var pending = mockStatic(PendingChanges.class);
        var routing = new ScimEventListenerProvider(session);
        var dispatcher = mock(ScimDispatcher.class);
        routing.dispatcher = dispatcher;
        fire.accept(routing);
        return new Routed(dispatcher, pending);
    }

    private static Routed routed(AdminEvent e) {
        return routed(mock(KeycloakSession.class, RETURNS_DEEP_STUBS), l -> l.onEvent(e, false));
    }

    private static Routed routed(Event e) {
        return routed(mock(KeycloakSession.class, RETURNS_DEEP_STUBS), l -> l.onEvent(e));
    }

    @Test
    void aRoleGrantedToAGroupRequestsARoleRefreshAndRecordsNoUser() {
        try (var r = routed(event(ResourceType.REALM_ROLE_MAPPING, OperationType.CREATE,
                "groups/g1/role-mappings/realm"))) {
            verify(r.d()).requestRoleRefresh();
            r.pending().verifyNoInteractions();
        }
    }

    @Test
    void aClientRoleGrantedToAGroupRequestsARoleRefresh() {
        try (var r = routed(event(ResourceType.CLIENT_ROLE_MAPPING, OperationType.CREATE,
                "groups/g1/role-mappings/clients/c1"))) {
            verify(r.d()).requestRoleRefresh();
        }
    }

    @Test
    void aClientRoleGrantedToAUserRecordsThatUser() {
        try (var r = routed(event(ResourceType.CLIENT_ROLE_MAPPING, OperationType.CREATE,
                "users/u1/role-mappings/clients/c1"))) {
            r.recordedUser("u1", ScimOutboxRow.REPLACE);
            verify(r.d(), never()).requestRoleRefresh();
        }
    }

    @Test
    void aRealmRoleChangeRequestsARoleRefresh() {
        try (var r = routed(event(ResourceType.REALM_ROLE, OperationType.UPDATE, "roles-by-id/r1"))) {
            verify(r.d()).requestRoleRefresh();
        }
    }

    @Test
    void aClientRoleChangeRequestsARoleRefresh() {
        try (var r = routed(event(ResourceType.CLIENT_ROLE, OperationType.DELETE, "clients/c1/roles/x"))) {
            verify(r.d()).requestRoleRefresh();
        }
    }

    @Test
    void aClientDeleteRequestsARoleRefresh() {
        try (var r = routed(event(ResourceType.CLIENT, OperationType.DELETE, "clients/c1"))) {
            verify(r.d()).requestRoleRefresh();
        }
    }

    @Test
    void aClientUpdateDoesNothing() {
        try (var r = routed(event(ResourceType.CLIENT, OperationType.UPDATE, "clients/c1"))) {
            verifyNoInteractions(r.d());
            r.pending().verifyNoInteractions();
        }
    }

    @Test
    void aMoveUnderANewParentRequestsARoleRefreshOnly() {
        try (var r = routed(event(ResourceType.GROUP, OperationType.UPDATE, "groups/parent-1/children"))) {
            verify(r.d()).requestRoleRefresh();
            r.pending().verifyNoInteractions();
        }
    }

    @Test
    void aMoveToTheTopLevelRequestsARoleRefreshOnly() {
        try (var r = routed(event(ResourceType.GROUP, OperationType.UPDATE, "groups"))) {
            verify(r.d()).requestRoleRefresh();
            r.pending().verifyNoInteractions();
        }
    }

    @Test
    void aGroupRenameRecordsTheGroupAndRequestsNoRoleRefresh() {
        try (var r = routed(event(ResourceType.GROUP, OperationType.UPDATE, "groups/g1"))) {
            r.recordedGroup("g1", ScimOutboxRow.REPLACE);
            verify(r.d(), never()).requestRoleRefresh();
        }
    }

    @Test
    void aGroupDeleteOnADefaultGroupsPathDoesNothing() {
        try (var r = routed(event(ResourceType.GROUP, OperationType.DELETE, "default-groups/g1"))) {
            verifyNoInteractions(r.d());
            r.pending().verifyNoInteractions();
        }
    }

    @Test
    void aGroupUpdateOnAPermissionsPathDoesNothing() {
        try (var r = routed(event(ResourceType.GROUP, OperationType.UPDATE, "groups/g1/management/permissions"))) {
            verifyNoInteractions(r.d());
            r.pending().verifyNoInteractions();
        }
    }

    @Test
    void aGroupDeleteRecordsTheDeleteAndRequestsARoleRefresh() {
        try (var r = routed(event(ResourceType.GROUP, OperationType.DELETE, "groups/g1"))) {
            r.recordedGroup("g1", ScimOutboxRow.DELETE);
            verify(r.d()).requestRoleRefresh();
        }
    }

    @Test
    void aGroupIdWithADotIsAccepted() {
        try (var r = routed(event(ResourceType.GROUP, OperationType.DELETE, "groups/abc.def"))) {
            r.recordedGroup("abc.def", ScimOutboxRow.DELETE);
        }
    }

    @Test
    void aTopLevelGroupCreateRecordsACreate() {
        try (var r = routed(event(ResourceType.GROUP, OperationType.CREATE, "groups/g1"))) {
            r.recordedGroup("g1", ScimOutboxRow.CREATE);
            verify(r.d(), never()).requestRoleRefresh();
        }
    }

    @Test
    void theBareGroupsPathWithCreateDoesNothing() {
        try (var r = routed(event(ResourceType.GROUP, OperationType.CREATE, "groups"))) {
            verifyNoInteractions(r.d());
            r.pending().verifyNoInteractions();
        }
    }

    @Test
    void anAdminUserUpdateRecordsAReplace() {
        try (var r = routed(event(ResourceType.USER, OperationType.UPDATE, "users/u1"))) {
            r.recordedUser("u1", ScimOutboxRow.REPLACE);
        }
    }

    @Test
    void aMembershipAddWithAnUnknownGroupRecordsTheMembershipAndTheUser() {
        var session = mock(KeycloakSession.class, RETURNS_DEEP_STUBS);
        when(session.groups().getGroupById(any(), eq("g1"))).thenReturn(null);
        var e = event(ResourceType.GROUP_MEMBERSHIP, OperationType.CREATE, "users/u1/groups/g1");
        try (var r = routed(session, l -> l.onEvent(e, false))) {
            r.pending().verify(() -> PendingChanges.membership(any(), any(), eq("g1"), eq("u1"), eq(true), eq(true)));
        }
    }

    /**
     * With group-patchOp=true a group replace carries no members, so a new
     * user's groups must go out as one membership add each.
     */
    @Test
    void aUserCreateRecordsEachMembership() {
        var session = mock(KeycloakSession.class, RETURNS_DEEP_STUBS);
        var group = mock(GroupModel.class);
        when(group.getId()).thenReturn("g1");
        var user = mock(UserModel.class);
        when(user.getGroupsStream()).thenAnswer(i -> Stream.of(group));
        when(session.users().getUserById(any(), eq("u1"))).thenReturn(user);

        try (var r = routed(session, l -> l.onEvent(event(ResourceType.USER, OperationType.CREATE, "users/u1"), false))) {
            r.recordedUser("u1", ScimOutboxRow.CREATE);
            r.pending().verify(() -> PendingChanges.membership(any(), any(), eq("g1"), eq("u1"), eq(true), eq(false)));
        }
    }

    private static Event userEvent(EventType type, Map<String, String> details) {
        var e = new Event();
        e.setType(type);
        e.setUserId("u1");
        e.setDetails(details);
        return e;
    }

    @Test
    void aBrokeredRegistrationRecordsACreate() {
        try (var r = routed(userEvent(EventType.REGISTER, Map.of(Details.REGISTER_METHOD, "broker")))) {
            r.recordedUser("u1", ScimOutboxRow.CREATE);
        }
    }

    @Test
    void aFormRegistrationWaitsForEmailVerification() {
        try (var r = routed(userEvent(EventType.REGISTER, Map.of(Details.REGISTER_METHOD, "form")))) {
            r.pending().verifyNoInteractions();
        }
    }

    @Test
    void anEmailVerificationRecordsACreate() {
        try (var r = routed(userEvent(EventType.VERIFY_EMAIL, Map.of()))) {
            r.recordedUser("u1", ScimOutboxRow.CREATE);
        }
    }

    @Test
    void anAccountProfileUpdateRecordsAReplace() {
        try (var r = routed(userEvent(EventType.UPDATE_PROFILE, Map.of()))) {
            r.recordedUser("u1", ScimOutboxRow.REPLACE);
        }
    }

    @Test
    void aBrokeredLoginRecordsTheUserForAnIfChangedSend() {
        try (var r = routed(userEvent(EventType.LOGIN, Map.of(Details.IDENTITY_PROVIDER, "upstream")))) {
            r.pending().verify(() -> PendingChanges.brokeredLogin(any(), any(), eq("u1")));
            verifyNoInteractions(r.d());
        }
    }

    @Test
    void aPasswordLoginRecordsNothing() {
        try (var r = routed(userEvent(EventType.LOGIN, Map.of(Details.USERNAME, "alice")))) {
            r.pending().verifyNoInteractions();
        }
    }
}
