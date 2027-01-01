package sh.libre.scim.storage;

import java.net.URI;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import jakarta.ws.rs.core.MediaType;

import org.jboss.logging.Logger;
import org.keycloak.common.util.MultivaluedHashMap;
import org.keycloak.component.ComponentModel;
import org.keycloak.component.ComponentValidationException;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.utils.KeycloakModelUtils;
import org.keycloak.models.utils.PostMigrationEvent;
import org.keycloak.provider.ProviderConfigProperty;
import org.keycloak.provider.ProviderConfigurationBuilder;
import org.keycloak.storage.UserStorageProviderFactory;
import org.keycloak.storage.UserStorageProviderModel;
import org.keycloak.storage.user.ImportSynchronization;
import org.keycloak.storage.user.SynchronizationResult;

import sh.libre.scim.config.KeyMove;
import sh.libre.scim.config.NodeSettings;
import sh.libre.scim.config.Renames;
import sh.libre.scim.config.ScimSettings;
import sh.libre.scim.core.ScimDispatcher;
import sh.libre.scim.config.StartupKeyMove;
import sh.libre.scim.core.ExtensionAttributeMappings;
import sh.libre.scim.core.OAuthClientCredentialsTokenSource;
import sh.libre.scim.core.ScimSync;
import sh.libre.scim.reconcile.ReconcilerConfigValidator;
import sh.libre.scim.reconcile.ScheduleWatcher;


public class ScimStorageProviderFactory
        implements UserStorageProviderFactory<ScimStorageProvider>, ImportSynchronization {
    private static final Logger LOGGER = Logger.getLogger(ScimStorageProviderFactory.class);
    public final static String ID = "scim";
    /**
     * A session attribute. When TRUE, a save only moves old keys and runs no
     * checks. Set it only in a session that does nothing but the startup move:
     * a session attribute stays for the whole session.
     */
    public static final String KEY_MOVE_ATTRIBUTE = "scim.config.keyMove";

    public static String reconcilerTaskName(String componentId) {
        return "scim-reconciler-" + componentId;
    }

    protected static final List<ProviderConfigProperty> configMetadata;

    /** The names of the form properties, in form order. */
    public static List<String> formKeys() {
        return configMetadata.stream().map(ProviderConfigProperty::getName).toList();
    }

    static {
        configMetadata = ProviderConfigurationBuilder.create()
                .property()
                .name(ScimSettings.ENDPOINT)
                .type(ProviderConfigProperty.STRING_TYPE)
                .label("Connection: SCIM base URL")
                .helpText("The base URL of the SCIM 2.0 server, for example https://scim.example.com/scim/v2. Required.")
                .add()
                .property()
                .name(ScimSettings.CONTENT_TYPE)
                .type(ProviderConfigProperty.LIST_TYPE)
                .label("Connection: request content type")
                .helpText("The Content-Type of requests that have a body. Default application/scim+json. Use application/json only if the server rejects application/scim+json.")
                .options(MediaType.APPLICATION_JSON, ScimSettings.DEFAULT_CONTENT_TYPE)
                .defaultValue(ScimSettings.DEFAULT_CONTENT_TYPE)
                .add()
                .property()
                .name(ScimSettings.AUTH_METHOD)
                .type(ProviderConfigProperty.LIST_TYPE)
                .label("Connection: authentication")
                .helpText("How the plugin signs in to the SCIM server. Default none. Fill in the fields below that start with the same word.")
                .options("none", "basic", "bearer", "oauth-client-credentials")
                .defaultValue("none")
                .add()
                .property()
                .name(ScimSettings.AUTH_BASIC_USERNAME)
                .type(ProviderConfigProperty.STRING_TYPE)
                .label("Connection: basic username")
                .helpText("The username for basic authentication. Required when authentication is basic.")
                .add()
                .property()
                .name(ScimSettings.AUTH_BASIC_PASSWORD)
                .type(ProviderConfigProperty.PASSWORD)
                .label("Connection: basic password")
                .helpText("The password for basic authentication. Required when authentication is basic. A Keycloak vault reference such as ${vault.scim-secret} works. See Configuration: Vault references.")
                .secret(true)
                .add()
                .property()
                .name(ScimSettings.AUTH_BEARER_TOKEN)
                .type(ProviderConfigProperty.PASSWORD)
                .label("Connection: bearer token")
                .helpText("The token for bearer authentication. Required when authentication is bearer. A Keycloak vault reference such as ${vault.scim-secret} works. See Configuration: Vault references.")
                .secret(true)
                .add()
                .property()
                .name(ScimSettings.AUTH_OAUTH_TOKEN_URL)
                .type(ProviderConfigProperty.STRING_TYPE)
                .label("Connection: OAuth token URL")
                .helpText("The OAuth 2.0 token endpoint, for example https://idp.example.com/realms/main/protocol/openid-connect/token. When authentication is oauth-client-credentials, set this or the OAuth issuer URL. This URL wins when you set both.")
                .add()
                .property()
                .name(ScimSettings.AUTH_OAUTH_ISSUER_URL)
                .type(ProviderConfigProperty.STRING_TYPE)
                .label("Connection: OAuth issuer URL")
                .helpText("The OpenID Connect issuer, for example https://idp.example.com/realms/main. The plugin reads the token endpoint from the discovery document of the issuer. Used only when the OAuth token URL is empty.")
                .add()
                .property()
                .name(ScimSettings.AUTH_OAUTH_CLIENT_ID)
                .type(ProviderConfigProperty.STRING_TYPE)
                .label("Connection: OAuth client ID")
                .helpText("Required when authentication is oauth-client-credentials.")
                .add()
                .property()
                .name(ScimSettings.AUTH_OAUTH_CLIENT_SECRET)
                .type(ProviderConfigProperty.PASSWORD)
                .label("Connection: OAuth client secret")
                .helpText("Required when authentication is oauth-client-credentials. A Keycloak vault reference such as ${vault.scim-secret} works. See Configuration: Vault references.")
                .secret(true)
                .add()
                .property()
                .name(ScimSettings.AUTH_OAUTH_SCOPE)
                .type(ProviderConfigProperty.STRING_TYPE)
                .label("Connection: OAuth scope")
                .helpText("Optional. Scopes, separated by spaces, sent as the scope parameter of the token request. Leave empty to send none.")
                .add()
                .property()
                .name(ScimSettings.AUTH_OAUTH_CLIENT_AUTH)
                .type(ProviderConfigProperty.LIST_TYPE)
                .label("Connection: OAuth client authentication")
                .helpText("How the token request sends the client ID and secret. Default basic: in an Authorization header (client_secret_basic). post: in the form body (client_secret_post).")
                .options("basic", "post")
                .defaultValue("basic")
                .add()
                .property()
                .name(ScimSettings.USERS_ENABLED)
                .type(ProviderConfigProperty.BOOLEAN_TYPE)
                .label("Users: send users")
                .helpText("When on, the plugin sends user changes to the SCIM server. Default on. This does not choose which users are sent. To do that, use \"Users: send only users with this role\".")
                .defaultValue("true")
                .add()
                .property()
                .name(ScimSettings.USERS_REQUIRED_ROLE)
                .type(ProviderConfigProperty.STRING_TYPE)
                .label("Users: send only users with this role")
                .helpText("Optional. Leave empty to send all users. When set, only users who have this realm role are sent. The role can come directly, from a group, or from a composite role. The role must exist when you save. To leave out one user or group, set its scim-skip attribute to true.")
                .add()
                .property()
                .name(ScimSettings.USERS_USERNAME_SOURCE)
                .type(ProviderConfigProperty.LIST_TYPE)
                .label("Users: SCIM userName from")
                .helpText("The Keycloak field that becomes the SCIM userName. Default username.")
                .options("username", "email")
                .defaultValue("username")
                .add()
                .property()
                .name(ScimSettings.USERS_UPDATE_METHOD)
                .type(ProviderConfigProperty.LIST_TYPE)
                .label("Users: update method")
                .helpText("How the plugin updates a user that exists on the server. Default put: send the whole user. patch: send a PATCH; the server must support PATCH on users.")
                .options("put", "patch")
                .defaultValue("put")
                .add()
                .property()
                .name(ScimSettings.USERS_PATCH_CHANGED_ONLY)
                .type(ProviderConfigProperty.BOOLEAN_TYPE)
                .label("Users: PATCH only changed attributes")
                .helpText("With users-update-method=patch: when on, a user PATCH sends only the attributes that changed since the last PATCH, and a remove for each attribute that is gone. The plugin stores a short hash of each attribute, not its value. The first PATCH of each user is full. Default off.")
                .defaultValue("false")
                .add()
                .property()
                .name(ScimSettings.USERS_CREATE_ON_UPDATE)
                .type(ProviderConfigProperty.BOOLEAN_TYPE)
                .label("Users: create a missing user on update")
                .helpText("When on, an update to a user with no SCIM mapping creates the user on the server. Default off: a missing mapping is logged as an error. The server can already have this user. Check how it treats a repeated create before you turn this on.")
                .defaultValue("false")
                .add()
                .property()
                .name(ScimSettings.USERS_REMOVAL)
                .type(ProviderConfigProperty.LIST_TYPE)
                .label("Users: when a user is removed")
                .helpText("What the plugin does on the server when a user is deleted in Keycloak. Default deactivate: set active to false and keep the mapping, so a returning user gets the same remote id. delete: delete the remote user and the mapping. Groups are always deleted.")
                .options("deactivate", "delete")
                .defaultValue("deactivate")
                .add()
                .property()
                .name(ScimSettings.USERS_ADOPT_ON_CONFLICT)
                .type(ProviderConfigProperty.LIST_TYPE)
                .label("Users: adopt the server user on a create conflict")
                .helpText("What the plugin does when a user create gets HTTP 409, because the server already has the user. Default external-id: link the server user whose externalId is the Keycloak user id. external-id-or-username: also link the server user with the same userName. Use it only when no other system writes users to this server. off: the create fails.")
                .options("external-id", "external-id-or-username", "off")
                .defaultValue("external-id")
                .add()
                .property()
                .name(ScimSettings.USERS_EXTENSION_ATTRIBUTES)
                .type(ProviderConfigProperty.MULTIVALUED_STRING_TYPE)
                .label("Users: extension attributes")
                .helpText("One row for each attribute: \"<Keycloak attribute> = <schema URN>:<attribute> [; type=<type>] [; multi]\". Types: string (default), boolean, integer, decimal, dateTime, reference. See Configuration: Extension attributes.")
                .add()
                .property()
                .name(ScimSettings.USERS_BULK_CREATE)
                .type(ProviderConfigProperty.BOOLEAN_TYPE)
                .label("Users: create in bulk from LDAP")
                .helpText("When on, user creates from LDAP (a sync or a first login) are sent in SCIM /Bulk requests. Default off. A server that says it has no /Bulk, or that rejects /Bulk, gets one request per user. The plugin caps \"Users: bulk batch size\" at the server's maxOperations. Cannot be used with \"Failures\" set to undo-change or undo-if-temporary.")
                .defaultValue("false")
                .add()
                .property()
                .name(ScimSettings.REPLACE_IF_MATCH)
                .type(ProviderConfigProperty.BOOLEAN_TYPE)
                .label("Replace: send If-Match")
                .helpText("When on, and the server's /ServiceProviderConfig says etag.supported=true, a PUT of a user or a group sends the server's last version of the resource in If-Match. This includes a PUT in a /Bulk request. If someone changed the resource on the server, the server answers 412. The plugin then reads the resource again, logs a WARN, counts the conflict in keycloak_scim_conflicts_total, and sends the PUT once more with the new version. Keycloak stays the source of the data. Default off.")
                .defaultValue("false")
                .add()
                .property()
                .name(ScimSettings.PATCH_IF_MATCH)
                .type(ProviderConfigProperty.BOOLEAN_TYPE)
                .label("PATCH: send If-Match")
                .helpText("When on, and the server's /ServiceProviderConfig says etag.supported=true, a PATCH of a user or a group sends the server's last version of the resource in If-Match. This includes a PATCH in a /Bulk request. On 412, the plugin reads the resource again, logs a WARN, counts the conflict in keycloak_scim_conflicts_total, and sends a full PATCH with the new version. When the answer to a PATCH has no version (for example 204), the plugin reads the resource to get it, so each such PATCH costs one more request. Keycloak stays the source of the data. Default off.")
                .defaultValue("false")
                .add()
                .property()
                .name(ScimSettings.USERS_BULK_REPLACE)
                .type(ProviderConfigProperty.BOOLEAN_TYPE)
                .label("Users: replace in bulk on SCIM sync")
                .helpText("When on, a SCIM sync (full, changed users, or role refresh) sends its user replaces in SCIM /Bulk requests. Default off. The batch size is \"Users: bulk batch size\", capped at the maxOperations in the server's /ServiceProviderConfig. A server that says it has no /Bulk, or that rejects /Bulk, gets one request per user. A request that the server refuses as too large (413) is sent again as one request per user, which is slow.")
                .defaultValue("false")
                .add()
                .property()
                .name(ScimSettings.USERS_BULK_DELETE)
                .type(ProviderConfigProperty.BOOLEAN_TYPE)
                .label("Users: remove in bulk on reconcile")
                .helpText("When on, the reconciler sends its user removals (DELETE, or a PATCH to active false with \"Users: when a user is removed\" set to deactivate) in SCIM /Bulk requests. Default off. The batch size is \"Users: bulk batch size\", capped at the server's maxOperations. A server that says it has no /Bulk, or that rejects /Bulk, gets one request per user. A deactivate with \"Users: update method\" set to put always goes one user at a time.")
                .defaultValue("false")
                .add()
                .property()
                .name(ScimSettings.GROUPS_BULK_DELETE)
                .type(ProviderConfigProperty.BOOLEAN_TYPE)
                .label("Groups: remove in bulk on reconcile")
                .helpText("When on, the LDAP reconciler sends its group DELETEs in SCIM /Bulk requests, with the batch size of \"Users: bulk batch size\", capped at the maxOperations in the server's /ServiceProviderConfig. A server that says it has no /Bulk, or that rejects /Bulk, gets one DELETE per group. Default off.")
                .defaultValue("false")
                .add()
                .property()
                .name(ScimSettings.USERS_BULK_BATCH_SIZE)
                .type(ProviderConfigProperty.STRING_TYPE)
                .label("Users: bulk batch size")
                .helpText("The most user operations (creates, replaces, and removals) in one /Bulk request. The plugin caps it at the maxOperations in the server's /ServiceProviderConfig. A request that the server refuses as too large (413) falls back to one request per user, which is slow. It must not be larger than the bulk-drain-size node option (default 100). Leave empty to use -Dscim.dispatch.bulkBatchSize if set, else 20.")
                .add()
                .property()
                .name(ScimSettings.GROUPS_ENABLED)
                .type(ProviderConfigProperty.BOOLEAN_TYPE)
                .label("Groups: send groups")
                .helpText("When on, the plugin sends groups and group membership changes. Default on. Turning this off does not stop user changes.")
                .defaultValue("true")
                .add()
                .property()
                .name(ScimSettings.GROUPS_NAME_REGEX)
                .type(ProviderConfigProperty.STRING_TYPE)
                .label("Groups: send only groups whose name matches")
                .helpText("Optional Java regular expression. It must match the whole group name. Leave empty to send all groups. Membership changes in groups that do not match are not sent. After you change it, run a sync to send what it skipped. See Configuration: Group filters.")
                .add()
                .property()
                .name(ScimSettings.GROUPS_UNDER)
                .type(ProviderConfigProperty.STRING_TYPE)
                .label("Groups: send only groups under")
                .helpText("Optional group name, or a full path that starts with / (for example /customers). Only groups below this group are sent, not the group itself. Leave empty to send all groups. When \"Groups: send only groups whose name matches\" is also set, a group must pass both. See Configuration: Group filters.")
                .add()
                .property()
                .name(ScimSettings.GROUPS_UPDATE_METHOD)
                .type(ProviderConfigProperty.LIST_TYPE)
                .label("Groups: update method")
                .helpText("How the plugin sends group changes. Default patch: one small PATCH for each membership change. LDAP group membership needs patch. put: send the whole group with all its members for each change. A put repairs drift on the server, but its size grows with the group.")
                .options("patch", "put")
                .defaultValue("patch")
                .add()
                .property()
                .name(ScimSettings.GROUPS_ADOPT_ON_CONFLICT)
                .type(ProviderConfigProperty.LIST_TYPE)
                .label("Groups: adopt the server group on a create conflict")
                .helpText("What the plugin does when a group create gets HTTP 409, because the server already has the group. Default external-id: link the server group whose externalId is the Keycloak group id. external-id-or-display-name: also link the one server group with the same displayName. Two Keycloak groups can have the same name under different parents, so use it only when group names are unique and no other system writes groups to this server. off: the create fails.")
                .options("external-id", "external-id-or-display-name", "off")
                .defaultValue("external-id")
                .add()
                .property()
                .name(ScimSettings.GROUPS_COALESCE_SECONDS)
                .type(ProviderConfigProperty.STRING_TYPE)
                .label("Groups: collect membership changes (seconds)")
                .helpText("Default 0: send each membership change at once, inside the request. A value from 1 to 60: collect the changes to one group for up to this time, and then send them together after the commit. One request then carries many changes. Each node collects only its own changes. Needs \"Failures: when a send fails during an admin change\" set to keep-change.")
                .defaultValue("0")
                .add()
                .property()
                .name(ScimSettings.GROUPS_PATCH_BATCH_SIZE)
                .type(ProviderConfigProperty.STRING_TYPE)
                .label("Groups: members in one collected PATCH")
                .helpText("The most members in one PATCH that sends collected membership changes. Used only when \"Groups: collect membership changes (seconds)\" is above 0 and the update method is patch. Default 100.")
                .defaultValue("100")
                .add()
                .property()
                .name(ScimSettings.ADMIN_ON_FAILURE)
                .type(ProviderConfigProperty.LIST_TYPE)
                .label("Failures: when a send fails during an admin change")
                .helpText("For changes in the admin console, the account console, and the admin REST API. Default keep-change: log the failure and keep the Keycloak change. undo-change: undo the Keycloak change on any failure. undo-if-temporary: undo only if the server cannot be reached, or returns a 5xx or 429. LDAP sync and SCIM sync never undo. Only keep-change works with \"Users: create in bulk from LDAP\" and with \"Groups: collect membership changes (seconds)\".")
                .options("keep-change", "undo-change", "undo-if-temporary")
                .defaultValue("keep-change")
                .add()
                .property()
                .name(ScimSettings.SYNC_IMPORT_MODE)
                .type(ProviderConfigProperty.LIST_TYPE)
                .label("Sync: import from the SCIM server")
                .helpText("What a sync does with the users and groups on the server. Default off. match-only: link each remote resource to the local one with the same username or email, and change nothing else. create-local: also create a local resource for each remote one with no match. delete-remote: also delete each remote resource with no match.")
                .options("off", "match-only", "create-local", "delete-remote")
                .defaultValue("off")
                .add()
                .property()
                .name(ScimSettings.SYNC_IMPORT_PAGE_SIZE)
                .type(ProviderConfigProperty.STRING_TYPE)
                .label("Sync: import page size")
                .helpText("Resources asked for in each page of the server's list. Set it at or below the server's page limit. Default 100.")
                .defaultValue("100")
                .add()
                .property()
                .name(ScimSettings.SYNC_EXPORT)
                .type(ProviderConfigProperty.BOOLEAN_TYPE)
                .label("Sync: export to the SCIM server")
                .helpText("When on, a sync sends every local user and group to the server, with the group members. Default off.")
                .defaultValue("false")
                .add()
                .property()
                .name(ScimSettings.SYNC_EXPORT_CHANGED_GROUPS)
                .type(ProviderConfigProperty.BOOLEAN_TYPE)
                .label("Sync: send groups in the changed users sync")
                .helpText("When on, the changed users sync also sends each group whose name or members changed, with all its members. Default on. Turn it off if very large groups change often. Groups whose members are in LDAP are not sent.")
                .defaultValue("true")
                .add()
                .property()
                .name(ScimSettings.SYNC_EXPORT_PAGE_SIZE)
                .type(ProviderConfigProperty.STRING_TYPE)
                .label("Sync: export page size")
                .helpText("Users sent in each export transaction. A failure costs one page, not the whole run. This is also how many throttled users in a row stop the run. Default 50.")
                .defaultValue("50")
                .add()
                .property()
                .name(ScimSettings.SYNC_EXPORT_PAGE_MAX_SECONDS)
                .type(ProviderConfigProperty.STRING_TYPE)
                .label("Sync: export page time limit (seconds)")
                .helpText("The longest time for one export page. A page that reaches it saves its work, and the next page continues. Keep it well below Keycloak's transaction timeout of 300 seconds. Default 45.")
                .defaultValue("45")
                .add()
                .property()
                .name(ScimSettings.SYNC_ON_FAILURE)
                .type(ProviderConfigProperty.LIST_TYPE)
                .label("Sync: when a send fails")
                .helpText("Default auto: skip a resource that fails for a permanent reason or is throttled (429); stop the run if the server cannot be reached or returns a 5xx. continue: always skip and go on. stop: stop at the first failure.")
                .options("auto", "continue", "stop")
                .defaultValue("auto")
                .add()
                .property()
                .name(ScimSettings.LDAP_RECONCILER_ENABLED)
                .type(ProviderConfigProperty.BOOLEAN_TYPE)
                .label("LDAP reconciler: remove users deleted in LDAP")
                .helpText("When on, a periodic task removes from the server each mapped user who is gone from Keycloak, or whose ldap-federation-last-seen attribute is older than the stale time. Default off. It works around Keycloak issue #35235. \"Users: when a user is removed\" decides between deactivate and delete.")
                .defaultValue("false")
                .add()
                .property()
                .name(ScimSettings.LDAP_RECONCILER_INTERVAL_SECONDS)
                .type(ProviderConfigProperty.STRING_TYPE)
                .label("LDAP reconciler: interval (seconds)")
                .helpText("How often the task runs. Default 86400 (24 hours).")
                .defaultValue("86400")
                .add()
                .property()
                .name(ScimSettings.LDAP_RECONCILER_STALE_THRESHOLD_SECONDS)
                .type(ProviderConfigProperty.STRING_TYPE)
                .label("LDAP reconciler: stale after (seconds)")
                .helpText("A user not seen by an LDAP sync for this long counts as gone. Must be longer than the LDAP sync period. Default 172800 (48 hours).")
                .defaultValue("172800")
                .add()
                .property()
                .name(ScimSettings.LDAP_RECONCILER_MAX_REMOVAL_PERCENT)
                .type(ProviderConfigProperty.STRING_TYPE)
                .label("LDAP reconciler: most removals (percent)")
                .helpText("A reconcile pass that would remove more than this percent of the checked users, or of the checked groups, removes nothing and logs an ERROR. An LDAP outage or an empty search makes every user look stale; this stops the pass that would follow. A pass that removes 10 or fewer of a type is never stopped. The admin API can skip the check with force=true. 1 to 100; 100 turns the check off. Default 10.")
                .defaultValue("10")
                .add()
                .property()
                .name(ScimSettings.DRIFT_CHECK_INTERVAL_SECONDS)
                .type(ProviderConfigProperty.STRING_TYPE)
                .label("Drift check: interval (seconds)")
                .helpText("Default 0: no timed drift check. A value of 300 or more: one node of the cluster lists the server's users and groups at this interval, and compares them with the mappings. It changes nothing. The status endpoint and the keycloak_scim_drift_resources gauge show the result. Each check reads the whole server, so use a long interval, for example 86400 (24 hours).")
                .defaultValue("0")
                .add()
                .build();
    }

    @Override
    public ScimStorageProvider create(KeycloakSession session, ComponentModel model) {
        LOGGER.info("create");
        return new ScimStorageProvider();
    }

    @Override
    public void onCreate(KeycloakSession session, org.keycloak.models.RealmModel realm, ComponentModel model) {
        ScheduleWatcher.apply(session.getKeycloakSessionFactory(), session, realm.getId(), model);
    }

    @Override
    public void onUpdate(KeycloakSession session, org.keycloak.models.RealmModel realm,
                         ComponentModel oldModel, ComponentModel newModel) {
        OAuthClientCredentialsTokenSource.invalidate(newModel.getId());
        ScheduleWatcher.apply(session.getKeycloakSessionFactory(), session, realm.getId(), newModel);
        if (patchStatesAreStale(oldModel, newModel)) {
            int cleared = session.getProvider(org.keycloak.connections.jpa.JpaConnectionProvider.class)
                .getEntityManager().createNamedQuery("clearPatchStates")
                .setParameter("realmId", realm.getId())
                .setParameter("componentId", newModel.getId())
                .executeUpdate();
            LOGGER.infof("Component %s: cleared the PATCH state of %d resources; their next PATCH is full",
                newModel.getId(), cleared);
        }
    }

    /**
     * Whether the stored PATCH states may not match the server. They are kept
     * only while the diff is on, so a state from before it was turned off, or
     * from another server, can be old.
     */
    static boolean patchStatesAreStale(ComponentModel oldModel, ComponentModel newModel) {
        if (!diffsPatches(newModel)) {
            return false;
        }
        return !diffsPatches(oldModel) || !java.util.Objects.equals(
            ScimSettings.of(oldModel).endpoint(), ScimSettings.of(newModel).endpoint());
    }

    private static boolean diffsPatches(ComponentModel model) {
        var settings = ScimSettings.of(model);
        return settings.usersPatchChangedOnly() && settings.usersUpdateMethod() == ScimSettings.UpdateMethod.PATCH;
    }

    @Override
    public void close() {
        // The first factory of the plugin to close drains the SCIM queues.
        ScimDispatcher.drainOnShutdown();
    }

    @Override
    public void preRemove(KeycloakSession session, org.keycloak.models.RealmModel realm, ComponentModel model) {
        OAuthClientCredentialsTokenSource.invalidate(model.getId());
        ScheduleWatcher.remove(session, model);
    }

    @Override
    public void validateConfiguration(KeycloakSession session, org.keycloak.models.RealmModel realm,
                                      ComponentModel model)
            throws org.keycloak.component.ComponentValidationException {
        ComponentModel storedModel = model.getId() == null ? null : realm.getComponent(model.getId());
        MultivaluedHashMap<String, String> stored = null;
        if (storedModel != null) {
            // Compare with the stored config as if it were moved already. Else
            // each key that the move adds counts as changed, and a new check
            // could block an unrelated save.
            stored = new MultivaluedHashMap<>(storedModel.getConfig());
            KeyMove.apply(stored, stored);
        }
        MultivaluedHashMap<String, String> cfg = model.getConfig();
        if (storedModel != null) {
            KeyMove.markCleared(cfg, storedModel.getConfig());
        }
        for (String oldKey : KeyMove.apply(cfg, stored)) {
            LOGGER.warnf("SCIM component %s: old setting key %s is moved; use %s",
                model.getId(), oldKey, Renames.newKeyFor(oldKey, cfg));
        }
        if (Boolean.TRUE.equals(session.getAttribute(KEY_MOVE_ATTRIBUTE))) {
            return; // the startup move: keep the component as it is, only add keys
        }
        var s = ScimSettings.of(model);

        // Checks that existed before the key rename. They run on each save.
        var ldapFederations = realm.getComponentsStream()
            .filter(c -> "ldap".equals(c.getProviderId()))
            .toList();
        ReconcilerConfigValidator.validate(model, ldapFederations);

        requirePositiveIntIfSet(model, ScimSettings.SYNC_EXPORT_PAGE_SIZE);
        requirePositiveIntIfSet(model, ScimSettings.SYNC_EXPORT_PAGE_MAX_SECONDS);
        requirePositiveIntIfSet(model, ScimSettings.SYNC_IMPORT_PAGE_SIZE);
        requirePositiveIntIfSet(model, ScimSettings.GROUPS_PATCH_BATCH_SIZE);
        requirePositiveIntIfSet(model, ScimSettings.LDAP_RECONCILER_MAX_REMOVAL_PERCENT);
        String maxRemoval = model.get(ScimSettings.LDAP_RECONCILER_MAX_REMOVAL_PERCENT);
        if (maxRemoval != null && Integer.parseInt(maxRemoval) > 100) {
            throw new ComponentValidationException(ScimSettings.LDAP_RECONCILER_MAX_REMOVAL_PERCENT
                + " must be 100 or less (got " + maxRemoval + ")");
        }
        String drift = model.get(ScimSettings.DRIFT_CHECK_INTERVAL_SECONDS);
        if (drift != null && !drift.isBlank() && !(drift.matches("\\d{1,9}") && (Long.parseLong(drift) == 0
                || Long.parseLong(drift) >= ScimSettings.MIN_DRIFT_CHECK_INTERVAL_SECONDS))) {
            throw new ComponentValidationException(ScimSettings.DRIFT_CHECK_INTERVAL_SECONDS
                + " must be 0 (off) or a whole number of seconds from "
                + ScimSettings.MIN_DRIFT_CHECK_INTERVAL_SECONDS + " (got '" + forMessage(drift) + "')");
        }
        String coalesce = model.get(ScimSettings.GROUPS_COALESCE_SECONDS);
        if (coalesce != null && !(coalesce.matches("\\d{1,2}")
                && Integer.parseInt(coalesce) <= ScimSettings.MAX_GROUPS_COALESCE_SECONDS)) {
            throw new ComponentValidationException(ScimSettings.GROUPS_COALESCE_SECONDS
                + " must be a whole number from 0 to " + ScimSettings.MAX_GROUPS_COALESCE_SECONDS
                + " (got '" + forMessage(coalesce) + "')");
        }

        // A typo must not hard-delete users. Accept only the exact option values.
        String removal = model.get(ScimSettings.USERS_REMOVAL);
        List<String> removalOptions = optionsOf(ScimSettings.USERS_REMOVAL);
        if (removal != null && !removalOptions.contains(removal)) {
            throw new ComponentValidationException(
                ScimSettings.USERS_REMOVAL + " must be one of " + removalOptions
                + " (got '" + forMessage(removal) + "')");
        }

        try {
            // Map.get rather than MultivaluedMap.getList — see UserAdapter.apply.
            var rows = cfg.get(ScimSettings.USERS_EXTENSION_ATTRIBUTES);
            ExtensionAttributeMappings.parse(rows == null ? List.of() : rows);
        } catch (IllegalArgumentException e) {
            throw new ComponentValidationException(
                "Invalid " + ScimSettings.USERS_EXTENSION_ATTRIBUTES + ": " + e.getMessage(), e);
        }

        String nameRegex = model.get(ScimSettings.GROUPS_NAME_REGEX);
        if (nameRegex != null && !nameRegex.isBlank()) {
            try {
                Pattern pattern = Pattern.compile(nameRegex.trim());
                // This realm-wide stream includes nested groups, not just top-level groups.
                try (var groups = session.groups().getGroupsStream(realm)) {
                    if (groups.noneMatch(group -> pattern.matcher(group.getName()).matches())) {
                        throw new ComponentValidationException(
                            ScimSettings.GROUPS_NAME_REGEX + " does not match any existing group in this realm. "
                            + "Create or import a matching group first.");
                    }
                }
            } catch (PatternSyntaxException e) {
                throw new ComponentValidationException(
                    ScimSettings.GROUPS_NAME_REGEX + " is not a valid Java regular expression: " + e.getMessage(), e);
            }
        }

        String under = model.get(ScimSettings.GROUPS_UNDER);
        if (under != null && !under.isBlank()) {
            String container = under.trim();
            boolean matchPath = container.startsWith("/");
            try (var groups = session.groups().getGroupsStream(realm)) {
                if (groups.noneMatch(group -> container.equals(
                        matchPath ? KeycloakModelUtils.buildGroupPath(group) : group.getName()))) {
                    throw new ComponentValidationException(
                        ScimSettings.GROUPS_UNDER + " does not match any existing group in this realm. "
                        + "Create or import a matching group first.");
                }
            }
        }

        String onFailure = model.get(ScimSettings.ADMIN_ON_FAILURE, "keep-change");
        if (!"keep-change".equals(onFailure) && s.usersBulkCreate()) {
            throw new ComponentValidationException(
                ScimSettings.ADMIN_ON_FAILURE + "=" + onFailure + " cannot be used with "
                + ScimSettings.USERS_BULK_CREATE + ": bulk creates are sent after the commit and cannot be undone");
        }
        if (!"keep-change".equals(onFailure) && s.groupsCoalesceSeconds() > 0) {
            throw new ComponentValidationException(
                ScimSettings.ADMIN_ON_FAILURE + "=" + onFailure + " cannot be used with "
                + ScimSettings.GROUPS_COALESCE_SECONDS + ": collected membership changes are sent after the commit "
                + "and cannot be undone");
        }

        String authMethod = model.get(ScimSettings.AUTH_METHOD);
        if ("oauth-client-credentials".equals(authMethod)) {
            requireNonBlank(model, ScimSettings.AUTH_OAUTH_CLIENT_ID);
            requireNonBlank(model, ScimSettings.AUTH_OAUTH_CLIENT_SECRET);
            String tokenUrl = model.get(ScimSettings.AUTH_OAUTH_TOKEN_URL);
            String issuerUrl = model.get(ScimSettings.AUTH_OAUTH_ISSUER_URL);
            boolean hasTokenUrl = tokenUrl != null && !tokenUrl.isBlank();
            boolean hasIssuerUrl = issuerUrl != null && !issuerUrl.isBlank();
            if (!hasTokenUrl && !hasIssuerUrl) {
                throw new ComponentValidationException(ScimSettings.AUTH_OAUTH_TOKEN_URL + " or "
                    + ScimSettings.AUTH_OAUTH_ISSUER_URL + " is required when " + ScimSettings.AUTH_METHOD
                    + " is oauth-client-credentials");
            }
            if (hasTokenUrl) {
                requireHttpUrl(ScimSettings.AUTH_OAUTH_TOKEN_URL, tokenUrl.trim());
            }
            if (hasIssuerUrl) {
                requireHttpUrl(ScimSettings.AUTH_OAUTH_ISSUER_URL, issuerUrl.trim());
            }
        }

        // New checks. Each runs only when its value changes in this save, so
        // an old value that a new check rejects does not block another field.
        var finalStored = stored;
        Predicate<String> changed = key -> finalStored == null || !Objects.equals(finalStored.get(key), cfg.get(key));

        if (changed.test(ScimSettings.ENDPOINT)) {
            String endpoint = model.get(ScimSettings.ENDPOINT);
            if (endpoint == null || endpoint.isBlank()) {
                throw new ComponentValidationException(ScimSettings.ENDPOINT + " is required");
            }
            requireHttpUrl(ScimSettings.ENDPOINT, endpoint.trim());
        }

        for (var p : configMetadata) {
            String value = model.get(p.getName());
            // A blank value reads as the default on new nodes. During a rolling upgrade, old nodes keep the old key.
            if (!ProviderConfigProperty.LIST_TYPE.equals(p.getType())
                    || value == null || value.isBlank() || !changed.test(p.getName())) {
                continue;
            }
            // Exact match: the runtime reads these values exactly. KeyMove already moved mapped values to lower case.
            if (!p.getOptions().contains(value)) {
                throw new ComponentValidationException(
                    p.getName() + " must be one of " + p.getOptions() + " (got '" + forMessage(value) + "')");
            }
        }

        // A changed auth-method needs its own secret: the move does not copy
        // an old secret from one method to another.
        List<String> authFields = switch (authMethod == null ? "" : authMethod) {
            case "basic" -> List.of(ScimSettings.AUTH_BASIC_USERNAME, ScimSettings.AUTH_BASIC_PASSWORD);
            case "bearer" -> List.of(ScimSettings.AUTH_BEARER_TOKEN);
            default -> List.of();
        };
        for (String key : authFields) {
            if (changed.test(ScimSettings.AUTH_METHOD) || changed.test(key)) {
                requireNonBlank(model, key);
            }
        }

        if (stored == null) {
            for (String key : List.of(ScimSettings.AUTH_BASIC_PASSWORD, ScimSettings.AUTH_BEARER_TOKEN,
                    ScimSettings.AUTH_OAUTH_CLIENT_SECRET)) {
                if (SECRET_MASK.equals(model.get(key))) {
                    throw new ComponentValidationException(
                        key + " is the mask value " + SECRET_MASK + ". Enter the real secret.");
                }
            }
        }

        String role = model.get(ScimSettings.USERS_REQUIRED_ROLE);
        if (role != null && !role.isBlank() && changed.test(ScimSettings.USERS_REQUIRED_ROLE)
                && realm.getRole(role.trim()) == null) {
            throw new ComponentValidationException(
                ScimSettings.USERS_REQUIRED_ROLE + " names a realm role that does not exist: '"
                + forMessage(role.trim()) + "'");
        }

        String batch = model.get(ScimSettings.USERS_BULK_BATCH_SIZE);
        if (batch != null && batch.isBlank()) {
            // An emptied field means unset, so the -D fallback applies.
            cfg.remove(ScimSettings.USERS_BULK_BATCH_SIZE);
        } else if (batch != null && changed.test(ScimSettings.USERS_BULK_BATCH_SIZE)) {
            requirePositiveIntIfSet(model, ScimSettings.USERS_BULK_BATCH_SIZE);
            int drain = NodeSettings.require().bulkDrainSize();
            if (Integer.parseInt(batch) > drain) {
                throw new ComponentValidationException(
                    ScimSettings.USERS_BULK_BATCH_SIZE + " must not be larger than " + drain
                    + ", the " + NodeSettings.BULK_DRAIN_SIZE + " node option (got " + batch + ")");
            }
        }

        if (changed.test(ScimSettings.SYNC_EXPORT_PAGE_MAX_SECONDS)
                && model.get(ScimSettings.SYNC_EXPORT_PAGE_MAX_SECONDS) != null
                && s.syncExportPageMaxSeconds() >= MAX_PAGE_SECONDS) {
            throw new ComponentValidationException(
                ScimSettings.SYNC_EXPORT_PAGE_MAX_SECONDS + " must be less than " + MAX_PAGE_SECONDS
                + ", the Keycloak transaction timeout (got " + s.syncExportPageMaxSeconds() + ")");
        }
    }

    /** The value the admin console shows in place of a stored secret. */
    private static final String SECRET_MASK = "**********";
    /** Keycloak's default transaction timeout, in seconds. */
    private static final int MAX_PAGE_SECONDS = 300;

    /** The options of a list property in the form. */
    private static List<String> optionsOf(String key) {
        return configMetadata.stream().filter(p -> key.equals(p.getName()))
            .findFirst().orElseThrow().getOptions();
    }

    /** Throws unless {@code value} is an absolute http or https URL with a host. */
    private static void requireHttpUrl(String key, String value) {
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException e) {
            throw new ComponentValidationException(key + " must be an absolute http or https URL", e);
        }
        String scheme = uri.getScheme();
        if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
            throw new ComponentValidationException(key + " must be an absolute http or https URL");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new ComponentValidationException(key + " must be an absolute http or https URL with a host");
        }
    }

    /** Returns the trimmed value of {@code name}, or throws if it is absent or blank. */
    private static String requireNonBlank(ComponentModel m, String name) {
        String v = m.get(name);
        if (v == null || v.isBlank()) {
            throw new ComponentValidationException(
                name + " is required when " + ScimSettings.AUTH_METHOD + " is " + m.get(ScimSettings.AUTH_METHOD));
        }
        return v.trim();
    }

    /** Throws unless {@code name} is absent or a whole number greater than zero. */
    private static void requirePositiveIntIfSet(ComponentModel m, String name) {
        String value = m.get(name);
        if (value == null) {
            return;
        }
        int parsed;
        try {
            parsed = Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new ComponentValidationException(
                name + " must be a whole number greater than zero (got '" + forMessage(value) + "')");
        }
        if (parsed <= 0) {
            throw new ComponentValidationException(
                name + " must be a whole number greater than zero (got " + parsed + ")");
        }
    }

    /** Longest value {@link #forMessage} will show before it cuts the rest. */
    private static final int MAX_MESSAGE_VALUE_LENGTH = 40;

    /**
     * Cleans a value before it goes into an exception message. The value came
     * from an operator and is shown as typed in the admin console and the log,
     * so a control character (a stray newline, say) must not break the line
     * and a long paste must not blow up the message.
     */
    private static String forMessage(String value) {
        String cleaned = value.replaceAll("\\p{Cntrl}", "?");
        if (cleaned.length() <= MAX_MESSAGE_VALUE_LENGTH) {
            return cleaned;
        }
        return cleaned.substring(0, MAX_MESSAGE_VALUE_LENGTH) + "...";
    }

    @Override
    public String getId() {
        return ID;
    }

    @Override
    public List<ProviderConfigProperty> getConfigProperties() {
        return configMetadata;
    }

    @Override
    public SynchronizationResult sync(KeycloakSessionFactory sessionFactory, String realmId,
            UserStorageProviderModel model) {
        LOGGER.infof("SCIM sync requested for component %s (%s) in realm %s",
            model.getId(), model.getName(), realmId);
        return ScimSync.run(sessionFactory, realmId, model);
    }

    @Override
    public SynchronizationResult syncSince(Date lastSync, KeycloakSessionFactory sessionFactory, String realmId,
            UserStorageProviderModel model) {
        // The body hash tells which users changed. lastSync cannot: Keycloak
        // stores no modified time on a user.
        LOGGER.infof("SCIM changed-users sync requested for component %s (%s) in realm %s",
            model.getId(), model.getName(), realmId);
        return ScimSync.runChanged(sessionFactory, realmId, model);
    }

    @Override
    public void postInit(KeycloakSessionFactory factory) {
        // Boot-time scan: schedule timers for components already configured
        // across all realms. The runtime entry points for newly-added or
        // updated components are onCreate / onUpdate; this scan only handles
        // the case where Keycloak restarts with components already in place.
        //
        // We defer the scan to PostMigrationEvent rather than running it inline
        // in postInit: factory postInit can run before Keycloak's JPA layer is
        // initialized in some startup orderings, where session.realms() fails
        // with "emf is null". PostMigrationEvent fires once the DB/migration
        // layer is ready — the safe point to touch realms/components.
        factory.register(event -> {
            if (event instanceof PostMigrationEvent) {
                try {
                    StartupKeyMove.run(factory);
                } catch (RuntimeException e) {
                    LOGGER.warn("Could not move the SCIM setting keys at startup", e);
                }
                scheduleReconcilersForExistingComponents(factory);
                try {
                    sh.libre.scim.outbox.OutboxSender.start(factory);
                } catch (RuntimeException e) {
                    LOGGER.error("Cannot start the SCIM outbox sender; outbox changes are sent after a restart", e);
                }
            }
        });
    }

    /**
     * Schedules reconciler timers for every SCIM component already present
     * across all realms. Invoked once at startup, after {@link PostMigrationEvent}.
     *
     * <p>Still wrapped defensively: a failed scan is recoverable — onCreate /
     * onUpdate / next-restart will pick things up — so we log and continue
     * rather than abort startup.
     */
    private void scheduleReconcilersForExistingComponents(KeycloakSessionFactory factory) {
        try {
            KeycloakModelUtils.runJobInTransaction(factory, session ->
                session.realms().getRealmsStream().forEach(realm ->
                    realm.getComponentsStream()
                        .filter(c -> ID.equals(c.getProviderId()))
                        .forEach(c -> ScheduleWatcher.apply(factory, session, realm.getId(), c))
                )
            );
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Reconciler boot-time scan failed; the schedule watcher tries again within a minute");
        }
        try {
            KeycloakModelUtils.runJobInTransaction(factory, session -> ScheduleWatcher.start(factory, session));
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Cannot start the SCIM schedule watcher; schedule changes on other nodes apply here "
                + "only after a restart");
        }
    }

}
