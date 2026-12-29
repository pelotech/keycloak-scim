package sh.libre.scim.core;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.NoResultException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import de.captaingoldfish.scim.sdk.common.constants.enums.HttpMethod;
import de.captaingoldfish.scim.sdk.common.request.BulkRequest;
import de.captaingoldfish.scim.sdk.common.request.BulkRequestOperation;
import de.captaingoldfish.scim.sdk.common.request.PatchOpRequest;
import de.captaingoldfish.scim.sdk.common.resources.Group;
import de.captaingoldfish.scim.sdk.common.resources.ResourceNode;
import de.captaingoldfish.scim.sdk.common.resources.User;
import de.captaingoldfish.scim.sdk.common.response.BulkResponse;
import de.captaingoldfish.scim.sdk.common.response.ListResponse;

import org.jboss.logging.Logger;
import org.keycloak.component.ComponentModel;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.GroupModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RoleMapperModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.utils.KeycloakModelUtils;
import org.keycloak.storage.StorageId;
import org.keycloak.storage.user.SynchronizationResult;

import io.github.resilience4j.core.IntervalFunction;
import io.github.resilience4j.core.IntervalBiFunction;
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
import sh.libre.scim.storage.ScimStorageProviderFactory;
import sh.libre.scim.wire.KeycloakWireTransport;
import sh.libre.scim.wire.ScimWire;
import sh.libre.scim.wire.WireIOException;
import sh.libre.scim.wire.WireRequest;
import sh.libre.scim.wire.WireResult;
import sh.libre.scim.wire.WireTransport;


public class ScimClient {
    private static final ScimTracingBridge TRACING = ScimTracingBridge.create();

    // The background callers use these: the LDAP mapper's workers, the bulk
    // lane and the reconciler. No person waits for them, and they have no
    // page to fit inside. A call inside a person's request uses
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
    private List<PendingReplace> userReplaces;
    private int userReplaceBatchSize;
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
        this(model, session, new ScimAuthHeaders(model, session), defaultRetryConfig(),
            DEFAULT_REQUEST_TIMEOUT_SECONDS, DEFAULT_CONNECT_TIMEOUT_SECONDS, DEFAULT_SOCKET_TIMEOUT_SECONDS);
    }

    // package-private for tests: the default retry policy with 1 ms waits, so
    // a test of a failure that exhausts the retries does not wait ~37 s.
    static ScimClient withoutBackoff(ComponentModel model, KeycloakSession session) {
        return new ScimClient(model, session, new ScimAuthHeaders(model, session),
            retryConfig(10, IntervalFunction.of(1), Duration.ofMillis(1)),
            DEFAULT_REQUEST_TIMEOUT_SECONDS, DEFAULT_CONNECT_TIMEOUT_SECONDS, DEFAULT_SOCKET_TIMEOUT_SECONDS);
    }

    // package-private for tests: inject an explicit token source.
    ScimClient(ComponentModel model, KeycloakSession session, OAuthClientCredentialsTokenSource tokenSource) {
        this(model, session, new ScimAuthHeaders(model, tokenSource), defaultRetryConfig(),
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
     * A client for one page of a sync run. It uses {@link #syncRetryConfig()}:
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
        return new ScimClient(model, session, new ScimAuthHeaders(model, session), syncRetryConfig(),
            SYNC_PAGE_REQUEST_TIMEOUT_SECONDS, SYNC_PAGE_CONNECT_TIMEOUT_SECONDS,
            SYNC_PAGE_SOCKET_TIMEOUT_SECONDS);
    }

    /**
     * A client for a call made inside a person's request: an admin or account
     * event. The person waits for the call, so it gets the sync page's small
     * budget: three attempts, two backoff waits (500ms + 750ms), a 1-second
     * pool-lease wait, a 3-second connect and a 10-second read.
     *
     * <p>Against a server that answers 5xx, the call gives up after about 1.3
     * seconds. Against a server that does not answer, the normal worst case is
     * about 43 seconds; see {@link #forSyncPage} for what can push it further.
     * The 10 attempts and 30-second timeouts of the default client would make
     * the person wait about 37 seconds, or several minutes.
     *
     * <p>A server slower than 10 seconds per write now fails the call. Under
     * {@code admin-on-failure=keep-change} the change still saves, and the next sync
     * sends it. Under {@code always} or {@code critical-only}, such a failure
     * rolls the person's change back.
     */
    static ScimClient forInteractive(ComponentModel model, KeycloakSession session) {
        return new ScimClient(model, session, new ScimAuthHeaders(model, session), syncRetryConfig(),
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
        return new ScimClient(model, session, new ScimAuthHeaders(model, session), syncRetryConfig(),
            DEFAULT_REQUEST_TIMEOUT_SECONDS, DEFAULT_CONNECT_TIMEOUT_SECONDS,
            DEFAULT_SOCKET_TIMEOUT_SECONDS);
    }

    /** Retry policy for background calls, which no person waits for. */
    static RetryConfig defaultRetryConfig() {
        return retryConfig(10, IntervalFunction.ofExponentialBackoff(), DEFAULT_RETRY_AFTER_CAP);
    }

    /** Retry policy for every part of a sync: three attempts instead of the default ten. */
    static RetryConfig syncRetryConfig() {
        return retryConfig(3, syncInterval(), SYNC_RETRY_AFTER_CAP);
    }

    // The longest wait that a Retry-After header can ask for. A background
    // call holds a lane thread while it waits; a sync or interactive call
    // must fit its time budget, and a person may wait for it.
    static final Duration DEFAULT_RETRY_AFTER_CAP = Duration.ofSeconds(30);
    static final Duration SYNC_RETRY_AFTER_CAP = Duration.ofSeconds(5);

    /**
     * The wait before the next attempt: the backoff, or the server's
     * {@code Retry-After} if it is longer. The {@code Retry-After} wait is
     * capped at {@code cap}. Each wait uses one attempt of the budget.
     */
    // package-private for tests
    static IntervalBiFunction<Object> retryAfterInterval(IntervalFunction backoff, Duration cap) {
        return (attempt, outcome) -> {
            long wait = backoff.apply(attempt);
            if (outcome != null && outcome.isRight()
                    && outcome.get() instanceof WireResult<?> result && result.retryAfter() != null) {
                wait = Math.max(wait, Math.min(result.retryAfter().toMillis(), cap.toMillis()));
            }
            return wait;
        };
    }

    // package-private for tests
    static IntervalFunction syncInterval() {
        // Backoff starts at 500ms and multiplies by 1.5, capped at 5s. At
        // three attempts there are two waits: 500ms and 750ms. Neither
        // reaches the cap. The cap stays as a ceiling in case the attempt
        // count rises later.
        return IntervalFunction.ofExponentialBackoff(Duration.ofMillis(500), 1.5, Duration.ofSeconds(5));
    }

    // package-private for tests
    static RetryConfig retryConfig(int maxAttempts, IntervalFunction interval, Duration retryAfterCap) {
        return RetryConfig.custom()
            .maxAttempts(maxAttempts)
            .intervalBiFunction(retryAfterInterval(interval, retryAfterCap))
            // The transport throws WireIOException for every I/O fault, a
            // timeout included, and all of them retry.
            //
            // An HTTP error response does not throw; it comes back as a
            // WireResult. The result predicate retries the transient ones
            // (429 and any 5xx but 501 — see isRetryableStatus). See
            // ScimResilienceIT#serverErrorIsRetriedAndEventuallySucceeds.
            .retryExceptions(WireIOException.class)
            .retryOnResult(result ->
                result instanceof WireResult<?> wire && isRetryableStatus(wire.status()))
            .build();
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

    // 429 (rate-limited) and any 5xx but 501 are transient; retry with backoff.
    // 501 means the server does not implement the request, so a retry cannot help.
    // 401/403 are deliberately excluded — sendWithAuthRefresh handles those
    // (token re-mint + one retry), and this retry runs inside that wrapper.
    // package-private for tests
    static boolean isRetryableStatus(int status) {
        return status == 429 || (status >= 500 && status != 501);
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

    private WireTransport transport() {
        if (transport == null) {
            transport = new KeycloakWireTransport(session, scimApplicationBaseUrl, auth.headers());
        }
        return transport;
    }

    /** Sends one request, with no retry and no token refresh. */
    private <T extends ResourceNode> WireResult<T> send(WireRequest request, Class<T> type) {
        return ScimWire.parse(request, transport().send(request, timeouts), type);
    }

    /**
     * Sends a request with {@code retry}, inside the token refresh. The
     * request is built again for each attempt, so a fault while it is built
     * is handled the same way as a fault while it is sent.
     */
    private <T extends ResourceNode> WireResult<T> sendRetried(
            String resource, String operation, Retry retry, Supplier<WireRequest> request, Class<T> type) {
        return timed(resource, operation, () -> retry.executeSupplier(() -> send(request.get(), type)));
    }

    /**
     * Runs {@code send} inside the token refresh, and records one timer
     * sample for it. A metrics fault never stops the send.
     */
    private <R extends WireResult<?>> R timed(String resource, String operation, Supplier<R> send) {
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

    private List<ScimResource> findMappingsForCreate(Adapter<?, ?> adapter) {
        requireNotSkipped(adapter, "create");
        return adapter.query("findById", adapter.getId()).getResultList();
    }

    private boolean skipAmbiguousCreate(Adapter<?, ?> adapter, List<ScimResource> existing) {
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
        return new ProvisioningOutcome(true, null);
    }

    // POSTs the resource to the SCIM target and returns the raw response. Shared
    // by create() (which then persists the mapping in the caller's transaction)
    // and provisionGroupForMembership() (which persists in a nested transaction
    // under a lock). Does NOT touch the mapping table — persistence is the
    // caller's concern.
    private <S extends ResourceNode> WireResult<S> postResource(Adapter<?, S> adapter) {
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
                    () -> ScimWire.create(adapter.getSCIMEndpoint(), adapter.toSCIM(false)),
                    adapter.getResourceClass());
            } catch (RuntimeException e) {
                span.recordError(e);
                throw classifyCrudFailure("create " + adapter.getId(), e);
            }
            span.setHttpStatus(response.status());
            return response;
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
    private void purgeDeactivatedTombstones(Adapter<?, ?> adapter) {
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
                "create " + adapter.getId() + ": " + response.detail());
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
    private boolean adoptOnConflict(Adapter<?, ?> adapter) {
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
                WireResult<S> response;
                boolean recreated = false;
                try {
                    response = sendRetried(adapter.getType(), "replace", retry,
                        () -> usePatch
                            ? ScimWire.patch(endpoint, externalId, patches == null ? adapter.toPatch() : patches.get(0))
                            : ScimWire.replace(endpoint, externalId, adapter.toSCIM(false)),
                        type);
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
                                send(ScimWire.create(endpoint, adapter.toSCIM(false)), type);
                            if (createResponse.isOk()) {
                                applyRecreate(adapter, resource, createResponse);
                                recreated = true;
                            }
                            response = createResponse;
                        }
                    }
                    if (!response.isOk()) {
                        throw new InvalidResponseFromScimEndpointException(
                            response.status(),
                            "replace " + adapter.getId() + ": " + response.detail());
                    }
                }
                // A re-create sent all members in its POST.
                if (patches != null && patched && !recreated) {
                    for (var patch : patches.subList(1, patches.size())) {
                        WireResult<S> more;
                        try {
                            more = sendRetried(adapter.getType(), "replace", retry,
                                () -> ScimWire.patch(endpoint, externalId, patch), type);
                        } catch (RuntimeException e) {
                            span.recordError(e);
                            throw classifyCrudFailure("replace " + adapter.getId(), e);
                        }
                        if (!more.isOk()) {
                            throw new InvalidResponseFromScimEndpointException(more.status(),
                                "replace " + adapter.getId() + " (more members): " + more.detail());
                        }
                    }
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
                        "delete " + id + ": " + response.detail());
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
                                "deactivate (get) " + adapter.getId() + ": " + getResponse.detail());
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
                        "deactivate " + adapter.getId() + ": " + response.detail());
                }
                markDeactivated(mapping, adapter.getId(), "set active:false");
            } catch (NoResultException e) {
                span.recordError(e);
                LOGGER.warnf("Failed to deactivate resource %s, scim mapping not found", adapter.getId());
            }
        }
    }

    /** Flags the (managed) mapping row; flushes with the surrounding transaction. */
    private void markDeactivated(ScimResource mapping, String kcId, String reason) {
        mapping.setDeactivatedAt(System.currentTimeMillis());
        LOGGER.infof("SCIM user %s deactivated (%s); mapping retained", kcId, reason);
    }

    /**
     * Propagates a single group-membership change as a minimal SCIM PATCH —
     * one member ADD or REMOVE — rather than re-sending the entire member list
     * via {@link #replace}. Only the {@code GROUP_MEMBERSHIP} event path uses
     * this; group attribute changes still go through {@code replace}.
     *
     * <p>When {@code groups-update-method} is put (the remote doesn't support
     * PATCH), this falls back to a full {@code replace} so behaviour is
     * unchanged for those deployments. A missing group or user mapping (e.g.
     * the user was never synced) is logged and skipped, mirroring {@link #delete}.
     *
     * @return {@code true} if applied; {@code false} if it couldn't be applied this
     *     import because the group or user mapping isn't committed yet (lazy-import
     *     lag), or because the fallback replace pushed nothing. An excluded group
     *     counts as applied: there is nothing to push and nothing to retry.
     *     {@code false} is the self-heal signal — the caller retries next
     *     import — so hard failures throw rather than return it.
     * @throws ScimPropagationException on a hard failure (non-2xx after retries, or
     *     a transport-level failure, both transient).
     */
    public boolean patchGroupMembership(
            AdapterFactory<GroupModel, Group, GroupAdapter> factory,
            String groupId, String userId, boolean isAdd) {

        if (!isGroupMembershipDeltaEnabled()) {
            var group = session.groups().getGroupById(
                    session.getContext().getRealm(), groupId);
            // groups-update-method=put propagates a membership change via a full-group
            // `replace` (PUT the whole member list). For a FEDERATED (non-local)
            // group, building that list enumerates the group's members and can
            // re-import any not-yet-imported member (re-import loop). Local groups
            // enumerate already-local members and are safe. So skip the replace
            // for a federated group — membership for federated groups requires
            // groups-update-method=patch (see docs/ldap-federation-support.md).
            if (group == null || !StorageId.isLocalStorage(group.getId())) {
                if (group != null) {
                    LOGGER.warnf("Skipping membership change for federated group %s: "
                            + "groups-update-method=put cannot propagate it without a re-import "
                            + "loop; requires groups-update-method=patch", groupId);
                }
                return true;
            }
            var groupAdapter = getAdapter(factory);
            boolean pushed = replaceBody(groupAdapter, () -> groupAdapter.apply(group));
            // The two results answer different questions. The replace says
            // whether it pushed. This method says whether the membership is
            // handled, and the caller retries when it is not. An excluded
            // group has nothing to push and nothing to retry, so it is
            // handled. Any other empty push leaves the membership behind, and
            // the next import must try again.
            if (!pushed && Boolean.TRUE.equals(groupAdapter.skip)) {
                return true;
            }
            return pushed;
        }

        var adapter = getAdapter(factory);
        // The PATCH below is built from the stored mapping, so check the group's
        // exclusions (scim-skip, groups-name-regex, groups-under) here. An
        // excluded group has nothing to send and nothing to retry.
        var group = session.groups().getGroupById(session.getContext().getRealm(), groupId);
        if (group != null) {
            adapter.applyForProvisioning(group);
            if (Boolean.TRUE.equals(adapter.skip)) {
                LOGGER.debugf("Skipping membership patch: group %s is excluded from propagation", groupId);
                return true;
            }
        }
        try (var span = TRACING.startSpan(
                isAdd ? "scim.group.member.add" : "scim.group.member.remove",
                "Group", scimApplicationBaseUrl)) {
            try {
                adapter.setId(groupId);
                var groupMapping = adapter.query("findById", groupId).getSingleResult();
                adapter.apply(groupMapping);

                var userMapping = adapter.query("findById", userId, "User").getSingleResult();
                String userExternalId = userMapping.getExternalId();
                String endpoint = adapter.getSCIMEndpoint();
                String groupExternalId = adapter.getExternalId();

                var retry = registry.retry("patchMembership");
                WireResult<Group> response;
                try {
                    response = sendRetried("Group", isAdd ? "group_member_add" : "group_member_remove",
                        retry, () -> ScimWire.patch(
                            endpoint, groupExternalId, adapter.toMembershipPatch(userExternalId, isAdd)),
                        Group.class);
                } catch (RuntimeException e) {
                    // Scopes ONLY the send, so the non-2xx throw below (a sibling
                    // statement) is not caught and re-classified here, and the
                    // lazy-lag NoResultException from the earlier getSingleResult
                    // calls falls through to the outer catch. Don't widen this.
                    span.recordError(e);
                    throw classifyCrudFailure("patch membership " + groupId + "/" + userId, e);
                }

                span.setHttpStatus(response.status());
                if (!response.isOk()) {
                    throw new InvalidResponseFromScimEndpointException(
                        response.status(),
                        "PATCH membership group " + groupId + " / user " + userId
                            + ": " + response.detail());
                }
                return true;
            } catch (NoResultException e) {
                span.recordError(e);
                LOGGER.infof("Skipping membership patch: no SCIM mapping for group %s or user %s",
                        groupId, userId);
                // Direction-aware: a REMOVE with no mapping has nothing to remove
                // (applied → true), but an ADD with no mapping did NOT propagate
                // (e.g. the user's SCIM mapping isn't committed yet — the lazy-import
                // lag), so report not-applied so the caller retries on a later import.
                return !isAdd;
            }
        }
    }

    /** Whether this component collects membership changes in the group lane. */
    public boolean coalescesGroups() {
        return ScimSettings.of(model).groupsCoalesceSeconds() > 0;
    }

    /**
     * The membership changes that one batch sends: the state at send time.
     * A member gets an add, and a non-member gets a remove. Keycloak fires a
     * join only for a user who is not a direct member. So when the first
     * change of a user is a join, the user was not a member before the batch.
     * If the user is still not a member, the server needs nothing.
     *
     * <p>A leave can fire for a user who was not a direct member, so a first
     * leave says nothing about the state before. That user always gets the
     * state.
     *
     * @param membersNow the users of the batch that are members now
     * @return the users to add (key true) and to remove (key false), in the order of their first change
     */
    static Map<Boolean, List<String>> membershipDelta(List<ScimGroupLane.Item> items, Set<String> membersNow) {
        var firstIsAdd = new LinkedHashMap<String, Boolean>();
        items.forEach(item -> firstIsAdd.putIfAbsent(item.userId(), item.isAdd()));
        var delta = Map.<Boolean, List<String>>of(true, new ArrayList<>(), false, new ArrayList<>());
        firstIsAdd.forEach((userId, firstAdd) -> {
            if (membersNow.contains(userId)) {
                delta.get(true).add(userId);
            } else if (!firstAdd) {
                delta.get(false).add(userId);
            }
        });
        return delta;
    }

    /** The users of {@code userIds} that are direct members of the group in the database. */
    private Set<String> membersNow(String groupId, Collection<String> userIds) {
        return new HashSet<>(getEM().createQuery(
                "select m.user.id from UserGroupMembershipEntity m where m.groupId = :groupId and m.user.id in :ids",
                String.class)
            .setParameter("groupId", groupId)
            .setParameter("ids", userIds)
            .getResultList());
    }

    /**
     * Sends one batch of membership changes to one group: the state that the
     * database has now. {@code put} sends one PUT. {@code patch} sends PATCH
     * requests of at most {@code groups-patch-batch-size} members.
     *
     * <p>A group whose members Keycloak reads from LDAP has members that the
     * database does not show. Its changes go out one at a time, in order, as
     * without the lane.
     *
     * @throws ScimPropagationException on a 429, a 5xx, or a transport failure after the retries
     */
    void sendMembershipBatch(AdapterFactory<GroupModel, Group, GroupAdapter> factory, String groupId,
            List<ScimGroupLane.Item> items) {
        var realm = session.getContext().getRealm();
        var group = session.groups().getGroupById(realm, groupId);
        if (group == null) {
            LOGGER.debugf("SCIM group lane: group %s is gone; its membership changes are dropped", groupId);
            return;
        }
        if (GroupAdapter.membersInLdap(realm, group)) {
            for (var item : items) {
                patchGroupMembership(factory, groupId, item.userId(), item.isAdd());
            }
            return;
        }
        var adapter = getAdapter(factory);
        adapter.applyForProvisioning(group);
        if (Boolean.TRUE.equals(adapter.skip)) {
            return;
        }
        var delta = membershipDelta(items,
            membersNow(groupId, items.stream().map(ScimGroupLane.Item::userId).distinct().toList()));
        if (delta.get(true).isEmpty() && delta.get(false).isEmpty()) {
            return;
        }
        if (!isGroupMembershipDeltaEnabled()) {
            // The same rule as patchGroupMembership: a PUT of a federated group can re-import its members.
            if (!StorageId.isLocalStorage(groupId)) {
                LOGGER.warnf("Skipping membership change for federated group %s: "
                        + "groups-update-method=put cannot propagate it without a re-import "
                        + "loop; requires groups-update-method=patch", groupId);
                return;
            }
            var putAdapter = getAdapter(factory);
            replaceBody(putAdapter, () -> putAdapter.apply(group));
            return;
        }
        var groupMapping = adapter.query("findById", groupId).getResultList();
        if (groupMapping.isEmpty()) {
            LOGGER.infof("SCIM group lane: group %s has no mapping; the next sync sends it", groupId);
            return;
        }
        adapter.apply(groupMapping.get(0));
        var ops = new ArrayList<Map.Entry<String, Boolean>>();
        delta.forEach((isAdd, userIds) -> userIds.forEach(userId -> {
            var userMapping = adapter.query("findById", userId, "User").getResultList();
            if (userMapping.isEmpty()) {
                LOGGER.infof("SCIM group lane: user %s has no mapping; the next sync sends its membership", userId);
            } else {
                ops.add(Map.entry(userMapping.get(0).getExternalId(), isAdd));
            }
        }));
        int size = ScimSettings.of(model).groupsPatchBatchSize();
        for (int from = 0; from < ops.size(); from += size) {
            if (!sendMembershipChunk(adapter, ops.subList(from, Math.min(ops.size(), from + size)))) {
                return;
            }
        }
    }

    /**
     * Sends one PATCH for some members. RFC 7644 makes a PATCH atomic, so one
     * unknown member can fail it with 400 or 409. Then each member goes in a
     * request of its own, and a member that still fails is logged and skipped.
     *
     * @param ops remote user IDs, true to add and false to remove
     * @return false when the group is gone on the server, so the batch stops
     */
    private boolean sendMembershipChunk(GroupAdapter adapter, List<Map.Entry<String, Boolean>> ops) {
        var response = sendMembershipPatch(adapter, ops);
        int status = response.status();
        if (response.isOk()) {
            return true;
        }
        if (status == 404) {
            LOGGER.warnf("SCIM group lane: group %s is gone on the server; its membership changes are dropped",
                adapter.getId());
            return false;
        }
        if (status != 400 && status != 409) {
            throw new InvalidResponseFromScimEndpointException(status,
                "PATCH members of group " + adapter.getId() + ": " + response.detail());
        }
        if (ops.size() == 1) {
            LOGGER.warnf("SCIM group lane: the server rejected the %s of one member of group %s (%d): %s",
                ops.get(0).getValue() ? "add" : "remove", adapter.getId(), status, response.detail());
            return true;
        }
        LOGGER.infof("SCIM group lane: the server rejected a PATCH of %d members of group %s (%d); "
            + "sending them one at a time", ops.size(), adapter.getId(), status);
        for (var op : ops) {
            if (!sendMembershipChunk(adapter, List.of(op))) {
                return false;
            }
        }
        return true;
    }

    /** The response after the retries. */
    private WireResult<Group> sendMembershipPatch(GroupAdapter adapter, List<Map.Entry<String, Boolean>> ops) {
        var adds = ops.stream().filter(Map.Entry::getValue).map(Map.Entry::getKey).toList();
        var removes = ops.stream().filter(op -> !op.getValue()).map(Map.Entry::getKey).toList();
        String endpoint = adapter.getSCIMEndpoint();
        String groupExternalId = adapter.getExternalId();
        try (var span = TRACING.startSpan("scim.group.member.batch", "Group", scimApplicationBaseUrl)) {
            WireResult<Group> response;
            try {
                response = sendRetried("Group", "group_member_batch", registry.retry("patchMembership"),
                    () -> ScimWire.patch(endpoint, groupExternalId, GroupAdapter.membershipPatch(adds, removes)),
                    Group.class);
            } catch (RuntimeException e) {
                span.recordError(e);
                throw classifyCrudFailure("patch members of group " + adapter.getId(), e);
            }
            span.setHttpStatus(response.status());
            return response;
        }
    }

    /**
     * Ensures a federated user's membership in one group is reflected in SCIM:
     * the SCIM group exists, and the user is a member. Used by the LDAP-import
     * path.
     *
     * <p>Returns whether the membership is now propagated: {@code true} when the
     * member-add applied (or the group already had it), or the group is excluded
     * from propagation (nothing to send, nothing to retry), {@code false} when it
     * could not be propagated this import — the local group is missing, or the
     * add hit the lazy-import lag (the user's SCIM mapping isn't committed yet).
     * The caller uses this to track the propagated-group set and to retry a
     * {@code false} on a later import, rather than re-asserting every membership
     * on every import.
     *
     * <p>{@link #provisionGroupForMembership} short-circuits once the group has a
     * local mapping, and the member-add is a single-member delta PATCH.
     * Provisioning is deliberately <em>member-less</em> — it must not enumerate
     * the group's members, because on a federated group that re-imports every
     * member and re-fires {@code onImportUserFromLDAP} (an unbounded re-import
     * loop).
     *
     * <p>When {@code groups-update-method=put}, {@link #patchGroupMembership} falls
     * back to a full {@code replace} that itself provisions the group and the
     * membership, so the explicit member-less provisioning is redundant and
     * skipped. NOTE: that {@code replace} path <em>does</em> enumerate members
     * (via {@code GroupAdapter.apply(GroupModel)}), so the re-import loop can
     * still occur on the non-default {@code groups-update-method=put} path — a known
     * residual (see docs/roadmap.md). A missing local group is logged and skipped.
     *
     * @return {@code true} when the membership is now propagated; {@code false}
     *     when it could not be propagated this import (the local group is missing,
     *     or the add hit the lazy-import lag) — the caller should retry on a later
     *     import.
     * @throws ScimPropagationException on a hard failure propagated from
     *     {@link #patchGroupMembership} (non-2xx after retries, or transport-level).
     */
    public boolean ensureGroupMembership(
            AdapterFactory<GroupModel, Group, GroupAdapter> factory,
            String groupId, String userId) {
        var group = session.groups().getGroupById(session.getContext().getRealm(), groupId);
        if (group == null) {
            LOGGER.infof("Skipping membership ensure: group %s not found locally", groupId);
            return false;
        }
        if (isGroupMembershipDeltaEnabled()) {
            provisionGroupForMembership(factory, group);
        }
        return this.patchGroupMembership(factory, groupId, userId, true);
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
                userReplaces.add(new PendingReplace(user, mapping, hash, mapping.getBodyHash()));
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
    private boolean replaceAndStoreHash(Adapter<?, ?> adapter, ScimResource mapping, String hash,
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
    private static RefreshOutcome pushCounted(String id, String branch, BooleanSupplier push,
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
    private static RefreshOutcome countFailure(String id, ScimPropagationException e,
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

    /**
     * One user replace that waits in the batch: the applied adapter, its
     * mapping row, its new body hash, and the stored hash when it went into
     * the batch. The hash write only succeeds if the stored hash is still
     * {@code hashBefore}.
     */
    record PendingReplace(UserAdapter adapter, ScimResource mapping, String hash, String hashBefore) {}

    /**
     * Turns on {@code users-bulk-replace} for this client: {@link #refreshOne}
     * keeps the user replaces and sends them in /Bulk requests of at most
     * {@code batchSize} operations. The caller must call
     * {@link #flushUserReplaces} before its transaction ends.
     *
     * <p>The server's /ServiceProviderConfig decides first: a server that
     * says it has no /Bulk gets single requests, and its maxOperations caps
     * the batch.
     */
    void batchUserReplaces(int batchSize) {
        var bulk = serverCapabilities();
        if (!bulk.tryBulk()) {
            LOGGER.debugf("SCIM server of component %s has no /Bulk; replaces go one at a time", model.getId());
            return;
        }
        userReplaceBatchSize = bulk.batchSize(batchSize);
        userReplaces = new ArrayList<>(userReplaceBatchSize);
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

    /**
     * For the connection test: one read of /ServiceProviderConfig, with auth
     * and the token refresh, but no retry and no cache.
     */
    WireResult<ObjectNode> readServiceProviderConfig() {
        var request = ScimWire.serviceProviderConfig();
        return timed("ServiceProviderConfig", "read",
            () -> ScimWire.parse(request, transport().send(request, timeouts), ObjectNode.class));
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

    /** Counts one operation of a /Bulk response. A metrics fault never stops the sync. */
    private void recordBulkOperation(String operation, Integer status) {
        try {
            var realm = session.getContext().getRealm();
            ScimMetrics.recordBulkOperation(realm == null ? "" : realm.getName(), model.getId(), "User",
                operation, status == null ? "missing" : ScimMetrics.outcome(status));
        } catch (RuntimeException e) {
            LOGGER.debug("Cannot record the SCIM bulk operation metric", e);
        }
    }

    /**
     * A /Bulk request got 404, 405 or 501. Remembers it, so the next batches
     * of this component skip /Bulk until the cache entry ends.
     *
     * @return true when the status means the server has no /Bulk
     */
    private boolean rememberNoBulk(int status) {
        if (!ServerCapabilities.meansNoBulk(status)) {
            return false;
        }
        ServerCapabilities.markNone(model.getId(), scimApplicationBaseUrl);
        return true;
    }

    /**
     * Sends the user replaces that wait in the batch in one /Bulk request,
     * and counts the result of each one. A failed operation does not drop the
     * others. Only an operation that succeeded stores its body hash.
     *
     * @return STOP if any user says stop, THROTTLED if all were throttled,
     *     else CONTINUE. DEFERRED when the batch is empty, so an empty
     *     batch does not break a throttle streak.
     */
    RefreshOutcome flushUserReplaces(SynchronizationResult syncRes, SyncErrorPolicy policy) {
        if (userReplaces == null || userReplaces.isEmpty()) {
            return RefreshOutcome.DEFERRED;
        }
        var batch = List.copyOf(userReplaces);
        userReplaces.clear();
        boolean usePatch = usesPatch("User");
        var operations = new ArrayList<BulkRequestOperation>(batch.size());
        for (var p : batch) {
            p.adapter().apply(p.mapping()); // the body carries the remote id, as on the single path
            operations.add(BulkRequestOperation.builder()
                .method(usePatch ? HttpMethod.PATCH : HttpMethod.PUT)
                .bulkId(p.adapter().getId())
                .path("/Users/" + p.adapter().getExternalId())
                .data((usePatch ? p.adapter().toPatch() : p.adapter().toSCIM(false)).toString())
                .build());
        }
        var indexes = java.util.stream.IntStream.range(0, batch.size()).boxed().toList();
        var parts = serverCapabilities().payloadParts(indexes,
            i -> ServerCapabilities.bytes(operations.get(i).toString()));
        if (parts.size() == 1) {
            return flushReplacePart(batch, operations, syncRes, policy);
        }
        var outcomes = new ArrayList<RefreshOutcome>();
        for (var part : parts) {
            int from = part.getFirst();
            int to = part.getLast() + 1;
            var outcome = flushReplacePart(batch.subList(from, to), operations.subList(from, to), syncRes, policy);
            outcomes.add(outcome);
            if (outcome == RefreshOutcome.STOP) {
                break;
            }
        }
        return outcomes.contains(RefreshOutcome.STOP) ? RefreshOutcome.STOP
            : outcomes.stream().allMatch(o -> o == RefreshOutcome.THROTTLED) ? RefreshOutcome.THROTTLED
            : RefreshOutcome.CONTINUE;
    }

    /**
     * Sends one /Bulk request of user replaces, and handles the result of
     * each one. A part after a refused request finds the "no /Bulk" mark and
     * sends its users one at a time.
     */
    private RefreshOutcome flushReplacePart(List<PendingReplace> batch, List<BulkRequestOperation> operations,
            SynchronizationResult syncRes, SyncErrorPolicy policy) {
        if (!serverCapabilities().tryBulk()) {
            return combine(batch, true, p -> replaceOne(p, syncRes, policy));
        }
        var request = ScimWire.bulk(BulkRequest.builder().bulkRequestOperation(operations).build());
        var retry = registry.retry("bulkReplace");
        WireResult<BulkResponse> response;
        try (var span = TRACING.startSpan("scim.bulkReplace", "User", scimApplicationBaseUrl)) {
            try {
                response = timed("User", "bulk_replace", () -> retry.executeSupplier(
                    () -> ScimWire.parse(request, transport().send(request, timeouts), BulkResponse.class)));
                span.setHttpStatus(response.status());
            } catch (RuntimeException e) {
                span.recordError(e);
                var failure = classifyCrudFailure("bulk replace", e);
                return combine(batch, false, p -> countFailure(p.adapter().getId(), failure, syncRes, policy));
            }
        }
        if (response instanceof WireResult.Rejected<BulkResponse> rejected) {
            int status = rejected.status();
            if (status == 429 || (status >= 500 && status != 501)) {
                var failure = new InvalidResponseFromScimEndpointException(status, "bulk replace: " + rejected.body());
                return combine(batch, false, p -> countFailure(p.adapter().getId(), failure, syncRes, policy));
            }
            // The server has no /Bulk, or the request is too large for it.
            LOGGER.warnf("SCIM /Bulk replace failed with HTTP %d; sending its %d users one at a time",
                status, batch.size());
            if (rememberNoBulk(status)) {
                userReplaces = null; // the rest of this page goes one at a time too
            }
            return combine(batch, true, p -> replaceOne(p, syncRes, policy));
        }
        var bulk = response.resource();
        if (bulk == null) {
            LOGGER.warnf("SCIM /Bulk replace returned HTTP %d with no body; sending its %d users one at a time",
                response.status(), batch.size());
            return combine(batch, true, p -> replaceOne(p, syncRes, policy));
        }
        return combine(batch, false, p -> {
            String id = p.adapter().getId();
            var op = bulk.getByBulkId(id).or(() -> bulk.getBulkResponseOperations().stream()
                .filter(o -> o.getLocation().filter(l -> l.endsWith("/" + p.mapping().getExternalId())).isPresent())
                .findFirst());
            Integer status = op.map(o -> o.getStatus()).orElse(null);
            recordBulkOperation("bulk_replace", status);
            if (status != null && recreatesAfterFailedReplace(status)) {
                // The single path sends the PUT, gets the 404 and re-creates the user.
                return replaceOne(p, syncRes, policy);
            }
            return pushCounted(id, "replace", () -> {
                if (status == null) {
                    throw new InvalidResponseFromScimEndpointException(response.status(),
                        "bulk replace " + id + ": no operation in the response");
                }
                if (status < 200 || status >= 300) {
                    throw new InvalidResponseFromScimEndpointException(status,
                        "bulk replace " + id + ": " + op.get().getResponse().map(Object::toString).orElse(""));
                }
                if (p.hash() != null) {
                    writeBodyHash(p.mapping(), p.mapping().getExternalId(), p.hashBefore(), p.hash());
                }
                return true;
            }, syncRes, policy);
        });
    }

    /**
     * users-bulk-delete: removes users in SCIM /Bulk requests of at most
     * {@code batchSize} operations, capped at the server's maxOperations.
     * Each user gets a DELETE, or with users-removal=deactivate a PATCH that
     * sets active to false. A 2xx or a 404 for an operation removes the
     * mapping, or flags it as deactivated. Any other result keeps the mapping,
     * so the next reconcile tries again.
     *
     * <p>A server with no /Bulk gets one request per user, as without the
     * setting. So does a deactivate with users-update-method=put: it needs
     * a GET of each user first.
     */
    public void removeUsersInBulk(List<String> userIds, int batchSize) {
        boolean deactivate = shouldDeactivate(model, "User");
        var bulk = serverCapabilities();
        if (!bulk.tryBulk() || (deactivate && !usesPatch("User"))) {
            removeOneAtATime(userIds);
            return;
        }
        int size = bulk.batchSize(batchSize);
        for (int from = 0; from < userIds.size(); from += size) {
            removeBatch(userIds.subList(from, Math.min(userIds.size(), from + size)), deactivate);
        }
    }

    private void removeOneAtATime(List<String> userIds) {
        for (String id : userIds) {
            try {
                delete(UserAdapter::new, id);
            } catch (RuntimeException e) {
                LOGGER.warnf(e, "SCIM removal of user %s failed; the next reconcile tries again", id);
            }
        }
    }

    private void removeBatch(List<String> userIds, boolean deactivate) {
        var adapter = getAdapter(UserAdapter::new);
        var rows = new ArrayList<ScimResource>();
        for (String id : userIds) {
            adapter.query("findById", id).getResultList().stream()
                .filter(row -> !deactivate || row.getDeactivatedAt() == null)
                .findFirst().ifPresent(rows::add);
        }
        if (rows.isEmpty()) {
            return;
        }
        String operation = deactivate ? "bulk_deactivate" : "bulk_delete";
        var operations = new ArrayList<BulkRequestOperation>(rows.size());
        for (var row : rows) {
            var op = BulkRequestOperation.builder()
                .method(deactivate ? HttpMethod.PATCH : HttpMethod.DELETE)
                .bulkId(row.getId())
                .path("/Users/" + row.getExternalId());
            if (deactivate) {
                op.data(deactivatePatch().toString());
            }
            operations.add(op.build());
        }
        var indexes = java.util.stream.IntStream.range(0, rows.size()).boxed().toList();
        for (var part : serverCapabilities().payloadParts(indexes,
                i -> ServerCapabilities.bytes(operations.get(i).toString()))) {
            int from = part.getFirst();
            int to = part.getLast() + 1;
            removePart(rows.subList(from, to), operations.subList(from, to), deactivate, operation);
        }
    }

    /** Sends one /Bulk request of user removals, and handles the result of each one. */
    private void removePart(List<ScimResource> rows, List<BulkRequestOperation> operations, boolean deactivate,
            String operation) {
        if (!serverCapabilities().tryBulk()) {
            removeOneAtATime(rows.stream().map(ScimResource::getId).toList());
            return;
        }
        var request = ScimWire.bulk(BulkRequest.builder().bulkRequestOperation(operations).build());
        var retry = registry.retry("bulkDelete");
        WireResult<BulkResponse> response;
        try (var span = TRACING.startSpan("scim.bulkDelete", "User", scimApplicationBaseUrl)) {
            try {
                response = timed("User", operation, () -> retry.executeSupplier(
                    () -> ScimWire.parse(request, transport().send(request, timeouts), BulkResponse.class)));
                span.setHttpStatus(response.status());
            } catch (RuntimeException e) {
                span.recordError(e);
                LOGGER.warnf(e, "SCIM /Bulk removal of %d users failed; the next reconcile tries again", rows.size());
                return;
            }
        }
        if (response instanceof WireResult.Rejected<BulkResponse> rejected) {
            int status = rejected.status();
            if (status == 429 || (status >= 500 && status != 501)) {
                LOGGER.warnf("SCIM /Bulk removal of %d users failed with HTTP %d; the next reconcile tries again: %s",
                    rows.size(), status, rejected.body());
                return;
            }
            // The server has no /Bulk, or the request is too large for it.
            LOGGER.warnf("SCIM /Bulk removal failed with HTTP %d; removing its %d users one at a time",
                status, rows.size());
            rememberNoBulk(status);
            removeOneAtATime(rows.stream().map(ScimResource::getId).toList());
            return;
        }
        var bulkResponse = response.resource();
        if (bulkResponse == null) {
            LOGGER.warnf("SCIM /Bulk removal returned HTTP %d with no body; removing its %d users one at a time",
                response.status(), rows.size());
            removeOneAtATime(rows.stream().map(ScimResource::getId).toList());
            return;
        }
        for (var row : rows) {
            // RFC 7644 makes bulkId optional outside a POST, so match the location too.
            var op = bulkResponse.getByBulkId(row.getId()).or(() -> bulkResponse.getBulkResponseOperations().stream()
                .filter(o -> o.getLocation().filter(l -> l.endsWith("/" + row.getExternalId())).isPresent())
                .findFirst());
            Integer status = op.map(o -> o.getStatus()).orElse(null);
            recordBulkOperation(operation, status);
            if (status != null && (status == 404 || (status >= 200 && status < 300))) {
                if (deactivate) {
                    markDeactivated(row, row.getId(), status == 404 ? "remote already gone (404)" : "bulk");
                } else {
                    getEM().remove(row);
                }
            } else {
                LOGGER.warnf("SCIM /Bulk removal of user %s failed (%s); the next reconcile tries again: %s",
                    row.getId(), status == null ? "no operation in the response" : "HTTP " + status,
                    op.flatMap(o -> o.getResponse()).map(Object::toString).orElse(""));
            }
        }
    }

    private RefreshOutcome replaceOne(PendingReplace p, SynchronizationResult syncRes, SyncErrorPolicy policy) {
        return pushCounted(p.adapter().getId(), "replace",
            () -> replaceAndStoreHash(p.adapter(), p.mapping(), p.hash(), p.hashBefore()), syncRes, policy);
    }

    /**
     * Handles each user of the batch: STOP if any says stop, THROTTLED if all
     * were throttled, else CONTINUE.
     *
     * @param sends true when {@code handle} sends a request. Then a stop ends
     *     the loop, and the users after it are not sent and not counted. The
     *     result of a /Bulk request that was sent is always handled in full.
     */
    private static RefreshOutcome combine(List<PendingReplace> batch, boolean sends,
            Function<PendingReplace, RefreshOutcome> handle) {
        boolean stop = false;
        boolean allThrottled = true;
        for (var p : batch) {
            if (stop && sends) {
                break;
            }
            var outcome = handle.apply(p);
            stop |= outcome == RefreshOutcome.STOP;
            allThrottled &= outcome == RefreshOutcome.THROTTLED;
        }
        return stop ? RefreshOutcome.STOP : allThrottled ? RefreshOutcome.THROTTLED : RefreshOutcome.CONTINUE;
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

    /**
     * @param progress called once per resource, before anything is done with
     *     it. A sync run uses this call to prove it is still alive.
     */
    public <M extends RoleMapperModel, S extends ResourceNode, A extends Adapter<M, S>> void importResources(
            AdapterFactory<M, S, A> factory, SynchronizationResult syncRes, Runnable progress) {
        LOGGER.info("Import");
        try (var ignored = TRACING.startSpan("scim.sync.import", getAdapter(factory).getType(), scimApplicationBaseUrl)) {
            var adapter = getAdapter(factory);
            String endpoint = adapter.getSCIMEndpoint();
            Class<S> resourceClass = adapter.getResourceClass();
            var retry = registry.retry("list");
            int pageSize = ScimSettings.of(model).syncImportPageSize();
            boolean sorted = serverCapabilities().sorts();
            long startIndex = 1;
            while (true) {
                long start = startIndex;
                var request = ScimWire.list(endpoint, start, pageSize, sorted);
                WireResult<ListResponse<S>> response = auth.sendWithAuthRefresh(() -> retry.executeSupplier(
                    () -> ScimWire.parseList(request, transport().send(request, timeouts), resourceClass)),
                    WireResult::status);
                if (!response.isOk() || response.resource() == null) {
                    throw new InvalidResponseFromScimEndpointException(response.status(),
                        "list " + endpoint + " from " + start + ": " + response.detail());
                }
                var page = response.resource();
                int removedBefore = syncRes.getRemoved();
                if (!importListed(factory, page.getListedResources(), syncRes, progress)) {
                    return;
                }
                var next = ScimWire.nextStartIndex(start, page);
                if (next.isEmpty()) {
                    return;
                }
                // DELETE_REMOTE removed resources from this page, so the
                // resources after it moved up by as many places.
                startIndex = next.getAsLong() - (syncRes.getRemoved() - removedBefore);
            }
        }
    }

    /**
     * Holds the import loop, so a test can drive it with a plain list and no
     * endpoint. Reports progress at the top of every iteration, before any
     * branch: the loop leaves most iterations through a {@code continue} on a
     * valid mapping, a tombstone, or an inactive remote user, and the steady
     * state of an import is a valid mapping on every resource, so a report at
     * the end of the body would almost never fire.
     */
    // package-private so a test can drive the loop without an endpoint
    /** @return false when the error policy stops the run */
    <M extends RoleMapperModel, S extends ResourceNode, A extends Adapter<M, S>> boolean importListed(
            AdapterFactory<M, S, A> factory, List<S> resources, SynchronizationResult syncRes, Runnable progress) {
        SyncErrorPolicy policy = SyncErrorPolicy.fromConfig(ScimSettings.of(this.model).syncOnFailure());
        // Declared before the loop so the propagation catch below always has
        // an adapter to read the failed resource's id from.
        A adapter = getAdapter(factory);
        for (var resource : resources) {
            // Report before any branch. A steady-state import is a valid
            // mapping on every resource, and every branch below this line
            // can exit the iteration early, so a later report would never run.
            progress.run();
            try {
                LOGGER.infof("Reconciling remote resource %s", resource);
                adapter = getAdapter(factory);
                adapter.apply(resource);

                var mapping = adapter.getMapping();
                if (mapping != null) {
                    adapter.apply(mapping);
                    if (adapter.entityExists()) {
                        LOGGER.info("Valid mapping found, skipping");
                        continue;
                    } else if (mapping.getDeactivatedAt() != null) {
                        // Deactivation tombstone: the local user is
                        // supposed to be absent. Keep the row so a
                        // returning user gets the same remote id.
                        LOGGER.debugf("Keeping deactivated mapping %s (tombstone)", mapping.getId());
                        continue;
                    } else {
                        LOGGER.info("Delete a dangling mapping");
                        adapter.deleteMapping();
                    }
                }

                var mapped = adapter.tryToMap();
                if (mapped) {
                    LOGGER.info("Matched");
                    adapter.saveMapping();
                } else {
                    if (shouldDeactivate(model, adapter.getType())
                            && resource instanceof User remoteUser
                            && !remoteUser.isActive().orElse(true)) {
                        // Users we deactivated still show up in the
                        // consumer's /Users list, and their local absence
                        // is expected. DELETE_REMOTE would hard-delete our
                        // own tombstone and CREATE_LOCAL would resurrect a
                        // deprovisioned user, so skip both.
                        LOGGER.debugf("Skipping inactive remote user %s under delete-mode=deactivate",
                            resource.getId().orElse("?"));
                        continue;
                    }
                    switch (ScimSettings.of(this.model).syncImportMode()) {
                        case CREATE_LOCAL:
                            LOGGER.info("Create local resource");
                            try {
                                adapter.createEntity();
                                adapter.saveMapping();
                                syncRes.increaseAdded();
                            } catch (Exception e) {
                                LOGGER.error(e);
                            }
                            break;
                        case DELETE_REMOTE:
                            LOGGER.info("Delete remote resource");
                            var deleted = send(ScimWire.delete(adapter.getSCIMEndpoint(), resource.getId().get()),
                                adapter.getResourceClass());
                            if (!deleted.isOk()) {
                                throw new InvalidResponseFromScimEndpointException(deleted.status(),
                                    "delete remote " + resource.getId().get() + ": " + deleted.detail());
                            }
                            syncRes.increaseRemoved();
                            break;
                    }
                }
            } catch (ScimPropagationException e) {
                // More-specific than the generic handler below; must come
                // first or the classified throw would be swallowed there.
                LOGGER.warnf(e, "SCIM sync: resource %s failed (%s)",
                    adapter.getId(), e.getClass().getSimpleName());
                syncRes.increaseFailed();
                if (policy.shouldStopRun(e)) {
                    LOGGER.errorf("SCIM sync aborted after %s on resource %s",
                        e.getClass().getSimpleName(), adapter.getId());
                    return false; // stop the whole import
                }
                // else continue
            } catch (Exception e) {
                LOGGER.error(e);
                e.printStackTrace();
                syncRes.increaseFailed();
            }
        }
        return true;
    }

    /** Aggregated result from a single {@link #bulkCreateUsers} call. */
    public record BulkResult(int created, int skipped, int failed) {
        static final BulkResult EMPTY = new BulkResult(0, 0, 0);
    }

    /** Builds the bulk-create request from (bulkId, json) pairs. Static + package-private = test seam. */
    static BulkRequest assembleBulkCreate(List<String[]> idJsonPairs) {
        var operations = new ArrayList<BulkRequestOperation>(idJsonPairs.size());
        for (var p : idJsonPairs) { // p[0] = bulkId (kcUserId), p[1] = SCIM user JSON
            operations.add(BulkRequestOperation.builder()
                .method(HttpMethod.POST)
                .bulkId(p[0])
                .path("/Users")
                .data(p[1])
                .build());
        }
        return BulkRequest.builder().bulkRequestOperation(operations).build();
    }

    /**
     * Batched user create via SCIM /Bulk. Re-fetches each user by id in THIS worker
     * session (attributes populated post-commit), applies the adapter, skips
     * scim-skip + already-mapped users, POSTs the rest as one bulk request, then
     * persists a mapping for each operation the server accepted. Per-op failures are
     * logged, not fatal to the batch. {@code failOnErrors} is intentionally unset
     * (server attempts every op). Runs inside the lane's worker transaction.
     *
     * <p>A server that has no /Bulk, a 4xx other than 429, a 501, or a 2xx
     * with no body that parses: each user goes on the single create path, as
     * for replaces. A 5xx or a 429 counts each user as failed.
     */
    public BulkResult bulkCreateUsers(List<BulkUserOp> ops) {
        if (ops.isEmpty()) return BulkResult.EMPTY;
        var realm = session.getContext().getRealm();

        var pending = new ArrayList<UserAdapter>(ops.size());
        int skipped = 0, failed = 0;
        for (var op : ops) {
            var user = session.users().getUserById(realm, op.kcUserId());
            if (user == null) { skipped++; continue; }
            var adapter = new UserAdapter(session, model.getId());
            adapter.apply(user);
            if (adapter.skip) { skipped++; continue; }
            var existing = findMappingsForCreate(adapter);
            if (skipAmbiguousCreate(adapter, existing)) {
                skipped++;
                continue;
            }
            if (!existing.isEmpty()) {
                if (existing.getFirst().getDeactivatedAt() != null) {
                    // Today's callers only feed the bulk lane freshly created
                    // users (new KC ids, no mapping), so this shouldn't be
                    // reachable from real LDAP flows. If a flagged mapping does
                    // show up (a future caller, or an overlapping sync),
                    // reactivate it with an individual replace rather than
                    // silently skipping.
                    try {
                        this.replace(UserAdapter::new, user);
                    } catch (ScimPropagationException e) {
                        LOGGER.warnf(e, "Bulk-lane reactivation replace failed for user %s", op.kcUserId());
                        failed++;
                        continue;
                    }
                    // A reactivation is not a bulk create, so count it as skipped.
                }
                skipped++;
                continue;
            }
            pending.add(adapter);
        }
        if (pending.isEmpty()) return new BulkResult(0, skipped, failed);
        if (!serverCapabilities().tryBulk()) {
            return createOneByOne(pending, skipped, failed);
        }

        int created = 0;
        for (var part : serverCapabilities().payloadParts(pending,
                a -> ServerCapabilities.bytes(a.toSCIM(false).toString()) + a.getId().length())) {
            var result = bulkCreatePart(part);
            created += result.created();
            failed += result.failed();
        }
        return new BulkResult(created, skipped, failed);
    }

    /**
     * Sends one /Bulk create of {@code pending}. A part after a refused
     * request finds the "no /Bulk" mark and creates its users one at a time.
     *
     * @return the created and failed users; skipped is always 0
     */
    private BulkResult bulkCreatePart(List<UserAdapter> pending) {
        if (!serverCapabilities().tryBulk()) {
            return createOneByOne(pending, 0, 0);
        }
        int failed = 0;
        var pairs = new ArrayList<String[]>(pending.size());
        for (var a : pending) {
            pairs.add(new String[]{ a.getId(), a.toSCIM(false).toString() });
        }

        var retry = registry.retry("bulkCreate");
        var request = ScimWire.bulk(assembleBulkCreate(pairs));
        WireResult<BulkResponse> response;
        try (var span = TRACING.startSpan("scim.bulkCreate", "User", scimApplicationBaseUrl)) {
            response = timed("User", "bulk_create", () -> retry.executeSupplier(
                () -> ScimWire.parse(request, transport().send(request, timeouts), BulkResponse.class)));
            span.setHttpStatus(response.status());
        }

        if (response instanceof WireResult.Rejected<BulkResponse> rejected) {
            int status = rejected.status();
            if (status == 429 || (status >= 500 && status != 501)) {
                // A single create would fail the same way. The next sync with sync-export creates them.
                LOGGER.warnf("SCIM /Bulk create failed: HTTP %d %s; %d user create(s) lost this round",
                    status, rejected.body(), pending.size());
                return new BulkResult(0, 0, pending.size());
            }
            // The server has no /Bulk, or the request is too large for it.
            LOGGER.warnf("SCIM /Bulk create failed with HTTP %d; sending its %d users one at a time",
                status, pending.size());
            rememberNoBulk(status);
            return createOneByOne(pending, 0, 0);
        }

        var bulk = response.resource();
        if (bulk == null) {
            // Conformant servers return a body on a 2xx /Bulk. Without one, the
            // plugin cannot tell which creates the server applied.
            LOGGER.warnf("SCIM /Bulk create returned HTTP %d with no body that parses; "
                + "sending its %d users one at a time", response.status(), pending.size());
            return createOneByOne(pending, 0, 0);
        }
        int created = 0;
        for (var adapter : pending) {
            var maybe = bulk.getByBulkId(adapter.getId());
            if (maybe.isEmpty()) {
                recordBulkOperation("bulk_create", null);
                failed++;
                LOGGER.warnf("No bulk response op for user %s", adapter.getId());
                continue;
            }
            var rop = maybe.get();
            Integer status = rop.getStatus();
            recordBulkOperation("bulk_create", status);
            var extId = rop.getResourceId();
            if (status != null && status >= 200 && status < 300 && extId.isPresent()) {
                adapter.setExternalId(extId.get());
                adapter.saveMapping();
                purgeDeactivatedTombstones(adapter);
                created++;
            } else if (status != null && status == 409 && adoptInBulk(adapter)) {
                created++;
            } else {
                failed++;
                LOGGER.warnf("Bulk create failed for user %s: status=%s", adapter.getId(), String.valueOf(status));
            }
        }
        return new BulkResult(created, 0, failed);
    }

    /** A 409 operation in a /Bulk create: adopt the server user, as on the single path. */
    private boolean adoptInBulk(UserAdapter adapter) {
        try {
            return adoptOnConflict(adapter);
        } catch (ScimPropagationException e) {
            LOGGER.warnf(e, "Adopt of user %s after a /Bulk 409 failed", adapter.getId());
            return false;
        }
    }

    /**
     * Creates each user on the single path, for a server that has no /Bulk
     * or refused the request. After a failure that a later request would
     * meet too (a 5xx, a 429, or a transport error), the rest of the users
     * count as failed and are not sent. So a server that fails during the
     * fall-back costs one more failed create, not one per user.
     */
    private BulkResult createOneByOne(List<UserAdapter> pending, int skipped, int failed) {
        int created = 0;
        for (int i = 0; i < pending.size(); i++) {
            var adapter = pending.get(i);
            try {
                handleCreateResponse(adapter, postResource(adapter));
                created++;
            } catch (ScimPropagationException e) {
                failed++;
                LOGGER.warnf(e, "Single create of user %s failed after the /Bulk fall-back", adapter.getId());
                if (e.isTransient()) {
                    failed += pending.size() - i - 1;
                    LOGGER.warnf("%d user create(s) lost this round", pending.size() - i - 1);
                    break;
                }
            }
        }
        return new BulkResult(created, skipped, failed);
    }
}
