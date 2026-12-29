package sh.libre.scim.core;

import static org.assertj.core.api.Assertions.assertThat;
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
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Stream;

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
import org.keycloak.models.UserProvider;

import sh.libre.scim.jpa.ScimResource;
import sh.libre.scim.wire.WireOp;
import sh.libre.scim.wire.WireRequest;
import sh.libre.scim.wire.WireResponse;

/** users-bulk-create: the fall-back to single creates when the server refuses /Bulk. */
class ScimClientBulkCreateTest {

    private static final String CREATED = "{\"schemas\":[\"urn:ietf:params:scim:schemas:core:2.0:User\"],\"id\":\"r-%s\"}";

    private KeycloakSession session;
    private ComponentModel model;
    private final List<WireRequest> sent = new ArrayList<>();
    private final List<ScimResource> saved = new ArrayList<>();
    private WireResponse serviceProviderConfig = new WireResponse(404, "");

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
        var realm = mock(RealmModel.class);
        when(session.getContext()).thenReturn(context);
        when(context.getRealm()).thenReturn(realm);
        when(realm.getId()).thenReturn("realm-1");
        when(realm.getName()).thenReturn("realm-one");
        model = new ComponentModel();
        var config = new MultivaluedHashMap<String, String>();
        config.putSingle("auth-mode", "NONE");
        config.putSingle("endpoint", "https://scim.example/scim/v2");
        config.putSingle("content-type", "application/scim+json");
        model.setConfig(config);
        model.setId("comp-1");
        when(realm.getComponent("comp-1")).thenReturn(model);
        var users = mock(UserProvider.class);
        when(session.users()).thenReturn(users);
        when(users.getUserById(eq(realm), anyString())).thenAnswer(i -> user(i.getArgument(1)));
        var jpa = mock(JpaConnectionProvider.class);
        var em = mock(EntityManager.class);
        when(session.getProvider(JpaConnectionProvider.class)).thenReturn(jpa);
        when(jpa.getEntityManager()).thenReturn(em);
        TypedQuery<ScimResource> noRow = mock(TypedQuery.class, RETURNS_SELF);
        when(noRow.getResultList()).thenReturn(List.of());
        when(em.createNamedQuery(eq("findById"), eq(ScimResource.class))).thenReturn(noRow);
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

    /** A client whose /Bulk answers come from {@code bulk}. Each single POST /Users gets a 201. */
    private ScimClient client(Function<WireRequest, WireResponse> bulk) {
        var client = ScimClient.withoutBackoff(model, session);
        client.transport = (request, timeouts) -> {
            if (request.path().equals("/ServiceProviderConfig")) {
                return serviceProviderConfig;
            }
            sent.add(request);
            if (request.op() == WireOp.BULK) {
                return bulk.apply(request);
            }
            String id = request.body().replaceAll(".*\"userName\":\"name-([^\"]+)\".*", "$1");
            return new WireResponse(201, CREATED.formatted(id));
        };
        return client;
    }

    private static List<BulkUserOp> ops(String... ids) {
        return Stream.of(ids).map(id -> new BulkUserOp("realm-1", "comp-1", id)).toList();
    }

    private long singleCreates() {
        return sent.stream().filter(r -> r.op() == WireOp.CREATE).count();
    }

    @Test
    void aServerWithoutBulkGetsEachCreateOnTheSinglePath() {
        var result = client(r -> new WireResponse(404, "{}")).bulkCreateUsers(ops("u1", "u2"));

        assertThat(result).isEqualTo(new ScimClient.BulkResult(2, 0, 0));
        assertThat(singleCreates()).isEqualTo(2);
        assertThat(saved).extracting(ScimResource::getExternalId).containsExactly("r-u1", "r-u2");
    }

    @Test
    void theNoBulkMarkSkipsBulkForTheNextBatch() {
        client(r -> new WireResponse(405, "{}")).bulkCreateUsers(ops("u1"));
        client(r -> new WireResponse(405, "{}")).bulkCreateUsers(ops("u2"));

        assertThat(sent.stream().filter(r -> r.op() == WireOp.BULK)).hasSize(1);
        assertThat(singleCreates()).isEqualTo(2);
    }

    @Test
    void aServerThatSaysNoBulkGetsNoBulkRequest() {
        serviceProviderConfig = new WireResponse(200, "{\"bulk\":{\"supported\":false}}");

        var result = client(r -> new WireResponse(200, "{}")).bulkCreateUsers(ops("u1", "u2"));

        assertThat(result.created()).isEqualTo(2);
        assertThat(sent).allMatch(r -> r.op() == WireOp.CREATE);
    }

    @Test
    void aTooLargeRequestOrAnEmptyAnswerFallsBack() {
        assertThat(client(r -> new WireResponse(413, "{}")).bulkCreateUsers(ops("u1")).created()).isEqualTo(1);
        assertThat(client(r -> new WireResponse(200, "")).bulkCreateUsers(ops("u2")).created()).isEqualTo(1);
        assertThat(singleCreates()).isEqualTo(2);
    }

    @Test
    void aServerErrorOrThrottleFailsEachCreateWithoutAFallback() {
        assertThat(client(r -> new WireResponse(503, "{}")).bulkCreateUsers(ops("u1", "u2")))
            .isEqualTo(new ScimClient.BulkResult(0, 0, 2));
        assertThat(client(r -> new WireResponse(429, "{}")).bulkCreateUsers(ops("u3")))
            .isEqualTo(new ScimClient.BulkResult(0, 0, 1));
        assertThat(singleCreates()).isZero();
        assertThat(saved).isEmpty();
    }

    @Test
    void aServerErrorDuringTheFallBackStopsIt() {
        var client = client(r -> new WireResponse(404, "{}"));
        var single = client.transport;
        client.transport = (request, timeouts) -> request.op() == WireOp.CREATE
            ? recordAnd(request, new WireResponse(503, "{}")) : single.send(request, timeouts);

        var result = client.bulkCreateUsers(ops("u1", "u2", "u3"));

        assertThat(result).isEqualTo(new ScimClient.BulkResult(0, 0, 3));
        // withoutBackoff retries the first single create; the other users are not sent.
        assertThat(sent.stream().filter(r -> r.op() == WireOp.CREATE).map(WireRequest::body).distinct()).hasSize(1);
    }

    private WireResponse recordAnd(WireRequest request, WireResponse response) {
        sent.add(request);
        return response;
    }

    @Test
    void aRefusedSingleCreateDoesNotStopTheOthers() {
        var client = client(r -> new WireResponse(404, "{}"));
        var single = client.transport;
        client.transport = (request, timeouts) -> request.op() == WireOp.CREATE && request.body().contains("name-u1")
            ? new WireResponse(400, "{}") : single.send(request, timeouts);

        var result = client.bulkCreateUsers(ops("u1", "u2"));

        assertThat(result).isEqualTo(new ScimClient.BulkResult(1, 0, 1));
        assertThat(saved).extracting(ScimResource::getExternalId).containsExactly("r-u2");
    }
}
