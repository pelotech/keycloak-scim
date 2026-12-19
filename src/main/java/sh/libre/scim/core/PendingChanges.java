package sh.libre.scim.core;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jboss.logging.Logger;
import org.keycloak.component.ComponentModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakTransaction;
import org.keycloak.models.RealmModel;

import sh.libre.scim.core.exceptions.ScimPropagationException;
import sh.libre.scim.storage.ScimStorageProviderFactory;

/**
 * The SCIM work that Keycloak-internal changes caused in one session and one
 * realm. Internal events (for example a group join by an identity-provider
 * mapper or a workflow step) only record what changed. After the session's
 * transaction commits, the plugin sends each change once, on the worker pool.
 *
 * <p>Admin events still send at once, inside the request, so that
 * {@code rollback-strategy} works. They mark what they sent, and this class
 * then skips it. The LDAP mapper marks the users it handles, because it
 * already sends their memberships.
 *
 * <p>Not thread-safe: a Keycloak session belongs to one thread.
 */
public final class PendingChanges implements KeycloakTransaction {

    private static final Logger LOGGER = Logger.getLogger(PendingChanges.class);
    private static final String ATTRIBUTE = PendingChanges.class.getName() + ".";
    private static final String LDAP_ATTRIBUTE = ATTRIBUTE + "ldap.";

    /** One membership change. A later opposite change to the same pair cancels it. */
    record Membership(String groupId, String userId, boolean isAdd) {}

    private final KeycloakSession session;
    private final String realmId;
    /** Read when the first change is recorded, so the commit needs no database access. */
    private final List<String> componentIds;
    private final Map<String, Membership> memberships = new LinkedHashMap<>();
    /** User id to whether a missing user mapping may be recovered (an add, not a remove). */
    private final Map<String, Boolean> users = new LinkedHashMap<>();
    private boolean done;

    private PendingChanges(KeycloakSession session, RealmModel realm) {
        this.session = session;
        this.realmId = realm.getId();
        this.componentIds = realm.getComponentsStream()
            .filter(m -> ScimStorageProviderFactory.ID.equals(m.getProviderId()) && m.get("enabled", true))
            .filter(m -> m.get("propagation-user", false) || m.get("propagation-group", false))
            .map(ComponentModel::getId)
            .toList();
    }

    /** The changes for this session and realm. Enlists the commit-time send on first use. */
    static PendingChanges of(KeycloakSession session, RealmModel realm) {
        String key = ATTRIBUTE + realm.getId();
        var pending = session.getAttribute(key, PendingChanges.class);
        if (pending == null) {
            pending = new PendingChanges(session, realm);
            session.setAttribute(key, pending);
            session.getTransactionManager().enlistAfterCompletion(pending);
        }
        return pending;
    }

    /** The changes for this session and realm, or null if nothing was recorded. */
    private static PendingChanges existing(KeycloakSession session, RealmModel realm) {
        return realm == null ? null : session.getAttribute(ATTRIBUTE + realm.getId(), PendingChanges.class);
    }

    /**
     * Records a membership change. When {@code userChanges} is true, the group
     * grants a SCIM role, so the user's SCIM body changes too.
     */
    public static void membership(KeycloakSession session, RealmModel realm, String groupId, String userId,
            boolean isAdd, boolean userChanges) {
        var pending = of(session, realm);
        String key = groupId + "/" + userId;
        var earlier = pending.memberships.get(key);
        if (earlier != null && earlier.isAdd() != isAdd) {
            // A join and a leave in one transaction leave the membership as it was.
            pending.memberships.remove(key);
        } else {
            pending.memberships.put(key, new Membership(groupId, userId, isAdd));
        }
        if (userChanges) {
            pending.users.merge(userId, isAdd, Boolean::logicalOr);
        }
    }

    /** The admin path sent this membership change. */
    public static void membershipSent(KeycloakSession session, RealmModel realm, String groupId, String userId) {
        var pending = existing(session, realm);
        if (pending != null) {
            pending.memberships.remove(groupId + "/" + userId);
        }
    }

    /** The admin path sent this user. */
    public static void userSent(KeycloakSession session, RealmModel realm, String userId) {
        var pending = existing(session, realm);
        if (pending != null) {
            pending.users.remove(userId);
        }
    }

    /**
     * The LDAP mapper sends this user and its memberships itself. A plain
     * session set, so that an LDAP import that fires no internal event costs
     * nothing more.
     */
    @SuppressWarnings("unchecked")
    public static void handledByLdap(KeycloakSession session, RealmModel realm, String userId) {
        String key = LDAP_ATTRIBUTE + realm.getId();
        var ids = (Set<String>) session.getAttribute(key);
        if (ids == null) {
            ids = new HashSet<>();
            session.setAttribute(key, ids);
        }
        ids.add(userId);
    }

    @SuppressWarnings("unchecked")
    private Set<String> handledByLdap() {
        var ids = (Set<String>) session.getAttribute(LDAP_ATTRIBUTE + realmId);
        return ids == null ? Set.of() : ids;
    }

    List<Membership> memberships() {
        var ldap = handledByLdap();
        return memberships.values().stream()
            .filter(m -> !ldap.contains(m.userId()))
            .toList();
    }

    Map<String, Boolean> users() {
        var result = new LinkedHashMap<>(users);
        result.keySet().removeAll(handledByLdap());
        return result;
    }

    @Override
    public void commit() {
        done = true;
        var memberships = memberships();
        var users = users();
        if (memberships.isEmpty() && users.isEmpty()) {
            return;
        }
        if (componentIds.isEmpty()) {
            return;
        }
        ScimDispatcher.submitToComponents(session.getKeycloakSessionFactory(), realmId, componentIds,
            (client, workerSession) -> send(client, workerSession, users, memberships));
    }

    /**
     * Sends the users first, so that a recovered user has a mapping before its
     * membership PATCH. Each failure is logged and the rest still go out.
     */
    static void send(ScimClient client, KeycloakSession workerSession, Map<String, Boolean> users,
            List<Membership> memberships) {
        var realm = workerSession.getContext().getRealm();
        var component = realm.getComponent(client.getComponentId());
        if (component.get("propagation-user", false)) {
            users.forEach((userId, allowRecovery) -> {
                var user = workerSession.users().getUserById(realm, userId);
                if (user == null) {
                    return;
                }
                try {
                    if (allowRecovery) {
                        client.replace(UserAdapter::new, user);
                    } else {
                        client.replaceWithoutRecovery(user);
                    }
                } catch (ScimPropagationException e) {
                    LOGGER.warnf(e, "SCIM: user %s update after an internal change failed", userId);
                }
            });
        }
        if (component.get("propagation-group", false)) {
            for (var m : memberships) {
                try {
                    client.patchGroupMembership(GroupAdapter::new, m.groupId(), m.userId(), m.isAdd());
                } catch (ScimPropagationException e) {
                    LOGGER.warnf(e, "SCIM: membership %s of user %s in group %s failed",
                        m.isAdd() ? "add" : "remove", m.userId(), m.groupId());
                }
            }
        }
    }

    @Override
    public void rollback() {
        done = true;
    }

    @Override public void begin() {}
    @Override public void setRollbackOnly() {}
    @Override public boolean getRollbackOnly() { return false; }
    @Override public boolean isActive() { return !done; }
}
