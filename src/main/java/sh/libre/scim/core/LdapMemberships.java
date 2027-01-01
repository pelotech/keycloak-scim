package sh.libre.scim.core;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.jboss.logging.Logger;
import org.keycloak.models.GroupModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.storage.federated.UserFederatedStorageProvider;

import sh.libre.scim.core.exceptions.ScimPropagationException;

/**
 * Sends the group changes of one user that an LDAP import made. LDAP-driven
 * changes fire no membership event, so the LDAP mapper records an outbox row
 * for the user, and the outbox sender calls this.
 *
 * <ul>
 *   <li>Removals: groups sent before that the user has left: a remove PATCH.
 *   <li>Additions: groups of the user that were not sent before: an add PATCH.
 * </ul>
 *
 * <p>Both are a difference with the groups sent before, which are kept for
 * each component in federated storage. So a re-import of a user whose groups
 * did not change (each full sync re-imports every user) sends no PATCH.
 * {@code getGroupsStream()} reads the user's own groups. It does not read the
 * members of a group, so it cannot start the federated re-import loop again.
 */
public final class LdapMemberships {

    /** The federated storage attribute with the group ids sent for one component. */
    public static final String PROPAGATED_GROUPS_ATTR_PREFIX = "scim-propagated-groups-";

    private static final Logger LOGGER = Logger.getLogger(LdapMemberships.class);

    private LdapMemberships() {
    }

    /**
     * Sends the difference. A change that fails is not recorded as sent, so
     * the next import of the user tries it again. So this does not throw for
     * one failed group.
     */
    public static void send(KeycloakSession session, RealmModel realm, ScimClient client, String userId) {
        // Only the single-member PATCH is safe. With groups-update-method=put,
        // add and remove become a full-group replace that reads the members of
        // the federated group and imports them again, without end. So federated
        // membership changes need groups-update-method=patch, the default.
        if (!client.isGroupMembershipDeltaEnabled()) {
            return;
        }
        var u = session.users().getUserById(realm, userId);
        if (u == null) return;

        Set<String> current = u.getGroupsStream()
                .map(GroupModel::getId)
                .collect(Collectors.toSet());

        // Federated storage is a local JPA store. The user's own attributes come
        // from LDAP, and are read-only with editMode=READ_ONLY.
        var fed = session.getProvider(UserFederatedStorageProvider.class);
        String attr = PROPAGATED_GROUPS_ATTR_PREFIX + client.getComponentId();
        List<String> storedList = fed.getAttributes(realm, userId).get(attr);
        Set<String> stored = storedList == null
                ? new HashSet<>() : new HashSet<>(storedList);

        // Removals. Keep a group whose remove did not apply, so the next import tries again.
        Set<String> kept = new HashSet<>();
        stored.stream().filter(gid -> !current.contains(gid)).forEach(gid -> {
            try {
                if (!client.patchGroupMembership(GroupAdapter::new, gid, userId, false)) {
                    kept.add(gid);
                }
            } catch (ScimPropagationException e) {
                LOGGER.warnf(e, "SCIM LDAP import: membership remove for group %s / user %s "
                        + "failed (%s); will retry next import",
                        gid, userId, e.getClass().getSimpleName());
                kept.add(gid);
            }
            PendingChanges.groupMembersChanged(session, realm, gid);
        });

        // Additions. A failed or skipped add is not recorded, so the next import
        // tries again. This also repairs a group that was not imported yet.
        Set<String> addedOk = new HashSet<>();
        current.stream().filter(gid -> !stored.contains(gid)).forEach(gid -> {
            try {
                if (client.ensureGroupMembership(GroupAdapter::new, gid, userId)) {
                    addedOk.add(gid);
                }
            } catch (ScimPropagationException e) {
                LOGGER.warnf(e, "SCIM LDAP import: membership add for group %s / user %s "
                        + "failed (%s); will retry next import",
                        gid, userId, e.getClass().getSimpleName());
            }
            PendingChanges.groupMembersChanged(session, realm, gid);
        });

        // What the server has now: the groups sent before that stay, the new
        // adds, and the failed removes (still on the server, to try again).
        Set<String> next = new HashSet<>(addedOk);
        current.stream().filter(stored::contains).forEach(next::add);
        next.addAll(kept);
        if (next.isEmpty()) {
            fed.removeAttribute(realm, userId, attr);
        } else {
            fed.setAttribute(realm, userId, attr, new ArrayList<>(next));
        }
    }
}
