package sh.libre.scim.core;

import jakarta.persistence.NoResultException;

import java.util.List;
import java.util.function.Function;

import com.fasterxml.jackson.databind.JsonNode;

import de.captaingoldfish.scim.sdk.common.request.PatchOpRequest;
import de.captaingoldfish.scim.sdk.common.resources.Group;
import de.captaingoldfish.scim.sdk.common.resources.ResourceNode;

import org.jboss.logging.Logger;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.utils.KeycloakModelUtils;

import io.github.resilience4j.retry.Retry;

import sh.libre.scim.config.ScimSettings;
import sh.libre.scim.core.exceptions.InconsistentScimMappingException;
import sh.libre.scim.core.exceptions.InvalidResponseFromScimEndpointException;
import sh.libre.scim.core.exceptions.ScimPropagationException;
import sh.libre.scim.core.exceptions.TransientScimMappingException;
import sh.libre.scim.jpa.ScimResource;
import sh.libre.scim.wire.ScimWire;
import sh.libre.scim.wire.WireRequest;
import sh.libre.scim.wire.WireResult;

/**
 * The replace path of one {@link ScimClient}: the PUT or PATCH, If-Match and
 * the 412 handling, the PATCH diff, the chain of group PATCHes, the re-create
 * after a 404, and the stored version.
 */
final class ScimReplace {
    private static final Logger LOGGER = ScimClient.LOGGER;
    private static final ScimTracingBridge TRACING = ScimClient.TRACING;

    private final ScimClient client;

    ScimReplace(ScimClient client) {
        this.client = client;
    }

    /**
     * Whether a failed replace re-creates the resource. Only a 404 means the
     * remote resource is gone. A 400 means the server rejected the body, so a
     * create would not fix it.
     */
    static boolean recreatesAfterFailedReplace(int status) {
        return status == 404;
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
            client.getEM().remove(client.getEM().contains(oldRow) ? oldRow : client.getEM().merge(oldRow));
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
        try (var span = TRACING.startSpan("scim.replace", adapter.getType(), client.scimApplicationBaseUrl)) {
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
                var retry = client.registry.retry("replace");
                // A group with many members goes out in more than one PATCH.
                List<PatchOpRequest> patches = adapter instanceof GroupAdapter group
                    ? group.toPatches(ScimSettings.of(client.model).groupsPatchBatchSize())
                    : null;
                boolean usePatch = client.usesPatch(adapter.getType());
                boolean patched = usePatch;
                String ifMatch = sendsIfMatch() ? resource.getVersion() : null;
                // A user PATCH with users-patch-changed-only sends only what changed since the last one.
                PatchOpRequest userPatch = usePatch && patches == null ? adapter.toPatch() : null;
                String patchState = null;
                if (userPatch != null && ScimSettings.of(client.model).usersPatchChangedOnly()) {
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
                    response = client.sendRetried(adapter.getType(), "replace", retry,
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
                    throw ScimClient.classifyCrudFailure("replace " + adapter.getId(), e);
                }
                if (!response.isOk()) {
                    int statusCode = response.status();
                    if (statusCode == 405 && "Group".equals(adapter.getType()) && !usePatch) {
                        LOGGER.infof("PUT not supported (405) for group %s, falling back to PATCH", adapter.getId());
                        response = client.send(ScimWire.patch(endpoint, externalId, patches.get(0)), type);
                        patched = true;
                    }
                    if (!response.isOk()) {
                        int currentStatus = response.status();
                        if (recreatesAfterFailedReplace(currentStatus)) {
                            LOGGER.infof("Remote resource %s not found (%d), re-creating", adapter.getId(), currentStatus);
                            WireResult<S> createResponse =
                                client.send(ScimWire.create(endpoint, client.createBody(adapter)), type);
                            if (createResponse.isOk()) {
                                applyRecreate(adapter, resource, createResponse);
                                recreated = true;
                                client.sendRemainingMembers(adapter);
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
                            throw ScimClient.classifyCrudFailure("replace " + adapter.getId(), e);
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
                if (!recreated && ScimSettings.of(client.model).ifMatch()) {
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
        return ScimSettings.of(client.model).ifMatch() && client.serverCapabilities().supportsEtag();
    }

    /**
     * Reads the version of a resource after a PATCH whose answer had none.
     * A failed read returns null: the next PATCH then sends no If-Match.
     */
    private String readVersion(Adapter<?, ?> adapter, Retry retry) {
        try {
            var read = client.sendRetried(adapter.getType(), "get", retry,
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
        if (!ScimSettings.of(client.model).ifMatch()) {
            mapping = null;
        }
        String ifMatch = mapping != null && sendsIfMatch() ? mapping.getVersion() : null;
        String endpoint = adapter.getSCIMEndpoint();
        String externalId = adapter.getExternalId();
        WireResult<Group> response = client.sendRetried("Group", op, retry,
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
            Function<String, WireRequest> request) {
        String endpoint = adapter.getSCIMEndpoint();
        String externalId = adapter.getExternalId();
        Class<S> type = adapter.getResourceClass();
        WireResult<S> read = client.sendRetried(adapter.getType(), "get", retry,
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
        var realm = client.session.getContext().getRealm();
        ScimMetrics.recordConflict(realm == null ? "" : realm.getName(), client.model.getId(), adapter.getType());
        LOGGER.warnf("SCIM %s %s changed on the server since the last send (server id %s, version %s, now %s);"
            + " sending the Keycloak state again", adapter.getType(), adapter.getId(), externalId,
            mapping.getVersion(), version);
        mapping.setVersion(version);
        return client.sendRetried(adapter.getType(), "replace", retry, () -> request.apply(version), type);
    }

    /** The {@code meta.version} of a server resource, or null. */
    static String versionOf(JsonNode resource) {
        if (resource == null) {
            return null;
        }
        var version = resource.path("meta").path("version");
        return version.isTextual() && !version.asText().isBlank() ? version.asText() : null;
    }

    /** Only with the setting on, so that a replace writes no extra column by default. */
    void storeVersion(ScimResource mapping, JsonNode resource) {
        if (mapping != null && ScimSettings.of(client.model).ifMatch()) {
            mapping.setVersion(versionOf(resource));
        }
    }

    /**
     * Stores the state of a full user PATCH that a /Bulk replace sent, in a
     * transaction of its own. A failure only logs: the stored state is then
     * older, and the next PATCH sends more than it needs.
     */
    void writePatchState(ScimResource mapping, PatchOpRequest fullPatch) {
        if (!ScimSettings.of(client.model).usersPatchChangedOnly()) {
            return;
        }
        String state = PatchDiff.encode(PatchDiff.stateOf(fullPatch));
        try {
            KeycloakModelUtils.runJobInTransaction(client.session.getKeycloakSessionFactory(), s ->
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
     * own, as {@link ScimClient#writeBodyHash} does. A failure only logs: the next PUT
     * then gets one 412 and reads the resource again.
     */
    void writeVersion(ScimResource mapping, String version) {
        // A server without ETags never gets If-Match, so skip the extra transaction for each user.
        if (!sendsIfMatch()) {
            return;
        }
        try {
            KeycloakModelUtils.runJobInTransaction(client.session.getKeycloakSessionFactory(), s ->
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
    private <S extends ResourceNode> ScimClient.ProvisioningOutcome resolveMappingForUpdate(
            Adapter<?, S> adapter, boolean allowRecovery) {
        boolean recoveryEligible = allowRecovery && "User".equals(adapter.getType())
            && ScimSettings.of(client.model).usersCreateOnUpdate();
        var mapping = findMappingForReplace(adapter, recoveryEligible);
        if (mapping != null) return new ScimClient.ProvisioningOutcome(false, mapping);
        if (!recoveryEligible) throw missingMappingForReplace(adapter);
        return provisionUnmappedUserOnUpdate(adapter);
    }

    /**
     * Provisions an eligible user and returns either state already sent or the
     * mapping found by provisioning's recheck. Failures remain classified errors.
     */
    private <S extends ResourceNode> ScimClient.ProvisioningOutcome provisionUnmappedUserOnUpdate(
            Adapter<?, S> adapter) {
        LOGGER.infof("SCIM mapping recovery started: realm=%s component=%s user=%s",
            client.getRealmId(), client.model.getId(), adapter.getId());
        try {
            // Recheck in case another worker established the mapping after the first lookup.
            var existing = client.findMappingsForCreate(adapter);
            if (existing.size() > 1) {
                throw new InconsistentScimMappingException(
                    "ambiguous SCIM mapping for User " + adapter.getId() + " during recovery");
            }
            var outcome = client.provisionResolved(adapter, existing.isEmpty() ? null : existing.getFirst());
            if (outcome.stateSent()) {
                LOGGER.infof("SCIM mapping recovery provisioned: realm=%s component=%s user=%s",
                    client.getRealmId(), client.model.getId(), adapter.getId());
            }
            return outcome;
        } catch (RuntimeException e) {
            LOGGER.warnf("SCIM mapping recovery failed: realm=%s component=%s user=%s category=%s",
                client.getRealmId(), client.model.getId(), adapter.getId(), e.getClass().getSimpleName());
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
}
