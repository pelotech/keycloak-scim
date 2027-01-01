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
import sh.libre.scim.jpa.ScimOutboxRow;
import sh.libre.scim.outbox.OutboxSender;
import sh.libre.scim.outbox.OutboxStore;
import sh.libre.scim.storage.ScimStorageProviderFactory;

/**
 * The SCIM work that Keycloak-internal changes caused in one session and one
 * realm. Internal events (for example a group join by an identity-provider
 * mapper or a workflow step) only record what changed. When the session's
 * transaction commits, the changes go into the outbox in that transaction,
 * and the outbox sender sends them after the commit.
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
 * membership changes through the outbox, which waits that long. The admin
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
    /** One enabled SCIM component: what it sends, and whether it collects membership changes. */
    record Target(String componentId, boolean users, boolean groups, boolean coalescing) {}

    /** Read when the first change is recorded. */
    private final List<Target> targets;
    /** Membership changes that the admin path left to the outbox. Only the coalescing components get them. */
    private final List<Membership> forLane = new ArrayList<>();
    private final Map<String, Membership> memberships = new LinkedHashMap<>();
    private final Map<String, Send> users = new LinkedHashMap<>();
    private boolean done;

    private PendingChanges(KeycloakSession session, RealmModel realm) {
        this.session = session;
        this.realmId = realm.getId();
        this.targets = realm.getComponentsStream()
            .filter(m -> ScimStorageProviderFactory.ID.equals(m.getProviderId()))
            .map(m -> {
                var s = ScimSettings.of(m);
                return new Target(m.getId(), s.enabled() && s.usersEnabled(), s.enabled() && s.groupsEnabled(),
                    s.groupsCoalesceSeconds() > 0);
            })
            .filter(t -> t.users() || t.groups())
            .toList();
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

    /**
     * The changes for this session and realm. On first use, enlists the
     * write of the outbox rows before the commit, and the wake of the sender
     * after it.
     */
    static PendingChanges of(KeycloakSession session, RealmModel realm) {
        String key = ATTRIBUTE + realm.getId();
        var pending = session.getAttribute(key, PendingChanges.class);
        if (pending == null) {
            pending = new PendingChanges(session, realm);
            session.setAttribute(key, pending);
            session.getTransactionManager().enlistPrepare(pending.writer());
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
     * Sends a user, only if its SCIM body changed. For a change whose
     * transaction has already committed, such as a workflow step: the outbox
     * rows go in a transaction of their own.
     */
    public static void sendIfChanged(KeycloakSession session, RealmModel realm, String userId) {
        var ids = componentIds(realm);
        if (ids.isEmpty()) {
            return;
        }
        String realmId = realm.getId();
        long now = System.currentTimeMillis();
        KeycloakModelUtils.runJobInTransaction(session.getKeycloakSessionFactory(), s -> {
            var store = new OutboxStore(s.getProvider(JpaConnectionProvider.class).getEntityManager());
            ids.forEach(id -> store.add(realmId, id, ScimOutboxRow.USER, userId, ScimOutboxRow.IF_CHANGED, null, now));
        });
        OutboxSender.wakeUp();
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

    /** One outbox row. */
    record Row(String componentId, String type, String resourceId, String op, String memberId) {}

    /**
     * The outbox rows for the recorded changes. A coalescing component also
     * gets the membership changes that the admin path left to it, first,
     * because they came first.
     */
    List<Row> rows() {
        var ldap = handledByLdap();
        var users = users();
        var memberships = memberships();
        var admin = forLane.stream().filter(m -> !ldap.contains(m.userId())).toList();
        var rows = new ArrayList<Row>();
        for (var target : targets) {
            if (target.users()) {
                users.forEach((userId, mode) -> rows.add(new Row(target.componentId(), ScimOutboxRow.USER, userId,
                    switch (mode) {
                        case RECOVERY -> ScimOutboxRow.REPLACE;
                        case NO_RECOVERY -> ScimOutboxRow.REPLACE_ONLY;
                        case IF_CHANGED -> ScimOutboxRow.IF_CHANGED;
                    }, null)));
            }
            if (target.groups()) {
                var changes = new ArrayList<Membership>();
                if (target.coalescing()) {
                    changes.addAll(admin);
                }
                changes.addAll(memberships);
                changes.forEach(m -> rows.add(new Row(target.componentId(), ScimOutboxRow.MEMBERS, m.groupId(),
                    m.isAdd() ? ScimOutboxRow.ADD : ScimOutboxRow.REMOVE, m.userId())));
            }
        }
        return rows;
    }

    /** Writes the rows in the Keycloak transaction, before it commits. */
    private KeycloakTransaction writer() {
        return new org.keycloak.models.AbstractKeycloakTransaction() {
            @Override
            protected void commitImpl() {
                var rows = rows();
                if (rows.isEmpty()) {
                    return;
                }
                var store = new OutboxStore(session.getProvider(JpaConnectionProvider.class).getEntityManager());
                long now = System.currentTimeMillis();
                rows.forEach(r -> store.add(realmId, r.componentId(), r.type(), r.resourceId(), r.op(),
                    r.memberId(), now));
                wrote = true;
            }

            @Override
            protected void rollbackImpl() {
            }
        };
    }

    private boolean wrote;

    /** After the commit: the rows are in the outbox, so the sender of this node can look at once. */
    @Override
    public void commit() {
        done = true;
        if (wrote) {
            OutboxSender.wakeUp();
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
