package sh.libre.scim.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.captaingoldfish.scim.sdk.common.resources.Group;
import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;
import org.junit.jupiter.api.Test;
import org.keycloak.common.util.MultivaluedHashMap;
import org.keycloak.component.ComponentModel;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.GroupModel;
import org.keycloak.models.GroupProvider;
import org.keycloak.models.KeycloakContext;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;

import sh.libre.scim.outbox.OutboxWork.Change;
import sh.libre.scim.core.exceptions.InvalidResponseFromScimEndpointException;
import sh.libre.scim.jpa.ScimResource;
import sh.libre.scim.wire.WireResponse;

/** The send of one group lane batch: chunks, the fallback, and the stops. */
class ScimClientMembershipBatchTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final List<JsonNode> bodies = new ArrayList<>();
    private Set<String> membersNow = Set.of();
    private boolean groupExists = true;
    private final ScimResource groupMapping = new ScimResource();
    private final List<String> ifMatches = new ArrayList<>();

    private ComponentModel model(int batchSize) {
        return model(batchSize, false);
    }

    private ComponentModel model(int batchSize, boolean ifMatch) {
        var model = new ComponentModel();
        var config = new MultivaluedHashMap<String, String>();
        config.putSingle("auth-method", "none");
        config.putSingle("endpoint", "https://scim.example/scim/v2");
        config.putSingle("groups-update-method", "patch");
        config.putSingle("groups-patch-batch-size", String.valueOf(batchSize));
        config.putSingle("if-match", String.valueOf(ifMatch));
        model.setConfig(config);
        model.setId("comp-1");
        return model;
    }

    @SuppressWarnings("unchecked")
    private KeycloakSession session() {
        var session = mock(KeycloakSession.class);
        var context = mock(KeycloakContext.class);
        var realm = mock(RealmModel.class);
        when(session.getContext()).thenReturn(context);
        when(context.getRealm()).thenReturn(realm);
        when(realm.getName()).thenReturn("realm-1");
        var groups = mock(GroupProvider.class);
        when(session.groups()).thenReturn(groups);
        when(groups.getGroupById(realm, "grp-1")).thenAnswer(i -> groupExists ? mock(GroupModel.class) : null);
        var jpa = mock(JpaConnectionProvider.class);
        var em = mock(EntityManager.class);
        when(session.getProvider(JpaConnectionProvider.class)).thenReturn(jpa);
        when(jpa.getEntityManager()).thenReturn(em);
        TypedQuery<String> members = mock(TypedQuery.class);
        when(em.createQuery(anyString(), eq(String.class))).thenReturn(members);
        when(members.setParameter(anyString(), org.mockito.ArgumentMatchers.any())).thenReturn(members);
        when(members.getResultList()).thenAnswer(i -> List.copyOf(membersNow));
        return session;
    }

    @SuppressWarnings("unchecked")
    private GroupAdapter adapter() {
        var adapter = mock(GroupAdapter.class);
        adapter.skip = false;
        when(adapter.getType()).thenReturn("Group");
        when(adapter.getSCIMEndpoint()).thenReturn("Groups");
        when(adapter.getExternalId()).thenReturn("grp-ext-1");
        when(adapter.getId()).thenReturn("grp-1");
        when(adapter.getResourceClass()).thenReturn(Group.class);
        TypedQuery<ScimResource> groupQuery = mock(TypedQuery.class);
        when(groupQuery.getResultList()).thenReturn(List.of(groupMapping));
        when(adapter.query("findById", "grp-1")).thenReturn(groupQuery);
        when(adapter.query(anyString(), anyString(), eq("User"))).thenAnswer(i -> {
            var mapping = mock(ScimResource.class);
            when(mapping.getExternalId()).thenReturn("ext-" + i.getArgument(1));
            TypedQuery<ScimResource> userQuery = mock(TypedQuery.class);
            when(userQuery.getResultList()).thenReturn(List.of(mapping));
            return userQuery;
        });
        return adapter;
    }

    /** Sends the batch. {@code status} answers each PATCH body. */
    private void send(int batchSize, List<Change> items, Function<JsonNode, Integer> status) {
        var adapter = adapter();
        AdapterFactory<GroupModel, Group, GroupAdapter> factory = (s, c) -> adapter;
        var client = ScimClient.withoutBackoff(model(batchSize), session());
        client.transport = (request, timeouts) -> {
            try {
                var body = JSON.readTree(request.body());
                bodies.add(body);
                return new WireResponse(status.apply(body), "{}");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        client.sendMembershipBatch(factory, "grp-1", items);
    }

    private static Change add(String userId) {
        return new Change(userId, true);
    }

    private static Change remove(String userId) {
        return new Change(userId, false);
    }

    /** The members that one PATCH body changes: "+ext" for an add, "-ext" for a remove. */
    private static List<String> changes(JsonNode body) {
        var result = new ArrayList<String>();
        for (var op : body.get("Operations")) {
            if ("add".equals(op.get("op").asText())) {
                op.get("value").forEach(m -> result.add("+" + m.get("value").asText()));
            } else {
                String path = op.get("path").asText();
                result.add("-" + path.substring(path.indexOf('"') + 1, path.lastIndexOf('"')));
            }
        }
        return result;
    }

    @Test
    void theChangesGoInChunksOfTheBatchSize() {
        membersNow = Set.of("u1", "u2", "u3", "u4", "u5");
        send(2, List.of(add("u1"), add("u2"), add("u3"), add("u4"), add("u5")), body -> 200);

        assertThat(bodies).extracting(ScimClientMembershipBatchTest::changes).containsExactly(
            List.of("+ext-u1", "+ext-u2"), List.of("+ext-u3", "+ext-u4"), List.of("+ext-u5"));
    }

    @Test
    void oneBodyCarriesTheAddsAndTheRemoves() {
        membersNow = Set.of("u1");
        send(100, List.of(add("u1"), remove("u2"), add("u3"), remove("u3")), body -> 200);

        // u3 joined and left: it was not a member before, and is not now.
        assertThat(bodies).extracting(ScimClientMembershipBatchTest::changes)
            .containsExactly(List.of("+ext-u1", "-ext-u2"));
    }

    @Test
    void aRejectedPatchFallsBackToOneMemberPerRequest() {
        membersNow = Set.of("u1", "u2", "u3");
        // The server rejects a PATCH with more than one member, and u2 always.
        send(100, List.of(add("u1"), add("u2"), add("u3")), body -> {
            var changes = changes(body);
            return changes.size() > 1 || changes.contains("+ext-u2") ? 400 : 200;
        });

        assertThat(bodies).extracting(ScimClientMembershipBatchTest::changes).containsExactly(
            List.of("+ext-u1", "+ext-u2", "+ext-u3"), List.of("+ext-u1"), List.of("+ext-u2"), List.of("+ext-u3"));
    }

    @Test
    void aGroupGoneOnTheServerStopsTheBatch() {
        membersNow = Set.of("u1", "u2", "u3");
        send(1, List.of(add("u1"), add("u2"), add("u3")), body -> 404);

        assertThat(bodies).hasSize(1);
    }

    @Test
    void aServerErrorAfterTheRetriesThrows() {
        membersNow = Set.of("u1");
        assertThatThrownBy(() -> send(100, List.of(add("u1")), body -> 500))
            .isInstanceOf(InvalidResponseFromScimEndpointException.class);
    }

    @Test
    void aGroupGoneInKeycloakSendsNothing() {
        groupExists = false;
        membersNow = Set.of("u1");
        send(100, List.of(add("u1")), body -> 200);

        assertThat(bodies).isEmpty();
    }

    @Test
    void aBatchWithNoChangeOfStateSendsNothing() {
        send(100, List.of(add("u1"), remove("u1")), body -> 200);

        assertThat(bodies).isEmpty();
    }

    @Test
    void aMemberPatchSendsIfMatchAndSendsAgainAfterA412() {
        ServerCapabilities.resetForTests();
        groupMapping.setVersion("v1");
        membersNow = Set.of("u1");
        var adapter = adapter();
        AdapterFactory<GroupModel, Group, GroupAdapter> factory = (s, c) -> adapter;
        var client = ScimClient.withoutBackoff(model(100, true), session());
        client.transport = (request, timeouts) -> {
            if (request.path().endsWith("ServiceProviderConfig")) {
                return new WireResponse(200, "{\"etag\":{\"supported\":true}}");
            }
            if (request.op() == sh.libre.scim.wire.WireOp.GET) {
                return new WireResponse(200, "{\"id\":\"grp-ext-1\",\"meta\":{\"version\":\"v2\"}}");
            }
            ifMatches.add(request.ifMatch());
            return "v1".equals(request.ifMatch()) ? new WireResponse(412, "{}")
                : new WireResponse(200, "{\"id\":\"grp-ext-1\",\"meta\":{\"version\":\"v3\"}}");
        };
        try {
            client.sendMembershipBatch(factory, "grp-1", List.of(add("u1")));
        } finally {
            ServerCapabilities.resetForTests();
        }

        assertThat(ifMatches).containsExactly("v1", "v2");
        assertThat(groupMapping.getVersion()).as("the version of the last answer").isEqualTo("v3");
    }
}
