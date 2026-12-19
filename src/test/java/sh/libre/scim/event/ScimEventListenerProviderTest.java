package sh.libre.scim.event;

import static org.mockito.ArgumentMatchers.contains;
import sh.libre.scim.core.PendingChanges;
import static org.mockito.ArgumentMatchers.anyString;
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
import org.mockito.ArgumentCaptor;

import sh.libre.scim.core.ScimClient;
import sh.libre.scim.core.ScimDispatcher;

import java.util.function.Consumer;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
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

    private static ScimDispatcher routed(AdminEvent e) {
        var routing = new ScimEventListenerProvider(mock(KeycloakSession.class, RETURNS_DEEP_STUBS));
        var dispatcher = mock(ScimDispatcher.class);
        routing.dispatcher = dispatcher;
        routing.onEvent(e, false);
        return dispatcher;
    }

    @Test
    void aRoleGrantedToAGroupRequestsARoleRefreshAndSendsNoUser() {
        var d = routed(event(ResourceType.REALM_ROLE_MAPPING, OperationType.CREATE,
            "groups/g1/role-mappings/realm"));
        verify(d).requestRoleRefresh();
        verify(d, never()).run(any(), any());
    }

    @Test
    void aClientRoleGrantedToAGroupRequestsARoleRefresh() {
        var d = routed(event(ResourceType.CLIENT_ROLE_MAPPING, OperationType.CREATE,
            "groups/g1/role-mappings/clients/c1"));
        verify(d).requestRoleRefresh();
    }

    @Test
    void aClientRoleGrantedToAUserSendsThatUser() {
        var d = routed(event(ResourceType.CLIENT_ROLE_MAPPING, OperationType.CREATE,
            "users/u1/role-mappings/clients/c1"));
        verify(d).run(eq(ScimDispatcher.SCOPE_USER), any());
        verify(d, never()).requestRoleRefresh();
    }

    @Test
    void aRealmRoleChangeRequestsARoleRefresh() {
        var d = routed(event(ResourceType.REALM_ROLE, OperationType.UPDATE, "roles-by-id/r1"));
        verify(d).requestRoleRefresh();
    }

    @Test
    void aClientRoleChangeRequestsARoleRefresh() {
        var d = routed(event(ResourceType.CLIENT_ROLE, OperationType.DELETE, "clients/c1/roles/x"));
        verify(d).requestRoleRefresh();
    }

    @Test
    void aClientDeleteRequestsARoleRefresh() {
        var d = routed(event(ResourceType.CLIENT, OperationType.DELETE, "clients/c1"));
        verify(d).requestRoleRefresh();
    }

    @Test
    void aClientUpdateDoesNothing() {
        var d = routed(event(ResourceType.CLIENT, OperationType.UPDATE, "clients/c1"));
        verifyNoInteractions(d);
    }

    @Test
    void aMoveUnderANewParentRequestsARoleRefreshOnly() {
        var d = routed(event(ResourceType.GROUP, OperationType.UPDATE, "groups/parent-1/children"));
        verify(d).requestRoleRefresh();
        verify(d, never()).run(any(), any());
    }

    @Test
    void aMoveToTheTopLevelRequestsARoleRefreshOnly() {
        var d = routed(event(ResourceType.GROUP, OperationType.UPDATE, "groups"));
        verify(d).requestRoleRefresh();
        verify(d, never()).run(any(), any());
    }

    @Test
    void aGroupRenameUpdatesTheGroupAndRequestsNoRoleRefresh() {
        var d = routed(event(ResourceType.GROUP, OperationType.UPDATE, "groups/g1"));
        verify(d).run(eq(ScimDispatcher.SCOPE_GROUP), any());
        verify(d, never()).requestRoleRefresh();
    }

    @Test
    void aGroupDeleteOnADefaultGroupsPathDoesNothing() {
        var d = routed(event(ResourceType.GROUP, OperationType.DELETE, "default-groups/g1"));
        verifyNoInteractions(d);
    }

    @Test
    void aGroupUpdateOnAPermissionsPathDoesNothing() {
        var d = routed(event(ResourceType.GROUP, OperationType.UPDATE, "groups/g1/management/permissions"));
        verifyNoInteractions(d);
    }

    @Test
    void aGroupDeleteDeletesTheGroupAndRequestsARoleRefresh() {
        var d = routed(event(ResourceType.GROUP, OperationType.DELETE, "groups/g1"));
        verify(d).run(eq(ScimDispatcher.SCOPE_GROUP), any());
        verify(d).requestRoleRefresh();
    }

    @Test
    void aGroupIdWithADotIsAccepted() {
        var d = routed(event(ResourceType.GROUP, OperationType.DELETE, "groups/abc.def"));
        verify(d).run(eq(ScimDispatcher.SCOPE_GROUP), any());
        verify(d).requestRoleRefresh();
    }

    @Test
    void aTopLevelGroupCreateIsUnchanged() {
        var d = routed(event(ResourceType.GROUP, OperationType.CREATE, "groups/g1"));
        verify(d).run(eq(ScimDispatcher.SCOPE_GROUP), any());
        verify(d, never()).requestRoleRefresh();
    }

    @Test
    void theBareGroupsPathWithCreateDoesNothing() {
        var d = routed(event(ResourceType.GROUP, OperationType.CREATE, "groups"));
        verifyNoInteractions(d);
    }

    /**
     * With group-patchOp=true a group replace carries no members, so a new
     * user's groups must go out as one membership add each.
     */
    @Test
    @SuppressWarnings("unchecked")
    void aUserCreateSendsEachMembership() {
        var session = mock(KeycloakSession.class, RETURNS_DEEP_STUBS);
        var group = mock(GroupModel.class);
        when(group.getId()).thenReturn("g1");
        var user = mock(UserModel.class);
        when(user.getGroupsStream()).thenAnswer(i -> Stream.of(group));
        when(session.users().getUserById(any(), eq("u1"))).thenReturn(user);
        var routing = new ScimEventListenerProvider(session);
        var dispatcher = mock(ScimDispatcher.class);
        routing.dispatcher = dispatcher;

        routing.onEvent(event(ResourceType.USER, OperationType.CREATE, "users/u1"), false);

        ArgumentCaptor<Consumer<ScimClient>> op = ArgumentCaptor.forClass(Consumer.class);
        verify(dispatcher).run(eq(ScimDispatcher.SCOPE_GROUP), op.capture());
        var client = mock(ScimClient.class);
        op.getValue().accept(client);
        verify(client).patchGroupMembership(any(), eq("g1"), eq("u1"), eq(true));
        verify(client, never()).replace(any(), any());
    }

    private static ScimDispatcher routedRegister(String method) {
        var routing = new ScimEventListenerProvider(mock(KeycloakSession.class, RETURNS_DEEP_STUBS));
        var dispatcher = mock(ScimDispatcher.class);
        routing.dispatcher = dispatcher;
        var e = new Event();
        e.setType(EventType.REGISTER);
        e.setUserId("u1");
        e.setDetails(Map.of(Details.REGISTER_METHOD, method));
        routing.onEvent(e);
        return dispatcher;
    }

    @Test
    void aBrokeredRegistrationSendsTheUser() {
        var d = routedRegister("broker");
        verify(d).run(eq(ScimDispatcher.SCOPE_USER), any());
    }

    @Test
    void aFormRegistrationWaitsForEmailVerification() {
        verifyNoInteractions(routedRegister("form"));
    }

    private static KeycloakSession routedLogin(Map<String, String> details) {
        var session = mock(KeycloakSession.class, RETURNS_DEEP_STUBS);
        when(session.getAttribute(anyString(), any())).thenReturn(null);
        when(session.getContext().getRealm().getId()).thenReturn("realm-1");
        when(session.getContext().getRealm().getComponentsStream()).thenAnswer(i -> Stream.empty());
        org.mockito.Mockito.doReturn(null).when(session).getProvider(org.keycloak.models.cache.UserCache.class);
        var routing = new ScimEventListenerProvider(session);
        routing.dispatcher = mock(ScimDispatcher.class);
        var e = new Event();
        e.setType(EventType.LOGIN);
        e.setUserId("u1");
        e.setDetails(details);
        routing.onEvent(e);
        verifyNoInteractions(routing.dispatcher);
        return session;
    }

    @Test
    void aBrokeredLoginRecordsTheUserForACommitTimeSend() {
        var session = routedLogin(Map.of(Details.IDENTITY_PROVIDER, "upstream"));
        verify(session.getTransactionManager()).enlistAfterCompletion(any(PendingChanges.class));
    }

    @Test
    void aPasswordLoginRecordsNothing() {
        var session = routedLogin(Map.of(Details.USERNAME, "alice"));
        verify(session.getTransactionManager(), never()).enlistAfterCompletion(any());
    }

    /** The session's attribute writes after the event, to see the "sent" mark. */
    private static KeycloakSession sentMarks(AdminEvent e) {
        var session = mock(KeycloakSession.class, RETURNS_DEEP_STUBS);
        var routing = new ScimEventListenerProvider(session);
        routing.dispatcher = mock(ScimDispatcher.class);
        routing.onEvent(e, false);
        return session;
    }

    @Test
    void anAdminUserUpdateMarksTheUserAsSent() {
        var session = sentMarks(event(ResourceType.USER, OperationType.UPDATE, "users/u1"));
        verify(session).setAttribute(contains(".sent."), any());
    }

    @Test
    void anAdminUserRoleMappingMarksTheUserAsSent() {
        var session = sentMarks(event(ResourceType.REALM_ROLE_MAPPING, OperationType.CREATE,
            "users/u1/role-mappings/realm"));
        verify(session).setAttribute(contains(".sent."), any());
    }

    @Test
    void anAccountProfileUpdateMarksTheUserAsSent() {
        var session = mock(KeycloakSession.class, RETURNS_DEEP_STUBS);
        var routing = new ScimEventListenerProvider(session);
        routing.dispatcher = mock(ScimDispatcher.class);
        var e = new Event();
        e.setType(EventType.UPDATE_PROFILE);
        e.setUserId("u1");
        routing.onEvent(e);
        verify(session).setAttribute(contains(".sent."), any());
    }
}
