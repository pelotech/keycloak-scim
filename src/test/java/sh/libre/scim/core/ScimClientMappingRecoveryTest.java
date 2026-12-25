package sh.libre.scim.core;

import com.github.tomakehurst.wiremock.WireMockServer;
import de.captaingoldfish.scim.sdk.common.resources.User;
import jakarta.persistence.EntityManager;
import jakarta.persistence.NoResultException;
import jakarta.persistence.NonUniqueResultException;
import jakarta.persistence.PersistenceException;
import jakarta.persistence.Query;
import jakarta.persistence.QueryTimeoutException;
import jakarta.persistence.TypedQuery;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLTransientConnectionException;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.keycloak.common.util.MultivaluedHashMap;
import org.keycloak.component.ComponentModel;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakContext;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakTransaction;
import org.keycloak.models.ModelException;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.UserProvider;
import org.keycloak.services.DefaultKeycloakTransactionManager;
import org.keycloak.tracing.NoopTracingProvider;
import org.keycloak.tracing.TracingProvider;
import sh.libre.scim.core.exceptions.InconsistentScimMappingException;
import sh.libre.scim.core.exceptions.InvalidResponseFromScimEndpointException;
import sh.libre.scim.core.exceptions.TransientScimMappingException;
import sh.libre.scim.jpa.ScimResource;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Real HTTP requests and real adapters, with a controlled mapping store. */
class ScimClientMappingRecoveryTest {
    private WireMockServer server;
    private org.apache.http.impl.client.CloseableHttpClient http;
    private ScimClient client;
    private ComponentModel component;
    private KeycloakSession session;
    private UserModel user;
    private EntityManager em;
    private TypedQuery<ScimResource> query;
    private final AtomicReference<ScimResource> mapping = new AtomicReference<>();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        // The real transport takes its permits from the node settings.
        sh.libre.scim.config.NodeSettings.install(sh.libre.scim.config.NodeSettings.read(k -> null, k -> null));
        var creates = new java.util.concurrent.atomic.AtomicInteger();
        server = new WireMockServer(options().dynamicPort().extensions(
            new com.github.tomakehurst.wiremock.extension.ResponseDefinitionTransformerV2() {
                public String getName() { return "unique-user"; }
                public boolean applyGlobally() { return false; }
                public com.github.tomakehurst.wiremock.http.ResponseDefinition transform(
                        com.github.tomakehurst.wiremock.stubbing.ServeEvent event) {
                    return creates.incrementAndGet() == 1
                        ? aResponse().withStatus(201).withHeader("Content-Type", "application/scim+json")
                            .withBody("{\"id\":\"remote-1\",\"schemas\":[\"urn:ietf:params:scim:schemas:core:2.0:User\"]}").build()
                        : aResponse().withStatus(409).build();
                }
            }));
        server.start();
        component = new ComponentModel();
        component.setId("destination-1");
        var cfg = new MultivaluedHashMap<String, String>();
        cfg.putSingle("auth-mode", "NONE");
        cfg.putSingle("endpoint", server.baseUrl());
        cfg.putSingle("content-type", "application/scim+json");
        cfg.putSingle("user-provision-on-update", "true");
        component.setConfig(cfg);
        session = mock(KeycloakSession.class);
        // Keycloak 26.5 transactions trace each commit and rollback.
        when(session.getProvider(TracingProvider.class)).thenReturn(new NoopTracingProvider());
        var context = mock(KeycloakContext.class);
        var realm = mock(RealmModel.class);
        when(session.getContext()).thenReturn(context);
        when(context.getRealm()).thenReturn(realm);
        when(realm.getId()).thenReturn("realm-1");
        when(realm.getComponent(component.getId())).thenReturn(component);
        var jpa = mock(JpaConnectionProvider.class);
        em = mock(EntityManager.class);
        when(session.getProvider(JpaConnectionProvider.class)).thenReturn(jpa);
        when(jpa.getEntityManager()).thenReturn(em);
        http = org.apache.http.impl.client.HttpClients.createDefault();
        var httpProvider = mock(org.keycloak.connections.httpclient.HttpClientProvider.class);
        when(httpProvider.getHttpClient()).thenReturn(http);
        when(httpProvider.getMaxConsumedResponseSize()).thenReturn(10_000_000L);
        when(session.getProvider(org.keycloak.connections.httpclient.HttpClientProvider.class)).thenReturn(httpProvider);
        query = mock(TypedQuery.class, RETURNS_SELF);
        when(em.createNamedQuery("findById", ScimResource.class)).thenReturn(query);
        when(query.getSingleResult()).thenAnswer(inv -> {
            if (mapping.get() == null) throw new NoResultException();
            return mapping.get();
        });
        when(query.getResultList()).thenAnswer(inv -> mapping.get() == null ? List.of() : List.of(mapping.get()));
        when(em.createNamedQuery("deleteDeactivatedByExternalId")).thenReturn(mock(Query.class, RETURNS_SELF));
        doAnswer(inv -> { mapping.set(inv.getArgument(0)); return null; }).when(em).persist(any(ScimResource.class));
        user = mock(UserModel.class);
        when(user.getId()).thenReturn("kc-user-1");
        when(user.getUsername()).thenReturn("alice");
        when(user.getFirstName()).thenReturn("Alice");
        when(user.getEmail()).thenReturn("alice@example.test");
        when(user.isEnabled()).thenReturn(true);
        client = ScimClient.forInteractive(component, session);
        server.stubFor(post(urlEqualTo("/Users")).willReturn(aResponse().withStatus(201)
            .withHeader("Content-Type", "application/scim+json")
            .withBody("{\"schemas\":[\"urn:ietf:params:scim:schemas:core:2.0:User\"],\"id\":\"remote-1\"}")));
        server.stubFor(put(urlEqualTo("/Users/remote-1")).willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/scim+json")
            .withBody("{\"id\":\"remote-1\",\"schemas\":[\"urn:ietf:params:scim:schemas:core:2.0:User\"]}")));
        server.stubFor(patch(urlEqualTo("/Users/remote-1")).willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/scim+json")
            .withBody("{\"id\":\"remote-1\",\"schemas\":[\"urn:ietf:params:scim:schemas:core:2.0:User\"]}")));
    }

    @AfterEach
    void tearDown() {
        server.stop();
        try {
            http.close();
        } catch (java.io.IOException ignored) {
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void ldapReimportSkipsRecoveryButUpdatesTheMappingCreatedByAnInteractiveEdit(boolean enabled) {
        when(user.isEnabled()).thenReturn(enabled);
        assertThatThrownBy(() -> client.replaceWithoutRecovery(user))
            .isInstanceOf(InconsistentScimMappingException.class);
        server.verify(0, postRequestedFor(urlEqualTo("/Users")));
        assertThat(mapping.get()).isNull();

        client.replace(UserAdapter::new, user);
        server.verify(1, postRequestedFor(urlEqualTo("/Users"))
            .withRequestBody(matchingJsonPath("$.active", equalTo(Boolean.toString(enabled)))));
        client.replaceWithoutRecovery(user);
        server.verify(1, putRequestedFor(urlEqualTo("/Users/remote-1")));
        server.verify(1, postRequestedFor(urlEqualTo("/Users")));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void recoversCurrentStateAndLaterUpdatesUseReturnedId(boolean enabled) {
        when(user.isEnabled()).thenReturn(enabled);
        String enterprise = "urn:ietf:params:scim:schemas:extension:enterprise:2.0:User";
        component.getConfig().put("user-extension-mappings", List.of("department = " + enterprise + ":department"));
        when(user.getFirstAttribute("department")).thenReturn("Engineering");
        var role = mock(org.keycloak.models.RoleModel.class);
        when(role.getName()).thenReturn("scim-role");
        when(role.getFirstAttribute("scim")).thenReturn("true");
        when(user.getRoleMappingsStream()).thenAnswer(inv -> java.util.stream.Stream.of(role));
        client.replace(UserAdapter::new, user);
        assertThat(mapping.get().getExternalId()).isEqualTo("remote-1");
        assertThat(mapping.get().getId()).isEqualTo("kc-user-1");
        assertThat(mapping.get().getComponentId()).isEqualTo("destination-1");
        assertThat(mapping.get().getRealmId()).isEqualTo("realm-1");
        server.verify(1, postRequestedFor(urlEqualTo("/Users"))
            .withRequestBody(matchingJsonPath("$.active", equalTo(Boolean.toString(enabled))))
            .withRequestBody(matchingJsonPath("$.name.givenName", equalTo("Alice")))
            .withRequestBody(matchingJsonPath("$.externalId", equalTo("kc-user-1")))
            .withRequestBody(matchingJsonPath("$['" + enterprise + "'].department", equalTo("Engineering")))
            .withRequestBody(matchingJsonPath("$.roles[0].value", equalTo("scim-role"))));
        when(user.getFirstName()).thenReturn("Changed");
        client.replace(UserAdapter::new, user);
        server.verify(1, postRequestedFor(urlEqualTo("/Users")));
        server.verify(1, putRequestedFor(urlEqualTo("/Users/remote-1"))
            .withRequestBody(matchingJsonPath("$.name.givenName", equalTo("Changed"))));
        assertThat(mapping.get().getBodyHash()).startsWith("cleared-");
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"unset,true", "unset,false", "false,true", "false,false"})
    void recoveryIsOffUnlessDestinationOptsIn(String policy, boolean enabled) {
        when(user.isEnabled()).thenReturn(enabled);
        if ("unset".equals(policy)) component.getConfig().remove("user-provision-on-update");
        else component.getConfig().putSingle("user-provision-on-update", policy);
        assertThatThrownBy(() -> client.replace(UserAdapter::new, user))
            .isInstanceOf(InconsistentScimMappingException.class);
        assertThat(mapping.get()).isNull();
        server.verify(0, postRequestedFor(urlEqualTo("/Users")));
        verify(em, never()).persist(any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void policyOffStillAllowsRegularCreationAndMappedUpdates(boolean enabled) {
        component.getConfig().putSingle("user-provision-on-update", "false");
        client.create(UserAdapter::new, user);
        when(user.isEnabled()).thenReturn(enabled);
        client.replace(UserAdapter::new, user);
        server.verify(1, postRequestedFor(urlEqualTo("/Users")));
        server.verify(1, putRequestedFor(urlEqualTo("/Users/remote-1"))
            .withRequestBody(matchingJsonPath("$.active", equalTo(Boolean.toString(enabled)))));
    }

    @Test
    void mappedPatchBehaviorIsPreservedAfterRecovery() {
        component.getConfig().putSingle("user-patchOp", "true");
        client.replace(UserAdapter::new, user);
        client.replace(UserAdapter::new, user);
        server.verify(1, postRequestedFor(urlEqualTo("/Users")));
        server.verify(1, patchRequestedFor(urlEqualTo("/Users/remote-1")));
    }

    @Test
    void excludedUserIsNotProvisioned() {
        when(user.getFirstAttribute("scim-skip")).thenReturn("true");
        client.replace(UserAdapter::new, user);
        assertThat(mapping.get()).isNull();
        server.verify(0, postRequestedFor(urlEqualTo("/Users")));
    }

    @Test
    void propagationRoleExclusionIsRespected() {
        component.getConfig().putSingle("propagation-role", "missing-role");
        client.replace(UserAdapter::new, user);
        assertThat(mapping.get()).isNull();
        server.verify(0, postRequestedFor(urlEqualTo("/Users")));
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 409, 503})
    void rejectedRecoveryIsClassifiedAndDoesNotMap(int status) {
        server.stubFor(post(urlEqualTo("/Users")).willReturn(aResponse().withStatus(status)
            .withHeader("Content-Type", "application/scim+json")
            .withBody("{\"schemas\":[\"urn:ietf:params:scim:api:messages:2.0:Error\"],\"status\":\"" + status + "\"}")));
        var error = catchThrowableOfType(() -> client.replace(UserAdapter::new, user),
            InvalidResponseFromScimEndpointException.class);
        assertThat(error).isNotNull();
        assertThat(error.isTransient()).isEqualTo(status == 503);
        assertThat(mapping.get()).isNull();
        if (status == 409) server.verify(1, postRequestedFor(urlEqualTo("/Users")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"unset", "false", "ldap", "group"})
    void ineligibleLookupFailureReturnsFalseWithoutProvisioning(String operation) {
        if ("unset".equals(operation)) component.getConfig().remove("user-provision-on-update");
        if ("false".equals(operation)) component.put("user-provision-on-update", "false");
        Adapter<?, ?> adapter = "group".equals(operation)
            ? new GroupAdapter(session, component.getId()) : new UserAdapter(session, component.getId());
        adapter.setId(user.getId());
        doThrow(new NonUniqueResultException(), new QueryTimeoutException()).when(query).getSingleResult();
        for (int i = 0; i < 2; i++) {
            assertThat(client.replaceBody(adapter, () -> {}, null, !"ldap".equals(operation))).isFalse();
        }
        verify(query, times(2)).getSingleResult();
        verify(query, never()).getResultList();
        assertThat(server.getAllServeEvents()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({
        "false, always, duplicate, false", "false, always, timeout, false",
        "false, critical-only, timeout, false",
        "true, never, duplicate, false", "true, never, timeout, false",
        "true, always, duplicate, true", "true, always, timeout, true",
        "true, critical-only, duplicate, false", "true, critical-only, timeout, true"
    })
    void lookupFailureOnlyVetoesCommitForEligibleRecovery(
            boolean enabled, String strategy, String failure, boolean rollback) {
        component.put("user-provision-on-update", Boolean.toString(enabled));
        component.put("rollback-strategy", strategy);
        doThrow("duplicate".equals(failure) ? new NonUniqueResultException() : new QueryTimeoutException())
            .when(query).getSingleResult();
        var transactions = new DefaultKeycloakTransactionManager(session);
        when(session.getTransactionManager()).thenReturn(transactions);
        transactions.begin();
        var persistence = mock(KeycloakTransaction.class);
        transactions.enlist(persistence);
        try (var dispatcher = new ScimDispatcher(session)) {
            dispatcher.runOne(component, destination -> destination.replace(UserAdapter::new, user));
        }
        verify(query).getSingleResult();
        assertThat(server.getAllServeEvents()).isEmpty();
        assertThat(transactions.getRollbackOnly()).isEqualTo(rollback);
        if (rollback) {
            assertThatThrownBy(transactions::commit).isInstanceOf(ModelException.class);
            verify(persistence).rollback();
        } else {
            transactions.commit();
            verify(persistence).commit();
        }
    }

    @Test
    void ldapLookupFailureDoesNotEscapeWhenDestinationOptsIn() {
        doThrow(new QueryTimeoutException()).when(query).getSingleResult();
        client.replaceWithoutRecovery(user);
        verify(query).getSingleResult();
        assertThat(server.getAllServeEvents()).isEmpty();
    }

    @Test
    void transientLookupFailurePreservesCauseAndDoesNotProvision() {
        var failure = new PersistenceException(new SQLTransientConnectionException());
        doThrow(failure).when(query).getSingleResult();
        assertThatThrownBy(() -> client.replace(UserAdapter::new, user))
            .isInstanceOf(TransientScimMappingException.class).hasCause(failure);
        verify(query, never()).getResultList();
        assertThat(server.getAllServeEvents()).isEmpty();
    }

    @Test
    void explicitNonTransientConnectionFailureRemainsPermanent() {
        var failure = new PersistenceException(new SQLNonTransientConnectionException("rejected", "08004"));
        doThrow(failure).when(query).getSingleResult();
        assertThatThrownBy(() -> client.replace(UserAdapter::new, user))
            .isInstanceOf(InconsistentScimMappingException.class).hasCause(failure);
        assertThat(server.getAllServeEvents()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"40001", "08006"})
    void transientRecheckFailureStopsBeforePost(String sqlState) {
        var failure = new PersistenceException(new SQLException("database failure", sqlState));
        doThrow(failure).when(query).getResultList();
        assertThatThrownBy(() -> client.replace(UserAdapter::new, user))
            .isInstanceOf(TransientScimMappingException.class).hasCause(failure);
        assertThat(server.getAllServeEvents()).isEmpty();
    }

    @Test
    void transientSaveFailureDoesNotRepeatThePost() {
        var failure = new jakarta.persistence.LockTimeoutException();
        doThrow(failure).when(em).persist(any());
        assertThatThrownBy(() -> client.replace(UserAdapter::new, user))
            .isInstanceOf(TransientScimMappingException.class).hasCause(failure);
        assertThat(mapping.get()).isNull();
        server.verify(1, postRequestedFor(urlEqualTo("/Users")));
    }

    @Test
    void ambiguousMappingLookupDoesNotTriggerProvisioning() {
        doThrow(new NonUniqueResultException()).when(query).getSingleResult();
        assertThatThrownBy(() -> client.replace(UserAdapter::new, user))
            .isInstanceOf(InconsistentScimMappingException.class);
        server.verify(0, postRequestedFor(urlEqualTo("/Users")));
    }

    @Test
    void mappingAppearingDuringCreateStillReceivesTheUpdate() {
        var existing = new ScimResource();
        existing.setExternalId("remote-1");
        when(query.getResultList()).thenReturn(List.of(existing));
        client.replace(UserAdapter::new, user);
        server.verify(0, postRequestedFor(urlEqualTo("/Users")));
        server.verify(1, putRequestedFor(urlEqualTo("/Users/remote-1"))
            .withRequestBody(matchingJsonPath("$.name.givenName", equalTo("Alice"))));
        verify(query, times(1)).getSingleResult();
    }

    private List<ScimResource> duplicateMappings(int deactivatedIndex) {
        var rows = List.of(new ScimResource(), new ScimResource());
        rows.get(0).setExternalId("remote-1");
        rows.get(1).setExternalId("remote-2");
        if (deactivatedIndex >= 0) rows.get(deactivatedIndex).setDeactivatedAt(1L);
        return rows;
    }

    @ParameterizedTest
    @CsvSource({"User,false,-1", "User,true,-1", "User,false,0", "User,true,1",
        "Group,false,-1", "Group,true,-1", "Group,true,0", "Group,false,1"})
    void ordinaryCreateSkipsDuplicateMappings(String type, boolean recovery, int deactivatedIndex) {
        component.put("user-provision-on-update", Boolean.toString(recovery));
        Adapter<?, ?> adapter = "User".equals(type)
            ? new UserAdapter(session, component.getId()) : new GroupAdapter(session, component.getId());
        adapter.setId("resource-1");
        when(query.getResultList()).thenReturn(duplicateMappings(deactivatedIndex));

        assertThat(client.createApplied(adapter)).isFalse();

        verify(query).getResultList();
        verify(query, never()).getSingleResult();
        verify(em, never()).persist(any());
        assertThat(server.getAllServeEvents()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void duplicateCreateDoesNotVetoCommitUnderAlways(boolean recovery) {
        component.put("user-provision-on-update", Boolean.toString(recovery));
        component.put("rollback-strategy", "always");
        when(query.getResultList()).thenReturn(duplicateMappings(0));
        var transactions = new DefaultKeycloakTransactionManager(session);
        when(session.getTransactionManager()).thenReturn(transactions);
        transactions.begin();
        var persistence = mock(KeycloakTransaction.class);
        transactions.enlist(persistence);

        try (var dispatcher = new ScimDispatcher(session)) {
            dispatcher.runOne(component, destination -> destination.create(UserAdapter::new, user));
        }

        verify(query).getResultList();
        assertThat(transactions.getRollbackOnly()).isFalse();
        transactions.commit();
        verify(persistence).commit();
        assertThat(server.getAllServeEvents()).isEmpty();
    }

    @Test
    void bulkCreateNeverReactivatesTheFirstOfMultipleMappings() {
        var users = mock(UserProvider.class);
        when(session.users()).thenReturn(users);
        when(users.getUserById(session.getContext().getRealm(), user.getId())).thenReturn(user);
        when(query.getResultList()).thenReturn(duplicateMappings(0));
        var op = new BulkUserOp("realm-1", component.getId(), user.getId());

        assertThat(client.bulkCreateUsers(List.of(op))).isEqualTo(new ScimClient.BulkResult(0, 1, 0));

        verify(query).getResultList();
        verify(query, never()).getSingleResult();
        assertThat(server.getAllServeEvents()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 1})
    void ambiguousMappingAppearingDuringProvisioningRemainsVisibleFailure(int deactivatedIndex) {
        when(query.getResultList()).thenReturn(duplicateMappings(deactivatedIndex));
        var failure = catchThrowableOfType(() -> client.replace(UserAdapter::new, user),
            InconsistentScimMappingException.class);
        assertThat(failure).isNotNull();
        assertThat(failure.isTransient()).isFalse();
        verify(query).getSingleResult();
        verify(query).getResultList();
        assertThat(server.getAllServeEvents()).isEmpty();
    }

    @Test
    void localPersistenceFailureDoesNotReportRecoverySuccess() {
        doThrow(new IllegalStateException("store unavailable")).when(em).persist(any());
        assertThatThrownBy(() -> client.replace(UserAdapter::new, user))
            .isInstanceOf(InconsistentScimMappingException.class);
        assertThat(mapping.get()).isNull();
        server.verify(1, postRequestedFor(urlEqualTo("/Users")));
    }
    @ParameterizedTest
    @ValueSource(strings = {"", "{}", "{\"id\":\" \"}"})
    void invalidSuccessfulResponseDoesNotEstablishMapping(String body) {
        server.stubFor(post(urlEqualTo("/Users")).willReturn(aResponse().withStatus(201)
            .withHeader("Content-Type", "application/scim+json").withBody(body)));
        assertThatThrownBy(() -> client.replace(UserAdapter::new, user))
            .isInstanceOf(InvalidResponseFromScimEndpointException.class);
        assertThat(mapping.get()).isNull();
        verify(em, never()).persist(any());
    }

    @Test
    void lostCreateResponseCanBecomeAConflictWithoutInventingAMapping() {
        server.stubFor(post(urlEqualTo("/Users"))
            .inScenario("lost-response").whenScenarioStateIs("Started")
            .willSetStateTo("created")
            .willReturn(aResponse().withFault(com.github.tomakehurst.wiremock.http.Fault.EMPTY_RESPONSE)));
        server.stubFor(post(urlEqualTo("/Users"))
            .inScenario("lost-response").whenScenarioStateIs("created")
            .willReturn(aResponse().withStatus(409)));
        var error = catchThrowableOfType(() -> client.replace(UserAdapter::new, user),
            InvalidResponseFromScimEndpointException.class);
        assertThat(error).isNotNull();
        assertThat(error.httpStatus()).isEqualTo(409);
        assertThat(error.isTransient()).isFalse();
        assertThat(mapping.get()).isNull();
        verify(em, never()).persist(any());
        assertThat(server.findAll(postRequestedFor(urlEqualTo("/Users")))).hasSizeGreaterThanOrEqualTo(2);
    }

    @Test
    void concurrentRecoverySurfacesReceiverConflictAndMapsOnlyTheAcceptedResponse() throws Exception {
        var barrier = new java.util.concurrent.CyclicBarrier(2);
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        when(query.getResultList()).thenAnswer(inv -> {
            if (reads.incrementAndGet() <= 2) {
                barrier.await(5, java.util.concurrent.TimeUnit.SECONDS);
                return List.of(); // both attempts observed absence before either POST
            }
            return mapping.get() == null ? List.of() : List.of(mapping.get());
        });
        server.stubFor(post(urlEqualTo("/Users"))
            .willReturn(aResponse().withTransformers("unique-user")));
        java.util.function.Supplier<Throwable> attempt = () -> {
            var worker = ScimClient.forInteractive(component, session);
            return catchThrowable(() -> worker.replace(UserAdapter::new, user));
        };
        var first = java.util.concurrent.CompletableFuture.supplyAsync(attempt);
        var second = java.util.concurrent.CompletableFuture.supplyAsync(attempt);
        var outcomes = java.util.Arrays.asList(first.get(10, java.util.concurrent.TimeUnit.SECONDS),
            second.get(10, java.util.concurrent.TimeUnit.SECONDS));
        assertThat(outcomes.stream().filter(java.util.Objects::isNull).count()).isEqualTo(1);
        var failure = outcomes.stream().filter(java.util.Objects::nonNull).findFirst().orElseThrow();
        assertThat(failure).isInstanceOf(InvalidResponseFromScimEndpointException.class);
        assertThat(((InvalidResponseFromScimEndpointException) failure).httpStatus()).isEqualTo(409);
        verify(em, times(1)).persist(any(ScimResource.class));
        assertThat(mapping.get().getExternalId()).isEqualTo("remote-1");
    }

}
