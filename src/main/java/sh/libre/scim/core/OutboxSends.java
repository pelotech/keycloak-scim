package sh.libre.scim.core;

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
            case OutboxWork.Upsert u -> {
                if (user) {
                    upsertUser(session, realm, client, u);
                } else {
                    upsertGroup(session, realm, client, u);
                }
            }
            case OutboxWork.Members m -> {
                var items = m.changes().stream()
                    .map(c -> new ScimGroupLane.Item(realm.getId(), component.getId(), key.resourceId(), c.userId(),
                        c.isAdd(), 0))
                    .toList();
                client.sendMembershipBatch(GroupAdapter::new, key.resourceId(), items);
            }
        }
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
