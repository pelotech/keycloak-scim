package sh.libre.scim.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.common.util.MultivaluedHashMap;
import org.keycloak.component.ComponentModel;
import org.keycloak.models.KeycloakContext;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.KeycloakTransaction;
import org.keycloak.models.KeycloakTransactionManager;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.UserProvider;
import org.keycloak.models.cache.UserCache;

import sh.libre.scim.core.PendingChanges.Membership;
import sh.libre.scim.core.exceptions.InvalidResponseFromScimEndpointException;
import sh.libre.scim.jpa.ScimOutboxRow;

class PendingChangesTest {

    private final Map<String, Object> attributes = new HashMap<>();
    private final KeycloakSession session = sessionWithAttributes();
    private final RealmModel realm = realm();

    private KeycloakSession sessionWithAttributes() {
        var s = mock(KeycloakSession.class);
        when(s.getTransactionManager()).thenReturn(mock(KeycloakTransactionManager.class));
        when(s.getAttribute(anyString())).thenAnswer(i -> attributes.get(i.<String>getArgument(0)));
        when(s.getAttribute(anyString(), any())).thenAnswer(i -> attributes.get(i.<String>getArgument(0)));
        doAnswer(i -> attributes.put(i.getArgument(0), i.getArgument(1))).when(s).setAttribute(anyString(), any());
        return s;
    }

    private static RealmModel realm() {
        var r = mock(RealmModel.class);
        when(r.getId()).thenReturn("realm-1");
        when(r.getComponentsStream()).thenAnswer(i -> Stream.empty());
        return r;
    }

    private PendingChanges pending() {
        return PendingChanges.of(session, realm);
    }

    /**
     * The send must run after the user cache invalidation. Otherwise a worker
     * can read a stale cached user. The user cache session enlists its
     * invalidation when it is created, so the send creates it first.
     */
    @Test
    void theSendIsEnlistedAfterTheUserCacheInvalidation() {
        var invalidation = mock(KeycloakTransaction.class);
        when(session.getProvider(UserCache.class)).thenAnswer(i -> {
            session.getTransactionManager().enlistAfterCompletion(invalidation);
            return mock(UserCache.class);
        });

        PendingChanges.membership(session, realm, "g1", "u1", true, false);

        var order = inOrder(session.getTransactionManager());
        order.verify(session.getTransactionManager()).enlistAfterCompletion(invalidation);
        order.verify(session.getTransactionManager()).enlistAfterCompletion(pending());
    }

    @Test
    void theFirstChangeEnlistsOneCommitTimeSend() {
        PendingChanges.membership(session, realm, "g1", "u1", true, false);
        PendingChanges.membership(session, realm, "g2", "u1", true, false);

        verify(session.getTransactionManager()).enlistAfterCompletion(pending());
        assertThat(pending().memberships()).containsExactly(
            new Membership("g1", "u1", true), new Membership("g2", "u1", true));
    }

    @Test
    void aJoinAndALeaveOfTheSamePairCancelOut() {
        PendingChanges.membership(session, realm, "g1", "u1", true, false);
        PendingChanges.membership(session, realm, "g1", "u1", false, false);

        assertThat(pending().memberships()).isEmpty();
    }

    @Test
    void theMembershipsOfAUserThatTheLdapMapperHandlesAreSkipped() {
        PendingChanges.membership(session, realm, "g1", "u1", true, true);
        PendingChanges.membership(session, realm, "g1", "u2", true, false);

        PendingChanges.handledByLdap(session, realm, "u1");
        PendingChanges.user(session, realm, "u1", ScimOutboxRow.CREATE);
        PendingChanges.ldapGroups(session, realm, "u1");

        assertThat(pending().memberships()).containsExactly(new Membership("g1", "u2", true));
        // The mapper records the user itself; the CREATE wins over the REPLACE of the role-granting join.
        assertThat(pending().users()).containsExactly(Map.entry("u1", ScimOutboxRow.CREATE));
    }

    @Test
    void recoveryIsAllowedWhenAnyRoleGrantingChangeWasAnAdd() {
        PendingChanges.membership(session, realm, "g1", "u1", false, true);
        PendingChanges.membership(session, realm, "g2", "u2", false, true);
        PendingChanges.membership(session, realm, "g3", "u2", true, true);

        assertThat(pending().users()).containsExactly(Map.entry("u1", ScimOutboxRow.REPLACE_ONLY), Map.entry("u2", ScimOutboxRow.REPLACE));
    }

    @Test
    void aBrokeredLoginSendsOnlyIfChangedAndAStrongerChangeWins() {
        PendingChanges.brokeredLogin(session, realm, "u1");
        PendingChanges.brokeredLogin(session, realm, "u2");
        PendingChanges.membership(session, realm, "g1", "u2", true, true);
        PendingChanges.brokeredLogin(session, realm, "u2");

        assertThat(pending().users()).containsExactly(Map.entry("u1", ScimOutboxRow.IF_CHANGED), Map.entry("u2", ScimOutboxRow.REPLACE));
    }

    @Test
    void aDeleteWinsOverEveryOtherOp() {
        PendingChanges.user(session, realm, "u1", ScimOutboxRow.CREATE);
        PendingChanges.user(session, realm, "u1", ScimOutboxRow.DELETE);
        PendingChanges.user(session, realm, "u1", ScimOutboxRow.REPLACE);

        assertThat(pending().users()).containsExactly(Map.entry("u1", ScimOutboxRow.DELETE));
    }

    @Test
    void aCreateWinsOverALaterReplace() {
        PendingChanges.user(session, realm, "u1", ScimOutboxRow.CREATE);
        PendingChanges.user(session, realm, "u1", ScimOutboxRow.REPLACE);
        PendingChanges.brokeredLogin(session, realm, "u1");

        assertThat(pending().users()).containsExactly(Map.entry("u1", ScimOutboxRow.CREATE));
    }

    /** A realm with one SCIM component that collects membership changes and one that does not. */
    private static RealmModel realmWithCoalescing() {
        var r = mock(RealmModel.class);
        when(r.getId()).thenReturn("realm-1");
        var coalescing = scimComponent("c-wait", "2");
        var direct = scimComponent("c-now", "0");
        when(r.getComponentsStream()).thenAnswer(i -> Stream.of(coalescing, direct));
        return r;
    }

    private static ComponentModel scimComponent(String id, String coalesceSeconds) {
        var model = new ComponentModel();
        model.setProviderId(sh.libre.scim.storage.ScimStorageProviderFactory.ID);
        var config = new MultivaluedHashMap<String, String>();
        config.putSingle("groups-enabled", "true");
        config.putSingle("groups-coalesce-seconds", coalesceSeconds);
        model.setConfig(config);
        model.setId(id);
        return model;
    }

    /** The hook that clears the group hashes after the commit, or null. */
    private PendingChanges.GroupHashClear enlistedClear() {
        var captor = ArgumentCaptor.forClass(KeycloakTransaction.class);
        verify(session.getTransactionManager()).enlistAfterCompletion(captor.capture());
        return (PendingChanges.GroupHashClear) captor.getValue();
    }

    @Test
    void aGroupMembershipChangeWritesNothingInTheTransaction() {
        var r = realmWithCoalescing();

        PendingChanges.groupMembersChanged(session, r, "g2");
        PendingChanges.groupMembersChanged(session, r, "g1");
        PendingChanges.groupMembersChanged(session, r, "g2");

        verify(session, never()).getProvider(JpaConnectionProvider.class);
        // One hook per session, with each group once, in sorted order.
        assertThat(enlistedClear().groupIds).containsExactly("g1", "g2");
    }

    @Test
    void aRealmThatSendsNoGroupsRegistersNothing() {
        PendingChanges.groupMembersChanged(session, realm, "g1");

        verify(session.getTransactionManager(), never()).enlistAfterCompletion(any());
    }

    @Test
    void theClearUpdatesEachGroupInOrderWithAFreshValue() {
        var em = mock(EntityManager.class);
        var query = mock(Query.class);
        var jpa = mock(JpaConnectionProvider.class);
        when(session.getProvider(JpaConnectionProvider.class)).thenReturn(jpa);
        when(jpa.getEntityManager()).thenReturn(em);
        when(em.createNamedQuery("clearBodyHashInAllComponents")).thenReturn(query);
        when(query.setParameter(anyString(), any())).thenReturn(query);
        var hashes = new java.util.ArrayList<String>();
        when(query.setParameter(eq("hash"), any())).thenAnswer(i -> {
            hashes.add(i.getArgument(1));
            return query;
        });

        PendingChanges.clearGroupHashes(session, "realm-1", new java.util.TreeSet<>(List.of("g2", "g1")));

        var order = inOrder(query);
        order.verify(query).setParameter("id", "g1");
        order.verify(query).executeUpdate();
        order.verify(query).setParameter("id", "g2");
        order.verify(query).executeUpdate();
        verify(query, times(2)).setParameter("type", "Group");
        verify(query, times(2)).setParameter("realmId", "realm-1");
        assertThat(hashes).hasSize(2).allSatisfy(h -> assertThat(h).startsWith("cleared-")).doesNotHaveDuplicates();
    }

    @Test
    void aRollbackClearsNothing() {
        var factory = mock(KeycloakSessionFactory.class);
        when(session.getKeycloakSessionFactory()).thenReturn(factory);
        PendingChanges.groupMembersChanged(session, realmWithCoalescing(), "g1");
        var clear = enlistedClear();

        clear.rollback();

        verify(factory, never()).create();
        assertThat(clear.isActive()).isFalse();
    }

    @Test
    void aFailedClearOnlyLogs() {
        var factory = mock(KeycloakSessionFactory.class);
        when(factory.create()).thenThrow(new IllegalStateException("database down"));
        when(session.getKeycloakSessionFactory()).thenReturn(factory);
        PendingChanges.groupMembersChanged(session, realmWithCoalescing(), "g1");
        var clear = enlistedClear();

        clear.commit();

        verify(factory).create();
        assertThat(clear.isActive()).isFalse();
    }

    @Test
    void eachComponentGetsTheSameGroupAndMembershipRows() {
        var r = realmWithCoalescing();
        PendingChanges.group(session, r, "g1", ScimOutboxRow.CREATE);
        PendingChanges.membership(session, r, "g1", "u1", true, false);
        PendingChanges.membership(session, r, "g2", "u2", false, false);

        assertThat(PendingChanges.of(session, r).rows()).containsExactly(
            new PendingChanges.Row("c-wait", "Group", "g1", "create", null),
            new PendingChanges.Row("c-wait", "Members", "g1", "add", "u1"),
            new PendingChanges.Row("c-wait", "Members", "g2", "remove", "u2"),
            new PendingChanges.Row("c-now", "Group", "g1", "create", null),
            new PendingChanges.Row("c-now", "Members", "g1", "add", "u1"),
            new PendingChanges.Row("c-now", "Members", "g2", "remove", "u2"));
    }

    @Test
    void theRowsSkipUsersThatTheLdapMapperHandles() {
        var r = realmWithCoalescing();
        PendingChanges.membership(session, r, "g1", "u1", true, false);
        PendingChanges.membership(session, r, "g2", "u1", true, true);
        PendingChanges.handledByLdap(session, r, "u1");

        assertThat(PendingChanges.of(session, r).rows()).isEmpty();
    }

    @Test
    void anLdapImportGivesOneLdapGroupsRowForEachComponentThatSendsGroups() {
        var r = realmWithCoalescing();
        PendingChanges.handledByLdap(session, r, "u1");
        PendingChanges.ldapGroups(session, r, "u1");
        PendingChanges.ldapGroups(session, r, "u1");

        assertThat(PendingChanges.of(session, r).rows()).containsExactly(
            new PendingChanges.Row("c-wait", "LdapGroups", "u1", "replace", null),
            new PendingChanges.Row("c-now", "LdapGroups", "u1", "replace", null));
    }

    @Test
    void eachSendModeIsAnOp() {
        var r = realmWithUsers();
        PendingChanges.membership(session, r, "g1", "u1", true, true);
        PendingChanges.membership(session, r, "g2", "u2", false, true);
        PendingChanges.brokeredLogin(session, r, "u3");

        assertThat(PendingChanges.of(session, r).rows()).containsExactly(
            new PendingChanges.Row("c-users", "User", "u1", "replace", null),
            new PendingChanges.Row("c-users", "User", "u2", "replace-only", null),
            new PendingChanges.Row("c-users", "User", "u3", "if-changed", null));
    }

    @Test
    void aComponentThatIsOffGetsNoRows() {
        var r = mock(RealmModel.class);
        when(r.getId()).thenReturn("realm-1");
        var off = scimComponent("c-off", "0");
        off.getConfig().putSingle("enabled", "false");
        when(r.getComponentsStream()).thenAnswer(i -> Stream.of(off));
        PendingChanges.membership(session, r, "g1", "u1", true, false);

        assertThat(PendingChanges.of(session, r).rows()).isEmpty();
    }

    /** A realm with one SCIM component that sends users and no groups. */
    private static RealmModel realmWithUsers() {
        var r = mock(RealmModel.class);
        when(r.getId()).thenReturn("realm-1");
        var model = new ComponentModel();
        model.setProviderId(sh.libre.scim.storage.ScimStorageProviderFactory.ID);
        var config = new MultivaluedHashMap<String, String>();
        config.putSingle("users-enabled", "true");
        config.putSingle("groups-enabled", "false");
        model.setConfig(config);
        model.setId("c-users");
        when(r.getComponentsStream()).thenAnswer(i -> Stream.of(model));
        return r;
    }

    @Test
    void aRoleChangeIsIfChangedAndAnAdminReplaceWins() {
        PendingChanges.roleChanged(session, realm, "u1");
        PendingChanges.roleChanged(session, realm, "u2");
        PendingChanges.user(session, realm, "u2", ScimOutboxRow.REPLACE);

        assertThat(pending().users()).containsExactly(
            Map.entry("u1", ScimOutboxRow.IF_CHANGED), Map.entry("u2", ScimOutboxRow.REPLACE));
    }
}
