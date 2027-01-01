package sh.libre.scim.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.common.util.MultivaluedHashMap;
import org.keycloak.component.ComponentModel;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakContext;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.storage.user.SynchronizationResult;

import sh.libre.scim.jpa.ScimResource;
import sh.libre.scim.wire.WireRequest;
import sh.libre.scim.wire.WireResponse;

/** users-bulk-replace: batching of user replaces and the result of each operation. */
class ScimClientBulkReplaceTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final SyncErrorPolicy AUTO = SyncErrorPolicy.fromConfig(null);

    private KeycloakSession session;
    private ComponentModel model;
    private final Map<String, ScimResource> rows = new HashMap<>();
    private final List<WireRequest> sent = new ArrayList<>();
    /** The answer to GET /ServiceProviderConfig. A 404 keeps the behavior without the document. */
    private WireResponse serviceProviderConfig = new WireResponse(404, "");
    private int serviceProviderConfigReads;
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    @AfterEach
    void tearDown() {
        Metrics.globalRegistry.remove(meters);
        meters.close();
        ServerCapabilities.resetForTests();
    }

    @BeforeEach
    void setUp() {
        ServerCapabilities.resetForTests();
        Metrics.globalRegistry.add(meters);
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
        model.setConfig(config);
        model.setId("comp-1");
        when(realm.getComponent("comp-1")).thenReturn(model);
        var jpa = mock(JpaConnectionProvider.class);
        var em = mock(EntityManager.class);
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
            case "getResultList" -> List.of(rows.get(id[0]));
            default -> null;
        });
        return self[0];
    }

    private UserModel user(String id) {
        var m = new ScimResource();
        m.setId(id);
        m.setRealmId("realm-1");
        m.setComponentId("comp-1");
        m.setType("User");
        m.setExternalId("ext-" + id);
        m.setBodyHash("0".repeat(64));
        rows.put(id, m);
        var user = mock(UserModel.class);
        when(user.getId()).thenReturn(id);
        when(user.getUsername()).thenReturn("name-" + id);
        when(user.isEnabled()).thenReturn(true);
        when(user.getRoleMappingsStream()).thenAnswer(i -> Stream.empty());
        when(user.getGroupsStream()).thenAnswer(i -> Stream.empty());
        return user;
    }

    /** A client with batches of {@code size} whose /Bulk answers come from {@code server}. */
    private ScimClient client(int size, Function<WireRequest, WireResponse> server) {
        var client = spy(ScimClient.forSyncPage(model, session));
        client.transport = (request, timeouts) -> {
            if (request.path().equals("/ServiceProviderConfig")) {
                serviceProviderConfigReads++;
                return serviceProviderConfig;
            }
            sent.add(request);
            return server.apply(request);
        };
        doReturn(true).when(client).replaceApplied(any(), any());
        doNothing().when(client).writeBodyHash(any(), anyString(), any(), anyString());
        client.batchUserReplaces(size);
        return client;
    }

    /** Answers each operation with the status the map gives its bulkId, 200 when absent. */
    private static Function<WireRequest, WireResponse> answers(Map<String, Integer> statuses) {
        return request -> {
            try {
                var ops = new ArrayList<String>();
                for (JsonNode op : JSON.readTree(request.body()).get("Operations")) {
                    String bulkId = op.get("bulkId").asText();
                    int status = statuses.getOrDefault(bulkId, 200);
                    ops.add("{\"method\":\"PUT\",\"bulkId\":\"%s\",\"status\":%d,\"location\":\"https://scim.example%s\"}"
                        .formatted(bulkId, status, op.get("path").asText()));
                }
                return new WireResponse(200, "{\"schemas\":[\"urn:ietf:params:scim:api:messages:2.0:BulkResponse\"],"
                    + "\"Operations\":[" + String.join(",", ops) + "]}");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
    }

    private RefreshOutcome refresh(ScimClient client, UserModel user, SynchronizationResult counters) {
        return client.refreshOne(UserAdapter::new, user, counters, AUTO, RefreshMode.FULL);
    }

    private List<Integer> operationCounts() {
        return sent.stream().map(r -> {
            try {
                return JSON.readTree(r.body()).get("Operations").size();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }).collect(Collectors.toList());
    }

    @Test
    void aFullBatchSendsOneBulkRequestAndTheRestGoesOnFlush() throws Exception {
        var client = client(2, answers(Map.of()));
        var counters = new SynchronizationResult();

        assertThat(refresh(client, user("u1"), counters)).isEqualTo(RefreshOutcome.DEFERRED);
        assertThat(sent).isEmpty();
        assertThat(refresh(client, user("u2"), counters)).isEqualTo(RefreshOutcome.CONTINUE);
        assertThat(refresh(client, user("u3"), counters)).isEqualTo(RefreshOutcome.DEFERRED);
        assertThat(client.flushUserReplaces(counters, AUTO)).isEqualTo(RefreshOutcome.CONTINUE);
        assertThat(client.flushUserReplaces(counters, AUTO)).as("an empty batch").isEqualTo(RefreshOutcome.DEFERRED);

        assertThat(operationCounts()).containsExactly(2, 1);
        var op = JSON.readTree(sent.get(0).body()).get("Operations").get(0);
        assertThat(op.get("method").asText()).isEqualTo("PUT");
        assertThat(op.get("path").asText()).isEqualTo("/Users/ext-u1");
        assertThat(op.get("data").get("id").asText()).isEqualTo("ext-u1");
        assertThat(counters.getUpdated()).isEqualTo(3);
        assertThat(counters.getFailed()).isZero();
        verify(client, times(3)).writeBodyHash(any(), anyString(), eq("0".repeat(64)), anyString());
        verify(client, never()).replaceApplied(any(), any());
    }

    @Test
    void aFailedOperationStoresNoHashAndKeepsTheOthers() {
        var client = client(3, answers(Map.of("u2", 400)));
        var counters = new SynchronizationResult();
        refresh(client, user("u1"), counters);
        refresh(client, user("u2"), counters);

        assertThat(refresh(client, user("u3"), counters)).isEqualTo(RefreshOutcome.CONTINUE);

        assertThat(counters.getUpdated()).isEqualTo(2);
        assertThat(counters.getFailed()).isEqualTo(1);
        verify(client).writeBodyHash(eq(rows.get("u1")), anyString(), any(), anyString());
        verify(client, never()).writeBodyHash(eq(rows.get("u2")), anyString(), any(), anyString());
        verify(client).writeBodyHash(eq(rows.get("u3")), anyString(), any(), anyString());
    }

    @Test
    void aStopFromOneOperationStillStoresTheHashesOfTheOthers() {
        var client = client(2, answers(Map.of("u1", 503)));
        var counters = new SynchronizationResult();
        refresh(client, user("u1"), counters);

        assertThat(refresh(client, user("u2"), counters)).isEqualTo(RefreshOutcome.STOP);

        verify(client).writeBodyHash(eq(rows.get("u2")), anyString(), any(), anyString());
        assertThat(counters.getFailed()).isEqualTo(1);
        assertThat(counters.getUpdated()).isEqualTo(1);
    }

    @Test
    void aMissingUserTakesTheSinglePathToBeCreatedAgain() {
        var client = client(2, answers(Map.of("u2", 404)));
        var counters = new SynchronizationResult();
        refresh(client, user("u1"), counters);
        refresh(client, user("u2"), counters);

        verify(client).replaceApplied(any(), eq(rows.get("u2")));
        verify(client, never()).replaceApplied(any(), eq(rows.get("u1")));
        assertThat(counters.getUpdated()).isEqualTo(2);
    }

    @Test
    void aServerWithoutBulkGetsEachUserOnTheSinglePath() {
        var client = client(2, request -> new WireResponse(404, "{}"));
        var counters = new SynchronizationResult();
        refresh(client, user("u1"), counters);
        refresh(client, user("u2"), counters);

        verify(client).replaceApplied(any(), eq(rows.get("u1")));
        verify(client).replaceApplied(any(), eq(rows.get("u2")));
        assertThat(counters.getUpdated()).isEqualTo(2);

        // The 404 marked "no /Bulk": the rest of this page and the next page skip it.
        refresh(client, user("u3"), counters);
        var nextPage = client(2, answers(Map.of()));
        refresh(nextPage, user("u4"), counters);
        assertThat(sent).as("only the first /Bulk request").hasSize(1);
        verify(client).replaceApplied(any(), eq(rows.get("u3")));
        verify(nextPage).replaceApplied(any(), eq(rows.get("u4")));
    }

    @Test
    void aServerErrorOnTheWholeRequestFailsEachUserWithoutAFallback() {
        var client = client(2, request -> new WireResponse(503, "{}"));
        var counters = new SynchronizationResult();
        refresh(client, user("u1"), counters);

        assertThat(refresh(client, user("u2"), counters)).isEqualTo(RefreshOutcome.STOP);

        verify(client, never()).replaceApplied(any(), any());
        verify(client, never()).writeBodyHash(any(), anyString(), any(), anyString());
        assertThat(counters.getFailed()).isEqualTo(2);
    }

    @Test
    void aThrottledBatchReportsThrottled() {
        var client = client(2, request -> new WireResponse(429, "{}"));
        var counters = new SynchronizationResult();
        refresh(client, user("u1"), counters);

        assertThat(refresh(client, user("u2"), counters)).isEqualTo(RefreshOutcome.THROTTLED);
    }

    @Test
    void patchUpdatesGoOutAsBulkPatchOperations() throws Exception {
        model.getConfig().putSingle("users-update-method", "patch");
        var client = client(1, answers(Map.of()));

        refresh(client, user("u1"), new SynchronizationResult());

        var op = JSON.readTree(sent.get(0).body()).get("Operations").get(0);
        assertThat(op.get("method").asText()).isEqualTo("PATCH");
        assertThat(op.get("data").get("Operations")).isNotNull();
    }

    @Test
    void aServerThatSaysNoBulkGetsSingleRequestsAndNoBulkRequest() {
        serviceProviderConfig = new WireResponse(200, "{\"bulk\":{\"supported\":false,\"maxOperations\":0}}");
        var client = client(2, answers(Map.of()));
        var counters = new SynchronizationResult();

        assertThat(refresh(client, user("u1"), counters)).isEqualTo(RefreshOutcome.CONTINUE);
        assertThat(refresh(client, user("u2"), counters)).isEqualTo(RefreshOutcome.CONTINUE);

        assertThat(sent).as("no /Bulk request").isEmpty();
        verify(client, times(2)).replaceApplied(any(), any());
        assertThat(counters.getUpdated()).isEqualTo(2);
    }

    @Test
    void maxOperationsOfTheServerCapsTheBatch() {
        serviceProviderConfig = new WireResponse(200, "{\"bulk\":{\"supported\":true,\"maxOperations\":2}}");
        var client = client(5, answers(Map.of()));
        var counters = new SynchronizationResult();
        for (var id : List.of("u1", "u2", "u3")) {
            refresh(client, user(id), counters);
        }
        client.flushUserReplaces(counters, AUTO);

        assertThat(operationCounts()).containsExactly(2, 1);
    }

    @Test
    void theDocumentIsReadOncePerComponentEvenWhenItFails() {
        serviceProviderConfig = new WireResponse(500, "down");
        client(2, answers(Map.of()));
        client(2, answers(Map.of()));

        assertThat(serviceProviderConfigReads).isEqualTo(1);
    }

    @Test
    void aTooLargeRequestFallsBackButKeepsBulkForTheNextBatch() {
        var client = client(1, request -> new WireResponse(413, "{}"));
        var counters = new SynchronizationResult();
        refresh(client, user("u1"), counters);
        refresh(client, user("u2"), counters);

        assertThat(sent).hasSize(2);
        verify(client, times(2)).replaceApplied(any(), any());
    }

    @Test
    void theOldHashIsTheOneReadWhenTheUserWentIntoTheBatch() {
        var client = client(2, answers(Map.of()));
        var counters = new SynchronizationResult();
        refresh(client, user("u1"), counters);
        rows.get("u1").setBodyHash("1".repeat(64));

        client.flushUserReplaces(counters, AUTO);

        verify(client).writeBodyHash(eq(rows.get("u1")), anyString(), eq("0".repeat(64)), anyString());
    }

    @Test
    void eachOperationIsCountedByItsOutcome() {
        var client = client(3, answers(Map.of("u2", 400, "u3", 503)));
        var counters = new SynchronizationResult();
        for (var id : List.of("u1", "u2", "u3")) {
            refresh(client, user(id), counters);
        }

        assertThat(bulkOperations("success")).isEqualTo(1);
        assertThat(bulkOperations("client_error")).isEqualTo(1);
        assertThat(bulkOperations("server_error")).isEqualTo(1);
    }

    private double bulkOperations(String outcome) {
        return meters.get("keycloak.scim.bulk.operations")
            .tags("realm", "realm-one", "component", "comp-1", "resource", "User",
                "operation", "bulk_replace", "outcome", outcome)
            .counter().count();
    }
}
