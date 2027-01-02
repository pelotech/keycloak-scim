package sh.libre.scim.core;

import java.util.ArrayList;
import java.util.List;

import org.jboss.logging.Logger;
import org.keycloak.component.ComponentModel;
import org.keycloak.models.GroupModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.RoleMapperModel;
import sh.libre.scim.config.ScimSettings;
import sh.libre.scim.jpa.ScimOutboxRow;
import sh.libre.scim.jpa.ScimResource;
import sh.libre.scim.outbox.OutboxStore;
import sh.libre.scim.wire.ScimWire;
import sh.libre.scim.wire.WireResult;

/**
 * Repairs what a drift check finds:
 *
 * <ul>
 * <li>unmapped: writes the mapping to the server resource (adopt), unless the
 * filters exclude it. When the Keycloak resource is mapped to a server
 * resource that is gone, the mapping moves to the unmapped one. When the
 * other server resource still exists, the unmapped one is a duplicate: the
 * repair deletes it only when asked to, else it leaves it;</li>
 * <li>gone: writes a replace to the outbox, so the server's 404 re-creates the resource. A
 * mapping whose Keycloak resource is gone, or which is flagged as
 * deactivated, is dropped instead, so nothing comes back that was removed.
 * This part runs only when the server sorts its lists;</li>
 * <li>members differ: writes a replace of the group to the outbox, so the
 * outbox sends the group again, with all its members.</li>
 * </ul>
 *
 * <p>The outbox rows and the mapping changes commit in the repair's
 * transaction. A duplicate delete has no outbox key, so the repair sends it.
 */
public final class DriftRepair {

    private static final Logger LOGGER = Logger.getLogger(DriftRepair.class);

    /** As the reconcile guard: 10 changes or fewer always pass. */
    static final int GUARD_FLOOR = 10;

    /**
     * What the repair did for one resource type.
     *
     * @param adopted unmapped server resources that now have a mapping
     * @param moved adopted resources whose Keycloak resource was mapped to a gone server resource
     * @param duplicatesDeleted unmapped server duplicates that the repair deleted
     * @param recreated gone resources whose replace went to the outbox, so the outbox re-creates them
     * @param dropped gone mappings that the repair removed
     * @param membersSent groups whose replace went to the outbox, so the outbox sends their members
     * @param skipped items that the repair left, with the reason in {@code problems}
     * @param failed items whose repair failed, with the reason in {@code problems}
     * @param problems at most 100 items with a reason, of the skipped and the failed
     */
    public record Fixed(int adopted, int moved, int duplicatesDeleted, int recreated, int dropped, int membersSent,
                        int skipped, int failed, List<Problem> problems) {}

    public record Problem(String keycloakId, String serverId, String reason) {}

    /**
     * @param refused the guard's reason when it stopped the repair; then nothing was changed
     * @param check the drift check that the repair used, with the lists cut to 100 items
     */
    public record Report(DriftCheck.Report check, String refused, Fixed users, Fixed groups, List<String> notes) {}

    private DriftRepair() {
    }

    /**
     * @param force repair even when more than the guard allows
     * @param deleteDuplicates delete an unmapped server resource whose Keycloak resource is mapped to
     *     another server resource that still exists
     */
    public static Report run(KeycloakSession session, RealmModel realm, ComponentModel model, boolean force,
                             boolean deleteDuplicates) {
        var check = DriftCheck.check(session, realm, model, Integer.MAX_VALUE);
        var notes = new ArrayList<String>();
        if (!check.complete()) {
            return new Report(check.trimmed(), null, null, null, notes);
        }
        int maxPercent = ScimSettings.of(model).ldapReconcilerMaxRemovalPercent();
        var client = ScimClient.forBatchSync(model, session);
        if (!force) {
            String refusal = guard("users", check.users(), maxPercent) + guard("groups", check.groups(), maxPercent);
            if (deleteDuplicates) {
                refusal += guardDuplicates("users", check.users(), duplicates(client, "User", check.users()),
                    maxPercent)
                    + guardDuplicates("groups", check.groups(), duplicates(client, "Group", check.groups()),
                    maxPercent);
            }
            if (!refusal.isEmpty()) {
                return new Report(check.trimmed(), "the repair would re-create or drop " + refusal.strip()
                    + " The limit is ldap-reconciler-max-removal-percent (" + maxPercent + "). Check the server "
                    + "first, then run with force=true.", null, null, notes);
            }
        }
        if (!check.sorted()) {
            notes.add("The server does not sort its lists, so the repair leaves the gone resources: a page "
                + "that moved can make a resource look gone.");
        }
        Fixed users = check.users() == null ? null
            : new Pass<>(client, UserAdapter::new, id -> session.users().getUserById(realm, id), check.sorted(),
                deleteDuplicates).run(check.users());
        Fixed groups = check.groups() == null ? null
            : new Pass<GroupModel, de.captaingoldfish.scim.sdk.common.resources.Group, GroupAdapter>(client,
                GroupAdapter::new, id -> session.groups().getGroupById(realm, id), check.sorted(), deleteDuplicates)
                .run(check.groups());
        return new Report(check.trimmed(), null, users, groups, notes);
    }

    /** One line for the status route. */
    public static String summary(Report report) {
        if (!report.check().complete()) {
            return "repair failed: " + report.check().error();
        }
        if (report.refused() != null) {
            return "repair refused: " + report.refused();
        }
        var text = new StringBuilder("repair done. Before it: ").append(DriftCheck.summary(report.check()));
        fixed(text, "users", report.users());
        fixed(text, "groups", report.groups());
        return text.toString();
    }

    private static void fixed(StringBuilder text, String type, Fixed f) {
        if (f == null) {
            return;
        }
        text.append(". Repaired ").append(type).append(": ").append(f.adopted()).append(" adopted, ")
            .append(f.moved()).append(" moved, ").append(f.duplicatesDeleted()).append(" duplicates deleted, ")
            .append(f.recreated()).append(" re-creates queued, ").append(f.dropped()).append(" dropped, ")
            .append(f.membersSent()).append(" group sends queued, ").append(f.skipped()).append(" skipped, ")
            .append(f.failed()).append(" failed");
        if (!f.problems().isEmpty()) {
            var p = f.problems().get(0);
            text.append(" (first: ").append(p.keycloakId()).append(": ").append(p.reason()).append(')');
        }
    }

    /** @return "" when the gone resources are within the limit, else a sentence with the counts */
    static String guard(String type, DriftCheck.Part part, int maxPercent) {
        if (part == null || part.gone() <= GUARD_FLOOR
                || (long) part.gone() * 100 <= (long) maxPercent * part.mappings()) {
            return "";
        }
        return part.gone() + " of " + part.mappings() + " " + type + ". ";
    }

    /** @return "" when the duplicates to delete are within the limit, else a sentence with the counts */
    static String guardDuplicates(String type, DriftCheck.Part part, int duplicates, int maxPercent) {
        if (part == null || duplicates <= GUARD_FLOOR || (long) duplicates * 100 <= (long) maxPercent * part.mappings()) {
            return "";
        }
        return "It would delete " + duplicates + " duplicate " + type + " for " + part.mappings() + " mappings. ";
    }

    /** The unmapped items whose Keycloak resource is mapped to a server resource that is not gone. */
    private static int duplicates(ScimClient client, String type, DriftCheck.Part part) {
        if (part == null) {
            return 0;
        }
        var gone = goneServerIds(part);
        int count = 0;
        for (var item : part.unmappedListed()) {
            var row = mappingOf(client, type, item.keycloakId());
            if (row != null && !gone.contains(row.getExternalId())) {
                count++;
            }
        }
        return count;
    }

    private static java.util.Set<String> goneServerIds(DriftCheck.Part part) {
        var gone = new java.util.HashSet<String>();
        for (var item : part.goneListed()) {
            gone.add(item.serverId());
        }
        return gone;
    }

    /** The mapping of a Keycloak resource, or null. */
    private static ScimResource mappingOf(ScimClient client, String type, String keycloakId) {
        return client.getEM().createNamedQuery("findById", ScimResource.class)
            .setParameter("realmId", client.getRealmId())
            .setParameter("componentId", client.getComponentId())
            .setParameter("type", type)
            .setParameter("id", keycloakId)
            .getResultStream().findFirst().orElse(null);
    }

    /** One resource type. */
    private static final class Pass<M extends RoleMapperModel, S extends de.captaingoldfish.scim.sdk.common.resources.ResourceNode,
            A extends Adapter<M, S>> {

        private final ScimClient client;
        private final AdapterFactory<M, S, A> factory;
        private final java.util.function.Function<String, M> find;
        private final boolean sorted;
        private final boolean deleteDuplicates;
        private final OutboxStore outbox;
        private final long now = System.currentTimeMillis();
        /** The gone server ids of the type. The check passes no limit to the repair, so this is all of them. */
        private java.util.Set<String> gone = java.util.Set.of();
        /** Gone server ids whose mapping moved to another server resource. */
        private final java.util.Set<String> movedFrom = new java.util.HashSet<>();
        private int adopted;
        private int moved;
        private int duplicatesDeleted;
        private int recreated;
        private int dropped;
        private int membersSent;
        private int skipped;
        private int failed;
        private final List<Problem> problems = new ArrayList<>();

        Pass(ScimClient client, AdapterFactory<M, S, A> factory, java.util.function.Function<String, M> find,
             boolean sorted, boolean deleteDuplicates) {
            this.client = client;
            this.factory = factory;
            this.find = find;
            this.sorted = sorted;
            this.deleteDuplicates = deleteDuplicates;
            this.outbox = new OutboxStore(client.getEM());
        }

        Fixed run(DriftCheck.Part part) {
            gone = goneServerIds(part);
            for (var item : part.unmappedListed()) {
                adopt(item);
            }
            if (sorted) {
                for (var item : part.goneListed()) {
                    if (!movedFrom.contains(item.serverId())) {
                        recreate(item);
                    }
                }
            }
            if (part.membersDifferListed() != null) {
                for (var item : part.membersDifferListed()) {
                    sendAgain(item);
                }
            }
            return new Fixed(adopted, moved, duplicatesDeleted, recreated, dropped, membersSent, skipped, failed,
                problems);
        }

        private void adopt(DriftCheck.Item item) {
            M kcModel = find.apply(item.keycloakId());
            if (kcModel == null) {
                skip(item, "the Keycloak resource is gone");
                return;
            }
            var adapter = client.getAdapter(factory);
            adapter.apply(kcModel);
            if (Boolean.TRUE.equals(adapter.skip)) {
                skip(item, "the component's filters exclude it");
                return;
            }
            var existing = adapter.getMapping();
            if (existing != null && gone.contains(existing.getExternalId())) {
                // The mapped server resource is gone, so the unmapped one takes its place.
                client.getEM().remove(existing);
                client.getEM().flush();
                movedFrom.add(existing.getExternalId());
                moved++;
                LOGGER.infof("Drift repair of component %s: the mapping of %s %s moves from the gone server "
                    + "resource %s to %s", client.getComponentId(), adapter.getType(), item.keycloakId(),
                    existing.getExternalId(), item.serverId());
            } else if (existing != null) {
                if (deleteDuplicates) {
                    deleteDuplicate(item, adapter, existing);
                } else {
                    skip(item, "it is mapped to the server resource " + existing.getExternalId()
                        + "; the server has a duplicate. Run the repair with duplicates=delete to delete it");
                }
                return;
            }
            adapter.setExternalId(item.serverId());
            adapter.saveMapping();
            adopted++;
            LOGGER.infof("Drift repair of component %s: adopted the server resource %s for %s %s",
                client.getComponentId(), item.serverId(), adapter.getType(), item.keycloakId());
        }

        /** Deletes the unmapped server resource. The mapping to the other server resource stays. */
        private void deleteDuplicate(DriftCheck.Item item, A adapter, ScimResource existing) {
            try {
                WireResult<S> response = client.sendRetried(adapter.getType(), "delete",
                    client.registry.retry("delete"),
                    () -> ScimWire.delete(adapter.getSCIMEndpoint(), item.serverId()), adapter.getResourceClass());
                if (!response.isOk() && response.status() != 404) {
                    fail(item, "delete " + item.serverId() + ": " + response.status() + " " + response.detail());
                    return;
                }
            } catch (RuntimeException e) {
                fail(item, "delete " + item.serverId() + ": " + e.getMessage());
                return;
            }
            duplicatesDeleted++;
            LOGGER.infof("Drift repair of component %s: deleted the server resource %s, a duplicate of %s for "
                + "%s %s", client.getComponentId(), item.serverId(), existing.getExternalId(), adapter.getType(),
                item.keycloakId());
        }

        private void recreate(DriftCheck.Item item) {
            var adapter = client.getAdapter(factory);
            M kcModel = find.apply(item.keycloakId());
            ScimResource row = mapping(adapter.getType(), item.serverId());
            if (row == null) {
                skip(item, "the mapping is gone");
                return;
            }
            if (kcModel == null || row.getDeactivatedAt() != null) {
                client.getEM().remove(row);
                dropped++;
                LOGGER.infof("Drift repair of component %s: dropped the mapping of %s %s, whose server resource %s "
                    + "is gone", client.getComponentId(), adapter.getType(), item.keycloakId(), item.serverId());
                return;
            }
            adapter.apply(kcModel);
            if (Boolean.TRUE.equals(adapter.skip)) {
                skip(item, "the component's filters exclude it");
                return;
            }
            queueReplace(adapter.getType(), item.keycloakId());
            recreated++;
        }

        private void sendAgain(DriftCheck.Item item) {
            M kcModel = find.apply(item.keycloakId());
            var adapter = client.getAdapter(factory);
            ScimResource row = mapping(adapter.getType(), item.serverId());
            if (kcModel == null || row == null) {
                skip(item, "the group or its mapping is gone");
                return;
            }
            queueReplace(adapter.getType(), item.keycloakId());
            membersSent++;
        }

        /** A replace of a mapping whose server resource is gone gets a 404, so the outbox re-creates it. */
        private void queueReplace(String type, String keycloakId) {
            outbox.add(client.getRealmId(), client.getComponentId(), type, keycloakId, ScimOutboxRow.REPLACE, null,
                now);
        }

        private ScimResource mapping(String type, String serverId) {
            return client.getEM().createNamedQuery("findByExternalId", ScimResource.class)
                .setParameter("realmId", client.getRealmId())
                .setParameter("componentId", client.getComponentId())
                .setParameter("type", type)
                .setParameter("id", serverId)
                .getResultStream().findFirst().orElse(null);
        }

        private void skip(DriftCheck.Item item, String reason) {
            skipped++;
            note(item, reason);
        }

        private void fail(DriftCheck.Item item, String reason) {
            failed++;
            note(item, reason);
        }

        private void note(DriftCheck.Item item, String reason) {
            LOGGER.warnf("Drift repair of component %s: %s / %s: %s", client.getComponentId(), item.keycloakId(),
                item.serverId(), reason);
            if (problems.size() < DriftCheck.MAX_LISTED) {
                problems.add(new Problem(item.keycloakId(), item.serverId(), reason));
            }
        }
    }
}
