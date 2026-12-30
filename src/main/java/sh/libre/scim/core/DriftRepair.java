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
import sh.libre.scim.core.exceptions.ScimPropagationException;
import sh.libre.scim.jpa.ScimResource;

/**
 * Repairs what a drift check finds:
 *
 * <ul>
 * <li>unmapped: writes the mapping to the server resource (adopt), unless the
 * Keycloak resource is mapped already, or the filters exclude it;</li>
 * <li>gone: sends a replace, so the server's 404 re-creates the resource. A
 * mapping whose Keycloak resource is gone, or which is flagged as
 * deactivated, is dropped instead, so nothing comes back that was removed.
 * This part runs only when the server sorts its lists;</li>
 * <li>members differ: sends the group again, with all its members.</li>
 * </ul>
 */
public final class DriftRepair {

    private static final Logger LOGGER = Logger.getLogger(DriftRepair.class);

    /** As the reconcile guard: 10 changes or fewer always pass. */
    static final int GUARD_FLOOR = 10;

    /**
     * What the repair did for one resource type.
     *
     * @param adopted unmapped server resources that now have a mapping
     * @param recreated gone resources that the server has again
     * @param dropped gone mappings that the repair removed
     * @param membersSent groups sent again for their members
     * @param skipped items that the repair left, with the reason in {@code problems}
     * @param failed items whose repair failed, with the reason in {@code problems}
     * @param problems at most 100 items with a reason, of the skipped and the failed
     */
    public record Fixed(int adopted, int recreated, int dropped, int membersSent, int skipped, int failed,
                        List<Problem> problems) {}

    public record Problem(String keycloakId, String serverId, String reason) {}

    /**
     * @param refused the guard's reason when it stopped the repair; then nothing was changed
     * @param check the drift check that the repair used, with the lists cut to 100 items
     */
    public record Report(DriftCheck.Report check, String refused, Fixed users, Fixed groups, List<String> notes) {}

    private DriftRepair() {
    }

    /** @param force repair the gone resources even when more than the guard allows */
    public static Report run(KeycloakSession session, RealmModel realm, ComponentModel model, boolean force) {
        var check = DriftCheck.check(session, realm, model, Integer.MAX_VALUE);
        var notes = new ArrayList<String>();
        if (!check.complete()) {
            return new Report(check.trimmed(), null, null, null, notes);
        }
        int maxPercent = ScimSettings.of(model).ldapReconcilerMaxRemovalPercent();
        if (!force) {
            String refusal = guard("users", check.users(), maxPercent) + guard("groups", check.groups(), maxPercent);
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
        var client = ScimClient.forBatchSync(model, session);
        Fixed users = check.users() == null ? null
            : new Pass<>(client, UserAdapter::new, id -> session.users().getUserById(realm, id), check.sorted())
                .run(check.users());
        Fixed groups = check.groups() == null ? null
            : new Pass<GroupModel, de.captaingoldfish.scim.sdk.common.resources.Group, GroupAdapter>(client,
                GroupAdapter::new, id -> session.groups().getGroupById(realm, id), check.sorted())
                .run(check.groups());
        return new Report(check.trimmed(), null, users, groups, notes);
    }

    /** @return "" when the gone resources are within the limit, else a sentence with the counts */
    static String guard(String type, DriftCheck.Part part, int maxPercent) {
        if (part == null || part.gone() <= GUARD_FLOOR
                || (long) part.gone() * 100 <= (long) maxPercent * part.mappings()) {
            return "";
        }
        return part.gone() + " of " + part.mappings() + " " + type + ". ";
    }

    /** One resource type. */
    private static final class Pass<M extends RoleMapperModel, S extends de.captaingoldfish.scim.sdk.common.resources.ResourceNode,
            A extends Adapter<M, S>> {

        private final ScimClient client;
        private final AdapterFactory<M, S, A> factory;
        private final java.util.function.Function<String, M> find;
        private final boolean sorted;
        private int adopted;
        private int recreated;
        private int dropped;
        private int membersSent;
        private int skipped;
        private int failed;
        private final List<Problem> problems = new ArrayList<>();

        Pass(ScimClient client, AdapterFactory<M, S, A> factory, java.util.function.Function<String, M> find,
             boolean sorted) {
            this.client = client;
            this.factory = factory;
            this.find = find;
            this.sorted = sorted;
        }

        Fixed run(DriftCheck.Part part) {
            for (var item : part.unmappedListed()) {
                adopt(item);
            }
            if (sorted) {
                for (var item : part.goneListed()) {
                    recreate(item);
                }
            }
            if (part.membersDifferListed() != null) {
                for (var item : part.membersDifferListed()) {
                    sendAgain(item);
                }
            }
            return new Fixed(adopted, recreated, dropped, membersSent, skipped, failed, problems);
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
            if (existing != null) {
                skip(item, "it is mapped to the server resource " + existing.getExternalId()
                    + "; the server has a duplicate");
                return;
            }
            adapter.setExternalId(item.serverId());
            adapter.saveMapping();
            adopted++;
            LOGGER.infof("Drift repair of component %s: adopted the server resource %s for %s %s",
                client.getComponentId(), item.serverId(), adapter.getType(), item.keycloakId());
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
            if (send(item, adapter, row)) {
                recreated++;
            }
        }

        private void sendAgain(DriftCheck.Item item) {
            M kcModel = find.apply(item.keycloakId());
            var adapter = client.getAdapter(factory);
            ScimResource row = mapping(adapter.getType(), item.serverId());
            if (kcModel == null || row == null) {
                skip(item, "the group or its mapping is gone");
                return;
            }
            adapter.apply(kcModel);
            if (send(item, adapter, row)) {
                membersSent++;
            }
        }

        private boolean send(DriftCheck.Item item, A adapter, ScimResource row) {
            try {
                if (client.replaceBody(adapter, () -> { }, row, false)) {
                    client.clearBodyHash(adapter);
                    return true;
                }
                fail(item, "nothing reached the server; see the Keycloak log");
            } catch (ScimPropagationException e) {
                fail(item, e.getMessage());
            }
            return false;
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
            if (problems.size() < DriftCheck.MAX_LISTED) {
                problems.add(new Problem(item.keycloakId(), item.serverId(), reason));
            }
        }
    }
}
