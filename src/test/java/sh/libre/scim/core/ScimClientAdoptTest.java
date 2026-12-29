package sh.libre.scim.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import jakarta.persistence.TypedQuery;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.common.util.MultivaluedHashMap;
import org.keycloak.component.ComponentModel;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakContext;
import org.keycloak.models.GroupModel;
import org.keycloak.models.GroupProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.UserProvider;

import sh.libre.scim.core.exceptions.InvalidResponseFromScimEndpointException;
import sh.libre.scim.jpa.ScimResource;
import sh.libre.scim.wire.WireOp;
import sh.libre.scim.wire.WireRequest;
import sh.libre.scim.wire.WireResponse;

/**
 * users-adopt-on-conflict and groups-adopt-on-conflict: a create that gets 409
 * adopts the existing server resource.
 */
class ScimClientAdoptTest {

    private static final String USER = "{\"schemas\":[\"urn:ietf:params:scim:schemas:core:2.0:User\"],"
        + "\"id\":\"%s\",\"userName\":\"%s\"%s}";
    private static final String GROUP = "{\"schemas\":[\"urn:ietf:params:scim:schemas:core:2.0:Group\"],"
        + "\"id\":\"%s\",\"displayName\":\"%s\"%s}";

    private KeycloakSession session;
    private RealmModel realm;
    private ComponentModel model;
    private TypedQuery<ScimResource> byServerId;
    private EntityManager em;
    private final List<WireRequest> sent = new ArrayList<>();
    /** The answer to GET /ServiceProviderConfig. It is not recorded in {@link #sent}. */
    private WireResponse serviceProviderConfig = new WireResponse(404, "");
    private final List<ScimResource> saved = new ArrayList<>();
    /** The filter text of a lookup, decoded, to the users the server lists for it. */
    private final Map<String, List<String>> server = new HashMap<>();

    @AfterEach
    void tearDown() {
        ServerCapabilities.resetForTests();
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        ServerCapabilities.resetForTests();
        session = mock(KeycloakSession.class);
        var context = mock(KeycloakContext.class);
        realm = mock(RealmModel.class);
        when(session.getContext()).thenReturn(context);
        when(context.getRealm()).thenReturn(realm);
        when(realm.getId()).thenReturn("realm-1");
        when(realm.getName()).thenReturn("realm-one");
        model = new ComponentModel();
        var config = new MultivaluedHashMap<String, String>();
        config.putSingle("auth-mode", "NONE");
        config.putSingle("endpoint", "https://scim.example/scim/v2");
        model.setConfig(config);
        model.setId("comp-1");
        when(realm.getComponent("comp-1")).thenReturn(model);
        var users = mock(UserProvider.class);
        when(session.users()).thenReturn(users);
        when(users.getUserById(eq(realm), anyString())).thenAnswer(i -> user(i.getArgument(1)));
        var jpa = mock(JpaConnectionProvider.class);
        em = mock(EntityManager.class);
        when(session.getProvider(JpaConnectionProvider.class)).thenReturn(jpa);
        when(jpa.getEntityManager()).thenReturn(em);
        TypedQuery<ScimResource> noRow = mock(TypedQuery.class, RETURNS_SELF);
        when(noRow.getResultList()).thenReturn(List.of());
        when(em.createNamedQuery(eq("findById"), eq(ScimResource.class))).thenReturn(noRow);
        byServerId = mock(TypedQuery.class, RETURNS_SELF);
        when(byServerId.getResultList()).thenReturn(List.of());
        when(em.createNamedQuery(eq("findByExternalId"), eq(ScimResource.class))).thenReturn(byServerId);
        when(em.createNamedQuery("deleteDeactivatedByExternalId")).thenReturn(mock(Query.class, RETURNS_SELF));
        doAnswer(i -> saved.add(i.getArgument(0))).when(em).persist(any(ScimResource.class));
    }

    private static UserModel user(String id) {
        var user = mock(UserModel.class);
        when(user.getId()).thenReturn(id);
        when(user.getUsername()).thenReturn("name-" + id);
        when(user.isEnabled()).thenReturn(true);
        when(user.getRoleMappingsStream()).thenAnswer(i -> Stream.empty());
        when(user.getGroupsStream()).thenAnswer(i -> Stream.empty());
        return user;
    }

    private static String serverUser(String id, String userName, String externalId) {
        return USER.formatted(id, userName, externalId == null ? "" : ",\"externalId\":\"" + externalId + "\"");
    }

    /** POST /Users gets 409; a lookup lists the users in {@link #server}; a PUT gets 200. */
    private ScimClient client() {
        var client = ScimClient.withoutBackoff(model, session);
        client.transport = (request, timeouts) -> {
            if (request.path().equals("/ServiceProviderConfig")) {
                return serviceProviderConfig;
            }
            sent.add(request);
            return switch (request.op()) {
                case CREATE -> new WireResponse(409, "{\"status\":\"409\",\"scimType\":\"uniqueness\"}");
                case LIST -> {
                    var matches = server.getOrDefault(filterOf(request), List.of());
                    int count = Integer.parseInt(request.path().replaceAll(".*[?&]count=(\\d+).*", "$1"));
                    var listed = matches.subList(0, Math.min(count, matches.size()));
                    yield new WireResponse(200, "{\"schemas\":[\"urn:ietf:params:scim:api:messages:2.0:ListResponse\"],"
                        + "\"totalResults\":" + matches.size() + ",\"Resources\":[" + String.join(",", listed) + "]}");
                }
                case REPLACE -> new WireResponse(200, request.body());
                case PATCH -> new WireResponse(204, "");
                case BULK -> new WireResponse(200, "{\"schemas\":[\"urn:ietf:params:scim:api:messages:2.0:BulkResponse\"],"
                    + "\"Operations\":[{\"method\":\"POST\",\"bulkId\":\"u1\",\"status\":\"409\"}]}");
                default -> new WireResponse(404, "");
            };
        };
        return client;
    }

    private static String filterOf(WireRequest request) {
        String query = request.path().substring(request.path().indexOf("filter=") + 7, request.path().indexOf("&count="));
        return URLDecoder.decode(query, StandardCharsets.UTF_8);
    }

    private boolean create(String id) {
        var adapter = new UserAdapter(session, "comp-1");
        adapter.apply(user(id));
        return client().createApplied(adapter);
    }

    private List<String> lookups() {
        return sent.stream().filter(r -> r.op() == WireOp.LIST).map(ScimClientAdoptTest::filterOf).toList();
    }

    private void assertNotAdopted(String id) {
        assertThatThrownBy(() -> create(id)).isInstanceOf(InvalidResponseFromScimEndpointException.class)
            .hasMessageContaining("409");
        assertThat(saved).isEmpty();
        assertThat(sent).noneMatch(r -> r.op() == WireOp.REPLACE);
    }

    @Test
    void aMatchByExternalIdIsAdoptedAndReplaced() {
        server.put("externalId eq \"u1\"", List.of(serverUser("srv-1", "name-u1", "u1")));

        assertThat(create("u1")).isTrue();

        assertThat(saved).extracting(ScimResource::getId, ScimResource::getExternalId)
            .containsExactly(org.assertj.core.groups.Tuple.tuple("u1", "srv-1"));
        assertThat(sent).filteredOn(r -> r.op() == WireOp.REPLACE).extracting(WireRequest::path)
            .containsExactly("/Users/srv-1");
        assertThat(lookups()).containsExactly("externalId eq \"u1\"");
    }

    @Test
    void aServerWithoutFilterGetsNoLookup() {
        serviceProviderConfig = new WireResponse(200, "{\"filter\":{\"supported\":false}}");
        server.put("externalId eq \"u1\"", List.of(serverUser("srv-1", "name-u1", "u1")));

        assertNotAdopted("u1");

        assertThat(lookups()).isEmpty();
        assertThat(saved).isEmpty();
    }

    @Test
    void maxResultsOfOneStillSeesASecondMatch() {
        serviceProviderConfig = new WireResponse(200, "{\"filter\":{\"supported\":true,\"maxResults\":1}}");
        server.put("externalId eq \"u1\"", List.of(serverUser("srv-1", "name-u1", "u1"),
            serverUser("srv-2", "name-u1", "u1")));

        assertNotAdopted("u1");

        assertThat(sent).filteredOn(r -> r.op() == WireOp.LIST).extracting(WireRequest::path)
            .allMatch(path -> path.endsWith("count=1"));
        assertThat(saved).isEmpty();
    }

    @Test
    void aServerWithoutPatchGetsThePutAfterTheAdopt() {
        model.getConfig().putSingle("users-update-method", "patch");
        serviceProviderConfig = new WireResponse(200, "{\"patch\":{\"supported\":false}}");
        server.put("externalId eq \"u1\"", List.of(serverUser("srv-1", "name-u1", "u1")));

        assertThat(create("u1")).isTrue();

        assertThat(sent).extracting(WireRequest::op).contains(WireOp.REPLACE).doesNotContain(WireOp.PATCH);
    }

    @Test
    void theNodeOptionIgnoresTheDocument() {
        model.getConfig().putSingle("users-update-method", "patch");
        serviceProviderConfig = new WireResponse(200, "{\"patch\":{\"supported\":false}}");
        server.put("externalId eq \"u1\"", List.of(serverUser("srv-1", "name-u1", "u1")));
        var settings = sh.libre.scim.config.NodeSettings.read(
            name -> "service-provider-config-ignore".equals(name) ? "patch.supported" : null, name -> null);
        sh.libre.scim.config.NodeSettings.install(settings);
        try {
            assertThat(create("u1")).isTrue();
        } finally {
            sh.libre.scim.config.NodeSettings.install(null);
        }

        assertThat(sent).extracting(WireRequest::op).contains(WireOp.PATCH).doesNotContain(WireOp.REPLACE);
    }

    @Test
    void theSettingSendsPatchWhenTheDocumentDoesNotSayNo() {
        model.getConfig().putSingle("users-update-method", "patch");
        server.put("externalId eq \"u1\"", List.of(serverUser("srv-1", "name-u1", "u1")));

        assertThat(create("u1")).isTrue();

        assertThat(sent).extracting(WireRequest::op).contains(WireOp.PATCH).doesNotContain(WireOp.REPLACE);
    }

    @Test
    void aMatchByUserNameNeedsTheSetting() {
        server.put("userName eq \"name-u1\"", List.of(serverUser("srv-2", "NAME-U1", null)));

        assertNotAdopted("u1");
        assertThat(lookups()).containsExactly("externalId eq \"u1\"");

        sent.clear();
        model.getConfig().putSingle("users-adopt-on-conflict", "external-id-or-username");
        assertThat(create("u1")).isTrue();
        assertThat(saved).extracting(ScimResource::getExternalId).containsExactly("srv-2");
        assertThat(lookups()).containsExactly("externalId eq \"u1\"", "userName eq \"name-u1\"");
    }

    @Test
    void offSendsNoLookup() {
        model.getConfig().putSingle("users-adopt-on-conflict", "off");
        server.put("externalId eq \"u1\"", List.of(serverUser("srv-1", "name-u1", "u1")));

        assertNotAdopted("u1");
        assertThat(lookups()).isEmpty();
    }

    @Test
    void noMatchOrTwoMatchesIsNotAdopted() {
        assertNotAdopted("u1");

        server.put("externalId eq \"u2\"",
            List.of(serverUser("srv-1", "name-u2", "u2"), serverUser("srv-9", "x", "u2")));
        assertNotAdopted("u2");
    }

    @Test
    void aServerUserThatAnotherUserMapsToIsNotAdopted() {
        server.put("externalId eq \"u1\"", List.of(serverUser("srv-1", "name-u1", "u1")));
        var row = new ScimResource();
        row.setId("someone-else");
        row.setExternalId("srv-1");
        when(byServerId.getResultList()).thenReturn(List.of(row));

        assertNotAdopted("u1");
    }

    @Test
    void aServerUserWithTheExternalIdOfAnotherUserIsNotAdopted() {
        model.getConfig().putSingle("users-adopt-on-conflict", "external-id-or-username");
        server.put("userName eq \"name-u1\"", List.of(serverUser("srv-2", "name-u1", "other-kc-user")));

        assertNotAdopted("u1");
    }

    @Test
    void aListedUserThatDoesNotMatchTheFilterIsNotAdopted() {
        // A server that ignores the filter lists some user.
        server.put("externalId eq \"u1\"", List.of(serverUser("srv-7", "name-u7", "u7")));

        assertNotAdopted("u1");
    }

    @Test
    void aFailedLookupKeepsThe409Failure() {
        var client = client();
        var normal = client.transport;
        client.transport = (request, timeouts) ->
            request.op() == WireOp.LIST ? new WireResponse(400, "{}") : normal.send(request, timeouts);
        var adapter = new UserAdapter(session, "comp-1");
        adapter.apply(user("u1"));

        assertThatThrownBy(() -> client.createApplied(adapter)).hasMessageContaining("409");
        assertThat(saved).isEmpty();
    }

    @Test
    void aRejectedExternalIdLookupFallsBackToUserNameWhenAllowed() {
        model.getConfig().putSingle("users-adopt-on-conflict", "external-id-or-username");
        server.put("userName eq \"name-u1\"", List.of(serverUser("srv-3", "name-u1", null)));
        var client = client();
        var normal = client.transport;
        client.transport = (request, timeouts) -> request.op() == WireOp.LIST && filterOf(request).startsWith("externalId")
            ? new WireResponse(400, "{\"scimType\":\"invalidFilter\"}") : normal.send(request, timeouts);
        var adapter = new UserAdapter(session, "comp-1");
        adapter.apply(user("u1"));

        assertThat(client.createApplied(adapter)).isTrue();
        assertThat(saved).extracting(ScimResource::getExternalId).containsExactly("srv-3");
    }

    @Test
    void aBulkOperationWith409IsAdopted() {
        model.getConfig().putSingle("users-bulk-create", "true");
        server.put("externalId eq \"u1\"", List.of(serverUser("srv-1", "name-u1", "u1")));
        var client = client();
        var normal = client.transport;
        // The server has /Bulk.
        client.transport = (request, timeouts) -> request.path().equals("/ServiceProviderConfig")
            ? new WireResponse(200, "{\"bulk\":{\"supported\":true,\"maxOperations\":10}}")
            : normal.send(request, timeouts);

        var result = client.bulkCreateUsers(List.of(new BulkUserOp("realm-1", "comp-1", "u1")));

        assertThat(result).isEqualTo(new ScimClient.BulkResult(1, 0, 0));
        assertThat(saved).extracting(ScimResource::getExternalId).containsExactly("srv-1");
        assertThat(sent).filteredOn(r -> r.op() == WireOp.REPLACE).extracting(WireRequest::path)
            .containsExactly("/Users/srv-1");
    }

    // Groups

    private static String serverGroup(String id, String displayName, String externalId) {
        return GROUP.formatted(id, displayName, externalId == null ? "" : ",\"externalId\":\"" + externalId + "\"");
    }

    /** A local group g1 named Team, with one member whose remote id is srv-u1. */
    @SuppressWarnings("unchecked")
    private GroupModel group() {
        when(realm.getComponentsStream()).thenAnswer(i -> Stream.empty());
        TypedQuery<String> members = mock(TypedQuery.class, RETURNS_SELF);
        when(members.getResultList()).thenReturn(List.of("srv-u1"));
        when(em.createQuery(anyString(), eq(String.class))).thenReturn(members);
        var group = mock(GroupModel.class);
        when(group.getId()).thenReturn("g1");
        when(group.getName()).thenReturn("Team");
        return group;
    }

    private boolean createGroup() {
        var adapter = new GroupAdapter(session, "comp-1");
        adapter.apply(group());
        return client().createApplied(adapter);
    }

    private void assertGroupNotAdopted() {
        assertThatThrownBy(this::createGroup).isInstanceOf(InvalidResponseFromScimEndpointException.class)
            .hasMessageContaining("409");
        assertThat(saved).isEmpty();
        assertThat(sent).noneMatch(r -> r.op() == WireOp.REPLACE || r.op() == WireOp.PATCH);
    }

    @Test
    void aGroupMatchByExternalIdIsAdoptedAndPatchedWithAllMembers() {
        server.put("externalId eq \"g1\"", List.of(serverGroup("srv-g", "Team", "g1")));

        assertThat(createGroup()).isTrue();

        assertThat(saved).extracting(ScimResource::getType, ScimResource::getId, ScimResource::getExternalId)
            .containsExactly(org.assertj.core.groups.Tuple.tuple("Group", "g1", "srv-g"));
        var patch = sent.stream().filter(r -> r.op() == WireOp.PATCH).toList();
        assertThat(patch).extracting(WireRequest::path).containsExactly("/Groups/srv-g");
        assertThat(patch.getFirst().body()).contains("\"members\"").contains("srv-u1");
        assertThat(lookups()).containsExactly("externalId eq \"g1\"");
    }

    @Test
    void aGroupAdoptedWithPutSendsTheWholeGroup() {
        model.getConfig().putSingle("groups-update-method", "put");
        server.put("externalId eq \"g1\"", List.of(serverGroup("srv-g", "Team", "g1")));

        assertThat(createGroup()).isTrue();

        var put = sent.stream().filter(r -> r.op() == WireOp.REPLACE).toList();
        assertThat(put).extracting(WireRequest::path).containsExactly("/Groups/srv-g");
        assertThat(put.getFirst().body()).contains("srv-u1");
    }

    @Test
    void aGroupMatchByDisplayNameNeedsTheSetting() {
        server.put("displayName eq \"Team\"", List.of(serverGroup("srv-g", "TEAM", null)));

        assertGroupNotAdopted();
        assertThat(lookups()).containsExactly("externalId eq \"g1\"");

        sent.clear();
        model.getConfig().putSingle("groups-adopt-on-conflict", "external-id-or-display-name");
        assertThat(createGroup()).isTrue();
        assertThat(saved).extracting(ScimResource::getExternalId).containsExactly("srv-g");
        assertThat(lookups()).containsExactly("externalId eq \"g1\"", "displayName eq \"Team\"");
    }

    @Test
    void offSendsNoGroupLookup() {
        model.getConfig().putSingle("groups-adopt-on-conflict", "off");
        server.put("externalId eq \"g1\"", List.of(serverGroup("srv-g", "Team", "g1")));

        assertGroupNotAdopted();
        assertThat(lookups()).isEmpty();
    }

    @Test
    void twoGroupsWithTheDisplayNameAreNotAdopted() {
        model.getConfig().putSingle("groups-adopt-on-conflict", "external-id-or-display-name");
        server.put("displayName eq \"Team\"", List.of(serverGroup("srv-g", "Team", null), serverGroup("srv-h", "Team", null)));

        assertGroupNotAdopted();
    }

    @Test
    void aServerGroupWithTheExternalIdOfAnotherGroupIsNotAdopted() {
        model.getConfig().putSingle("groups-adopt-on-conflict", "external-id-or-display-name");
        server.put("displayName eq \"Team\"", List.of(serverGroup("srv-g", "Team", "other-kc-group")));

        assertGroupNotAdopted();
    }

    @Test
    void aListedGroupThatDoesNotMatchTheFilterIsNotAdopted() {
        server.put("externalId eq \"g1\"", List.of(serverGroup("srv-g", "Team", "g7")));

        assertGroupNotAdopted();
    }

    @Test
    void aServerGroupThatAnotherGroupMapsToIsNotAdopted() {
        server.put("externalId eq \"g1\"", List.of(serverGroup("srv-g", "Team", "g1")));
        var row = new ScimResource();
        row.setId("g2");
        row.setExternalId("srv-g");
        when(byServerId.getResultList()).thenReturn(List.of(row));

        assertGroupNotAdopted();
    }

    @Test
    void aRejectedExternalIdLookupFallsBackToDisplayNameWhenAllowed() {
        model.getConfig().putSingle("groups-adopt-on-conflict", "external-id-or-display-name");
        server.put("displayName eq \"Team\"", List.of(serverGroup("srv-g", "Team", null)));
        var client = client();
        var normal = client.transport;
        client.transport = (request, timeouts) -> request.op() == WireOp.LIST && filterOf(request).startsWith("externalId")
            ? new WireResponse(400, "{\"scimType\":\"invalidFilter\"}") : normal.send(request, timeouts);
        var adapter = new GroupAdapter(session, "comp-1");
        adapter.apply(group());

        assertThat(client.createApplied(adapter)).isTrue();
        assertThat(saved).extracting(ScimResource::getExternalId).containsExactly("srv-g");
    }

    @Test
    void theLdapProvisionPathAdoptsWithoutASend() {
        server.put("externalId eq \"g1\"", List.of(serverGroup("srv-g", "Team", "g1")));
        var group = group();
        var groups = mock(GroupProvider.class);
        when(session.groups()).thenReturn(groups);
        when(groups.getGroupById(realm, "g1")).thenReturn(group);

        client().provisionGroupForMembership(GroupAdapter::new, group);

        assertThat(saved).extracting(ScimResource::getExternalId).containsExactly("srv-g");
        assertThat(sent).extracting(WireRequest::op).containsExactly(WireOp.CREATE, WireOp.LIST);
    }
}
