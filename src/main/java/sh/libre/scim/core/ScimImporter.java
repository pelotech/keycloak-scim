package sh.libre.scim.core;

import java.util.List;
import de.captaingoldfish.scim.sdk.common.resources.ResourceNode;
import de.captaingoldfish.scim.sdk.common.resources.User;
import de.captaingoldfish.scim.sdk.common.response.ListResponse;
import org.jboss.logging.Logger;
import org.keycloak.models.RoleMapperModel;
import org.keycloak.storage.user.SynchronizationResult;
import sh.libre.scim.config.ScimSettings;
import sh.libre.scim.core.exceptions.InvalidResponseFromScimEndpointException;
import sh.libre.scim.core.exceptions.ScimPropagationException;
import sh.libre.scim.wire.ScimWire;
import sh.libre.scim.wire.WireResult;

/** The sync import of one {@link ScimClient}: reads the server's resources and reconciles each one. */
final class ScimImporter {
    private static final Logger LOGGER = ScimClient.LOGGER;
    private static final ScimTracingBridge TRACING = ScimClient.TRACING;

    private final ScimClient client;

    ScimImporter(ScimClient client) {
        this.client = client;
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
        try (var ignored = TRACING.startSpan("scim.sync.import", client.getAdapter(factory).getType(), client.scimApplicationBaseUrl)) {
            var adapter = client.getAdapter(factory);
            String endpoint = adapter.getSCIMEndpoint();
            Class<S> resourceClass = adapter.getResourceClass();
            var retry = client.registry.retry("list");
            int pageSize = ScimSettings.of(client.model).syncImportPageSize();
            boolean sorted = client.serverCapabilities().sorts();
            long startIndex = 1;
            while (true) {
                long start = startIndex;
                var request = ScimWire.list(endpoint, start, pageSize, sorted);
                WireResult<ListResponse<S>> response = client.auth.sendWithAuthRefresh(() -> retry.executeSupplier(
                    () -> ScimWire.parseList(request, client.transport().send(request, client.timeouts), resourceClass)),
                    WireResult::status);
                if (!response.isOk() || response.resource() == null) {
                    throw new InvalidResponseFromScimEndpointException(response.status(),
                        "list " + endpoint + " from " + start + ": " + response.detail());
                }
                var page = response.resource();
                int removedBefore = syncRes.getRemoved();
                if (!client.importListed(factory, page.getListedResources(), syncRes, progress)) {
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
        SyncErrorPolicy policy = SyncErrorPolicy.fromConfig(ScimSettings.of(client.model).syncOnFailure());
        // Declared before the loop so the propagation catch below always has
        // an adapter to read the failed resource's id from.
        A adapter = client.getAdapter(factory);
        for (var resource : resources) {
            // Report before any branch. A steady-state import is a valid
            // mapping on every resource, and every branch below this line
            // can exit the iteration early, so a later report would never run.
            progress.run();
            try {
                LOGGER.infof("Reconciling remote resource %s", resource);
                adapter = client.getAdapter(factory);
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
                    if (ScimClient.shouldDeactivate(client.model, adapter.getType())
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
                    switch (ScimSettings.of(client.model).syncImportMode()) {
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
                            var deleted = client.send(ScimWire.delete(adapter.getSCIMEndpoint(), resource.getId().get()),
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
}
