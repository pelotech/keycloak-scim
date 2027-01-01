package sh.libre.scim.core;

import jakarta.persistence.NoResultException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import de.captaingoldfish.scim.sdk.common.resources.Group;
import de.captaingoldfish.scim.sdk.common.resources.User;
import org.jboss.logging.Logger;
import org.keycloak.models.GroupModel;
import org.keycloak.storage.StorageId;
import sh.libre.scim.config.ScimSettings;
import sh.libre.scim.core.exceptions.InvalidResponseFromScimEndpointException;
import sh.libre.scim.core.exceptions.ScimPropagationException;
import sh.libre.scim.outbox.OutboxWork;
import sh.libre.scim.wire.ScimWire;
import sh.libre.scim.wire.WireResult;

/** Group membership changes of one {@link ScimClient}: single PATCHes, lane batches, and the LDAP-import ensure. */
final class ScimMembership {
    private static final Logger LOGGER = ScimClient.LOGGER;
    private static final ScimTracingBridge TRACING = ScimClient.TRACING;

    private final ScimClient client;

    ScimMembership(ScimClient client) {
        this.client = client;
    }

    /**
     * Propagates a single group-membership change as a minimal SCIM PATCH —
     * one member ADD or REMOVE — rather than re-sending the entire member list
     * via {@link ScimClient#replace}. Only the {@code GROUP_MEMBERSHIP} event path uses
     * this; group attribute changes still go through {@code replace}.
     *
     * <p>When {@code groups-update-method} is put (the remote doesn't support
     * PATCH), this falls back to a full {@code replace} so behaviour is
     * unchanged for those deployments. A missing group or user mapping (e.g.
     * the user was never synced) is logged and skipped, mirroring {@link ScimClient#delete}.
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

        if (!client.isGroupMembershipDeltaEnabled()) {
            var group = client.session.groups().getGroupById(
                    client.session.getContext().getRealm(), groupId);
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
            var groupAdapter = client.getAdapter(factory);
            boolean pushed = client.replaceBody(groupAdapter, () -> groupAdapter.apply(group));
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

        var adapter = client.getAdapter(factory);
        // The PATCH below is built from the stored mapping, so check the group's
        // exclusions (scim-skip, groups-name-regex, groups-under) here. An
        // excluded group has nothing to send and nothing to retry.
        var group = client.session.groups().getGroupById(client.session.getContext().getRealm(), groupId);
        if (group != null) {
            adapter.applyForProvisioning(group);
            if (Boolean.TRUE.equals(adapter.skip)) {
                LOGGER.debugf("Skipping membership patch: group %s is excluded from propagation", groupId);
                return true;
            }
        }
        try (var span = TRACING.startSpan(
                isAdd ? "scim.group.member.add" : "scim.group.member.remove",
                "Group", client.scimApplicationBaseUrl)) {
            try {
                adapter.setId(groupId);
                var groupMapping = adapter.query("findById", groupId).getSingleResult();
                adapter.apply(groupMapping);

                var userMapping = adapter.query("findById", userId, "User").getSingleResult();
                String userExternalId = userMapping.getExternalId();
                String endpoint = adapter.getSCIMEndpoint();
                String groupExternalId = adapter.getExternalId();

                var retry = client.registry.retry("patchMembership");
                WireResult<Group> response;
                try {
                    response = client.sendRetried("Group", isAdd ? "group_member_add" : "group_member_remove",
                        retry, () -> ScimWire.patch(
                            endpoint, groupExternalId, adapter.toMembershipPatch(userExternalId, isAdd)),
                        Group.class);
                } catch (RuntimeException e) {
                    // Scopes ONLY the send, so the non-2xx throw below (a sibling
                    // statement) is not caught and re-classified here, and the
                    // lazy-lag NoResultException from the earlier getSingleResult
                    // calls falls through to the outer catch. Don't widen this.
                    span.recordError(e);
                    throw ScimClient.classifyCrudFailure("patch membership " + groupId + "/" + userId, e);
                }

                span.setHttpStatus(response.status());
                if (!response.isOk()) {
                    throw new InvalidResponseFromScimEndpointException(
                        response.status(),
                        "PATCH membership group " + groupId + " / user " + userId
                            + ": " + response.detail(), response.retryAfter());
                }
                client.keepMemberPatchVersion(adapter, response);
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
    static Map<Boolean, List<String>> membershipDelta(List<OutboxWork.Change> items, Set<String> membersNow) {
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
        return new HashSet<>(client.getEM().createQuery(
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
     * without coalescing.
     *
     * @throws ScimPropagationException on a 429, a 5xx, or a transport failure after the retries
     */
    void sendMembershipBatch(AdapterFactory<GroupModel, Group, GroupAdapter> factory, String groupId,
            List<OutboxWork.Change> items) {
        var realm = client.session.getContext().getRealm();
        var group = client.session.groups().getGroupById(realm, groupId);
        if (group == null) {
            LOGGER.debugf("SCIM membership send: group %s is gone; its membership changes are dropped", groupId);
            return;
        }
        if (GroupAdapter.membersInLdap(realm, group)) {
            for (var item : items) {
                client.patchGroupMembership(factory, groupId, item.userId(), item.isAdd());
            }
            return;
        }
        var adapter = client.getAdapter(factory);
        adapter.applyForProvisioning(group);
        if (Boolean.TRUE.equals(adapter.skip)) {
            return;
        }
        var delta = membershipDelta(items,
            membersNow(groupId, items.stream().map(OutboxWork.Change::userId).distinct().toList()));
        if (delta.get(true).isEmpty() && delta.get(false).isEmpty()) {
            return;
        }
        if (!client.isGroupMembershipDeltaEnabled()) {
            // The same rule as patchGroupMembership: a PUT of a federated group can re-import its members.
            if (!StorageId.isLocalStorage(groupId)) {
                LOGGER.warnf("Skipping membership change for federated group %s: "
                        + "groups-update-method=put cannot propagate it without a re-import "
                        + "loop; requires groups-update-method=patch", groupId);
                return;
            }
            var putAdapter = client.getAdapter(factory);
            client.replaceBody(putAdapter, () -> putAdapter.apply(group));
            return;
        }
        var groupMapping = adapter.query("findById", groupId).getResultList();
        if (groupMapping.isEmpty()) {
            LOGGER.infof("SCIM membership send: group %s has no mapping; the next sync sends it", groupId);
            return;
        }
        adapter.apply(groupMapping.get(0));
        var ops = new ArrayList<Map.Entry<String, Boolean>>();
        delta.forEach((isAdd, userIds) -> userIds.forEach(userId -> {
            var userMapping = adapter.query("findById", userId, "User").getResultList();
            if (userMapping.isEmpty()) {
                LOGGER.infof("SCIM membership send: user %s has no mapping; the next sync sends its membership", userId);
            } else {
                ops.add(Map.entry(userMapping.get(0).getExternalId(), isAdd));
            }
        }));
        int size = ScimSettings.of(client.model).groupsPatchBatchSize();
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
            client.keepMemberPatchVersion(adapter, response);
            return true;
        }
        if (status == 404) {
            LOGGER.warnf("SCIM membership send: group %s is gone on the server; its membership changes are dropped",
                adapter.getId());
            return false;
        }
        if (status != 400 && status != 409) {
            throw new InvalidResponseFromScimEndpointException(status,
                "PATCH members of group " + adapter.getId() + ": " + response.detail(), response.retryAfter());
        }
        if (ops.size() == 1) {
            LOGGER.warnf("SCIM membership send: the server rejected the %s of one member of group %s (%d): %s",
                ops.get(0).getValue() ? "add" : "remove", adapter.getId(), status, response.detail());
            return true;
        }
        LOGGER.infof("SCIM membership send: the server rejected a PATCH of %d members of group %s (%d); "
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
        try (var span = TRACING.startSpan("scim.group.member.batch", "Group", client.scimApplicationBaseUrl)) {
            WireResult<Group> response;
            try {
                response = client.sendRetried("Group", "group_member_batch", client.registry.retry("patchMembership"),
                    () -> ScimWire.patch(endpoint, groupExternalId, GroupAdapter.membershipPatch(adds, removes)),
                    Group.class);
            } catch (RuntimeException e) {
                span.recordError(e);
                throw ScimClient.classifyCrudFailure("patch members of group " + adapter.getId(), e);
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
     * <p>{@link ScimClient#provisionGroupForMembership} short-circuits once the group has a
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
        var group = client.session.groups().getGroupById(client.session.getContext().getRealm(), groupId);
        if (group == null) {
            LOGGER.infof("Skipping membership ensure: group %s not found locally", groupId);
            return false;
        }
        if (client.isGroupMembershipDeltaEnabled()) {
            client.provisionGroupForMembership(factory, group);
        }
        return client.patchGroupMembership(factory, groupId, userId, true);
    }
}
