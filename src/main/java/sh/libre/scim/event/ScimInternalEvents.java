package sh.libre.scim.event;

import java.util.HashSet;
import java.util.Set;

import org.jboss.logging.Logger;
import org.keycloak.events.EventListenerProvider;
import org.keycloak.models.GroupModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.RoleModel;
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
 * {@code admin-on-failure} works. No single event fires for every delete.
 * {@code UserPreRemovedEvent} fires for deletes through the user provider,
 * and {@code UserRemovedEvent} fires for deletes through the user manager.
 * The handler listens to both and sends each user once per session.
 *
 * <p>Direct role grants and revokes, and executed workflow steps, send the
 * user only if its SCIM body changed. Keycloak 26.5 has no workflow step
 * event (it came in 26.6), so the plugin finds that event at run time (see
 * {@link ReflectedEvent}).
 */
final class ScimInternalEvents {

    private static final Logger LOGGER = Logger.getLogger(ScimInternalEvents.class);
    private static final String DELETED_ATTRIBUTE = ScimInternalEvents.class.getName() + ".deleted.";

    // Reflection: Keycloak 26.5 lacks this event. Remove it when the floor reaches 26.6.
    private static final String STEP_EXECUTED =
        "org.keycloak.models.workflow.WorkflowProviderEvent$WorkflowStepExecutedEvent";
    private static final ReflectedEvent STEP = ReflectedEvent.find(STEP_EXECUTED,
        "getKeycloakSession", "getRealm", "getResourceType", "getResourceId", "getStepProviderId");

    /**
     * Workflow steps that fire their own events, which the plugin already
     * handles. A send after them would only repeat the work.
     */
    static final Set<String> STEPS_WITH_OWN_EVENTS =
        Set.of("join-group", "leave-group", "grant-role", "revoke-role", "delete-user");

    private ScimInternalEvents() {}

    /** Whether this Keycloak version has the executed workflow step event. */
    static boolean workflowEventsSupported() {
        return STEP != null;
    }

    static void onEvent(ProviderEvent event) {
        if (event instanceof UserModel.UserPreRemovedEvent removed) {
            onUserRemoved(removed.getKeycloakSession(), removed.getRealm(), removed.getUser());
        } else if (event instanceof UserModel.UserRemovedEvent removed) {
            onUserRemoved(removed.getKeycloakSession(), removed.getRealm(), removed.getUser());
        } else if (event instanceof GroupModel.GroupMemberJoinEvent join) {
            PendingChanges.groupMembersChanged(join.getKeycloakSession(), join.getRealm(), join.getGroup().getId());
            onMembership(join.getKeycloakSession(), join.getRealm(), join.getGroup(), join.getUser(), true);
        } else if (event instanceof GroupModel.GroupMemberLeaveEvent leave) {
            PendingChanges.groupMembersChanged(leave.getKeycloakSession(), leave.getRealm(),
                leave.getGroup().getId());
            onMembership(leave.getKeycloakSession(), leave.getRealm(), leave.getGroup(), leave.getUser(), false);
        } else if (event instanceof RoleModel.RoleGrantedEvent granted) {
            onRoleChange(granted.getKeycloakSession(), granted.getRealm(), granted.getUser());
        } else if (event instanceof RoleModel.RoleRevokedEvent revoked) {
            onRoleChange(revoked.getKeycloakSession(), revoked.getRealm(), revoked.getUser());
        } else if (STEP != null && STEP.matches(event)) {
            onWorkflowStep(
                (KeycloakSession) STEP.get(event, "getKeycloakSession"),
                (RealmModel) STEP.get(event, "getRealm"),
                STEP.get(event, "getResourceType"),
                (String) STEP.get(event, "getResourceId"),
                (String) STEP.get(event, "getStepProviderId"));
        }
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
     * @param resourceType the step's resource type, an enum (an Object, because the event is read by reflection)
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
