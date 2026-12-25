package sh.libre.scim.core;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.jboss.logging.Logger;
import org.keycloak.component.ComponentModel;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.KeycloakTransaction;
import org.keycloak.models.RealmModel;
import org.keycloak.models.utils.KeycloakModelUtils;

import sh.libre.scim.config.ScimSettings;
import sh.libre.scim.core.exceptions.ScimPropagationException;
import sh.libre.scim.storage.ScimStorageProviderFactory;

/**
 * The SCIM work that Keycloak-internal changes caused in one session and one
 * realm. Internal events (for example a group join by an identity-provider
 * mapper or a workflow step) only record what changed. After the session's
 * transaction commits, the plugin sends each change once, on the worker pool.
 *
 * <p>A brokered login records the user too, because the identity provider's
 * data can change the user without any event. That send is skipped when the
 * user's SCIM body did not change since the last send.
 *
 * <p>Admin events still send at once, inside the request, so that
 * {@code admin-on-failure} works. They mark what they sent, and this class
 * then skips it. The LDAP mapper marks the users it handles, because it
 * already sends their memberships.
 *
 * <p>A component with {@code groups-coalesce-seconds} above 0 gets its
 * membership changes through the group lane, after the commit. The admin
 * path records its membership changes here for such a component.
 *
 * <p>Not thread-safe: a Keycloak session belongs to one thread.
 */
public final class PendingChanges implements KeycloakTransaction {

    private static final Logger LOGGER = Logger.getLogger(PendingChanges.class);
    private static final String ATTRIBUTE = PendingChanges.class.getName() + ".";
    private static final String LDAP_ATTRIBUTE = ATTRIBUTE + "ldap.";
    private static final String SENT_ATTRIBUTE = ATTRIBUTE + "sent.";
    private static final String CLEARED_ATTRIBUTE = ATTRIBUTE + "cleared.";

    /** How to send a user. A stronger mode wins when one user is recorded twice. */
    enum Send {
        /** Only when the SCIM body changed since the last send. Creates nothing. */
        IF_CHANGED,
        /** Always, but do not create a user whose mapping is missing. */
        NO_RECOVERY,
        /** Always, and create the user again if its mapping is missing. */
        RECOVERY
    }

    /** One membership change. A later opposite change to the same pair cancels it. */
    record Membership(String groupId, String userId, boolean isAdd) {}

    private final KeycloakSession session;
    private final String realmId;
    /** Read when the first change is recorded, so the commit needs no database access. */
    private final List<String> componentIds;
    /** The components of {@link #componentIds} that collect membership changes, with their wait. */
    private final Map<String, Integer> coalescing = new LinkedHashMap<>();
    /** Membership changes that the admin path left to the group lane. Only the coalescing components get them. */
    private final List<Membership> forLane = new ArrayList<>();
    private final Map<String, Membership> memberships = new LinkedHashMap<>();
    private final Map<String, Send> users = new LinkedHashMap<>();
    private boolean done;

    private PendingChanges(KeycloakSession session, RealmModel realm) {
        this.session = session;
        this.realmId = realm.getId();
        this.componentIds = componentIds(realm);
        realm.getComponentsStream()
            .filter(m -> componentIds.contains(m.getId()))
            .forEach(m -> {
                var s = ScimSettings.of(m);
                if (s.groupsEnabled() && s.groupsCoalesceSeconds() > 0) {
                    coalescing.put(m.getId(), s.groupsCoalesceSeconds());
                }
            });
    }

    /** The enabled SCIM components of the realm that propagate users or groups. */
    private static List<String> componentIds(RealmModel realm) {
        return realm.getComponentsStream()
            .filter(m -> ScimStorageProviderFactory.ID.equals(m.getProviderId()))
            .filter(m -> {
                var s = ScimSettings.of(m);
                return s.enabled() && (s.usersEnabled() || s.groupsEnabled());
            })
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
            ScimDispatcher.enlistAfterUserCache(session, pending);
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
            pending.users.merge(userId, isAdd ? Send.RECOVERY : Send.NO_RECOVERY, PendingChanges::stronger);
        }
    }

    /**
     * The members of a group changed in this transaction. After the commit,
     * clears the group's body hash for every SCIM component of the realm, so
     * the next changed sync sends the group. Without this, changes that
     * cancel out leave the hash equal to the last sync, and a membership send
     * that was lost or arrived out of order is never repaired. Keycloak fires
     * the membership events for every change: admin, internal, and LDAP import.
     *
     * <p>The clear does not write in this transaction. A write here would lock
     * the group's mapping rows until the commit, so concurrent changes to one
     * group would wait for each other, and changes to two groups could
     * deadlock. One hook per session and realm clears all recorded groups in
     * one short transaction after the commit. A rollback clears nothing.
     */
    public static void groupMembersChanged(KeycloakSession session, RealmModel realm, String groupId) {
        if (realm == null || groupId == null) {
            return;
        }
        String key = CLEARED_ATTRIBUTE + realm.getId();
        var clear = session.getAttribute(key, GroupHashClear.class);
        if (clear == null) {
            boolean groupsSent = realm.getComponentsStream()
                .filter(m -> ScimStorageProviderFactory.ID.equals(m.getProviderId()))
                .anyMatch(m -> ScimSettings.of(m).enabled() && ScimSettings.of(m).groupsEnabled());
            clear = new GroupHashClear(session.getKeycloakSessionFactory(), realm.getId(), groupsSent);
            session.setAttribute(key, clear);
            if (groupsSent) {
                session.getTransactionManager().enlistAfterCompletion(clear);
            }
        }
        if (clear.groupsSent) {
            clear.groupIds.add(groupId);
        }
    }

    /**
     * Sets a fresh cleared hash on every mapping row of the groups, in the
     * order of the group ids. Two clears that lock rows in the same order
     * cannot deadlock. One fresh value per group: the compare-and-set of a
     * sync checks one row, so the value only has to differ from the old one.
     */
    static void clearGroupHashes(KeycloakSession session, String realmId, Collection<String> groupIds) {
        var em = session.getProvider(JpaConnectionProvider.class).getEntityManager();
        for (String groupId : groupIds) {
            em.createNamedQuery("clearBodyHashInAllComponents")
                .setParameter("hash", ScimBodyHash.cleared())
                .setParameter("realmId", realmId)
                .setParameter("type", "Group")
                .setParameter("id", groupId)
                .executeUpdate();
        }
    }

    /**
     * Clears the hashes of the groups whose members changed, after the commit,
     * on the request thread. A node crash between the commit and the clear
     * loses the clear; the next full sync repairs the group.
     */
    static final class GroupHashClear implements KeycloakTransaction {
        private final KeycloakSessionFactory factory;
        private final String realmId;
        final boolean groupsSent;
        /** Sorted, so that all clears lock rows in the same order. */
        final Set<String> groupIds = new TreeSet<>();
        private boolean done;

        GroupHashClear(KeycloakSessionFactory factory, String realmId, boolean groupsSent) {
            this.factory = factory;
            this.realmId = realmId;
            this.groupsSent = groupsSent;
        }

        @Override
        public void commit() {
            done = true;
            try {
                KeycloakModelUtils.runJobInTransaction(factory, s -> clearGroupHashes(s, realmId, groupIds));
            } catch (RuntimeException e) {
                LOGGER.warnf(e, "SCIM: hash clear for groups %s failed; the next full sync sends them", groupIds);
            }
        }

        @Override public void rollback() { done = true; }
        @Override public void begin() {}
        @Override public void setRollbackOnly() {}
        @Override public boolean getRollbackOnly() { return false; }
        @Override public boolean isActive() { return !done; }
    }

    /**
     * Records a login through an identity provider. The identity provider's
     * data can change the user's attributes without an event. A user that
     * this session already sent is not recorded.
     */
    public static void brokeredLogin(KeycloakSession session, RealmModel realm, String userId) {
        if (marked(session, SENT_ATTRIBUTE + realm.getId()).contains(userId)) {
            return;
        }
        of(session, realm).users.merge(userId, Send.IF_CHANGED, PendingChanges::stronger);
    }

    /**
     * Records a direct role grant or revoke. The SCIM roles may change. A user
     * that this session already sent is not recorded.
     */
    public static void roleChanged(KeycloakSession session, RealmModel realm, String userId) {
        brokeredLogin(session, realm, userId);
    }

    /**
     * Sends a user at once, on the worker pool, only if its SCIM body changed.
     * For a change whose transaction has already committed, such as a
     * workflow step.
     */
    public static void sendIfChanged(KeycloakSession session, RealmModel realm, String userId) {
        var ids = componentIds(realm);
        if (ids.isEmpty()) {
            return;
        }
        var users = Map.of(userId, Send.IF_CHANGED);
        ScimDispatcher.submitToComponents(session.getKeycloakSessionFactory(), realm.getId(), ids,
            (client, workerSession) -> send(client, workerSession, users, List.of()));
    }

    private static Send stronger(Send a, Send b) {
        return a.compareTo(b) >= 0 ? a : b;
    }

    /**
     * Records an admin membership change for the components that collect
     * membership changes. The other components sent it inside the request.
     */
    public static void coalesce(KeycloakSession session, RealmModel realm, String groupId, String userId,
            boolean isAdd) {
        of(session, realm).forLane.add(new Membership(groupId, userId, isAdd));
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
        mark(session, SENT_ATTRIBUTE + realm.getId(), userId);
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
    public static void handledByLdap(KeycloakSession session, RealmModel realm, String userId) {
        mark(session, LDAP_ATTRIBUTE + realm.getId(), userId);
    }

    private Set<String> handledByLdap() {
        return marked(session, LDAP_ATTRIBUTE + realmId);
    }

    /** @return true when {@code id} was not marked before */
    @SuppressWarnings("unchecked")
    private static boolean mark(KeycloakSession session, String key, String id) {
        var ids = (Set<String>) session.getAttribute(key);
        if (ids == null) {
            ids = new HashSet<>();
            session.setAttribute(key, ids);
        }
        return ids.add(id);
    }

    @SuppressWarnings("unchecked")
    private static Set<String> marked(KeycloakSession session, String key) {
        var ids = (Set<String>) session.getAttribute(key);
        return ids == null ? Set.of() : ids;
    }

    List<Membership> memberships() {
        var ldap = handledByLdap();
        return memberships.values().stream()
            .filter(m -> !ldap.contains(m.userId()))
            .toList();
    }

    Map<String, Send> users() {
        var result = new LinkedHashMap<>(users);
        result.keySet().removeAll(handledByLdap());
        return result;
    }

    /** The group lane changes for the coalescing components, in the order of the changes. */
    List<ScimGroupLane.Item> laneItems() {
        var ldap = handledByLdap();
        var changes = new ArrayList<>(forLane);
        changes.addAll(memberships());
        var items = new ArrayList<ScimGroupLane.Item>();
        coalescing.forEach((componentId, seconds) -> changes.stream()
            .filter(m -> !ldap.contains(m.userId()))
            .forEach(m -> items.add(new ScimGroupLane.Item(realmId, componentId, m.groupId(), m.userId(),
                m.isAdd(), seconds))));
        return items;
    }

    @Override
    public void commit() {
        done = true;
        var memberships = memberships();
        var users = users();
        var items = laneItems();
        if (memberships.isEmpty() && users.isEmpty() && items.isEmpty()) {
            return;
        }
        var factory = session.getKeycloakSessionFactory();
        var direct = componentIds.stream().filter(id -> !coalescing.containsKey(id)).toList();
        if (!direct.isEmpty() && !(memberships.isEmpty() && users.isEmpty())) {
            ScimDispatcher.submitToComponents(factory, realmId, direct,
                (client, workerSession) -> send(client, workerSession, users, memberships));
        }
        if (!coalescing.isEmpty() && !users.isEmpty()) {
            ScimDispatcher.submitToComponents(factory, realmId, List.copyOf(coalescing.keySet()),
                (client, workerSession) -> send(client, workerSession, users, List.of()));
        }
        if (!items.isEmpty()) {
            var lane = ScimGroupLane.get(session);
            for (var item : items) {
                try {
                    lane.submit(item);
                } catch (RuntimeException e) {
                    LOGGER.errorf(e, "SCIM: membership %s of user %s in group %s was not queued",
                        item.isAdd() ? "add" : "remove", item.userId(), item.groupId());
                }
            }
        }
    }

    /**
     * Sends the users first, so that a recovered user has a mapping before its
     * membership PATCH. Each failure is logged and the rest still go out.
     */
    static void send(ScimClient client, KeycloakSession workerSession, Map<String, Send> users,
            List<Membership> memberships) {
        var realm = workerSession.getContext().getRealm();
        var component = realm.getComponent(client.getComponentId());
        if (ScimSettings.of(component).usersEnabled()) {
            users.forEach((userId, mode) -> {
                var user = workerSession.users().getUserById(realm, userId);
                if (user == null) {
                    return;
                }
                try {
                    switch (mode) {
                        case RECOVERY -> client.replace(UserAdapter::new, user);
                        case NO_RECOVERY -> client.replaceWithoutRecovery(user);
                        case IF_CHANGED -> client.replaceIfChanged(user);
                    }
                } catch (ScimPropagationException e) {
                    LOGGER.warnf(e, "SCIM: user %s update after an internal change failed", userId);
                }
            });
        }
        if (ScimSettings.of(component).groupsEnabled()) {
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
