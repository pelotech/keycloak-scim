package sh.libre.scim.event;

import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;

import org.jboss.logging.Logger;
import org.keycloak.events.EventListenerProvider;
import org.keycloak.models.GroupModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.provider.ProviderEvent;

import sh.libre.scim.core.PendingChanges;

/**
 * Keycloak-internal events that change what the SCIM server must hold. They
 * fire for every caller: the admin API, identity-provider mappers, workflow
 * steps, and other providers. The membership handlers only record the
 * change. The plugin sends it after the transaction commits (see
 * {@link PendingChanges}).
 *
 * <p>A user delete is sent at once, inside the delete's transaction, so that
 * {@code rollback-strategy} works. No single event fires for every delete.
 * {@code UserPreRemovedEvent} fires for deletes through the user provider,
 * and {@code UserRemovedEvent} fires for deletes through the user manager.
 * The handler listens to both and sends each user once per session.
 */
final class ScimInternalEvents {

    private static final Logger LOGGER = Logger.getLogger(ScimInternalEvents.class);
    private static final String DELETED_ATTRIBUTE = ScimInternalEvents.class.getName() + ".deleted.";

    // Keycloak 26.0 membership events name the group but not the user. Newer
    // versions add getUser(). Look it up once, so the plugin still loads on 26.0.
    private static final Method JOIN_USER = userAccessor(GroupModel.GroupMemberJoinEvent.class);
    private static final Method LEAVE_USER = userAccessor(GroupModel.GroupMemberLeaveEvent.class);

    private ScimInternalEvents() {}

    /** Whether this Keycloak version tells which user joined or left a group. */
    static boolean supported() {
        return JOIN_USER != null && LEAVE_USER != null;
    }

    static void onEvent(ProviderEvent event) {
        if (event instanceof UserModel.UserPreRemovedEvent removed) {
            onUserRemoved(removed.getKeycloakSession(), removed.getRealm(), removed.getUser());
        } else if (event instanceof UserModel.UserRemovedEvent removed) {
            onUserRemoved(removed.getKeycloakSession(), removed.getRealm(), removed.getUser());
        } else if (event instanceof GroupModel.GroupMemberJoinEvent join && JOIN_USER != null) {
            onMembership(join.getKeycloakSession(), join.getRealm(), join.getGroup(), userOf(JOIN_USER, join), true);
        } else if (event instanceof GroupModel.GroupMemberLeaveEvent leave && LEAVE_USER != null) {
            onMembership(leave.getKeycloakSession(), leave.getRealm(), leave.getGroup(),
                userOf(LEAVE_USER, leave), false);
        }
    }

    private static Method userAccessor(Class<?> eventType) {
        try {
            return eventType.getMethod("getUser");
        } catch (NoSuchMethodException e) {
            return null;
        }
    }

    private static UserModel userOf(Method accessor, ProviderEvent event) {
        try {
            return (UserModel) accessor.invoke(event);
        } catch (ReflectiveOperationException e) {
            LOGGER.debugf(e, "SCIM: cannot read the user of %s", event.getClass().getName());
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    static void onUserRemoved(KeycloakSession session, RealmModel realm, UserModel user) {
        if (user == null || realm == null || !usesScim(realm)) {
            return;
        }
        // A delete through the user manager fires both events. Send it once.
        String key = DELETED_ATTRIBUTE + realm.getId();
        var sent = (Set<String>) session.getAttribute(key);
        if (sent == null) {
            sent = new HashSet<>();
            session.setAttribute(key, sent);
        }
        if (!sent.add(user.getId())) {
            return;
        }
        var listener = (ScimEventListenerProvider) session.getProvider(EventListenerProvider.class, "scim");
        listener.deleteUser(realm, user.getId());
    }

    /** The same switch as the admin and user events: the realm must use the scim listener. */
    private static boolean usesScim(RealmModel realm) {
        return realm.getEventsListenersStream().anyMatch("scim"::equals);
    }

    static void onMembership(KeycloakSession session, RealmModel realm, GroupModel group, UserModel user,
            boolean isAdd) {
        if (user == null) {
            return;
        }
        if (realm == null) {
            LOGGER.debugf("SCIM: membership change of user %s without a realm in the session; not sent",
                user.getId());
            return;
        }
        if (!usesScim(realm)) {
            return;
        }
        PendingChanges.membership(session, realm, group.getId(), user.getId(), isAdd,
            ScimEventListenerProvider.groupConfersScimRole(group));
    }
}
