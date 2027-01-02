package sh.libre.scim.core;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import org.keycloak.common.util.MultivaluedHashMap;
import org.keycloak.component.ComponentModel;
import org.keycloak.models.GroupModel;
import org.keycloak.models.GroupProvider;
import org.keycloak.models.KeycloakContext;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.mockito.InOrder;

class EnsureGroupMembershipTest {

    private ScimClient newClient(boolean groupPatchOp, GroupModel group) {
        return newClient(groupPatchOp, group, null);
    }

    private ScimClient newClient(boolean groupPatchOp, GroupModel group, String groupFilter) {
        var model = new ComponentModel();
        var config = new MultivaluedHashMap<String, String>();
        config.putSingle("auth-method", "none");
        config.putSingle("endpoint", "https://scim.example/scim/v2");
        config.putSingle("content-type", "application/scim+json");
        config.putSingle("groups-update-method", groupPatchOp ? "patch" : "put");
        if (groupFilter != null) {
            config.putSingle("groups-name-regex", groupFilter);
        }
        model.setConfig(config);
        model.setId("comp-grp");

        var session = mock(KeycloakSession.class);
        var context = mock(KeycloakContext.class);
        var realm = mock(RealmModel.class);
        var groups = mock(GroupProvider.class);
        when(session.getContext()).thenReturn(context);
        when(context.getRealm()).thenReturn(realm);
        when(session.groups()).thenReturn(groups);
        when(groups.getGroupById(realm, "grp-1")).thenReturn(group);
        // A real adapter reads its filter settings from the component.
        when(realm.getComponent("comp-grp")).thenReturn(model);
        // The fallback replace builds its own adapter, and an adapter reads the
        // entity manager from the session.
        var jpa = mock(JpaConnectionProvider.class);
        when(session.getProvider(JpaConnectionProvider.class)).thenReturn(jpa);
        when(jpa.getEntityManager()).thenReturn(mock(EntityManager.class));

        // ScimClient ctor does not touch the session; the spy stubs the public methods under test
        return new ScimClient(model, session);
    }

    @Test
    void groupPatchOpOn_ensuresGroupThenAddsMember() {
        var group = mock(GroupModel.class);
        var client = spy(newClient(true, group));
        doNothing().when(client).provisionGroupForMembership(any(), eq(group));
        doReturn(true).when(client).patchGroupMembership(any(), eq("grp-1"), eq("user-1"), eq(true));

        boolean applied = client.ensureGroupMembership(GroupAdapter::new, "grp-1", "user-1");

        assertTrue(applied); // propagated -> caller records it in the propagated-group set
        InOrder order = inOrder(client);
        order.verify(client).provisionGroupForMembership(any(), eq(group));
        order.verify(client).patchGroupMembership(any(), eq("grp-1"), eq("user-1"), eq(true));
    }

    @Test
    void groupPatchOpOff_skipsEnsureCreate_stillAddsMember() {
        var group = mock(GroupModel.class);
        var client = spy(newClient(false, group));
        doReturn(true).when(client).patchGroupMembership(any(), eq("grp-1"), eq("user-1"), eq(true));

        client.ensureGroupMembership(GroupAdapter::new, "grp-1", "user-1");

        verify(client, never()).provisionGroupForMembership(any(), eq(group));
        verify(client).patchGroupMembership(any(), eq("grp-1"), eq("user-1"), eq(true));
    }

    @Test
    void missingLocalGroup_isSkipped() {
        var client = spy(newClient(true, null));

        boolean applied = client.ensureGroupMembership(GroupAdapter::new, "grp-1", "user-1");

        assertFalse(applied); // not propagated -> caller leaves it unrecorded and retries
        verify(client, never()).provisionGroupForMembership(any(), any());
        verify(client, never()).patchGroupMembership(any(), eq("grp-1"), eq("user-1"), eq(true));
    }

    @Test
    void groupPatchOpOff_federatedGroup_skipsReplace() {
        // group-patchOp=false routes membership through a full `replace`, which
        // enumerates members and can re-import a federated group's members
        // (re-import loop). For a federated (non-local-storage) group it must
        // skip the replace entirely.
        var group = mock(GroupModel.class);
        when(group.getId()).thenReturn("f:ldap-component:cn=engineers,ou=groups");
        var client = spy(newClient(false, group));
        doReturn(true).when(client).replaceBody(any(), any());

        boolean applied = client.patchGroupMembership(GroupAdapter::new, "grp-1", "user-1", false);

        assertTrue(applied);
        verify(client, never()).replaceBody(any(), any());
    }

    @Test
    void groupPatchOpOff_localGroup_stillReplaces() {
        // A local group's members are already local, so `replace` is safe — keep it.
        var group = mock(GroupModel.class);
        when(group.getId()).thenReturn("grp-1");
        var client = spy(newClient(false, group));
        doReturn(true).when(client).replaceBody(any(), any());

        boolean applied = client.patchGroupMembership(GroupAdapter::new, "grp-1", "user-1", false);

        assertTrue(applied);
        verify(client).replaceBody(any(), any());
    }

    /**
     * An excluded group has nothing to push and nothing to retry, so the
     * membership counts as handled. The replace reports false for the same
     * adapter, because it answers whether it pushed.
     */
    @Test
    void groupPatchOpOff_excludedGroup_reportsHandled() {
        var group = mock(GroupModel.class);
        when(group.getId()).thenReturn("grp-1");
        var client = spy(newClient(false, group));
        doAnswer(invocation -> {
            // The replace applies the model, finds the exclusion, and pushes
            // nothing. This stub stands in for that.
            Adapter<?, ?> adapter = invocation.getArgument(0);
            adapter.skip = true;
            return false;
        }).when(client).replaceBody(any(), any());

        boolean applied = client.patchGroupMembership(GroupAdapter::new, "grp-1", "user-1", false);

        assertTrue(applied);
    }

    /**
     * The replace pushed nothing and raised nothing, so the membership is not
     * propagated. The caller must retry on a later import.
     */
    @Test
    void groupPatchOpOff_replaceThatPushedNothing_reportsNotApplied() {
        var group = mock(GroupModel.class);
        when(group.getId()).thenReturn("grp-1");
        var client = spy(newClient(false, group));
        doReturn(false).when(client).replaceBody(any(), any());

        boolean applied = client.patchGroupMembership(GroupAdapter::new, "grp-1", "user-1", false);

        assertFalse(applied);
    }

    /**
     * A group that the filters exclude has nothing to send and nothing to
     * retry. With group-patchOp=true the PATCH is built from the stored
     * mapping, so the filter check must happen before it. Returning false
     * here would make the LDAP mapper retry on every import.
     */
    @Test
    void groupPatchOpOn_filteredGroup_reportsHandledWithoutPatch() {
        var group = mock(GroupModel.class);
        when(group.getId()).thenReturn("grp-1");
        when(group.getName()).thenReturn("ops");
        var client = newClient(true, group, "team-.*");

        boolean applied = client.ensureGroupMembership(GroupAdapter::new, "grp-1", "user-1");

        // The entity manager mock returns no queries, so any mapping lookup
        // or PATCH attempt would fail before this point.
        assertTrue(applied);
    }

    /**
     * A membership change for a filtered group that the plugin sent before
     * the filter was set must not go out either.
     */
    @Test
    void groupPatchOpOn_filteredGroupSentBefore_skipsAddAndRemove() {
        var group = mock(GroupModel.class);
        when(group.getId()).thenReturn("grp-1");
        when(group.getName()).thenReturn("ops");
        var client = newClient(true, group, "team-.*");

        assertTrue(client.patchGroupMembership(GroupAdapter::new, "grp-1", "user-1", true));
        assertTrue(client.patchGroupMembership(GroupAdapter::new, "grp-1", "user-1", false));
    }
}
