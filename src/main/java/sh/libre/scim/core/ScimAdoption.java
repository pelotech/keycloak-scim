package sh.libre.scim.core;

import java.util.List;

import de.captaingoldfish.scim.sdk.common.resources.ResourceNode;
import de.captaingoldfish.scim.sdk.common.response.ListResponse;

import org.jboss.logging.Logger;

import sh.libre.scim.config.ScimSettings;
import sh.libre.scim.core.exceptions.ScimPropagationException;
import sh.libre.scim.wire.ScimWire;
import sh.libre.scim.wire.WireResult;

/** The adopt on 409 of one {@link ScimClient}: a create that got 409 links to the server resource that exists. */
final class ScimAdoption {
    private static final Logger LOGGER = ScimClient.LOGGER;

    private final ScimClient client;

    ScimAdoption(ScimClient client) {
        this.client = client;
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
        client.replaceApplied(adapter, adapter.toMapping());
        return true;
    }

    void adoptMapping(Adapter<?, ?> adapter, String serverId) {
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
    String findAdoptable(Adapter<?, ?> adapter) {
        var settings = ScimSettings.of(client.model);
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
            adapter.getType(), adapter.getId(), client.model.getId(), reason);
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
        var capabilities = client.serverCapabilities();
        if (!capabilities.allowsFilter()) {
            LOGGER.debugf("SCIM lookup of %s %s by %s skipped: the server says filter.supported=false",
                adapter.getType(), adapter.getId(), attribute);
            return null;
        }
        // With filter.maxResults=1, one listed resource cannot show that the match is not unique.
        var request = ScimWire.find(adapter.getSCIMEndpoint(), attribute, value, capabilities.findCount(2));
        var retry = client.registry.retry("create");
        WireResult<ListResponse<S>> response;
        try {
            response = client.timed(adapter.getType(), "find", () -> retry.executeSupplier(
                () -> ScimWire.parseList(request, client.transport().send(request, client.timeouts), adapter.getResourceClass())));
        } catch (RuntimeException e) {
            throw ScimClient.classifyCrudFailure("find " + adapter.getId(), e);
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
}
