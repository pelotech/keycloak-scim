package sh.libre.scim.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.stream.Stream;

import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.common.util.MultivaluedHashMap;
import org.keycloak.component.ComponentModel;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.GroupModel;
import org.keycloak.models.KeycloakContext;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.UserProvider;
import org.mockito.Answers;

import com.fasterxml.jackson.databind.ObjectMapper;

import sh.libre.scim.jpa.ScimResource;

/** The member list of a group: how it is read, hashed, and sent. */
class GroupAdapterMembersTest {

    private final KeycloakSession session = mock(KeycloakSession.class);
    private final RealmModel realm = mock(RealmModel.class);
    private final EntityManager em = mock(EntityManager.class);
    @SuppressWarnings("unchecked")
    private final TypedQuery<String> memberQuery = mock(TypedQuery.class, Answers.RETURNS_SELF);

    @BeforeEach
    void setUp() {
        var context = mock(KeycloakContext.class);
        when(session.getContext()).thenReturn(context);
        when(context.getRealm()).thenReturn(realm);
        when(realm.getId()).thenReturn("realm-1");
        var jpa = mock(JpaConnectionProvider.class);
        when(session.getProvider(JpaConnectionProvider.class)).thenReturn(jpa);
        when(jpa.getEntityManager()).thenReturn(em);
        when(em.createQuery(anyString(), eq(String.class))).thenReturn(memberQuery);
    }

    private static GroupModel group(String name, GroupModel parent) {
        var group = mock(GroupModel.class);
        when(group.getId()).thenReturn("id-" + name);
        when(group.getName()).thenReturn(name);
        when(group.getParent()).thenReturn(parent);
        return group;
    }

    private static ComponentModel ldapGroupMapper(String mode, String groupsPath) {
        var mapper = new ComponentModel();
        mapper.setProviderId(GroupAdapter.LDAP_GROUP_MAPPER);
        var config = new MultivaluedHashMap<String, String>();
        config.putSingle("mode", mode);
        if (groupsPath != null) {
            config.putSingle("groups.path", groupsPath);
        }
        mapper.setConfig(config);
        return mapper;
    }

    private GroupAdapter applied(GroupAdapter adapter, List<String> memberIds) {
        when(memberQuery.getResultList()).thenReturn(memberIds);
        adapter.apply(group("team", null));
        return adapter;
    }

    @Test
    void theHashIsTheSameForOneMemberSetInTwoOrders() {
        when(realm.getComponentsStream()).thenAnswer(i -> Stream.of(ldapGroupMapper("READ_ONLY", "/")));
        var a = mock(UserModel.class);
        var b = mock(UserModel.class);
        when(a.getId()).thenReturn("a");
        when(b.getId()).thenReturn("b");
        var users = mock(UserProvider.class);
        when(session.users()).thenReturn(users);
        var namedQuery = mappingQuery();
        var group = group("team", null);

        when(users.getGroupMembersStream(realm, group)).thenReturn(Stream.of(a, b));
        var first = new GroupAdapter(session, "comp-1");
        first.apply(group);
        when(users.getGroupMembersStream(realm, group)).thenReturn(Stream.of(b, a));
        var second = new GroupAdapter(session, "comp-1");
        second.apply(group);

        assertThat(ScimClient.bodyHashOf(first)).isEqualTo(ScimClient.bodyHashOf(second));
        assertThat(first.toSCIM(false).getMembers()).extracting(m -> m.getValue().orElseThrow())
            .containsExactly("ext-a", "ext-b");
        verify(namedQuery, never()).getSingleResult();
    }

    /** The findById mapping query, which maps user "x" to "ext-x". */
    @SuppressWarnings("unchecked")
    private TypedQuery<ScimResource> mappingQuery() {
        var query = mock(TypedQuery.class);
        when(em.createNamedQuery("findById", ScimResource.class)).thenReturn(query);
        var id = new String[1];
        when(query.setParameter(anyString(), org.mockito.ArgumentMatchers.any())).thenAnswer(i -> {
            if ("id".equals(i.getArgument(0))) {
                id[0] = i.getArgument(1);
            }
            return query;
        });
        when(query.getResultStream()).thenAnswer(i -> {
            var row = new ScimResource();
            row.setExternalId("ext-" + id[0]);
            return Stream.of(row);
        });
        return query;
    }

    @Test
    void aChangedMemberListChangesTheHash() {
        var one = applied(new GroupAdapter(session, "comp-1"), List.of("x"));
        var two = applied(new GroupAdapter(session, "comp-1"), List.of("x", "y"));

        assertThat(ScimClient.bodyHashOf(one)).isNotEqualTo(ScimClient.bodyHashOf(two));
    }

    @Test
    void aSyncPatchReplacesTheNameTheExternalIdAndTheMembers() throws Exception {
        var adapter = applied(GroupAdapter.forSync(session, "comp-1"), List.of("x", "y"));

        var ops = new ObjectMapper().readTree(adapter.toPatch().toString()).get("Operations");

        assertThat(ops).hasSize(3);
        assertThat(ops.get(0).get("path").asText()).isEqualTo("displayName");
        assertThat(ops.get(1).get("path").asText()).isEqualTo("externalId");
        assertThat(ops.get(2).get("op").asText()).isEqualToIgnoringCase("replace");
        assertThat(ops.get(2).get("path").asText()).isEqualTo("members");
        assertThat(ops.get(2).get("value").findValuesAsText("value")).containsExactly("x", "y");
    }

    @Test
    void aSyncPatchOfAnEmptyGroupRemovesAllMembers() throws Exception {
        var adapter = applied(GroupAdapter.forSync(session, "comp-1"), List.of());

        var ops = new ObjectMapper().readTree(adapter.toPatch().toString()).get("Operations");

        assertThat(ops).hasSize(3);
        assertThat(ops.get(2).get("op").asText()).isEqualToIgnoringCase("remove");
        assertThat(ops.get(2).get("path").asText()).isEqualTo("members");
    }

    @Test
    void aLargeSyncPatchReplacesTheFirstMembersAndAddsTheRest() throws Exception {
        var adapter = applied(GroupAdapter.forSync(session, "comp-1"), List.of("a", "b", "c", "d", "e"));

        var patches = adapter.toPatches(2);

        var mapper = new ObjectMapper();
        assertThat(patches).hasSize(3);
        var first = mapper.readTree(patches.get(0).toString()).get("Operations");
        assertThat(first).hasSize(3);
        assertThat(first.get(2).get("op").asText()).isEqualToIgnoringCase("replace");
        assertThat(first.get(2).get("value").findValuesAsText("value")).containsExactly("a", "b");
        var second = mapper.readTree(patches.get(1).toString()).get("Operations");
        assertThat(second).hasSize(1);
        assertThat(second.get(0).get("op").asText()).isEqualToIgnoringCase("add");
        assertThat(second.get(0).get("value").findValuesAsText("value")).containsExactly("c", "d");
        var third = mapper.readTree(patches.get(2).toString()).get("Operations");
        assertThat(third.get(0).get("value").findValuesAsText("value")).containsExactly("e");
    }

    @Test
    void aSyncPatchWithinTheBatchSizeIsOneRequest() {
        var adapter = applied(GroupAdapter.forSync(session, "comp-1"), List.of("a", "b"));

        assertThat(adapter.toPatches(2)).hasSize(1);
        assertThat(adapter.toPatches(2).get(0).toString()).isEqualTo(adapter.toPatch().toString());
    }

    @Test
    void aLargeCreateHoldsTheFirstMembersAndPatchesAddTheRest() throws Exception {
        var adapter = applied(new GroupAdapter(session, "comp-1"), List.of("a", "b", "c", "d", "e"));

        var create = adapter.toCreate(2);
        var rest = adapter.remainingMemberPatches(2);

        assertThat(create.getMembers()).extracting(m -> m.getValue().orElseThrow()).containsExactly("a", "b");
        var mapper = new ObjectMapper();
        assertThat(rest).hasSize(2);
        var second = mapper.readTree(rest.get(0).toString()).get("Operations");
        assertThat(second.get(0).get("op").asText()).isEqualToIgnoringCase("add");
        assertThat(second.get(0).get("value").findValuesAsText("value")).containsExactly("c", "d");
        assertThat(mapper.readTree(rest.get(1).toString()).get("Operations").get(0).get("value")
            .findValuesAsText("value")).containsExactly("e");
    }

    @Test
    void aCreateWithinTheBatchSizeHoldsAllMembersAndNeedsNoPatch() {
        var adapter = applied(new GroupAdapter(session, "comp-1"), List.of("a", "b"));

        assertThat(adapter.toCreate(2).getMembers()).hasSize(2);
        assertThat(adapter.remainingMemberPatches(2)).isEmpty();
    }

    @Test
    void anEventPatchSendsNoMembers() throws Exception {
        var adapter = applied(new GroupAdapter(session, "comp-1"), List.of("x"));

        var ops = new ObjectMapper().readTree(adapter.toPatch().toString()).get("Operations");

        assertThat(ops).hasSize(2);
    }

    @Test
    void aPutBodyListsTheMembersFromTheQuery() {
        var adapter = applied(new GroupAdapter(session, "comp-1"), List.of("x", "y"));

        assertThat(adapter.toSCIM(false).getMembers()).extracting(m -> m.getRef().orElseThrow())
            .containsExactly("Users/x", "Users/y");
    }

    @Test
    void membersAreInLdapOnlyUnderTheGroupsPathOfANonImportMapper() {
        var parent = group("ldap", null);
        var child = group("eng", parent);
        var other = group("local", null);

        when(realm.getComponentsStream()).thenAnswer(i -> Stream.of(ldapGroupMapper("IMPORT", "/")));
        assertThat(GroupAdapter.membersInLdap(realm, other)).isFalse();

        when(realm.getComponentsStream()).thenAnswer(i -> Stream.of(ldapGroupMapper("LDAP_ONLY", "/")));
        assertThat(GroupAdapter.membersInLdap(realm, other)).isTrue();

        when(realm.getComponentsStream()).thenAnswer(i -> Stream.of(ldapGroupMapper("READ_ONLY", null)));
        assertThat(GroupAdapter.membersInLdap(realm, other)).isTrue();

        when(realm.getComponentsStream()).thenAnswer(i -> Stream.of(ldapGroupMapper("READ_ONLY", "/ldap")));
        assertThat(GroupAdapter.membersInLdap(realm, parent)).isTrue();
        assertThat(GroupAdapter.membersInLdap(realm, child)).isTrue();
        assertThat(GroupAdapter.membersInLdap(realm, other)).isFalse();

        when(realm.getComponentsStream()).thenAnswer(i -> Stream.empty());
        assertThat(GroupAdapter.membersInLdap(realm, child)).isFalse();
    }
}
