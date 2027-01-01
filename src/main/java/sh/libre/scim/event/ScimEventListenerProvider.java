package sh.libre.scim.event;

import java.util.HashMap;
import java.util.regex.*;

import org.jboss.logging.Logger;
import org.keycloak.events.Details;
import org.keycloak.events.Event;
import org.keycloak.events.EventListenerProvider;
import org.keycloak.events.EventType;
import org.keycloak.events.admin.AdminEvent;
import org.keycloak.events.admin.OperationType;
import org.keycloak.events.admin.ResourceType;
import org.keycloak.models.GroupModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.utils.RoleUtils;

import sh.libre.scim.core.PendingChanges;
import sh.libre.scim.core.ScimDispatcher;
import sh.libre.scim.jpa.ScimOutboxRow;

public class ScimEventListenerProvider implements EventListenerProvider {
    final Logger LOGGER = Logger.getLogger(ScimEventListenerProvider.class);
    ScimDispatcher dispatcher;
    KeycloakSession session;
    HashMap<ResourceType, Pattern> patterns = new HashMap<ResourceType, Pattern>();

    public ScimEventListenerProvider(KeycloakSession session) {
        this.session = session;
        dispatcher = new ScimDispatcher(session);
        patterns.put(ResourceType.USER, Pattern.compile("users/(.+)"));
        // Only three paths: "groups" (a move to the top level), "groups/{id}",
        // and "groups/{id}/children" (a move under {id}, or a subgroup create).
        // With CREATE, "groups/{id}/children" names the parent. The code
        // creates the parent, not the new subgroup. This is a known gap. It
        // is tracked separately and not changed here.
        patterns.put(ResourceType.GROUP, Pattern.compile("^groups(?:/([^/]+)(/children)?)?$"));
        patterns.put(ResourceType.GROUP_MEMBERSHIP, Pattern.compile("users/(.+)/groups/(.+)"));
        patterns.put(ResourceType.REALM_ROLE_MAPPING, Pattern.compile("^(.+)/(.+)/role-mappings"));
        patterns.put(ResourceType.CLIENT_ROLE_MAPPING, Pattern.compile("^(.+)/(.+)/role-mappings"));
    }

    @Override
    public void close() {
        // Releases the dispatcher's cached ScimClients (Apache HttpClient
        // pools). Without this, every Keycloak session would leak whatever
        // SCIM clients its dispatcher accumulated.
        dispatcher.close();
    }

    @Override
    public void onEvent(Event event) {
        // An identity provider's first login creates the user without an
        // admin event, after the IdP mappers have set its attributes and groups.
        // Self-registration also sends REGISTER, but waits for VERIFY_EMAIL.
        if (event.getType() == EventType.REGISTER && event.getDetails() != null
                && "broker".equals(event.getDetails().get(Details.REGISTER_METHOD))) {
            createUser(event.getUserId());
        }
        // The identity provider's data can change the user at each login,
        // without an event. Send the user after commit, only if it changed.
        if (event.getType() == EventType.LOGIN && event.getDetails() != null
                && event.getDetails().get(Details.IDENTITY_PROVIDER) != null) {
            PendingChanges.brokeredLogin(session, session.getContext().getRealm(), event.getUserId());
        }
        if (event.getType() == EventType.VERIFY_EMAIL) {
            user(event.getUserId(), ScimOutboxRow.CREATE);
        }
        if (event.getType() == EventType.UPDATE_EMAIL || event.getType() == EventType.UPDATE_PROFILE) {
            user(event.getUserId(), ScimOutboxRow.REPLACE);
        }
    }

    /**
     * Records a user delete, in the delete's transaction. Every delete path
     * reaches this through {@link ScimInternalEvents}: the admin API, account
     * deletion, workflows, and the user storage.
     */
    void deleteUser(RealmModel realm, String userId) {
        PendingChanges.user(session, realm, userId, ScimOutboxRow.DELETE);
    }

    private void createUser(String userId) {
        user(userId, ScimOutboxRow.CREATE);
        // A group replace does not carry members with groups-update-method=patch, so
        // send each membership. With groups-update-method=put this is a full replace.
        var user = getUser(userId);
        if (user != null) {
            user.getGroupsStream().forEach(group -> PendingChanges.membership(session, session.getContext().getRealm(),
                group.getId(), userId, true, false));
        }
    }

    @Override
    public void onEvent(AdminEvent event, boolean includeRepresentation) {
        // A change to a role, or a deleted client, can change the roles of
        // any number of users. The path does not matter.
        var type = event.getResourceType();
        if (type == ResourceType.REALM_ROLE || type == ResourceType.CLIENT_ROLE
                || (type == ResourceType.CLIENT && event.getOperationType() == OperationType.DELETE)) {
            dispatcher.requestRoleRefresh();
            return;
        }
        var pattern = patterns.get(type);
        if (pattern == null) {
            return;
        }
        var matcher = pattern.matcher(event.getResourcePath());
        if (!matcher.find()) {
            return;
        }
        if (type == ResourceType.USER) {
            var userId = matcher.group(1);
            LOGGER.infof("%s %s", userId, event.getOperationType());
            if (event.getOperationType() == OperationType.CREATE) {
                createUser(userId);
            }
            if (event.getOperationType() == OperationType.UPDATE) {
                user(userId, ScimOutboxRow.REPLACE);
            }
        }
        if (type == ResourceType.GROUP) {
            var groupId = matcher.group(1);
            boolean children = matcher.group(2) != null;
            var op = event.getOperationType();
            LOGGER.infof("group %s %s", groupId, op);
            if (op == OperationType.UPDATE && (groupId == null || children)) {
                // A move. The path names the new parent, or no group, and a
                // move does not change the moved group's SCIM body. Only the
                // members' roles can change.
                dispatcher.requestRoleRefresh();
                return;
            }
            if (groupId == null) {
                return;
            }
            var realm = session.getContext().getRealm();
            if (op == OperationType.CREATE) {
                PendingChanges.group(session, realm, groupId, ScimOutboxRow.CREATE);
            }
            if (op == OperationType.UPDATE) {
                PendingChanges.group(session, realm, groupId, ScimOutboxRow.REPLACE);
            }
            if (op == OperationType.DELETE) {
                PendingChanges.group(session, realm, groupId, ScimOutboxRow.DELETE);
                dispatcher.requestRoleRefresh();
            }
        }
        if (type == ResourceType.GROUP_MEMBERSHIP) {
            var userId = matcher.group(1);
            var groupId = matcher.group(2);
            LOGGER.infof("%s %s from %s", event.getOperationType(), userId, groupId);
            boolean isAdd = event.getOperationType() == OperationType.CREATE;
            // Only effective SCIM roles change the user payload. Keep the existing
            // conservative user update when the group cannot be resolved.
            var group = getGroup(groupId);
            boolean updateUser = group == null || groupConfersScimRole(group);
            // The outbox sends the user before the membership, so the PATCH finds its remote id.
            PendingChanges.membership(session, session.getContext().getRealm(), groupId, userId, isAdd, updateUser);
        }
        if (type == ResourceType.REALM_ROLE_MAPPING
                || type == ResourceType.CLIENT_ROLE_MAPPING) {
            var kind = matcher.group(1);
            var id = matcher.group(2);
            LOGGER.infof("%s %s %s roles", event.getOperationType(), kind, id);
            if ("users".equals(kind)) {
                user(id, ScimOutboxRow.REPLACE);
            } else if ("groups".equals(kind)) {
                // Was a PUT for every member, inside this request. A role
                // refresh after commit reaches members of subgroups too, and
                // sends only users whose roles changed.
                dispatcher.requestRoleRefresh();
            }
        }
    }

    private void user(String userId, String op) {
        PendingChanges.user(session, session.getContext().getRealm(), userId, op);
    }

    private UserModel getUser(String id) {
        return session.users().getUserById(session.getContext().getRealm(), id);
    }

    private GroupModel getGroup(String id) {
        return session.groups().getGroupById(session.getContext().getRealm(), id);
    }

    /**
     * Whether the group, or any parent group, has a role mapping whose
     * composite expansion includes a role marked scim="true". This is the
     * same set of roles UserAdapter sends. If false, a membership change on
     * this group cannot change any member's SCIM roles.
     */
    // package-private for tests
    static boolean groupConfersScimRole(GroupModel group) {
        for (var g = group; g != null; g = g.getParent()) {
            boolean marked = RoleUtils.expandCompositeRolesStream(g.getRoleMappingsStream())
                    .anyMatch(r -> "true".equals(r.getFirstAttribute("scim")));
            if (marked) {
                return true;
            }
        }
        return false;
    }
}
