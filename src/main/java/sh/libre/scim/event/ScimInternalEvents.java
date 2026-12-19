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
 *
 * <p>Newer Keycloak versions add events that the plugin finds at run time
 * (see {@link ReflectedEvent}): direct role grants and revokes (26.4), and
 * executed workflow steps (26.6). Both send the user only if its SCIM body
 * changed.
 */
final class ScimInternalEvents {

    private static final Logger LOGGER = Logger.getLogger(ScimInternalEvents.class);
    private static final String DELETED_ATTRIBUTE = ScimInternalEvents.class.getName() + ".deleted.";

    // Keycloak 26.0 membership events name the group but not the user. Newer
    // versions add getUser(). Look it up once, so the plugin still loads on 26.0.
    private static final Method JOIN_USER = userAccessor(GroupModel.GroupMemberJoinEvent.class);
    private static final Method LEAVE_USER = userAccessor(GroupModel.GroupMemberLeaveEvent.class);

    private static final String ROLE_GRANTED = "org.keycloak.models.RoleModel$RoleGrantedEvent";
    private static final String ROLE_REVOKED = "org.keycloak.models.RoleModel$RoleRevokedEvent";
    private static final String STEP_EXECUTED =
        "org.keycloak.models.workflow.WorkflowProviderEvent$WorkflowStepExecutedEvent";
    private static final ReflectedEvent GRANTED =
        ReflectedEvent.find(ROLE_GRANTED, "getKeycloakSession", "getRealm", "getUser");
    private static final ReflectedEvent REVOKED =
        ReflectedEvent.find(ROLE_REVOKED, "getKeycloakSession", "getRealm", "getUser");
    private static final ReflectedEvent STEP = ReflectedEvent.find(STEP_EXECUTED,
        "getKeycloakSession", "getRealm", "getResourceType", "getResourceId", "getStepProviderId");

    /**
     * Workflow steps that fire their own events, which the plugin already
     * handles. A send after them would only repeat the work.
     */
    static final Set<String> STEPS_WITH_OWN_EVENTS =
        Set.of("join-group", "leave-group", "grant-role", "revoke-role", "delete-user");

    private ScimInternalEvents() {}

    /** Whether this Keycloak version tells which user joined or left a group. */
    static boolean supported() {
        return JOIN_USER != null && LEAVE_USER != null;
    }

    /** Whether this Keycloak version has the direct role grant and revoke events. */
    static boolean roleEventsSupported() {
        return GRANTED != null && REVOKED != null;
    }

    /** Whether this Keycloak version has the executed workflow step event. */
    static boolean workflowEventsSupported() {
        return STEP != null;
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
        } else if (GRANTED != null && GRANTED.matches(event)) {
            onRoleChange(GRANTED, event);
        } else if (REVOKED != null && REVOKED.matches(event)) {
            onRoleChange(REVOKED, event);
        } else if (STEP != null && STEP.matches(event)) {
            onWorkflowStep(
                (KeycloakSession) STEP.get(event, "getKeycloakSession"),
                (RealmModel) STEP.get(event, "getRealm"),
                STEP.get(event, "getResourceType"),
                (String) STEP.get(event, "getResourceId"),
                (String) STEP.get(event, "getStepProviderId"));
        }
    }

    private static void onRoleChange(ReflectedEvent type, ProviderEvent event) {
        onRoleChange((KeycloakSession) type.get(event, "getKeycloakSession"),
            (RealmModel) type.get(event, "getRealm"), (UserModel) type.get(event, "getUser"));
    }

    /**
     * Records a direct role grant or revoke. The send after the commit skips
     * the user if its SCIM body did not change, so a role that no SCIM role
     * depends on costs no request.
     */
    static void onRoleChange(KeycloakSession session, RealmModel realm, UserModel user) {
        if (user == null) {
            return;
        }
        if (realm == null) {
            LOGGER.debugf("SCIM: role change of user %s without a realm in the session; not sent", user.getId());
            return;
        }
        if (!usesScim(realm)) {
            return;
        }
        PendingChanges.roleChanged(session, realm, user.getId());
    }

    /**
     * Sends a user after a workflow step. The step's transaction has already
     * committed, so the send goes to the worker pool at once.
     *
     * @param resourceType the step's resource type, an enum of a class that
     *     only newer Keycloak versions have
     */
    static void onWorkflowStep(KeycloakSession session, RealmModel realm, Object resourceType, String userId,
            String stepId) {
        if (!(resourceType instanceof Enum<?> type) || !"USERS".equals(type.name()) || userId == null) {
            return;
        }
        if (STEPS_WITH_OWN_EVENTS.contains(stepId) || realm == null || !usesScim(realm)) {
            return;
        }
        PendingChanges.sendIfChanged(session, realm, userId);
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
