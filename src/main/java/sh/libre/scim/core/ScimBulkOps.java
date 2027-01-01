package sh.libre.scim.core;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import de.captaingoldfish.scim.sdk.common.constants.enums.HttpMethod;
import de.captaingoldfish.scim.sdk.common.request.BulkRequest;
import de.captaingoldfish.scim.sdk.common.request.BulkRequestOperation;
import de.captaingoldfish.scim.sdk.common.resources.User;
import de.captaingoldfish.scim.sdk.common.response.BulkResponse;
import org.jboss.logging.Logger;
import org.keycloak.storage.user.SynchronizationResult;
import sh.libre.scim.core.exceptions.InvalidResponseFromScimEndpointException;
import sh.libre.scim.core.exceptions.ScimPropagationException;
import sh.libre.scim.jpa.ScimResource;
import sh.libre.scim.wire.ScimWire;
import sh.libre.scim.wire.WireResult;

/**
 * The SCIM /Bulk work of one {@link ScimClient}: user creates, the batched user
 * replaces, and user removals. The batch of user replaces stays on the client.
 */
final class ScimBulkOps {
    private static final Logger LOGGER = ScimClient.LOGGER;
    private static final ScimTracingBridge TRACING = ScimClient.TRACING;

    private final ScimClient client;

    ScimBulkOps(ScimClient client) {
        this.client = client;
    }

    /**
     * One user replace that waits in the batch: the applied adapter, its
     * mapping row, its new body hash, and the stored hash when it went into
     * the batch. The hash write only succeeds if the stored hash is still
     * {@code hashBefore}.
     */
    record PendingReplace(UserAdapter adapter, ScimResource mapping, String hash, String hashBefore) {}

    /**
     * Turns on {@code users-bulk-replace} for this client: {@link ScimClient#refreshOne}
     * keeps the user replaces and sends them in /Bulk requests of at most
     * {@code batchSize} operations. The caller must call
     * {@link #flushUserReplaces} before its transaction ends.
     *
     * <p>The server's /ServiceProviderConfig decides first: a server that
     * says it has no /Bulk gets single requests, and its maxOperations caps
     * the batch.
     */
    void batchUserReplaces(int batchSize) {
        var bulk = client.serverCapabilities();
        if (!bulk.tryBulk()) {
            LOGGER.debugf("SCIM server of component %s has no /Bulk; replaces go one at a time", client.model.getId());
            return;
        }
        client.userReplaceBatchSize = bulk.batchSize(batchSize);
        client.userReplaces = new ArrayList<>(client.userReplaceBatchSize);
    }

    /** Counts one operation of a /Bulk response. A metrics fault never stops the sync. */
    private void recordBulkOperation(String operation, Integer status) {
        recordBulkOperation("User", operation, status);
    }

    private void recordBulkOperation(String resource, String operation, Integer status) {
        try {
            var realm = client.session.getContext().getRealm();
            ScimMetrics.recordBulkOperation(realm == null ? "" : realm.getName(), client.model.getId(), resource,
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
        client.recordServiceProviderConfig(
            ServerCapabilities.markNone(client.model.getId(), client.scimApplicationBaseUrl));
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
        if (client.userReplaces == null || client.userReplaces.isEmpty()) {
            return RefreshOutcome.DEFERRED;
        }
        var batch = List.copyOf(client.userReplaces);
        client.userReplaces.clear();
        boolean usePatch = client.usesPatch("User");
        boolean ifMatch = new ScimReplace(client).sendsIfMatch();
        var operations = new ArrayList<BulkRequestOperation>(batch.size());
        for (var p : batch) {
            p.adapter().apply(p.mapping()); // the body carries the remote id, as on the single path
            var op = BulkRequestOperation.builder()
                .method(usePatch ? HttpMethod.PATCH : HttpMethod.PUT)
                .bulkId(p.adapter().getId())
                .path("/Users/" + p.adapter().getExternalId())
                .data((usePatch ? p.adapter().toPatch() : p.adapter().toSCIM(false)).toString())
                .build();
            if (ifMatch && p.mapping().getVersion() != null) {
                // RFC 7644 3.7: the If-Match of one operation. The String setter takes no quotes.
                op.setVersion(de.captaingoldfish.scim.sdk.common.etag.ETag.parseETag(p.mapping().getVersion()));
            }
            operations.add(op);
        }
        var indexes = java.util.stream.IntStream.range(0, batch.size()).boxed().toList();
        var parts = client.serverCapabilities().payloadParts(indexes,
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
        if (!client.serverCapabilities().tryBulk()) {
            return combine(batch, true, p -> replaceOne(p, syncRes, policy));
        }
        var request = ScimWire.bulk(BulkRequest.builder().bulkRequestOperation(operations).build());
        var retry = client.registry.retry("bulkReplace");
        WireResult<BulkResponse> response;
        try (var span = TRACING.startSpan("scim.bulkReplace", "User", client.scimApplicationBaseUrl)) {
            try {
                response = client.timed("User", "bulk_replace", () -> retry.executeSupplier(
                    () -> ScimWire.parse(request, client.transport().send(request, client.timeouts), BulkResponse.class)));
                span.setHttpStatus(response.status());
            } catch (RuntimeException e) {
                span.recordError(e);
                var failure = ScimClient.classifyCrudFailure("bulk replace", e);
                return combine(batch, false, p -> ScimClient.countFailure(p.adapter().getId(), failure, syncRes, policy));
            }
        }
        if (response instanceof WireResult.Rejected<BulkResponse> rejected) {
            int status = rejected.status();
            if (status == 429 || (status >= 500 && status != 501)) {
                var failure = new InvalidResponseFromScimEndpointException(status, "bulk replace: " + rejected.body());
                return combine(batch, false, p -> ScimClient.countFailure(p.adapter().getId(), failure, syncRes, policy));
            }
            // The server has no /Bulk, or the request is too large for it.
            LOGGER.warnf("SCIM /Bulk replace failed with HTTP %d; sending its %d users one at a time",
                status, batch.size());
            if (rememberNoBulk(status)) {
                client.userReplaces = null; // the rest of this page goes one at a time too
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
            if (status != null && (ScimReplace.recreatesAfterFailedReplace(status) || status == 412)) {
                // The single path gets the 404 and re-creates the user, or gets the 412 and reads the new version.
                return replaceOne(p, syncRes, policy);
            }
            return ScimClient.pushCounted(id, "replace", () -> {
                if (status == null) {
                    throw new InvalidResponseFromScimEndpointException(response.status(),
                        "bulk replace " + id + ": no operation in the response");
                }
                if (status < 200 || status >= 300) {
                    throw new InvalidResponseFromScimEndpointException(status,
                        "bulk replace " + id + ": " + op.get().getResponse().map(Object::toString).orElse(""));
                }
                if (p.hash() != null) {
                    client.writeBodyHash(p.mapping(), p.mapping().getExternalId(), p.hashBefore(), p.hash());
                }
                // shortcut: an answer with no version clears it, so the next write has no If-Match; read it if servers do that.
                var version = op.get().path("version");
                new ScimReplace(client).writeVersion(p.mapping(), version.isTextual() ? version.asText() : null);
                if (client.usesPatch("User")) {
                    // A bulk PATCH is always full, so it is the state of the next diff.
                    new ScimReplace(client).writePatchState(p.mapping(), p.adapter().toPatch());
                }
                return true;
            }, syncRes, policy);
        });
    }

    /**
     * users-bulk-delete and groups-bulk-delete: removes users or groups in
     * SCIM /Bulk requests of at most {@code batchSize} operations, capped at
     * the server's maxOperations. Each one gets a DELETE, or for a user with
     * users-removal=deactivate a PATCH that sets active to false. A 2xx or a
     * 404 for an operation removes the mapping, or flags it as deactivated.
     * Any other result keeps the mapping, so the next reconcile tries again.
     *
     * <p>A server with no /Bulk gets one request for each. So does a user
     * deactivate when the server does not say patch.supported=true and
     * users-update-method is put: the single path then reads each user with
     * a GET, and sends a PUT.
     */
    public void removeInBulk(String type, List<String> ids, int batchSize) {
        boolean deactivate = ScimClient.shouldDeactivate(client.model, type);
        var bulk = client.serverCapabilities();
        // The deactivate is a PATCH of active only, so it needs PATCH, not users-update-method=patch.
        if (!bulk.tryBulk() || (deactivate && !client.usesPatch(type) && !bulk.supportsPatch())) {
            removeOneAtATime(type, ids);
            return;
        }
        int size = bulk.batchSize(batchSize);
        for (int from = 0; from < ids.size(); from += size) {
            removeBatch(type, ids.subList(from, Math.min(ids.size(), from + size)), deactivate);
        }
    }

    private void removeOneAtATime(String type, List<String> ids) {
        for (String id : ids) {
            try {
                if ("Group".equals(type)) {
                    client.delete(GroupAdapter::new, id);
                } else {
                    client.delete(UserAdapter::new, id);
                }
            } catch (RuntimeException e) {
                LOGGER.warnf(e, "SCIM removal of %s %s failed; the next reconcile tries again", type, id);
            }
        }
    }

    private void removeBatch(String type, List<String> ids, boolean deactivate) {
        Adapter<?, ?> adapter = "Group".equals(type)
            ? client.getAdapter(GroupAdapter::new) : client.getAdapter(UserAdapter::new);
        var rows = new ArrayList<ScimResource>();
        for (String id : ids) {
            adapter.query("findById", id).getResultList().stream()
                .filter(row -> !deactivate || row.getDeactivatedAt() == null)
                .findFirst().ifPresent(rows::add);
        }
        if (rows.isEmpty()) {
            return;
        }
        String operation = deactivate ? "bulk_deactivate" : "bulk_delete";
        String path = "/" + adapter.getSCIMEndpoint() + "/";
        var operations = new ArrayList<BulkRequestOperation>(rows.size());
        for (var row : rows) {
            var op = BulkRequestOperation.builder()
                .method(deactivate ? HttpMethod.PATCH : HttpMethod.DELETE)
                .bulkId(row.getId())
                .path(path + row.getExternalId());
            if (deactivate) {
                op.data(ScimClient.deactivatePatch().toString());
            }
            operations.add(op.build());
        }
        var indexes = java.util.stream.IntStream.range(0, rows.size()).boxed().toList();
        for (var part : client.serverCapabilities().payloadParts(indexes,
                i -> ServerCapabilities.bytes(operations.get(i).toString()))) {
            int from = part.getFirst();
            int to = part.getLast() + 1;
            removePart(type, rows.subList(from, to), operations.subList(from, to), deactivate, operation);
        }
    }

    /** Sends one /Bulk request of removals, and handles the result of each one. */
    private void removePart(String type, List<ScimResource> rows, List<BulkRequestOperation> operations,
            boolean deactivate, String operation) {
        String plural = "Group".equals(type) ? "groups" : "users";
        if (!client.serverCapabilities().tryBulk()) {
            removeOneAtATime(type, rows.stream().map(ScimResource::getId).toList());
            return;
        }
        var request = ScimWire.bulk(BulkRequest.builder().bulkRequestOperation(operations).build());
        var retry = client.registry.retry("bulkDelete");
        WireResult<BulkResponse> response;
        try (var span = TRACING.startSpan("scim.bulkDelete", type, client.scimApplicationBaseUrl)) {
            try {
                response = client.timed(type, operation, () -> retry.executeSupplier(
                    () -> ScimWire.parse(request, client.transport().send(request, client.timeouts), BulkResponse.class)));
                span.setHttpStatus(response.status());
            } catch (RuntimeException e) {
                span.recordError(e);
                LOGGER.warnf(e, "SCIM /Bulk removal of %d %s failed; the next reconcile tries again",
                    rows.size(), plural);
                return;
            }
        }
        if (response instanceof WireResult.Rejected<BulkResponse> rejected) {
            int status = rejected.status();
            if (status == 429 || (status >= 500 && status != 501)) {
                LOGGER.warnf("SCIM /Bulk removal of %d %s failed with HTTP %d; the next reconcile tries again: %s",
                    rows.size(), plural, status, rejected.body());
                return;
            }
            // The server has no /Bulk, or the request is too large for it.
            LOGGER.warnf("SCIM /Bulk removal failed with HTTP %d; removing its %d %s one at a time",
                status, rows.size(), plural);
            rememberNoBulk(status);
            removeOneAtATime(type, rows.stream().map(ScimResource::getId).toList());
            return;
        }
        var bulkResponse = response.resource();
        if (bulkResponse == null) {
            LOGGER.warnf("SCIM /Bulk removal returned HTTP %d with no body; removing its %d %s one at a time",
                response.status(), rows.size(), plural);
            removeOneAtATime(type, rows.stream().map(ScimResource::getId).toList());
            return;
        }
        for (var row : rows) {
            // RFC 7644 makes bulkId optional outside a POST, so match the location too.
            var op = bulkResponse.getByBulkId(row.getId()).or(() -> bulkResponse.getBulkResponseOperations().stream()
                .filter(o -> o.getLocation().filter(l -> l.endsWith("/" + row.getExternalId())).isPresent())
                .findFirst());
            Integer status = op.map(o -> o.getStatus()).orElse(null);
            recordBulkOperation(type, operation, status);
            if (status != null && (status == 404 || (status >= 200 && status < 300))) {
                if (deactivate) {
                    client.markDeactivated(row, row.getId(), status == 404 ? "remote already gone (404)" : "bulk");
                } else {
                    client.getEM().remove(row);
                }
            } else {
                LOGGER.warnf("SCIM /Bulk removal of %s %s failed (%s); the next reconcile tries again: %s",
                    type, row.getId(), status == null ? "no operation in the response" : "HTTP " + status,
                    op.flatMap(o -> o.getResponse()).map(Object::toString).orElse(""));
            }
        }
    }

    private RefreshOutcome replaceOne(PendingReplace p, SynchronizationResult syncRes, SyncErrorPolicy policy) {
        return ScimClient.pushCounted(p.adapter().getId(), "replace",
            () -> client.replaceAndStoreHash(p.adapter(), p.mapping(), p.hash(), p.hashBefore()), syncRes, policy);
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
     * (server attempts every op). Runs inside the outbox send transaction.
     *
     * <p>A server that has no /Bulk, a 4xx other than 429, a 501, or a 2xx
     * with no body that parses: each user goes on the single create path, as
     * for replaces. A 5xx or a 429 counts each user as failed.
     */
    public ScimClient.BulkResult bulkCreateUsers(List<String> userIds) {
        if (userIds.isEmpty()) return ScimClient.BulkResult.EMPTY;
        var realm = client.session.getContext().getRealm();

        var pending = new ArrayList<UserAdapter>(userIds.size());
        int skipped = 0, failed = 0;
        for (var userId : userIds) {
            var user = client.session.users().getUserById(realm, userId);
            if (user == null) { skipped++; continue; }
            var adapter = new UserAdapter(client.session, client.model.getId());
            adapter.apply(user);
            if (adapter.skip) { skipped++; continue; }
            var existing = client.findMappingsForCreate(adapter);
            if (client.skipAmbiguousCreate(adapter, existing)) {
                skipped++;
                continue;
            }
            if (!existing.isEmpty()) {
                if (existing.getFirst().getDeactivatedAt() != null) {
                    // The outbox sends only creates here, normally of freshly created
                    // users (new KC ids, no mapping), so this shouldn't be
                    // reachable from real LDAP flows. If a flagged mapping does
                    // show up (a future caller, or an overlapping sync),
                    // reactivate it with an individual replace rather than
                    // silently skipping.
                    try {
                        client.replace(UserAdapter::new, user);
                    } catch (ScimPropagationException e) {
                        LOGGER.warnf(e, "Bulk create: reactivation replace failed for user %s", userId);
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
        if (pending.isEmpty()) return new ScimClient.BulkResult(0, skipped, failed);
        if (!client.serverCapabilities().tryBulk()) {
            return createOneByOne(pending, skipped, failed);
        }

        int created = 0;
        for (var part : client.serverCapabilities().payloadParts(pending,
                a -> ServerCapabilities.bytes(a.toSCIM(false).toString()) + a.getId().length())) {
            var result = bulkCreatePart(part);
            created += result.created();
            failed += result.failed();
        }
        return new ScimClient.BulkResult(created, skipped, failed);
    }

    /**
     * Sends one /Bulk create of {@code pending}. A part after a refused
     * request finds the "no /Bulk" mark and creates its users one at a time.
     *
     * @return the created and failed users; skipped is always 0
     */
    private ScimClient.BulkResult bulkCreatePart(List<UserAdapter> pending) {
        if (!client.serverCapabilities().tryBulk()) {
            return createOneByOne(pending, 0, 0);
        }
        int failed = 0;
        var pairs = new ArrayList<String[]>(pending.size());
        for (var a : pending) {
            pairs.add(new String[]{ a.getId(), a.toSCIM(false).toString() });
        }

        var retry = client.registry.retry("bulkCreate");
        var request = ScimWire.bulk(assembleBulkCreate(pairs));
        WireResult<BulkResponse> response;
        try (var span = TRACING.startSpan("scim.bulkCreate", "User", client.scimApplicationBaseUrl)) {
            response = client.timed("User", "bulk_create", () -> retry.executeSupplier(
                () -> ScimWire.parse(request, client.transport().send(request, client.timeouts), BulkResponse.class)));
            span.setHttpStatus(response.status());
        }

        if (response instanceof WireResult.Rejected<BulkResponse> rejected) {
            int status = rejected.status();
            if (status == 429 || (status >= 500 && status != 501)) {
                // A single create would fail the same way. The next sync with sync-export creates them.
                LOGGER.warnf("SCIM /Bulk create failed: HTTP %d %s; %d user create(s) lost this round",
                    status, rejected.body(), pending.size());
                return new ScimClient.BulkResult(0, 0, pending.size());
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
            // RFC 7644 3.7 gives a create's result only as its location; some servers add an id.
            var extId = rop.getResourceId().or(() -> rop.getLocation().flatMap(ScimBulkOps::idFromLocation));
            if (status != null && status >= 200 && status < 300 && extId.isPresent()) {
                adapter.setExternalId(extId.get());
                adapter.saveMapping();
                client.purgeDeactivatedTombstones(adapter);
                created++;
            } else if (status != null && status == 409 && adoptInBulk(adapter)) {
                created++;
            } else {
                failed++;
                LOGGER.warnf("Bulk create failed for user %s: status=%s", adapter.getId(), String.valueOf(status));
            }
        }
        return new ScimClient.BulkResult(created, 0, failed);
    }

    /** The last path segment of a resource location, or empty when there is none. */
    static java.util.Optional<String> idFromLocation(String location) {
        String path = location.replaceFirst("[?#].*$", "").replaceFirst("/+$", "");
        String id = path.substring(path.lastIndexOf('/') + 1);
        return id.isEmpty() || path.indexOf('/') < 0 ? java.util.Optional.empty() : java.util.Optional.of(id);
    }

    /** A 409 operation in a /Bulk create: adopt the server user, as on the single path. */
    private boolean adoptInBulk(UserAdapter adapter) {
        try {
            return new ScimAdoption(client).adoptOnConflict(adapter);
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
    private ScimClient.BulkResult createOneByOne(List<UserAdapter> pending, int skipped, int failed) {
        int created = 0;
        for (int i = 0; i < pending.size(); i++) {
            var adapter = pending.get(i);
            try {
                client.handleCreateResponse(adapter, client.postResource(adapter));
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
        return new ScimClient.BulkResult(created, skipped, failed);
    }
}
