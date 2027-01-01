package sh.libre.scim.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.common.util.MultivaluedHashMap;
import org.keycloak.component.ComponentModel;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakContext;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;

import sh.libre.scim.jpa.ScimResource;
import sh.libre.scim.wire.WireRequest;
import sh.libre.scim.wire.WireResponse;

/** users-bulk-delete: the reconciler's user removals in /Bulk requests. */
class ScimClientBulkDeleteTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private KeycloakSession session;
    private ComponentModel model;
    private EntityManager em;
    private final Map<String, ScimResource> rows = new HashMap<>();
    private final List<WireRequest> sent = new ArrayList<>();
    /** The answer to GET /ServiceProviderConfig. A 404 keeps the behavior without the document. */
    private WireResponse serviceProviderConfig = new WireResponse(404, "");

    @AfterEach
    void tearDown() {
        ServerCapabilities.resetForTests();
    }

    @BeforeEach
    void setUp() {
        ServerCapabilities.resetForTests();
        session = mock(KeycloakSession.class);
        var context = mock(KeycloakContext.class);
        var realm = mock(RealmModel.class);
        when(session.getContext()).thenReturn(context);
        when(context.getRealm()).thenReturn(realm);
        when(realm.getId()).thenReturn("realm-1");
        when(realm.getName()).thenReturn("realm-one");
        model = new ComponentModel();
        var config = new MultivaluedHashMap<String, String>();
        config.putSingle("auth-method", "none");
        config.putSingle("endpoint", "https://scim.example/scim/v2");
        config.putSingle("content-type", "application/scim+json");
        config.putSingle("users-removal", "delete"); // the default is deactivate
        model.setConfig(config);
        model.setId("comp-1");
        when(realm.getComponent("comp-1")).thenReturn(model);
        var jpa = mock(JpaConnectionProvider.class);
        em = mock(EntityManager.class);
        when(session.getProvider(JpaConnectionProvider.class)).thenReturn(jpa);
        when(jpa.getEntityManager()).thenReturn(em);
        when(em.createNamedQuery(eq("findById"), eq(ScimResource.class))).thenAnswer(i -> findByIdQuery());
    }

    /** A findById query that returns the row of the id it was given. */
    @SuppressWarnings("unchecked")
    private TypedQuery<ScimResource> findByIdQuery() {
        String[] id = {null};
        TypedQuery<ScimResource>[] self = new TypedQuery[1];
        self[0] = mock(TypedQuery.class, i -> switch (i.getMethod().getName()) {
            case "setParameter" -> {
                if ("id".equals(i.getArgument(0))) {
                    id[0] = i.getArgument(1);
                }
                yield self[0];
            }
            case "getSingleResult" -> rows.get(id[0]);
            case "getResultList" -> rows.containsKey(id[0]) ? List.of(rows.get(id[0])) : List.of();
            default -> null;
        });
        return self[0];
    }

    private ScimResource row(String id) {
        var m = new ScimResource();
        m.setId(id);
        m.setRealmId("realm-1");
        m.setComponentId("comp-1");
        m.setType("User");
        m.setExternalId("ext-" + id);
        rows.put(id, m);
        return m;
    }

    private ScimClient client(Function<WireRequest, WireResponse> server) {
        var client = new ScimClient(model, session);
        client.transport = (request, timeouts) -> {
            if (request.path().equals("/ServiceProviderConfig")) {
                return serviceProviderConfig;
            }
            sent.add(request);
            return server.apply(request);
        };
        return client;
    }

    /**
     * Answers each operation with the status the map gives its bulkId, 204
     * when absent. With {@code withBulkId} false, the response carries only
     * the location, as RFC 7644 allows outside a POST.
     */
    private static Function<WireRequest, WireResponse> answers(Map<String, Integer> statuses, boolean withBulkId) {
        return request -> {
            try {
                var ops = new ArrayList<String>();
                for (JsonNode op : JSON.readTree(request.body()).get("Operations")) {
                    String bulkId = op.get("bulkId").asText();
                    int status = statuses.getOrDefault(bulkId, 204);
                    ops.add("{\"method\":\"%s\",%s\"status\":%d,\"location\":\"https://scim.example%s\"}"
                        .formatted(op.get("method").asText(),
                            withBulkId ? "\"bulkId\":\"" + bulkId + "\"," : "", status, op.get("path").asText()));
                }
                return new WireResponse(200, "{\"schemas\":[\"urn:ietf:params:scim:api:messages:2.0:BulkResponse\"],"
                    + "\"Operations\":[" + String.join(",", ops) + "]}");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
    }

    private JsonNode operations(int request) throws Exception {
        return JSON.readTree(sent.get(request).body()).get("Operations");
    }

    @Test
    void theRemovalsGoInBulkRequestsOfTheBatchSize() throws Exception {
        var u1 = row("u1");
        var u2 = row("u2");
        var u3 = row("u3");

        client(answers(Map.of(), true)).removeUsersInBulk(List.of("u1", "u2", "u3"), 2);

        assertThat(sent).hasSize(2);
        assertThat(sent).allMatch(r -> r.path().equals("/Bulk"));
        assertThat(operations(0)).hasSize(2);
        assertThat(operations(0).get(0).get("method").asText()).isEqualTo("DELETE");
        assertThat(operations(0).get(0).get("path").asText()).isEqualTo("/Users/ext-u1");
        assertThat(operations(1)).hasSize(1);
        verify(em).remove(u1);
        verify(em).remove(u2);
        verify(em).remove(u3);
    }

    @Test
    void aGoneUserLosesItsMappingAndAFailedOneKeepsIt() {
        var u1 = row("u1");
        var u2 = row("u2");

        // No bulkId in the response: the location finds the operation.
        client(answers(Map.of("u1", 404, "u2", 400), false)).removeUsersInBulk(List.of("u1", "u2"), 20);

        verify(em).remove(u1);
        verify(em, never()).remove(u2);
    }

    @Test
    void aThrottledRequestKeepsEveryMappingAndSendsNothingMore() {
        var u1 = row("u1");

        client(request -> new WireResponse(503, "{}")).removeUsersInBulk(List.of("u1"), 20);

        assertThat(sent).allMatch(r -> r.path().equals("/Bulk"));
        verify(em, never()).remove(u1);
    }

    @Test
    void aServerWithoutBulkGetsOneDeletePerUser() {
        var u1 = row("u1");
        var u2 = row("u2");

        client(request -> request.path().equals("/Bulk") ? new WireResponse(501, "{}") : new WireResponse(204, ""))
            .removeUsersInBulk(List.of("u1", "u2"), 20);

        assertThat(sent).extracting(WireRequest::path).containsExactly("/Bulk", "/Users/ext-u1", "/Users/ext-u2");
        verify(em).remove(u1);
        verify(em).remove(u2);

        // The 501 marked "no /Bulk": the next batch does not try it.
        sent.clear();
        row("u3");
        client(request -> new WireResponse(204, "")).removeUsersInBulk(List.of("u3"), 20);
        assertThat(sent).extracting(WireRequest::path).containsExactly("/Users/ext-u3");
    }

    @Test
    void aSingleDeleteThatGets404RemovesTheMapping() {
        var u1 = row("u1");
        serviceProviderConfig = new WireResponse(200, "{\"bulk\":{\"supported\":false}}");

        client(request -> new WireResponse(404, "{}")).removeUsersInBulk(List.of("u1"), 20);

        assertThat(sent).extracting(WireRequest::path).containsExactly("/Users/ext-u1");
        verify(em).remove(u1);
    }

    @Test
    void aDeactivateWithPatchSendsActiveFalseAndSkipsFlaggedUsers() throws Exception {
        model.getConfig().putSingle("users-removal", "deactivate");
        model.getConfig().putSingle("users-update-method", "patch");
        var u1 = row("u1");
        row("u2").setDeactivatedAt(1L);

        client(answers(Map.of(), true)).removeUsersInBulk(List.of("u1", "u2"), 20);

        assertThat(sent).hasSize(1);
        var ops = operations(0);
        assertThat(ops).hasSize(1);
        assertThat(ops.get(0).get("method").asText()).isEqualTo("PATCH");
        assertThat(ops.get(0).get("data").toString()).contains("active").contains("false");
        assertThat(u1.getDeactivatedAt()).isNotNull();
        verify(em, never()).remove(u1);
    }

    @Test
    void aDeactivateWithPutGoesOneUserAtATime() {
        model.getConfig().putSingle("users-removal", "deactivate");
        model.getConfig().putSingle("users-update-method", "put");
        row("u1");

        client(request -> new WireResponse(404, "{}")).removeUsersInBulk(List.of("u1"), 20);

        assertThat(sent).extracting(WireRequest::path).doesNotContain("/Bulk");
    }

    @Test
    void aDeactivateWithPutGoesInBulkWhenTheServerSaysItHasPatch() throws Exception {
        model.getConfig().putSingle("users-removal", "deactivate");
        model.getConfig().putSingle("users-update-method", "put");
        serviceProviderConfig = new WireResponse(200, """
            {"schemas": ["urn:ietf:params:scim:schemas:core:2.0:ServiceProviderConfig"],
             "patch": {"supported": true}, "bulk": {"supported": true, "maxOperations": 100}}""");
        var u1 = row("u1");

        client(answers(Map.of(), true)).removeUsersInBulk(List.of("u1"), 20);

        assertThat(sent).extracting(WireRequest::path).containsExactly("/Bulk");
        assertThat(operations(0).get(0).get("method").asText()).isEqualTo("PATCH");
        assertThat(u1.getDeactivatedAt()).isNotNull();
    }

    @Test
    void groupRemovalsGoInBulkAndAGoneGroupLosesItsMapping() throws Exception {
        var g1 = row("g1");
        g1.setType("Group");
        var g2 = row("g2");
        g2.setType("Group");

        client(answers(Map.of("g2", 404), true)).removeGroupsInBulk(List.of("g1", "g2"), 20);

        assertThat(sent).hasSize(1);
        var ops = operations(0);
        assertThat(ops).hasSize(2);
        assertThat(ops.get(0).get("method").asText()).isEqualTo("DELETE");
        assertThat(ops.get(0).get("path").asText()).isEqualTo("/Groups/ext-g1");
        verify(em).remove(g1);
        verify(em).remove(g2);
    }
}
