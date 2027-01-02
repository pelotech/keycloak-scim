package sh.libre.scim.core;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.NoResultException;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import de.captaingoldfish.scim.sdk.common.request.PatchOpRequest;
import de.captaingoldfish.scim.sdk.common.resources.Group;
import de.captaingoldfish.scim.sdk.common.resources.ResourceNode;
import de.captaingoldfish.scim.sdk.common.resources.User;
import de.captaingoldfish.scim.sdk.common.response.ListResponse;

import org.jboss.logging.Logger;
import org.keycloak.component.ComponentModel;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.GroupModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RoleMapperModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.utils.KeycloakModelUtils;
import org.keycloak.storage.user.SynchronizationResult;

import io.github.resilience4j.core.IntervalFunction;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;

import sh.libre.scim.config.NodeSettings;
import sh.libre.scim.config.ScimSettings;
import sh.libre.scim.core.exceptions.InconsistentScimMappingException;
import sh.libre.scim.core.exceptions.InvalidResponseFromScimEndpointException;
import sh.libre.scim.core.exceptions.ScimPropagationException;
import sh.libre.scim.core.exceptions.TransientScimMappingException;
import sh.libre.scim.jpa.ScimProvisionLock;
import sh.libre.scim.jpa.ScimResource;
import sh.libre.scim.wire.KeycloakWireTransport;
import sh.libre.scim.wire.ScimWire;
import sh.libre.scim.wire.WireIOException;
import sh.libre.scim.outbox.OutboxWork;
import sh.libre.scim.wire.WireRequest;
import sh.libre.scim.wire.WireResult;
import sh.libre.scim.wire.WireTransport;

public class ScimClient {
    static final ScimTracingBridge TRACING = ScimTracingBridge.create();

    // The background callers use these: the LDAP mapper's workers, the bulk
    // lane and the reconciler. No person waits for them, and they have no
    // page to fit inside. "Send now" and the connection test use
    // forInteractive instead.
    private static final int DEFAULT_REQUEST_TIMEOUT_SECONDS = 30;
    private static final int DEFAULT_CONNECT_TIMEOUT_SECONDS = 30;
    private static final int DEFAULT_SOCKET_TIMEOUT_SECONDS = 30;

    // Lease wait: time to get a free request slot and pooled connection. This never
    // touches the network, so 1 second is ample.
    private static final int SYNC_PAGE_REQUEST_TIMEOUT_SECONDS = 1;
    // TCP connect. A same-region connect takes under 50ms, so 3 seconds
    // leaves wide margin.
    private static final int SYNC_PAGE_CONNECT_TIMEOUT_SECONDS = 3;
    // Read: must hold one real SCIM write. A normal push takes well under
    // a second, so 10 seconds leaves a wide margin.
    private static final int SYNC_PAGE_SOCKET_TIMEOUT_SECONDS = 10;

    // Static so the static helpers below can log too.
    protected static final Logger LOGGER = Logger.getLogger(ScimClient.class);
    final protected RetryRegistry registry;
    /** The user replaces that wait for one /Bulk request; null when users-bulk-replace is off. */
    List<ScimBulkOps.PendingReplace> userReplaces;
    int userReplaceBatchSize;
    final protected KeycloakSession session;
    final protected ComponentModel model;
    final protected String scimApplicationBaseUrl;
    final protected ScimAuthHeaders auth;

    // package-private for tests
    final WireTransport.Timeouts timeouts;
    // Built on first use, so a test with a mock session needs no HTTP client.
    // Package-private so a test can set a fake.
    WireTransport transport;

    public ScimClient(ComponentModel model, KeycloakSession session) {
        this(model, session, new ScimAuthHeaders(model, session), ScimRetryPolicy.defaultRetryConfig(),
            DEFAULT_REQUEST_TIMEOUT_SECONDS, DEFAULT_CONNECT_TIMEOUT_SECONDS, DEFAULT_SOCKET_TIMEOUT_SECONDS);
    }

    /**
     * A client for one outbox send: three tries, as a sync page. The outbox
     * tries a failed send again on a later pass, with its own backoff, so a
     * long wait here would only hold a worker thread.
     */
    static ScimClient forOutbox(ComponentModel model, KeycloakSession session) {
        return new ScimClient(model, session, new ScimAuthHeaders(model, session), ScimRetryPolicy.syncRetryConfig(),
            DEFAULT_REQUEST_TIMEOUT_SECONDS, DEFAULT_CONNECT_TIMEOUT_SECONDS, DEFAULT_SOCKET_TIMEOUT_SECONDS);
    }

    // package-private for tests: the default retry policy with 1 ms waits, so
    // a test of a failure that exhausts the retries does not wait ~37 s.
    static ScimClient withoutBackoff(ComponentModel model, KeycloakSession session) {
        return new ScimClient(model, session, new ScimAuthHeaders(model, session),
            ScimRetryPolicy.retryConfig(10, IntervalFunction.of(1), Duration.ofMillis(1)),
            DEFAULT_REQUEST_TIMEOUT_SECONDS, DEFAULT_CONNECT_TIMEOUT_SECONDS, DEFAULT_SOCKET_TIMEOUT_SECONDS);
    }

    // package-private for tests: inject an explicit token source.
    ScimClient(ComponentModel model, KeycloakSession session, OAuthClientCredentialsTokenSource tokenSource) {
        this(model, session, new ScimAuthHeaders(model, tokenSource), ScimRetryPolicy.defaultRetryConfig(),
            DEFAULT_REQUEST_TIMEOUT_SECONDS, DEFAULT_CONNECT_TIMEOUT_SECONDS, DEFAULT_SOCKET_TIMEOUT_SECONDS);
    }

    private ScimClient(ComponentModel model, KeycloakSession session, ScimAuthHeaders auth,
                       RetryConfig retryConfig, int requestTimeoutSeconds, int connectTimeoutSeconds,
                       int socketTimeoutSeconds) {
        this.model = model;
        this.session = session;
        this.scimApplicationBaseUrl = ScimSettings.of(model).endpoint();
        this.auth = auth;
        this.timeouts = new WireTransport.Timeouts(
            connectTimeoutSeconds * 1000, socketTimeoutSeconds * 1000, requestTimeoutSeconds * 1000);
        registry = RetryRegistry.of(retryConfig);
    }

    /**
     * A client for one page of a sync run. It uses {@link ScimRetryPolicy#syncRetryConfig()}:
     * three attempts, each with a 1-second pool-lease wait, a 3-second connect,
     * and a 10-second read.
     *
     * <p>Three components (1 + 3 + 10 = 14 seconds) times three attempts is 42
     * seconds. Two backoff waits (500ms + 750ms) add 1.25 seconds. The total is
     * about 43.25 seconds. A later change adds a 45-second sync-page budget.
     * This value is meant to fit inside it.
     *
     * <p>This is the normal worst case, not a guarantee. Several things can
     * push one page past it:
     * <ul>
     * <li>The read timeout applies per read. A server that sends one byte
     * every 9 seconds holds an attempt open.</li>
     * <li>The TLS handshake and the DNS lookup are not covered by any of the
     * three timeouts.</li>
     * <li>The connect timeout applies per resolved address. A dual-stack
     * endpoint can pay it twice.</li>
     * <li>A 401 or 403 re-mints the token. It then runs the whole retry loop
     * again. That doubles the figure.</li>
     * <li>The token minter uses its own HTTP client with no timeouts. A
     * {@code CLIENT_CREDENTIALS} deployment is not bounded by this change.
     * That gap is tracked separately.</li>
     * <li>A failed {@code replace} can fall back to a PATCH and then to a
     * create. Both sit outside the retry loop and add about 14 seconds
     * each.</li>
     * </ul>
     */
    static ScimClient forSyncPage(ComponentModel model, KeycloakSession session) {
        return new ScimClient(model, session, new ScimAuthHeaders(model, session), ScimRetryPolicy.syncRetryConfig(),
            SYNC_PAGE_REQUEST_TIMEOUT_SECONDS, SYNC_PAGE_CONNECT_TIMEOUT_SECONDS,
            SYNC_PAGE_SOCKET_TIMEOUT_SECONDS);
    }

    /**
     * A client for a call made inside a person's request: "Send now" or the
     * connection test. The person waits for the call, so it gets the sync page's small
     * budget: three attempts, two backoff waits (500ms + 750ms), a 1-second
     * pool-lease wait, a 3-second connect and a 10-second read.
     *
     * <p>Against a server that answers 5xx, the call gives up after about 1.3
     * seconds. Against a server that does not answer, the normal worst case is
     * about 43 seconds; see {@link #forSyncPage} for what can push it further.
     * The 10 attempts and 30-second timeouts of the default client would make
     * the person wait about 37 seconds, or several minutes.
     *
     * <p>A server slower than 10 seconds per write fails the call.
     */
    static ScimClient forInteractive(ComponentModel model, KeycloakSession session) {
        return new ScimClient(model, session, new ScimAuthHeaders(model, session), ScimRetryPolicy.syncRetryConfig(),
            SYNC_PAGE_REQUEST_TIMEOUT_SECONDS, SYNC_PAGE_CONNECT_TIMEOUT_SECONDS,
            SYNC_PAGE_SOCKET_TIMEOUT_SECONDS);
    }

    /**
     * A client for the parts of a sync that run as one unit: the import and the
     * group refresh. It shares the sync page's three-attempt budget, so one
     * failing resource cannot hold the transaction for minutes.
     *
     * <p>It keeps the default HTTP timeouts. The page timeouts are sized for a
     * single user push. An import first reads the endpoint's whole resource
     * list, and that one response can take far longer than a push.
     */
    static ScimClient forBatchSync(ComponentModel model, KeycloakSession session) {
        return new ScimClient(model, session, new ScimAuthHeaders(model, session), ScimRetryPolicy.syncRetryConfig(),
            DEFAULT_REQUEST_TIMEOUT_SECONDS, DEFAULT_CONNECT_TIMEOUT_SECONDS,
            DEFAULT_SOCKET_TIMEOUT_SECONDS);
    }

    /** The SCIM provider component id — stable across syncs/restarts. */
    public String getComponentId() {
        return model.getId();
    }

    /**
     * Whether this component sends single-member delta PATCHes for group
     * membership ({@code groups-update-method=patch}, the default). When put,
     * membership changes go through a full-group {@code replace} (PUT the whole
     * member list), which enumerates a federated group's members and re-imports
     * them — an unbounded re-import loop. The federated-import membership path
     * therefore only runs when this is true (see ScimLdapStorageMapper).
     */
    public boolean isGroupMembershipDeltaEnabled() {
        return usesPatch("Group");
    }

    /**
     * Whether a change of this resource type goes out as PATCH: the component
     * setting says patch, and the server's /ServiceProviderConfig does not say
     * {@code patch.supported: false}. The document wins, so a server without
     * PATCH gets PUT. The document is read only when the setting says patch.
     */
    boolean usesPatch(String type) {
        return configuredPatch(model, type) && serverCapabilities().allowsPatch();
    }

    /**
     * Whether the component setting asks for PATCH. Groups use PATCH by
     * default ({@code groups-update-method=patch}); users use PUT by default
     * ({@code users-update-method=put}).
     */
    static boolean configuredPatch(ComponentModel model, String type) {
        if ("Group".equals(type)) {
            return ScimSettings.of(model).groupsUpdateMethod() == ScimSettings.UpdateMethod.PATCH;
        }
        if ("User".equals(type)) {
            return ScimSettings.of(model).usersUpdateMethod() == ScimSettings.UpdateMethod.PATCH;
        }
        return false;
    }

    /**
     * Whether a failed replace re-creates the resource. Only a 404 means the
     * remote resource is gone. A 400 means the server rejected the body, so a
     * create would not fix it.
     */
    static boolean recreatesAfterFailedReplace(int status) {
        return status == 404;
    }

    /** The PATCH that deactivates a user. RFC 7643 defines active as a boolean. */
    static PatchOpRequest deactivatePatch() {
        return new PatchOpRequest(List.of(
            ScimPatchOps.replace("active", JsonNodeFactory.instance.booleanNode(false))));
    }

    /**
     * Classifies an exception that escaped a CRUD retry supplier once the retry
     * budget was exhausted. An already-classified {@link ScimPropagationException}
     * (e.g. the non-2xx {@link InvalidResponseFromScimEndpointException}) passes
     * through; anything else is a transport failure (a {@link WireIOException})
     * and becomes a transient endpoint error. Package-private static as a test seam.
     */
    static ScimPropagationException classifyCrudFailure(String op, RuntimeException e) {
        if (e instanceof ScimPropagationException classified) {
            return classified;
        }
        return InvalidResponseFromScimEndpointException.transport(op, e);
    }

    WireTransport transport() {
        if (transport == null) {
            transport = new KeycloakWireTransport(session, scimApplicationBaseUrl, auth.headers());
        }
        return transport;
    }

    /** Sends one request, with no retry and no token refresh. */
    <T extends ResourceNode> WireResult<T> send(WireRequest request, Class<T> type) {
        return ScimWire.parse(request, transport().send(request, timeouts), type);
    }

    /**
     * Sends a request with {@code retry}, inside the token refresh. The
     * request is built again for each attempt, so a fault while it is built
     * is handled the same way as a fault while it is sent.
     */
    <T extends ResourceNode> WireResult<T> sendRetried(
            String resource, String operation, Retry retry, Supplier<WireRequest> request, Class<T> type) {
        return timed(resource, operation, () -> retry.executeSupplier(() -> send(request.get(), type)));
    }

    /**
     * Runs {@code send} inside the token refresh, and records one timer
     * sample for it. A metrics fault never stops the send.
     */
    <R extends WireResult<?>> R timed(String resource, String operation, Supplier<R> send) {
        long start = System.nanoTime();
        String outcome = "transport_error";
        try {
            R result = auth.sendWithAuthRefresh(send, WireResult::status);
            outcome = ScimMetrics.outcome(result.status());
            return result;
        } finally {
            try {
                var realm = session.getContext().getRealm();
                ScimMetrics.recordRequest(realm == null ? "" : realm.getName(), model.getId(),
                    resource, operation, outcome, System.nanoTime() - start);
            } catch (RuntimeException e) {
                LOGGER.debug("Cannot record the SCIM request metric", e);
            }
        }
    }

    /**
     * True when deprovisioning should set active:false instead of DELETE.
     * Only Users can deactivate (RFC 7643 Groups have no {@code active}
     * attribute); the default mode is {@code deactivate}. Package-private for tests.
     */
    static boolean shouldDeactivate(ComponentModel model, String adapterType) {
        return "deactivate".equals(ScimSettings.of(model).usersRemoval()) && "User".equals(adapterType);
    }

    protected String genScimUrl(String scimEndpoint, String resourcePath) {
        return "%s/%s/%s".formatted(scimApplicationBaseUrl,
                scimEndpoint,
                resourcePath);
    }

    protected EntityManager getEM() {
        return session.getProvider(JpaConnectionProvider.class).getEntityManager();
    }

    protected String getRealmId() {
        return session.getContext().getRealm().getId();
    }

    protected <M extends RoleMapperModel, S extends ResourceNode, A extends Adapter<M, S>> A getAdapter(
            AdapterFactory<M, S, A> factory) {
        return factory.create(session, this.model.getId());
    }

    public <M extends RoleMapperModel, S extends ResourceNode, A extends Adapter<M, S>> void create(
            AdapterFactory<M, S, A> factory, M kcModel) {
        var adapter = getAdapter(factory);
        adapter.apply(kcModel);
        if (adapter.skip) {
            return;
        }
        createApplied(adapter);
    }

    /**
     * Fails when the caller asks to push a resource the operator excluded.
     *
     * <p>A push cannot be undone at the endpoint, so a caller that forgets the
     * flag leaks data. It must fail before the request, not after it.
     *
     * @throws IllegalStateException if the adapter is flagged to skip
     */
    private static void requireNotSkipped(Adapter<?, ?> adapter, String op) {
        if (Boolean.TRUE.equals(adapter.skip)) {
            throw new IllegalStateException(
                op + " of " + adapter.getId() + ": this resource is excluded and must not be pushed");
        }
    }

    /**
     * Creates the resource that {@code adapter} already holds.
     *
     * <p>The caller must have applied the local model to the adapter. Applying
     * a model is expensive, so the sync path applies once and calls this
     * method.
     *
     * @return true when this call pushed the resource to the endpoint, false
     *     when it found nothing to push
     * @throws IllegalStateException if the adapter is flagged to skip
     * @throws ScimPropagationException if the push failed
     */
    // package-private: the sync path applies the model itself
    <S extends ResourceNode> boolean createApplied(Adapter<?, S> adapter) {
        var existing = findMappingsForCreate(adapter);
        if (skipAmbiguousCreate(adapter, existing)) return false;
        return provisionResolved(adapter, existing.isEmpty() ? null : existing.getFirst()).stateSent();
    }

    List<ScimResource> findMappingsForCreate(Adapter<?, ?> adapter) {
        requireNotSkipped(adapter, "create");
        return adapter.query("findById", adapter.getId()).getResultList();
    }

    boolean skipAmbiguousCreate(Adapter<?, ?> adapter, List<ScimResource> existing) {
        if (existing.size() <= 1) return false;
        LOGGER.warnf("Skipping SCIM create for %s %s on component %s: found %d mappings",
            adapter.getType(), adapter.getId(), model.getId(), existing.size());
        return true;
    }

    /** A provisioning attempt either sent the state or found a mapping to update. */
    private record ProvisioningOutcome(boolean stateSent, ScimResource mapping) {
        ProvisioningOutcome {
            if (!stateSent) {
                Objects.requireNonNull(mapping, "an unsent state requires a mapping to update");
            }
        }
    }

    /** The caller has ruled out duplicates. A null mapping means no row was found. */
    private <S extends ResourceNode> ProvisioningOutcome provisionResolved(
            Adapter<?, S> adapter, ScimResource mapping) {
        if (mapping != null) {
            // A live mapping needs no create. A tombstone preserves the existing
            // create behavior: push the local active state to the same remote id.
            if (mapping.getDeactivatedAt() != null) {
                LOGGER.infof("Create for deactivated mapping %s: reactivating via replace", adapter.getId());
                boolean pushed = replaceApplied(adapter);
                if (pushed) {
                    clearBodyHash(adapter);
                }
                return new ProvisioningOutcome(pushed, mapping);
            }
            return new ProvisioningOutcome(false, mapping);
        }
        handleCreateResponse(adapter, postResource(adapter));
        sendRemainingMembers(adapter);
        return new ProvisioningOutcome(true, null);
    }

    // POSTs the resource to the SCIM target and returns the raw response. Shared
    // by create() (which then persists the mapping in the caller's transaction)
    // and provisionGroupForMembership() (which persists in a nested transaction
    // under a lock). Does NOT touch the mapping table — persistence is the
    // caller's concern.
    <S extends ResourceNode> WireResult<S> postResource(Adapter<?, S> adapter) {
        // Fixed retry name (was "create-" + adapter.getId()). With ScimClient
        // instances now cached across many calls in ScimDispatcher, per-id
        // names would let the RetryRegistry accumulate Retry instances
        // unboundedly. Operation-name granularity is the right scope —
        // resilience4j's per-Retry state isn't per-resource anyway.
        var retry = registry.retry("create");

        try (var span = TRACING.startSpan("scim.create", adapter.getType(), scimApplicationBaseUrl)) {
            WireResult<S> response;
            try {
                response = sendRetried(adapter.getType(), "create", retry,
                    () -> ScimWire.create(adapter.getSCIMEndpoint(), createBody(adapter)),
                    adapter.getResourceClass());
            } catch (RuntimeException e) {
                span.recordError(e);
                throw classifyCrudFailure("create " + adapter.getId(), e);
            }
            span.setHttpStatus(response.status());
            return response;
        }
    }

    /**
     * The body of a create. With {@code groups-update-method=patch}, a group
     * create holds at most one batch of members ({@code groups-patch-batch-size}),
     * so a large group does not go out in one request.
     */
    private de.captaingoldfish.scim.sdk.common.resources.base.ScimObjectNode createBody(Adapter<?, ?> adapter) {
        if (adapter instanceof GroupAdapter group && usesPatch("Group")) {
            return group.toCreate(ScimSettings.of(model).groupsPatchBatchSize());
        }
        return adapter.toSCIM(false);
    }

    /**
     * After a group create: adds the members that {@link #createBody} left
     * out, in PATCHes of at most {@code groups-patch-batch-size}. The mapping
     * is saved before this runs. A failed PATCH throws, and the next sync
     * sends the group with all its members.
     */
    void sendRemainingMembers(Adapter<?, ?> adapter) {
        if (!(adapter instanceof GroupAdapter group) || !usesPatch("Group")) {
            return;
        }
        var retry = registry.retry("replace");
        var mapping = ScimSettings.of(model).ifMatch() ? adapter.getMapping() : null;
        for (var patch : group.remainingMemberPatches(ScimSettings.of(model).groupsPatchBatchSize())) {
            WireResult<Group> response;
            try {
                response = sendMemberPatch(group, mapping, "group_member_batch", retry, patch);
            } catch (RuntimeException e) {
                throw classifyCrudFailure("create " + adapter.getId() + " (more members)", e);
            }
            if (!response.isOk()) {
                throw new InvalidResponseFromScimEndpointException(response.status(),
                    "create " + adapter.getId() + " (more members): " + response.detail(), response.retryAfter());
            }
        }
    }

    // Provision the group for membership propagation WITHOUT enumerating its
    // members. The member-enumerating create()/apply(GroupModel) re-imports
    // every member on a federated group and triggers an unbounded re-import
    // loop; this path sets id + displayName + scim-skip only.
    // Package-private (not private) so EnsureGroupMembershipTest can spy-verify it.
    void provisionGroupForMembership(
            AdapterFactory<GroupModel, Group, GroupAdapter> factory, GroupModel group) {
        var adapter = getAdapter(factory);
        adapter.applyForProvisioning(group);
        // (No APPLY_MODEL_NANOS metric here — applyForProvisioning is a couple of
        // setters, unlike the member-enumerating apply() that create() times.)
        if (adapter.skip) {
            return;
        }

        // Lock-free fast path: the group is already provisioned (a committed
        // mapping exists). The steady state and every already-mapped group take
        // this branch and never touch the lock.
        if (adapter.query("findById", adapter.getId()).getResultList().size() != 0) {
            return;
        }

        // Atomic first-time provisioning, cluster-safe. Several federated-member
        // import workers can reach here for the SAME group concurrently (each in
        // its own transaction); without coordination they all POST /Groups and all
        // persist a mapping — a duplicate that collides in SCIM_RESOURCE (rolling a
        // worker back) or, on a non-deduping server, creates two groups. Serialize
        // on a pessimistic DB lock (SELECT ... FOR UPDATE on the single seeded
        // SCIM_PROVISION_LOCK row), taken on THIS worker's EntityManager and held
        // until its transaction commits: the lock works across cluster nodes, and
        // because it releases only at commit, the next worker to acquire it sees
        // the winner's committed mapping (re-check below) and skips its POST —
        // exactly one POST, one mapping.
        entityManager().find(ScimProvisionLock.class, ScimProvisionLock.GROUPS,
                LockModeType.PESSIMISTIC_WRITE);
        if (adapter.query("findById", adapter.getId()).getResultList().size() != 0) {
            return; // a concurrent worker provisioned + committed while we waited
        }
        WireResult<Group> response = postResource(adapter);
        if (!response.isOk()) {
            String serverId = response.status() == 409 ? findAdoptable(adapter) : null;
            if (serverId != null) {
                // No replace: this adapter has no members, and reading them can re-import LDAP users.
                adoptMapping(adapter, serverId);
                return;
            }
            LOGGER.warnf("Failed to provision group %s: HTTP %d %s",
                    adapter.getId(), response.status(), response.detail());
            return;
        }
        adapter.apply(response.resource()); // captures the server-assigned external id
        adapter.saveMapping(); // in this worker's own transaction; commits with it, releasing the lock
    }

    private EntityManager entityManager() {
        return session.getProvider(JpaConnectionProvider.class).getEntityManager();
    }

    /**
     * After a create stores a live mapping, drop any tombstone rows
     * (DEACTIVATED_AT set) with the same external id: the returning user's old
     * mapping under a former KC id. If those stuck around and the component
     * were later flipped back to users-removal=delete, the reconciler could
     * DELETE a remote id that a live mapping still points to, so this runs on
     * every create-path save no matter the current mode. Tombstones whose
     * external id never comes back are kept.
     */
    void purgeDeactivatedTombstones(Adapter<?, ?> adapter) {
        if (adapter.getExternalId() == null) {
            return;
        }
        int purged = getEM().createNamedQuery("deleteDeactivatedByExternalId")
            .setParameter("realmId", getRealmId())
            .setParameter("componentId", model.getId())
            .setParameter("type", adapter.getType())
            .setParameter("id", adapter.getExternalId())
            .executeUpdate();
        if (purged > 0) {
            LOGGER.infof("Purged %d deactivated mapping(s) for resurrected %s %s",
                purged, adapter.getType(), adapter.getExternalId());
        }
    }

    /**
     * Persists the SCIM mapping from a create response, but only when the POST
     * succeeded and supplied a nonblank remote id. Only that id is captured:
     * optional response fields must not overwrite the prepared local model or
     * prevent a valid mapping from being saved. Rejected or malformed responses
     * throw instead, leaving the resource unmapped for a later attempt.
     * Also purges any DEACTIVATED_AT tombstone with this resource's external
     * id; see {@link #purgeDeactivatedTombstones}.
     *
     * <p>A user or group create that got 409 can adopt the existing server
     * resource instead; see {@link #adoptOnConflict}.
     *
     * @return true if the mapping was applied and saved.
     * @throws InvalidResponseFromScimEndpointException if the POST was rejected
     *     or its successful response has no usable id.
     */
    // package-private for tests
    <S extends ResourceNode> boolean handleCreateResponse(Adapter<?, S> adapter, WireResult<S> response) {
        if (!response.isOk()) {
            if (response.status() == 409 && adoptOnConflict(adapter)) {
                return true;
            }
            throw new InvalidResponseFromScimEndpointException(
                response.status(),
                "create " + adapter.getId() + ": " + response.detail(), response.retryAfter());
        }

        var created = response.resource();
        var remoteId = created == null ? null : created.getId().orElse(null);
        if (remoteId == null || remoteId.isBlank()) {
            throw new InvalidResponseFromScimEndpointException(
                response.status(), "create " + adapter.getId() + ": the response has no id");
        }

        // The local model already supplied the body. Only the server-assigned
        // id is needed; optional response fields must not prevent mapping it.
        adapter.setExternalId(remoteId);
        adapter.saveMapping();
        storeVersion(adapter.getMapping(), created);
        purgeDeactivatedTombstones(adapter);
        warnOnActiveDisagreement(adapter, created);
        return true;
    }

    /**
     * Links a user or group whose create got 409 to the server resource that
     * already exists (see {@link #findAdoptable}). Saves the mapping and sends
     * a replace, so the server resource matches Keycloak. A group replace
     * sends the full member list, as a sync does. The body hash stays empty,
     * as after a create.
     *
     * @return true when the mapping is saved and the replace sent; false after
     *     a WARN that names the reason
     * @throws ScimPropagationException if a lookup has a transport failure or
     *     the replace fails. The mapping is saved in the caller's transaction.
     */
    boolean adoptOnConflict(Adapter<?, ?> adapter) {
        String serverId = findAdoptable(adapter);
        if (serverId == null) {
            return false;
        }
        adoptMapping(adapter, serverId);
        if (adapter instanceof GroupAdapter group) {
            group.patchMembers = true;
        }
        replaceApplied(adapter, adapter.toMapping());
        return true;
    }

    private void adoptMapping(Adapter<?, ?> adapter, String serverId) {
        adapter.setExternalId(serverId);
        adapter.saveMapping();
        LOGGER.infof("SCIM create of %s %s got 409; adopted the server resource %s",
            adapter.getType(), adapter.getId(), serverId);
    }

    /**
     * Finds the server resource that a create got 409 for. Looks it up by
     * externalId, which the plugin sets to the Keycloak id, and then by
     * userName or displayName when the setting allows it. Accepts only one
     * match that no other resource of this component owns. At most two
     * lookups, each with the create retries; no loop.
     *
     * @return the server id to adopt; null after a WARN that names the reason
     * @throws ScimPropagationException if a lookup has a transport failure
     */
    private String findAdoptable(Adapter<?, ?> adapter) {
        var settings = ScimSettings.of(model);
        String secondAttribute = null;
        String secondValue = null;
        if (adapter instanceof UserAdapter user) {
            var mode = settings.usersAdoptOnConflict();
            if (mode == ScimSettings.AdoptOnConflict.OFF) {
                return null;
            }
            if (mode == ScimSettings.AdoptOnConflict.EXTERNAL_ID_OR_USERNAME) {
                secondAttribute = "userName";
                secondValue = user.toSCIM(false).getUserName().orElse(null);
            }
        } else if (adapter instanceof GroupAdapter group) {
            var mode = settings.groupsAdoptOnConflict();
            if (mode == ScimSettings.GroupAdoptOnConflict.OFF) {
                return null;
            }
            if (mode == ScimSettings.GroupAdoptOnConflict.EXTERNAL_ID_OR_DISPLAY_NAME) {
                secondAttribute = "displayName";
                secondValue = group.getDisplayName();
            }
        } else {
            return null;
        }
        List<? extends ResourceNode> found = findResources(adapter, "externalId", adapter.getId());
        // A server that rejects the externalId filter can still accept the second filter.
        if ((found == null || found.isEmpty()) && secondAttribute != null) {
            found = findResources(adapter, secondAttribute, secondValue);
        }
        if (found == null) {
            return notAdopted(adapter, "the lookup failed");
        }
        if (found.size() != 1) {
            return notAdopted(adapter, found.isEmpty() ? "no server resource matches" : "more than one server resource matches");
        }
        var serverResource = found.getFirst();
        String serverId = serverResource.getId().orElse(null);
        if (serverId == null || serverId.isBlank()) {
            return notAdopted(adapter, "the server resource has no id");
        }
        String owner = serverResource.getExternalId().orElse("");
        if (!owner.isEmpty() && !owner.equals(adapter.getId())) {
            return notAdopted(adapter, "the server resource " + serverId + " has the externalId of another " + adapter.getType());
        }
        if (!adapter.query("findByExternalId", serverId).getResultList().isEmpty()) {
            return notAdopted(adapter, "another " + adapter.getType() + " of this component maps to the server resource " + serverId);
        }
        return serverId;
    }

    private String notAdopted(Adapter<?, ?> adapter, String reason) {
        LOGGER.warnf("SCIM create of %s %s got 409 on component %s; not adopting: %s",
            adapter.getType(), adapter.getId(), model.getId(), reason);
        return null;
    }

    /**
     * Finds the server resources whose {@code attribute} equals {@code value}.
     * Asks for at most two: enough to see that a match is not unique. A server
     * that ignores the filter can list a resource that does not match, so one
     * listed resource must have the value. Only externalId compares with case;
     * RFC 7643 sets caseExact false for userName and a group's displayName.
     *
     * @return the listed resources; empty when none matches; null when the
     *     server rejects the lookup
     */
    private <S extends ResourceNode> List<S> findResources(Adapter<?, S> adapter, String attribute, String value) {
        if (value == null || value.isEmpty()) {
            return List.of();
        }
        var capabilities = serverCapabilities();
        if (!capabilities.allowsFilter()) {
            LOGGER.debugf("SCIM lookup of %s %s by %s skipped: the server says filter.supported=false",
                adapter.getType(), adapter.getId(), attribute);
            return null;
        }
        // With filter.maxResults=1, one listed resource cannot show that the match is not unique.
        var request = ScimWire.find(adapter.getSCIMEndpoint(), attribute, value, capabilities.findCount(2));
        var retry = registry.retry("create");
        WireResult<ListResponse<S>> response;
        try {
            response = timed(adapter.getType(), "find", () -> retry.executeSupplier(
                () -> ScimWire.parseList(request, transport().send(request, timeouts), adapter.getResourceClass())));
        } catch (RuntimeException e) {
            throw classifyCrudFailure("find " + adapter.getId(), e);
        }
        if (!response.isOk() || response.resource() == null) {
            LOGGER.warnf("SCIM lookup of %s %s by %s failed: HTTP %d %s",
                adapter.getType(), adapter.getId(), attribute, response.status(), response.detail());
            return null;
        }
        var listed = response.resource().getListedResources();
        if (listed.size() == 1 && response.resource().getTotalResults() > 1) {
            // A server with filter.maxResults=1 lists one of several matches.
            LOGGER.warnf("SCIM lookup of %s %s by %s: the server has %d matches and lists one",
                adapter.getType(), adapter.getId(), attribute, response.resource().getTotalResults());
            return List.of(listed.getFirst(), listed.getFirst());
        }
        if (listed.size() == 1) {
            var node = listed.getFirst().get(attribute);
            String actual = node == null ? null : node.textValue();
            boolean matches = "externalId".equals(attribute) ? value.equals(actual) : value.equalsIgnoreCase(actual);
            if (!matches) {
                return List.of();
            }
        }
        return listed;
    }

    /**
     * Whether a create response contradicts the active state we pushed. A server
     * holding its own suspension state can accept a user as active and still
     * return {@code active: false}. An absent field counts as agreement, since
     * not every endpoint echoes it. Package-private static as a test seam.
     */
    static boolean activeStateDisagrees(Boolean pushed, User returned) {
        if (pushed == null) {
            return false;
        }
        return returned.isActive().map(a -> !a.equals(pushed)).orElse(false);
    }

    /**
     * Logs when the endpoint disagrees with the active state we pushed. We keep
     * our own value and store no active state locally, so without this the
     * difference is invisible: Keycloak shows an enabled user that the remote
     * treats as suspended.
     */
    private void warnOnActiveDisagreement(Adapter<?, ?> adapter, ResourceNode created) {
        if (!(created instanceof User createdUser) || !(adapter instanceof UserAdapter userAdapter)) {
            return;
        }
        if (activeStateDisagrees(userAdapter.getActive(), createdUser)) {
            LOGGER.warnf("SCIM user %s was created with active=%s but the endpoint returned active=%s; "
                + "the remote is holding its own suspension state",
                adapter.getId(), userAdapter.getActive(), createdUser.isActive().orElse(null));
        }
    }

    public <M extends RoleMapperModel, S extends ResourceNode, A extends Adapter<M, S>> void replace(
            AdapterFactory<M, S, A> factory, M kcModel) {
        var adapter = getAdapter(factory);
        // The model is applied inside the span, so a fault there is traced and
        // handled the way it always has been.
        if (replaceBody(adapter, () -> adapter.apply(kcModel))) {
            clearBodyHash(adapter);
        }
    }

    /** LDAP re-imports and group removals must not provision users with missing mappings. */
    public void replaceWithoutRecovery(UserModel user) {
        var adapter = getAdapter(UserAdapter::new);
        if (replaceBody(adapter, () -> adapter.apply(user), null, false)) {
            clearBodyHash(adapter);
        }
    }

    /**
     * Replaces a user only when its SCIM body differs from the last body sent.
     * A brokered login, a role change, and a workflow step call this, so most
     * calls send nothing.
     * Creates nothing: a user without a mapping, a deactivated mapping, or an
     * excluded user is skipped. After a send, stores the new body hash.
     *
     * @throws ScimPropagationException if the push failed
     */
    public void replaceIfChanged(UserModel user) {
        var adapter = getAdapter(UserAdapter::new);
        // Read the mapping before the apply. The apply reads all roles and
        // groups, and most users in a bulk create have no mapping yet.
        adapter.setId(user.getId());
        var mapping = adapter.getMapping();
        if (mapping == null || mapping.getDeactivatedAt() != null) {
            LOGGER.debugf("User %s: no active mapping, nothing to update", user.getId());
            return;
        }
        adapter.apply(user);
        if (Boolean.TRUE.equals(adapter.skip)) {
            return;
        }
        String hash = bodyHashOf(adapter);
        if (hash.equals(mapping.getBodyHash())) {
            LOGGER.debugf("User %s: SCIM body unchanged", adapter.getId());
            return;
        }
        String externalIdBefore = mapping.getExternalId();
        String hashBefore = mapping.getBodyHash();
        if (replaceApplied(adapter, mapping)
                && Objects.equals(externalIdBefore, adapter.getExternalId())) {
            writeBodyHash(mapping, externalIdBefore, hashBefore, hash);
        }
    }

    /**
     * Clears a body hash after an event sent the resource. The event's body
     * may differ from the one the hash describes. The hash becomes a fresh
     * value that never equals a real hash, so the next role refresh or
     * changed sync sends the resource. The value is not null, because a
     * refresh that read null could then write over the clear. The write goes
     * to the managed row, so a later flush in this transaction cannot restore
     * the old value. Runs in the caller's transaction.
     */
    // package-private so a test can stub it
    void clearBodyHash(Adapter<?, ?> adapter) {
        for (var row : adapter.query("findById", adapter.getId()).getResultList()) {
            row.setBodyHash(ScimBodyHash.cleared());
        }
    }

    /**
     * Replaces the resource that {@code adapter} already holds.
     *
     * <p>The caller must have applied the local model to the adapter. Applying
     * a model is expensive, so the sync path applies once and calls this
     * method.
     *
     * @return true when this call pushed the resource to the endpoint, false
     *     when it pushed nothing and logged the reason
     * @throws IllegalStateException if the adapter is flagged to skip
     * @throws ScimPropagationException if the push failed
     */
    // package-private: the sync path applies the model itself
    <S extends ResourceNode> boolean replaceApplied(Adapter<?, S> adapter) {
        return replaceApplied(adapter, null);
    }

    /**
     * Replaces the resource that {@code adapter} already holds, with the
     * mapping row the caller already read.
     *
     * <p>A read of that row takes page capacity on the sync path, so a caller
     * that holds it passes it here.
     *
     * @param knownMapping the mapping row for this resource, or null to read
     *     it here
     * @return true when this call pushed the resource to the endpoint, false
     *     when it pushed nothing and logged the reason
     * @throws IllegalStateException if the adapter is flagged to skip
     * @throws ScimPropagationException if the push failed
     */
    <S extends ResourceNode> boolean replaceApplied(Adapter<?, S> adapter, ScimResource knownMapping) {
        requireNotSkipped(adapter, "replace");
        return replaceBody(adapter, () -> {}, knownMapping, true);
    }

    /**
     * The body of a replace, which reads the mapping row itself.
     *
     * @return true when this call pushed the resource to the endpoint
     * @throws ScimPropagationException if the push failed
     */
    // package-private so the membership path and its test can reach it
    <S extends ResourceNode> boolean replaceBody(Adapter<?, S> adapter, Runnable applyModel) {
        return replaceBody(adapter, applyModel, null, true);
    }

    /**
     * Records a successful re-create. The server gave the resource a new
     * remote id, and the adapter still holds the old one. So this sets the
     * new id on purpose, drops the old mapping row and saves a new one. The
     * remote id is part of the row key, so the row cannot be updated in
     * place. Only the id is read from the response, so a partial response
     * cannot stop the row from moving to the new id.
     *
     * @throws InvalidResponseFromScimEndpointException if the response has no id
     */
    // package-private for tests
    <S extends ResourceNode> void applyRecreate(
            Adapter<?, S> adapter, ScimResource oldRow, WireResult<S> createResponse) {
        var created = createResponse.resource();
        var newId = created == null ? null : created.getId().orElse(null);
        if (newId == null || newId.isBlank()) {
            throw new InvalidResponseFromScimEndpointException(
                createResponse.status(),
                "re-create " + adapter.getId() + ": the response has no id");
        }
        var oldId = adapter.getExternalId();
        if (oldRow != null && newId.equals(oldRow.getExternalId())) {
            // The server gave the same id back. The row is still right.
            oldRow.setDeactivatedAt(null);
            storeVersion(oldRow, created);
            LOGGER.infof("Re-created %s %s: the remote id is the same, %s",
                adapter.getType(), adapter.getId(), newId);
            return;
        }
        // The response is not applied to the adapter. Only the id is needed,
        // and a partial response must not stop the new id from being kept.
        adapter.replaceExternalId(newId);
        if (oldRow != null) {
            // remove() needs a managed entity, so merge a detached row first.
            getEM().remove(getEM().contains(oldRow) ? oldRow : getEM().merge(oldRow));
        }
        adapter.saveMapping();
        storeVersion(adapter.getMapping(), created);
        LOGGER.infof("Re-created %s %s: remote id changed from %s to %s",
            adapter.getType(), adapter.getId(), oldId, newId);
    }

    /**
     * The body of a replace. {@code applyModel} carries the work the public
     * entry point must still do, so both entry points share one span and one
     * set of error handlers. An applied adapter passes an empty step.
     *
     * <p>{@code knownMapping} holds the mapping row when the caller has it. A
     * caller that applies the model here has no row yet, because the model
     * carries the id the row is found by, so it passes null.
     *
     * @return true when this call pushed the resource to the endpoint
     * @throws ScimPropagationException if the push failed
     */
    <S extends ResourceNode> boolean replaceBody(
            Adapter<?, S> adapter, Runnable applyModel, ScimResource knownMapping, boolean allowRecovery) {
        try (var span = TRACING.startSpan("scim.replace", adapter.getType(), scimApplicationBaseUrl)) {
            try {
                applyModel.run();
                // Only a caller that applies the model here can find this flag.
                // A caller with an applied adapter is stopped before this point.
                if (adapter.skip) {
                    return false;
                }
                var resource = knownMapping;
                if (resource == null) {
                    var outcome = resolveMappingForUpdate(adapter, allowRecovery);
                    if (outcome.stateSent()) {
                        return true;
                    }
                    resource = outcome.mapping();
                }
                adapter.apply(resource);
                String endpoint = adapter.getSCIMEndpoint();
                String externalId = adapter.getExternalId();
                Class<S> type = adapter.getResourceClass();
                var retry = registry.retry("replace");
                // A group with many members goes out in more than one PATCH.
                List<PatchOpRequest> patches = adapter instanceof GroupAdapter group
                    ? group.toPatches(ScimSettings.of(this.model).groupsPatchBatchSize())
                    : null;
                boolean usePatch = usesPatch(adapter.getType());
                boolean patched = usePatch;
                String ifMatch = sendsIfMatch() ? resource.getVersion() : null;
                // A user PATCH with users-patch-changed-only sends only what changed since the last one.
                PatchOpRequest userPatch = usePatch && patches == null ? adapter.toPatch() : null;
                String patchState = null;
                if (userPatch != null && ScimSettings.of(model).usersPatchChangedOnly()) {
                    patchState = PatchDiff.encode(PatchDiff.stateOf(userPatch));
                    var old = PatchDiff.decode(resource.getPatchState());
                    if (old != null) {
                        userPatch = PatchDiff.diff(userPatch, old);
                        if (userPatch.getOperations().isEmpty()) {
                            LOGGER.debugf("No attribute of %s %s changed since the last PATCH; sent nothing",
                                adapter.getType(), adapter.getId());
                            return true;
                        }
                    }
                }
                PatchOpRequest firstPatch = userPatch != null ? userPatch : patches == null ? null : patches.get(0);
                WireResult<S> response;
                boolean recreated = false;
                try {
                    response = sendRetried(adapter.getType(), "replace", retry,
                        () -> usePatch
                            ? ScimWire.patch(endpoint, externalId, firstPatch).ifMatch(ifMatch)
                            : ScimWire.replace(endpoint, externalId, adapter.toSCIM(false)).ifMatch(ifMatch),
                        type);
                    if (ifMatch != null && response.status() == 412) {
                        // After a conflict, a user PATCH is full, so that each attribute is the Keycloak one.
                        PatchOpRequest fullPatch = userPatch != null ? adapter.toPatch() : firstPatch;
                        response = replaceAfterConflict(adapter, resource, retry, version -> usePatch
                            ? ScimWire.patch(endpoint, externalId, fullPatch).ifMatch(version)
                            : ScimWire.replace(endpoint, externalId, adapter.toSCIM(false)).ifMatch(version));
                    }
                } catch (RuntimeException e) {
                    span.recordError(e);
                    throw classifyCrudFailure("replace " + adapter.getId(), e);
                }
                if (!response.isOk()) {
                    int statusCode = response.status();
                    if (statusCode == 405 && "Group".equals(adapter.getType()) && !usePatch) {
                        LOGGER.infof("PUT not supported (405) for group %s, falling back to PATCH", adapter.getId());
                        response = send(ScimWire.patch(endpoint, externalId, patches.get(0)), type);
                        patched = true;
                    }
                    if (!response.isOk()) {
                        int currentStatus = response.status();
                        if (recreatesAfterFailedReplace(currentStatus)) {
                            LOGGER.infof("Remote resource %s not found (%d), re-creating", adapter.getId(), currentStatus);
                            WireResult<S> createResponse =
                                send(ScimWire.create(endpoint, createBody(adapter)), type);
                            if (createResponse.isOk()) {
                                applyRecreate(adapter, resource, createResponse);
                                recreated = true;
                                sendRemainingMembers(adapter);
                            }
                            response = createResponse;
                        }
                    }
                    if (!response.isOk()) {
                        throw new InvalidResponseFromScimEndpointException(
                            response.status(),
                            "replace " + adapter.getId() + ": " + response.detail(), response.retryAfter());
                    }
                }
                // A re-create sent its members in its POST and in sendRemainingMembers.
                if (patches != null && patched && !recreated) {
                    if (patches.size() > 1) {
                        // The next PATCH sends this version in If-Match. Each PATCH keeps the version of its answer.
                        storeVersion(resource, response.resource());
                    }
                    for (var patch : patches.subList(1, patches.size())) {
                        WireResult<Group> more;
                        try {
                            more = sendMemberPatch((GroupAdapter) adapter, resource, "replace", retry, patch);
                        } catch (RuntimeException e) {
                            span.recordError(e);
                            throw classifyCrudFailure("replace " + adapter.getId(), e);
                        }
                        if (!more.isOk()) {
                            throw new InvalidResponseFromScimEndpointException(more.status(),
                                "replace " + adapter.getId() + " (more members): " + more.detail(), more.retryAfter());
                        }
                    }
                }
                if (patchState != null && patched && !recreated) {
                    resource.setPatchState(patchState);
                }
                if (!recreated && ScimSettings.of(model).ifMatch()) {
                    // After more PATCHes, the last one kept its version. A PATCH with no body gives none.
                    String version = patches != null && patches.size() > 1 && patched
                        ? resource.getVersion() : versionOf(response.resource());
                    if (version == null && patched && sendsIfMatch()) {
                        version = readVersion(adapter, retry);
                    }
                    resource.setVersion(version);
                }
                // A re-create removed the old row. The new row has no flag.
                if (!recreated && resource.getDeactivatedAt() != null) {
                    // A successful replace means the user is back (re-import or
                    // an explicit admin action). Sync-refresh skips flagged
                    // rows, so it never lands here.
                    resource.setDeactivatedAt(null);
                    LOGGER.infof("Cleared deactivation flag for %s %s", adapter.getType(), adapter.getId());
                }
                span.setHttpStatus(response.status());
                return true;
            } catch (ScimPropagationException e) {
                // Already classified (e.g. the final-failure throw above) — must
                // not be caught + downgraded by the generic Exception handler below.
                span.recordError(e);
                throw e;
            } catch (Exception e) {
                span.recordError(e);
                LOGGER.error(e);
                // The fault is logged and not raised, so only the return value
                // tells the caller that nothing reached the endpoint.
                return false;
            }
        }
    }

    /** Whether a PUT or a PATCH sends If-Match: the setting is on, and the server says it has ETags. */
    boolean sendsIfMatch() {
        return ScimSettings.of(model).ifMatch() && serverCapabilities().supportsEtag();
    }

    /**
     * Reads the version of a resource after a PATCH whose answer had none.
     * A failed read returns null: the next PATCH then sends no If-Match.
     */
    private String readVersion(Adapter<?, ?> adapter, Retry retry) {
        try {
            var read = sendRetried(adapter.getType(), "get", retry,
                () -> ScimWire.get(adapter.getSCIMEndpoint(), adapter.getExternalId()), adapter.getResourceClass());
            return read.isOk() ? versionOf(read.resource()) : null;
        } catch (RuntimeException e) {
            LOGGER.debugf(e, "Could not read the version of %s %s", adapter.getType(), adapter.getId());
            return null;
        }
    }

    /**
     * Sends a PATCH of group members. When {@link #sendsIfMatch} allows it,
     * the PATCH sends the stored version in If-Match. A 412 reads the group,
     * counts the conflict, and sends the same PATCH with the new version: an
     * add or a remove of a member is right for any state of the server. A
     * success keeps the version of the answer, so the next If-Match does not
     * see the plugin's own change as a conflict. An answer with no version
     * clears it, and the next PATCH sends no If-Match.
     *
     * @param mapping the row of the group that keeps its version, or null
     * @throws RuntimeException from the send, for the caller to classify
     */
    WireResult<Group> sendMemberPatch(GroupAdapter adapter, ScimResource mapping, String op, Retry retry,
            PatchOpRequest patch) {
        if (!ScimSettings.of(model).ifMatch()) {
            mapping = null;
        }
        String ifMatch = mapping != null && sendsIfMatch() ? mapping.getVersion() : null;
        String endpoint = adapter.getSCIMEndpoint();
        String externalId = adapter.getExternalId();
        WireResult<Group> response = sendRetried("Group", op, retry,
            () -> ScimWire.patch(endpoint, externalId, patch).ifMatch(ifMatch), Group.class);
        if (ifMatch != null && response.status() == 412) {
            response = replaceAfterConflict(adapter, mapping, retry,
                version -> ScimWire.patch(endpoint, externalId, patch).ifMatch(version));
        }
        if (response.isOk() && mapping != null) {
            mapping.setVersion(versionOf(response.resource()));
        }
        return response;
    }

    /**
     * After a 412: someone changed the resource on the server since the
     * plugin last sent or read it. Reads the resource for its new version,
     * logs and counts the conflict, and sends {@code request} once more with
     * that version. Keycloak is the source of the data, so the write wins. A
     * read that gets 404 returns that answer, so the caller re-creates the
     * resource. A failed read returns the 412.
     */
    private <S extends ResourceNode> WireResult<S> replaceAfterConflict(
            Adapter<?, S> adapter, ScimResource mapping, Retry retry,
            java.util.function.Function<String, WireRequest> request) {
        String endpoint = adapter.getSCIMEndpoint();
        String externalId = adapter.getExternalId();
        Class<S> type = adapter.getResourceClass();
        WireResult<S> read = sendRetried(adapter.getType(), "get", retry,
            () -> ScimWire.get(endpoint, externalId), type);
        if (read.status() == 404) {
            return read;
        }
        if (!read.isOk()) {
            return new WireResult.Rejected<>(412, null,
                "the resource changed on the server, and the read for its new version got "
                    + read.status() + ": " + read.detail());
        }
        String version = versionOf(read.resource());
        var realm = session.getContext().getRealm();
        ScimMetrics.recordConflict(realm == null ? "" : realm.getName(), model.getId(), adapter.getType());
        LOGGER.warnf("SCIM %s %s changed on the server since the last send (server id %s, version %s, now %s);"
            + " sending the Keycloak state again", adapter.getType(), adapter.getId(), externalId,
            mapping.getVersion(), version);
        mapping.setVersion(version);
        return sendRetried(adapter.getType(), "replace", retry, () -> request.apply(version), type);
    }

    /** The {@code meta.version} of a server resource, or null. */
    static String versionOf(com.fasterxml.jackson.databind.JsonNode resource) {
        if (resource == null) {
            return null;
        }
        var version = resource.path("meta").path("version");
        return version.isTextual() && !version.asText().isBlank() ? version.asText() : null;
    }

    /** Only with the setting on, so that a replace writes no extra column by default. */
    private void storeVersion(ScimResource mapping, com.fasterxml.jackson.databind.JsonNode resource) {
        if (mapping != null && ScimSettings.of(model).ifMatch()) {
            mapping.setVersion(versionOf(resource));
        }
    }

    /**
     * Stores the state of a full user PATCH that a /Bulk replace sent, in a
     * transaction of its own. A failure only logs: the stored state is then
     * older, and the next PATCH sends more than it needs.
     */
    void writePatchState(ScimResource mapping, PatchOpRequest fullPatch) {
        if (!ScimSettings.of(model).usersPatchChangedOnly()) {
            return;
        }
        String state = PatchDiff.encode(PatchDiff.stateOf(fullPatch));
        try {
            KeycloakModelUtils.runJobInTransaction(session.getKeycloakSessionFactory(), s ->
                s.getProvider(JpaConnectionProvider.class).getEntityManager()
                    .createNamedQuery("updatePatchState")
                    .setParameter("state", state)
                    .setParameter("realmId", mapping.getRealmId())
                    .setParameter("componentId", mapping.getComponentId())
                    .setParameter("type", mapping.getType())
                    .setParameter("id", mapping.getId())
                    .setParameter("externalId", mapping.getExternalId())
                    .executeUpdate());
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Could not store the PATCH state of %s %s", mapping.getType(), mapping.getId());
        }
    }

    /**
     * Stores the version that a /Bulk operation gave, in a transaction of its
     * own, as {@link #writeBodyHash} does. A failure only logs: the next PUT
     * then gets one 412 and reads the resource again.
     */
    void writeVersion(ScimResource mapping, String version) {
        // A server without ETags never gets If-Match, so skip the extra transaction for each user.
        if (!sendsIfMatch()) {
            return;
        }
        try {
            KeycloakModelUtils.runJobInTransaction(session.getKeycloakSessionFactory(), s ->
                s.getProvider(JpaConnectionProvider.class).getEntityManager()
                    .createNamedQuery("updateVersion")
                    .setParameter("version", version)
                    .setParameter("realmId", mapping.getRealmId())
                    .setParameter("componentId", mapping.getComponentId())
                    .setParameter("type", mapping.getType())
                    .setParameter("id", mapping.getId())
                    .setParameter("externalId", mapping.getExternalId())
                    .executeUpdate());
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Could not store the version of %s %s", mapping.getType(), mapping.getId());
        }
    }

    /**
     * Resolves an already-applied adapter to a mapping or a completed push.
     * Called when the caller has no known mapping. Looks it up and, if absent,
     * attempts provisioning only when the user recovery policy allows it.
     * A mapping found by provisioning's recheck is returned directly, without
     * another lookup. The caller must update it unless the state was already sent.
     *
     * @return an outcome indicating state already sent, or the mapping to update
     * @throws ScimPropagationException if lookup or provisioning fails, or a
     *     missing mapping cannot be recovered under this destination's policy
     */
    private <S extends ResourceNode> ProvisioningOutcome resolveMappingForUpdate(
            Adapter<?, S> adapter, boolean allowRecovery) {
        boolean recoveryEligible = allowRecovery && "User".equals(adapter.getType())
            && ScimSettings.of(model).usersCreateOnUpdate();
        var mapping = findMappingForReplace(adapter, recoveryEligible);
        if (mapping != null) return new ProvisioningOutcome(false, mapping);
        if (!recoveryEligible) throw missingMappingForReplace(adapter);
        return provisionUnmappedUserOnUpdate(adapter);
    }

    /**
     * Provisions an eligible user and returns either state already sent or the
     * mapping found by provisioning's recheck. Failures remain classified errors.
     */
    private <S extends ResourceNode> ProvisioningOutcome provisionUnmappedUserOnUpdate(Adapter<?, S> adapter) {
        LOGGER.infof("SCIM mapping recovery started: realm=%s component=%s user=%s",
            getRealmId(), model.getId(), adapter.getId());
        try {
            // Recheck in case another worker established the mapping after the first lookup.
            var existing = findMappingsForCreate(adapter);
            if (existing.size() > 1) {
                throw new InconsistentScimMappingException(
                    "ambiguous SCIM mapping for User " + adapter.getId() + " during recovery");
            }
            var outcome = provisionResolved(adapter, existing.isEmpty() ? null : existing.getFirst());
            if (outcome.stateSent()) {
                LOGGER.infof("SCIM mapping recovery provisioned: realm=%s component=%s user=%s",
                    getRealmId(), model.getId(), adapter.getId());
            }
            return outcome;
        } catch (RuntimeException e) {
            LOGGER.warnf("SCIM mapping recovery failed: realm=%s component=%s user=%s category=%s",
                getRealmId(), model.getId(), adapter.getId(), e.getClass().getSimpleName());
            throw classifyMappingFailure("failed to establish SCIM mapping for User " + adapter.getId(), e);
        }
    }

    private InconsistentScimMappingException missingMappingForReplace(Adapter<?, ?> adapter) {
        return new InconsistentScimMappingException(
            "no SCIM mapping for " + adapter.getType() + " " + adapter.getId() + " on replace",
            new NoResultException("mapping absent after provisioning check"));
    }

    /**
     * Looks up the adapter's mapping, scoped to its realm, destination, and
     * resource type. Only an absent row returns null; an ambiguous result or
     * other lookup failure is raised so it cannot trigger accidental provisioning.
     * This method does not attempt recovery or send a SCIM request.
     *
     * @return the existing mapping, or null when no row exists
     * @throws ScimPropagationException for a failed lookup during eligible recovery
     */
    private ScimResource findMappingForReplace(Adapter<?, ?> adapter, boolean recoveryEligible) {
        try {
            return adapter.query("findById", adapter.getId()).getSingleResult();
        } catch (NoResultException e) {
            return null;
        } catch (RuntimeException e) {
            // Outside recovery, preserve replaceBody's log-and-return-false behavior.
            // Only NoResultException above can lead to a provisioning attempt.
            if (!recoveryEligible) throw e;
            throw classifyMappingFailure("cannot read SCIM mapping for User " + adapter.getId(), e);
        }
    }

    private static ScimPropagationException classifyMappingFailure(String message, RuntimeException cause) {
        if (cause instanceof ScimPropagationException classified) return classified;
        if (TransientScimMappingException.isTransientDatabaseFailure(cause)) {
            return new TransientScimMappingException(message, cause);
        }
        return new InconsistentScimMappingException(message, cause);
    }

    public <M extends RoleMapperModel, S extends ResourceNode, A extends Adapter<M, S>> void delete(
            AdapterFactory<M, S, A> factory, String id) {
        var adapter = getAdapter(factory);
        adapter.setId(id);

        if (shouldDeactivate(model, adapter.getType())) {
            deactivateUser(adapter);
            return;
        }

        try (var span = TRACING.startSpan("scim.delete", adapter.getType(), scimApplicationBaseUrl)) {
            try {
                var resource = adapter.query("findById", adapter.getId()).getSingleResult();
                adapter.apply(resource);

                var retry = registry.retry("delete");

                WireResult<S> response;
                try {
                    response = sendRetried(adapter.getType(), "delete", retry,
                        () -> ScimWire.delete(adapter.getSCIMEndpoint(), adapter.getExternalId()),
                        adapter.getResourceClass());
                } catch (RuntimeException e) {
                    span.recordError(e);
                    throw classifyCrudFailure("delete " + id, e);
                }

                span.setHttpStatus(response.status());
                if (response.status() == 404) {
                    // The goal state: without this, each reconcile sends the DELETE again.
                    LOGGER.infof("SCIM %s %s is already gone (404); its mapping is removed", adapter.getType(), id);
                } else if (!response.isOk()) {
                    throw new InvalidResponseFromScimEndpointException(
                        response.status(),
                        "delete " + id + ": " + response.detail(), response.retryAfter());
                }

                getEM().remove(resource);

            } catch (NoResultException e) {
                span.recordError(e);
                LOGGER.warnf("Failed to delete resource %s, scim mapping not found", id);
            }
        }
    }

    /**
     * users-removal=deactivate: set {@code active: false} on the remote user
     * instead of DELETE, and keep the mapping row (flagged with DEACTIVATED_AT)
     * so a returning user reactivates under the same remote id. With
     * users-update-method on this is a single PATCH; otherwise GET plus a full PUT
     * with the flag flipped, skipping the PUT if the user is already inactive.
     *
     * <p>A 404 anywhere means the remote user is already gone, which is the
     * goal state: flag the mapping and stop. Unlike replace(), never re-create
     * on 404; re-creating a user in order to deactivate them is backwards. On
     * any other failure the classified exception propagates and DEACTIVATED_AT
     * stays null, so the next reconciler pass retries. Once flagged, repeat
     * calls return without HTTP.
     */
    private void deactivateUser(Adapter<?, ?> adapter) {
        try (var span = TRACING.startSpan("scim.deactivate", adapter.getType(), scimApplicationBaseUrl)) {
            try {
                ScimResource mapping = adapter.query("findById", adapter.getId()).getSingleResult();
                if (mapping.getDeactivatedAt() != null) {
                    LOGGER.debugf("User %s already deactivated, skipping", adapter.getId());
                    return;
                }
                adapter.apply(mapping);
                String endpoint = adapter.getSCIMEndpoint();
                String externalId = adapter.getExternalId();
                var retry = registry.retry("deactivate");

                WireResult<User> response;
                try {
                    if (usesPatch("User")) {
                        response = sendRetried("User", "deactivate", retry,
                            () -> ScimWire.patch(endpoint, externalId, deactivatePatch()), User.class);
                    } else {
                        // The GET has no timer sample. The PUT below records the deactivate.
                        WireResult<User> getResponse = auth.sendWithAuthRefresh(() -> retry.executeSupplier(
                            () -> send(ScimWire.get(endpoint, externalId), User.class)), WireResult::status);
                        span.setHttpStatus(getResponse.status());
                        if (getResponse.status() == 404) {
                            markDeactivated(mapping, adapter.getId(), "remote already gone (404)");
                            return;
                        }
                        if (!getResponse.isOk()) {
                            throw new InvalidResponseFromScimEndpointException(
                                getResponse.status(),
                                "deactivate (get) " + adapter.getId() + ": " + getResponse.detail(),
                                getResponse.retryAfter());
                        }
                        User remote = getResponse.resource();
                        if (!remote.isActive().orElse(true)) {
                            markDeactivated(mapping, adapter.getId(), "remote already inactive");
                            return;
                        }
                        remote.setActive(false);
                        response = sendRetried("User", "deactivate", retry,
                            () -> ScimWire.replace(endpoint, externalId, remote), User.class);
                    }
                } catch (RuntimeException e) {
                    span.recordError(e);
                    throw classifyCrudFailure("deactivate " + adapter.getId(), e);
                }

                span.setHttpStatus(response.status());
                if (response.status() == 404) {
                    markDeactivated(mapping, adapter.getId(), "remote already gone (404)");
                    return;
                }
                if (!response.isOk()) {
                    throw new InvalidResponseFromScimEndpointException(
                        response.status(),
                        "deactivate " + adapter.getId() + ": " + response.detail(), response.retryAfter());
                }
                markDeactivated(mapping, adapter.getId(), "set active:false");
            } catch (NoResultException e) {
                span.recordError(e);
                LOGGER.warnf("Failed to deactivate resource %s, scim mapping not found", adapter.getId());
            }
        }
    }

    /** Flags the (managed) mapping row; flushes with the surrounding transaction. */
    void markDeactivated(ScimResource mapping, String kcId, String reason) {
        mapping.setDeactivatedAt(System.currentTimeMillis());
        // The deactivate changed the server resource, and its answer is not read.
        mapping.setVersion(null);
        // So the next PATCH is full, and sends active=true again.
        mapping.setPatchState(null);
        LOGGER.infof("SCIM user %s deactivated (%s); mapping retained", kcId, reason);
    }

    /** See {@link ScimMembership#patchGroupMembership}. */
    public boolean patchGroupMembership(
            AdapterFactory<GroupModel, Group, GroupAdapter> factory,
            String groupId, String userId, boolean isAdd) {
        return new ScimMembership(this).patchGroupMembership(factory, groupId, userId, isAdd);
    }

    /** See {@link ScimMembership#sendMembershipBatch}. */
    void sendMembershipBatch(AdapterFactory<GroupModel, Group, GroupAdapter> factory, String groupId,
            List<OutboxWork.Change> items) {
        new ScimMembership(this).sendMembershipBatch(factory, groupId, items);
    }

    /** See {@link ScimMembership#ensureGroupMembership}. */
    public boolean ensureGroupMembership(
            AdapterFactory<GroupModel, Group, GroupAdapter> factory,
            String groupId, String userId) {
        return new ScimMembership(this).ensureGroupMembership(factory, groupId, userId);
    }

    public <M extends RoleMapperModel, S extends ResourceNode, A extends Adapter<M, S>> void refreshResources(
            AdapterFactory<M, S, A> factory,
            SynchronizationResult syncRes) {
        refreshResources(factory, syncRes, () -> {});
    }

    /**
     * @param progress called once per resource, before anything is done with
     *     it. A sync run uses this call to prove it is still alive.
     */
    public <M extends RoleMapperModel, S extends ResourceNode, A extends Adapter<M, S>> void refreshResources(
            AdapterFactory<M, S, A> factory,
            SynchronizationResult syncRes,
            Runnable progress) {
        LOGGER.info("Refresh resources");
        SyncErrorPolicy policy = SyncErrorPolicy.fromConfig(ScimSettings.of(this.model).syncOnFailure());
        try (var ignored = TRACING.startSpan("scim.sync.refresh", getAdapter(factory).getType(), scimApplicationBaseUrl)) {
            // Use a plain for-loop (not forEach) so a returned
            // RefreshOutcome.STOP can stop the whole run instead of just
            // skipping one lambda call.
            // This path drops RefreshOutcome.THROTTLED, so a throttling
            // endpoint makes it walk the whole tree. Groups accept that,
            // because a realm holds few groups. The throttle-streak guard
            // protects the user population, which is large.
            for (var resource : getAdapter(factory).getResourceStream().toList()) {
                progress.run();
                if (refreshOne(factory, resource, syncRes, policy) == RefreshOutcome.STOP) {
                    return;
                }
            }
        }
    }

    /**
     * Refreshes one local resource: creates it remotely when it has no mapping,
     * replaces it when it does. Resources that are not propagated (the
     * {@code admin} user, {@code scim-skip}, {@code users-required-role}
     * exclusions, deactivated mappings) are left alone and not counted. A
     * propagation failure is counted, and returns {@link RefreshOutcome#STOP}
     * when {@code policy} says the run should stop.
     *
     * <p>Only a push that reached the endpoint counts as updated. A push that
     * did not happen counts as failed, even when the client logged the cause
     * and raised nothing. Such a failure has no exception to classify, so the
     * policy decides on it through
     * {@link SyncErrorPolicy#shouldStopRunOnSilentFailure()}.
     *
     * <p>The model is applied once, here. The push methods take the adapter
     * this method already applied, because applying it again is expensive.
     * The replace path also takes the mapping row read here, so each user
     * costs one read of it.
     *
     * @param factory adapter factory for this resource's type
     * @param resource the local resource to reconcile
     * @param syncRes the run's counters; updated in place
     * @param policy decides whether a propagation failure stops the run
     * @return {@link RefreshOutcome#STOP} if the caller must stop the run,
     *     {@link RefreshOutcome#THROTTLED} if the endpoint throttled this
     *     push, {@link RefreshOutcome#CONTINUE} otherwise. A caller that
     *     discards the return value (e.g. a {@code forEach}) silently drops
     *     the policy stop and the throttle report.
     */
    // package-private: shared by the paged user path and the unpaged group path
    <M extends RoleMapperModel, S extends ResourceNode, A extends Adapter<M, S>> RefreshOutcome refreshOne(
            AdapterFactory<M, S, A> factory, M resource, SynchronizationResult syncRes, SyncErrorPolicy policy) {
        return refreshOne(factory, resource, syncRes, policy, RefreshMode.FULL);
    }

    /**
     * Like the 4-argument form, with a refresh mode.
     *
     * @param mode what to send. See {@link RefreshMode}.
     */
    <M extends RoleMapperModel, S extends ResourceNode, A extends Adapter<M, S>> RefreshOutcome refreshOne(
            AdapterFactory<M, S, A> factory, M resource, SynchronizationResult syncRes, SyncErrorPolicy policy,
            RefreshMode mode) {
        var adapter = getAdapter(factory);
        try {
            adapter.apply(resource);
            LOGGER.infof("Reconciling local resource %s", adapter.getId());
            // adapter.skip is a Boolean field; Mockito mocks skip field
            // initializers, so it's null (not the real default of false) on a
            // mock. Read it via Boolean.TRUE.equals rather than unboxing it
            // directly, or a mocked adapter with no explicit skip would NPE.
            if (Boolean.TRUE.equals(adapter.skip)) {
                LOGGER.debugf("Skipping refresh for excluded resource %s", adapter.getId());
                return RefreshOutcome.CONTINUE;
            }
            var mapping = adapter.getMapping();
            if (mapping != null && mapping.getDeactivatedAt() != null) {
                // Don't re-push a deactivated user just because a stale local
                // copy still exists; that would fight the reconciler, which
                // would deactivate it again next pass. Reactivation needs a
                // re-import or an explicit admin action.
                LOGGER.debugf("Skipping refresh for deactivated mapping %s", adapter.getId());
                return RefreshOutcome.CONTINUE;
            }
            String hash = bodyHashOf(adapter);
            if (mapping == null) {
                if (!mode.creates()) {
                    // A role refresh only updates users that were already
                    // sent. It never creates one.
                    return RefreshOutcome.CONTINUE;
                }
                LOGGER.info("Creating it");
                return pushCounted(adapter.getId(), "create", () -> {
                    boolean pushed = createApplied(adapter);
                    if (pushed && hash != null) {
                        storeHashOfNewMapping(adapter, hash);
                    }
                    return pushed;
                }, syncRes, policy);
            }
            if (mode.skipsUnchanged() && hash != null && hash.equals(mapping.getBodyHash())) {
                LOGGER.debugf("Skipping unchanged resource %s", adapter.getId());
                return RefreshOutcome.CONTINUE;
            }
            if (userReplaces != null && adapter instanceof UserAdapter user) {
                // Read the old hash now, as the single path does before its send.
                userReplaces.add(new ScimBulkOps.PendingReplace(user, mapping, hash, mapping.getBodyHash()));
                return userReplaces.size() < userReplaceBatchSize
                    ? RefreshOutcome.DEFERRED : flushUserReplaces(syncRes, policy);
            }
            LOGGER.info("Replacing it");
            return pushCounted(adapter.getId(), "replace",
                () -> replaceAndStoreHash(adapter, mapping, hash, mapping.getBodyHash()),
                syncRes, policy);
        } catch (ScimPropagationException e) {
            return countFailure(adapter.getId(), e, syncRes, policy);
        }
    }

    /**
     * Replaces a resource with the mapping row the caller read, and stores
     * the body hash after a send that reached the endpoint.
     *
     * @return true when the replace reached the endpoint
     */
    boolean replaceAndStoreHash(Adapter<?, ?> adapter, ScimResource mapping, String hash,
            String hashBefore) {
        // A 404 re-create gives the adapter a new remote id and
        // replaces this row with a new one. Read the old id first.
        String externalIdBefore = mapping.getExternalId();
        // Hand over the row read above. A second read of it would take
        // page capacity and return the same row.
        boolean pushed = replaceApplied(adapter, mapping);
        if (pushed && hash != null && Objects.equals(externalIdBefore, adapter.getExternalId())) {
            // After a re-create, the page transaction is removing the
            // old row, so this write skips it. The new row starts with
            // no hash, and the next role refresh sends the user once more.
            writeBodyHash(mapping, externalIdBefore, hashBefore, hash);
        }
        return pushed;
    }

    /**
     * Runs one push and counts its result. Only a push that reached the
     * endpoint counts as updated.
     *
     * @param branch the name of the push for the log: create or replace
     */
    static RefreshOutcome pushCounted(String id, String branch, BooleanSupplier push,
            SynchronizationResult syncRes, SyncErrorPolicy policy) {
        try {
            if (push.getAsBoolean()) {
                syncRes.increaseUpdated();
                return RefreshOutcome.CONTINUE;
            }
        } catch (ScimPropagationException e) {
            return countFailure(id, e, syncRes, policy);
        }
        // The push did not happen and raised nothing. Count it as a
        // failure, or the run reports work the endpoint never saw.
        // Name the branch, because its own error line carries no
        // resource id.
        LOGGER.warnf("SCIM sync: the %s of resource %s pushed nothing and reported no error", branch, id);
        syncRes.increaseFailed();
        // There is no exception to classify, so ask the policy about a
        // failure of this kind.
        if (policy.shouldStopRunOnSilentFailure()) {
            LOGGER.errorf("SCIM sync aborted after resource %s pushed nothing", id);
            return RefreshOutcome.STOP;
        }
        return RefreshOutcome.CONTINUE;
    }

    /** Counts one failed push and asks the policy what the run does next. */
    static RefreshOutcome countFailure(String id, ScimPropagationException e,
            SynchronizationResult syncRes, SyncErrorPolicy policy) {
        LOGGER.warnf(e, "SCIM sync: resource %s failed (%s)", id, e.getClass().getSimpleName());
        syncRes.increaseFailed();
        // Test the policy first. Under sync-on-failure=stop a throttled push
        // must also stop the run.
        if (policy.shouldStopRun(e)) {
            LOGGER.errorf("SCIM sync aborted after %s on resource %s", e.getClass().getSimpleName(), id);
            return RefreshOutcome.STOP;
        }
        return e.isThrottled() ? RefreshOutcome.THROTTLED : RefreshOutcome.CONTINUE;
    }

    /** See {@link ScimBulkOps#batchUserReplaces}. */
    void batchUserReplaces(int batchSize) {
        new ScimBulkOps(this).batchUserReplaces(batchSize);
    }

    /** What the server says in its /ServiceProviderConfig, from the node-wide cache. See {@link ServerCapabilities}. */
    ServerCapabilities serverCapabilities() {
        return ServerCapabilities.of(model.getId(), scimApplicationBaseUrl, this::fetchServerCapabilities);
    }

    /**
     * Reads the server's /ServiceProviderConfig once, with no retry. A
     * failure gives {@link ServerCapabilities#UNKNOWN}: try /Bulk and fall back.
     */
    private ServerCapabilities fetchServerCapabilities() {
        var request = ScimWire.serviceProviderConfig();
        try {
            WireResult<ObjectNode> result = timed("ServiceProviderConfig", "read",
                () -> ScimWire.parse(request, transport().send(request, timeouts), ObjectNode.class));
            if (result.isOk() && result.resource() != null) {
                var capabilities = ServerCapabilities.parse(result.resource(),
                    NodeSettings.ignoredServiceProviderConfigFields());
                warnOnOverrides(capabilities);
                recordServiceProviderConfig(capabilities);
                return capabilities;
            }
            LOGGER.warnf("SCIM /ServiceProviderConfig of component %s returned HTTP %d; "
                + "the plugin tries /Bulk and reads the document again in %s",
                model.getId(), result.status(), ServerCapabilities.TTL);
        } catch (RuntimeException e) {
            LOGGER.warnf("SCIM /ServiceProviderConfig of component %s failed (%s); "
                + "the plugin tries /Bulk and reads the document again in %s",
                model.getId(), e.getMessage(), ServerCapabilities.TTL);
        }
        return ServerCapabilities.UNKNOWN;
    }

    /** Stores the fields in the database, so the status of each node shows the newest read. */
    void recordServiceProviderConfig(ServerCapabilities capabilities) {
        var factory = session == null ? null : session.getKeycloakSessionFactory();
        if (factory != null) {
            ComponentStatus.recordServiceProviderConfig(factory, model.getId(), capabilities.fields());
        }
    }

    /**
     * For the connection test: one read of /ServiceProviderConfig, with auth
     * and the token refresh, but no retry and no cache.
     */
    WireResult<ObjectNode> readServiceProviderConfig() {
        var request = ScimWire.serviceProviderConfig();
        return timed("ServiceProviderConfig", "read",
            () -> ScimWire.parse(request, transport().send(request, timeouts), ObjectNode.class));
    }

    /** For the connection test: one page of one user, with auth and the token refresh, but no retry. */
    WireResult<ListResponse<User>> readOneUser() {
        var request = ScimWire.list("Users", 1, 1);
        return timed("User", "list", () -> ScimWire.parseList(request, transport().send(request, timeouts), User.class));
    }

    /** Logs, once per read of the document, each setting that the document overrides. */
    private void warnOnOverrides(ServerCapabilities capabilities) {
        if (!capabilities.allowsPatch()) {
            for (String type : List.of("User", "Group")) {
                if (configuredPatch(model, type)) {
                    LOGGER.warnf("SCIM server of component %s says patch.supported=false, so %s changes go out "
                        + "as PUT, not PATCH. To use PATCH anyway, add patch.supported to the node option "
                        + "spi-events-listener-scim-%s", model.getId(), type.toLowerCase(java.util.Locale.ROOT),
                        NodeSettings.SERVICE_PROVIDER_CONFIG_IGNORE);
                }
            }
        }
        if (!capabilities.allowsFilter()) {
            LOGGER.warnf("SCIM server of component %s says filter.supported=false, so a create that gets 409 "
                + "does not look up the server resource", model.getId());
        }
    }

    /** See {@link ScimBulkOps#flushUserReplaces}. */
    RefreshOutcome flushUserReplaces(SynchronizationResult syncRes, SyncErrorPolicy policy) {
        return new ScimBulkOps(this).flushUserReplaces(syncRes, policy);
    }

    /** See {@link ScimBulkOps#removeInBulk}. */
    public void removeUsersInBulk(List<String> userIds, int batchSize) {
        new ScimBulkOps(this).removeInBulk("User", userIds, batchSize);
    }

    /** See {@link ScimBulkOps#removeInBulk}. */
    public void removeGroupsInBulk(List<String> groupIds, int batchSize) {
        new ScimBulkOps(this).removeInBulk("Group", groupIds, batchSize);
    }

    /**
     * Stores the body hash on the mapping row that a create just added, so
     * that the next changed sync does not send the new user again. The row is
     * not committed yet, so {@link #writeBodyHash} cannot see it. This sets
     * the hash on the managed row, and the page transaction commits it.
     */
    // package-private so a test can stub it
    void storeHashOfNewMapping(Adapter<?, ?> adapter, String hash) {
        var mapping = adapter.getMapping();
        if (mapping != null) {
            mapping.setBodyHash(hash);
        }
    }

    /**
     * The body hash for a user or a group, or null for any other type. A
     * group's body holds its sorted member list, so {@code put} and
     * {@code patch} hash the same input.
     */
    // package-private so a test can compute the expected value
    static String bodyHashOf(Adapter<?, ?> adapter) {
        return adapter instanceof UserAdapter || adapter instanceof GroupAdapter
            ? ScimBodyHash.of(adapter.toSCIM(false)) : null;
    }

    /**
     * Stores a body hash in its own short transaction, so the page does not
     * hold a lock on the mapping row while it pushes other users. A failure
     * only means the next role refresh sends the user again.
     *
     * <p>The write is a compare-and-set. An event can send a newer body and
     * clear the hash while this send is in flight. The write then waits for
     * the event's lock, and it must not store the hash of the older body. It
     * changes the row only if the hash still equals {@code expected}, the
     * value the row had before the send.
     *
     * @param expected the hash the row had before the send; null if it had none
     */
    // package-private so a test can stub it
    void writeBodyHash(ScimResource mapping, String externalId, String expected, String hash) {
        try {
            int changed = KeycloakModelUtils.runJobInTransactionWithResult(session.getKeycloakSessionFactory(), s -> {
                var query = s.getProvider(JpaConnectionProvider.class).getEntityManager()
                    .createNamedQuery(expected == null ? "updateBodyHashIfNull" : "updateBodyHashIfEquals")
                    .setParameter("hash", hash)
                    .setParameter("realmId", mapping.getRealmId())
                    .setParameter("componentId", mapping.getComponentId())
                    .setParameter("type", mapping.getType())
                    .setParameter("id", mapping.getId())
                    .setParameter("externalId", externalId);
                if (expected != null) {
                    query.setParameter("expected", expected);
                }
                return query.executeUpdate();
            });
            if (changed == 0) {
                LOGGER.debugf("The body hash of %s %s changed during the send; left it alone",
                    mapping.getType(), mapping.getId());
            }
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Could not store the body hash of %s %s; the next role refresh sends it again",
                mapping.getType(), mapping.getId());
        }
    }

    public <M extends RoleMapperModel, S extends ResourceNode, A extends Adapter<M, S>> void importResources(
            AdapterFactory<M, S, A> factory, SynchronizationResult syncRes) {
        importResources(factory, syncRes, () -> {});
    }

    /** See {@link ScimImporter#importResources}. */
    public <M extends RoleMapperModel, S extends ResourceNode, A extends Adapter<M, S>> void importResources(
            AdapterFactory<M, S, A> factory, SynchronizationResult syncRes, Runnable progress) {
        new ScimImporter(this).importResources(factory, syncRes, progress);
    }

    /** See {@link ScimImporter#importListed}. */
    // package-private so a test can drive the loop without an endpoint
    <M extends RoleMapperModel, S extends ResourceNode, A extends Adapter<M, S>> boolean importListed(
            AdapterFactory<M, S, A> factory, List<S> resources, SynchronizationResult syncRes, Runnable progress) {
        return new ScimImporter(this).importListed(factory, resources, syncRes, progress);
    }

    /** Aggregated result from a single {@link #bulkCreateUsers} call. */
    public record BulkResult(int created, int skipped, int failed) {
        static final BulkResult EMPTY = new BulkResult(0, 0, 0);
    }

    /** See {@link ScimBulkOps#bulkCreateUsers}. */
    public BulkResult bulkCreateUsers(List<String> userIds) {
        return new ScimBulkOps(this).bulkCreateUsers(userIds);
    }
}
