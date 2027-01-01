package sh.libre.scim.core;

import java.util.List;
import java.util.function.Predicate;

import org.jboss.logging.Logger;
import org.keycloak.component.ComponentModel;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;

import sh.libre.scim.config.ScimSettings;
import sh.libre.scim.jpa.ScimOutboxRow;
import sh.libre.scim.jpa.ScimResource;
import sh.libre.scim.outbox.OutboxWork;

/**
 * Runs one outbox send with a {@link ScimClient}, from the Keycloak state
 * that {@code session} reads now. A failure throws, so that the sender keeps
 * the rows and tries again later.
 */
public final class OutboxSends {

    private static final Logger LOGGER = Logger.getLogger(OutboxSends.class);

    private OutboxSends() {
    }

    /** Sends {@code send}. Returns normally when there was nothing to send. */
    public static void perform(KeycloakSession session, RealmModel realm, ComponentModel component,
            OutboxWork.Send send) {
        var settings = ScimSettings.of(component);
        var key = send.key();
        // LdapGroups sends membership PATCHes, so groups-enabled decides.
        boolean user = ScimOutboxRow.USER.equals(key.type());
        if (!settings.enabled() || (user ? !settings.usersEnabled() : !settings.groupsEnabled())) {
            LOGGER.debugf("SCIM outbox: component %s does not send %s now; dropped", component.getId(), key.type());
            return;
        }
        var client = ScimClient.forOutbox(component, session);
        switch (send) {
            case OutboxWork.Delete d -> {
                if (user) {
                    client.delete(UserAdapter::new, key.resourceId());
                } else {
                    client.delete(GroupAdapter::new, key.resourceId());
                }
            }
            case OutboxWork.Upsert u when ScimOutboxRow.LDAP_GROUPS.equals(key.type()) ->
                LdapMemberships.send(session, realm, client, key.resourceId());
            case OutboxWork.Upsert u -> {
                if (user) {
                    upsertUser(session, realm, client, u);
                } else {
                    upsertGroup(session, realm, client, u);
                }
            }
            case OutboxWork.Members m -> client.sendMembershipBatch(GroupAdapter::new, key.resourceId(),
                fromState(m.changes(), userId -> isDirectMember(session, realm, userId, key.resourceId())));
        }
    }

    /**
     * One change for each user whose membership differs from the server's. The first row of a user
     * tells the server's state (an add means it was not a member). Keycloak's state now tells the
     * target. Two nodes can commit their rows in an order other than the row ids, so the last row
     * can be older than the state.
     */
    static List<OutboxWork.Change> fromState(List<OutboxWork.Change> changes, Predicate<String> isMember) {
        var firstOfUser = new java.util.LinkedHashMap<String, Boolean>();
        changes.forEach(c -> firstOfUser.putIfAbsent(c.userId(), c.isAdd()));
        var out = new java.util.ArrayList<OutboxWork.Change>();
        firstOfUser.forEach((userId, firstIsAdd) -> {
            boolean member = isMember.test(userId);
            if (member == firstIsAdd) { // the server had !firstIsAdd
                out.add(new OutboxWork.Change(userId, member));
            }
        });
        return out;
    }

    private static boolean isDirectMember(KeycloakSession session, RealmModel realm, String userId, String groupId) {
        var user = session.users().getUserById(realm, userId);
        return user != null && user.getGroupsStream().anyMatch(g -> groupId.equals(g.getId()));
    }

    /**
     * Creates users in /Bulk requests of at most {@code users-bulk-batch-size}
     * users, capped at the server's maxOperations. A user that has a mapping
     * already is skipped, so a second try after a failure sends only the
     * users that the first try did not create.
     *
     * @return the users that failed; their rows must be tried again
     */
    public static int bulkCreateUsers(KeycloakSession session, RealmModel realm, ComponentModel component,
            List<String> userIds) {
        var settings = ScimSettings.of(component);
        if (!settings.enabled() || !settings.usersEnabled()) {
            return 0;
        }
        var client = ScimClient.forOutbox(component, session);
        int size = client.serverCapabilities().batchSize(settings.usersBulkBatchSize());
        int failed = 0;
        for (int from = 0; from < userIds.size(); from += size) {
            failed += client.bulkCreateUsers(userIds.subList(from, Math.min(userIds.size(), from + size))).failed();
        }
        return failed;
    }

    private static void upsertUser(KeycloakSession session, RealmModel realm, ScimClient client,
            OutboxWork.Upsert send) {
        var user = session.users().getUserById(realm, send.key().resourceId());
        if (user == null) {
            return; // gone: its delete row comes, or came, on its own
        }
        switch (send.op()) {
            case ScimOutboxRow.CREATE -> {
                if (hasMapping(session, realm, send.key())) {
                    client.replace(UserAdapter::new, user);
                } else {
                    client.create(UserAdapter::new, user);
                }
            }
            case ScimOutboxRow.REPLACE_ONLY -> client.replaceWithoutRecovery(user);
            case ScimOutboxRow.IF_CHANGED -> client.replaceIfChanged(user);
            default -> client.replace(UserAdapter::new, user);
        }
    }

    private static void upsertGroup(KeycloakSession session, RealmModel realm, ScimClient client,
            OutboxWork.Upsert send) {
        var group = session.groups().getGroupById(realm, send.key().resourceId());
        if (group == null) {
            return;
        }
        if (ScimOutboxRow.CREATE.equals(send.op()) && !hasMapping(session, realm, send.key())) {
            client.create(GroupAdapter::new, group);
        } else {
            client.replace(GroupAdapter::new, group);
        }
    }

    private static boolean hasMapping(KeycloakSession session, RealmModel realm, OutboxWork.Key key) {
        return !session.getProvider(JpaConnectionProvider.class).getEntityManager()
            .createNamedQuery("findById", ScimResource.class)
            .setParameter("type", key.type())
            .setParameter("realmId", realm.getId())
            .setParameter("componentId", key.componentId())
            .setParameter("id", key.resourceId())
            .setMaxResults(1)
            .getResultList().isEmpty();
    }
}
