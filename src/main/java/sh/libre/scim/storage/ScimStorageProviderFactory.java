package sh.libre.scim.storage;

import java.net.URI;
import java.util.Date;
import java.util.List;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import jakarta.ws.rs.core.MediaType;

import org.jboss.logging.Logger;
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

import sh.libre.scim.config.ScimSettings;
import sh.libre.scim.core.ExtensionAttributeMappings;
import sh.libre.scim.core.OAuthClientCredentialsTokenSource;
import sh.libre.scim.core.ScimSync;
import sh.libre.scim.reconcile.ReconcilerConfigValidator;
import sh.libre.scim.reconcile.ReconcilerScheduler;


public class ScimStorageProviderFactory
        implements UserStorageProviderFactory<ScimStorageProvider>, ImportSynchronization {
    private static final Logger LOGGER = Logger.getLogger(ScimStorageProviderFactory.class);
    public final static String ID = "scim";

    // validateConfiguration still checks the old keys. A later change moves it to the new keys.
    private static final String OLD_GROUP_FILTER = "group-filter";
    private static final String OLD_GROUP_SUBGROUP_OF = "group-subgroup-of";
    private static final String OLD_DELETE_MODE = "delete-mode";
    private static final List<String> OLD_DELETE_MODES = List.of("delete", "deactivate");
    private static final String OLD_SYNC_PAGE_SIZE = "sync-page-size";
    private static final String OLD_SYNC_PAGE_MAX_SECONDS = "sync-page-max-seconds";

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
                .helpText("The password for basic authentication. Required when authentication is basic.")
                .secret(true)
                .add()
                .property()
                .name(ScimSettings.AUTH_BEARER_TOKEN)
                .type(ProviderConfigProperty.PASSWORD)
                .label("Connection: bearer token")
                .helpText("The token for bearer authentication. Required when authentication is bearer.")
                .secret(true)
                .add()
                .property()
                .name(ScimSettings.AUTH_OAUTH_TOKEN_URL)
                .type(ProviderConfigProperty.STRING_TYPE)
                .label("Connection: OAuth token URL")
                .helpText("The OAuth 2.0 token endpoint, for example https://idp.example.com/realms/main/protocol/openid-connect/token. Required when authentication is oauth-client-credentials.")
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
                .helpText("Required when authentication is oauth-client-credentials.")
                .secret(true)
                .add()
                .property()
                .name(ScimSettings.AUTH_OAUTH_SCOPE)
                .type(ProviderConfigProperty.STRING_TYPE)
                .label("Connection: OAuth scope")
                .helpText("Optional. Scopes, separated by spaces, sent as the scope parameter of the token request. Leave empty to send none.")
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
                .name(ScimSettings.USERS_EXTENSION_ATTRIBUTES)
                .type(ProviderConfigProperty.MULTIVALUED_STRING_TYPE)
                .label("Users: extension attributes")
                .helpText("One row for each attribute: \"<Keycloak attribute> = <schema URN>:<attribute> [; type=<type>] [; multi]\". Types: string (default), boolean, integer, decimal, dateTime, reference. See Configuration: Extension attributes.")
                .add()
                .property()
                .name(ScimSettings.USERS_BULK_CREATE)
                .type(ProviderConfigProperty.BOOLEAN_TYPE)
                .label("Users: create in bulk from LDAP")
                .helpText("When on, user creates from LDAP (a sync or a first login) are sent in SCIM /Bulk requests. Default off. The server must support /Bulk. Set -Dscim.dispatch.bulkBatchSize at or below the server's maxOperations. Cannot be used with \"Failures\" set to undo-change or undo-if-temporary.")
                .defaultValue("false")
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
                .name(ScimSettings.ADMIN_ON_FAILURE)
                .type(ProviderConfigProperty.LIST_TYPE)
                .label("Failures: when a send fails during an admin change")
                .helpText("For changes in the admin console, the account console, and the admin REST API. Default keep-change: log the failure and keep the Keycloak change. undo-change: undo the Keycloak change on any failure. undo-if-temporary: undo only if the server cannot be reached, or returns a 5xx or 429. LDAP sync and SCIM sync never undo. Cannot be used with \"Users: create in bulk from LDAP\".")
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
                .helpText("When on, a sync sends every local user and group to the server. Default off.")
                .defaultValue("false")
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
                .build();
    }

    @Override
    public ScimStorageProvider create(KeycloakSession session, ComponentModel model) {
        LOGGER.info("create");
        return new ScimStorageProvider();
    }

    @Override
    public void onCreate(KeycloakSession session, org.keycloak.models.RealmModel realm, ComponentModel model) {
        ReconcilerScheduler.scheduleIfEnabled(
            session.getKeycloakSessionFactory(), session, realm.getId(), model);
    }

    @Override
    public void onUpdate(KeycloakSession session, org.keycloak.models.RealmModel realm,
                         ComponentModel oldModel, ComponentModel newModel) {
        OAuthClientCredentialsTokenSource.invalidate(newModel.getId());
        ReconcilerScheduler.scheduleIfEnabled(
            session.getKeycloakSessionFactory(), session, realm.getId(), newModel);
    }

    @Override
    public void preRemove(KeycloakSession session, org.keycloak.models.RealmModel realm, ComponentModel model) {
        OAuthClientCredentialsTokenSource.invalidate(model.getId());
        ReconcilerScheduler.cancel(session, model);
    }

    @Override
    public void validateConfiguration(KeycloakSession session, org.keycloak.models.RealmModel realm,
                                      ComponentModel model)
            throws org.keycloak.component.ComponentValidationException {
        var ldapFederations = realm.getComponentsStream()
            .filter(c -> "ldap".equals(c.getProviderId()))
            .toList();
        ReconcilerConfigValidator.validate(model, ldapFederations);

        requirePositiveIntIfSet(model, OLD_SYNC_PAGE_SIZE);
        requirePositiveIntIfSet(model, OLD_SYNC_PAGE_MAX_SECONDS);
        requirePositiveIntIfSet(model, ScimSettings.SYNC_IMPORT_PAGE_SIZE);

        // The client reads any value other than "deactivate" as delete, so a
        // typo would hard-delete users. Accept only the exact option values.
        String deleteMode = model.get(OLD_DELETE_MODE);
        if (deleteMode != null && !OLD_DELETE_MODES.contains(deleteMode)) {
            throw new ComponentValidationException(
                OLD_DELETE_MODE + " must be one of " + OLD_DELETE_MODES + " (got '" + forMessage(deleteMode) + "')");
        }

        try {
            // Map.get rather than MultivaluedMap.getList — see UserAdapter.apply.
            var rows = model.getConfig().get("user-extension-mappings");
            ExtensionAttributeMappings.parse(rows == null ? List.of() : rows);
        } catch (IllegalArgumentException e) {
            throw new ComponentValidationException(
                "Invalid user-extension-mappings: " + e.getMessage(), e);
        }

        String groupFilter = model.get(OLD_GROUP_FILTER);
        if (groupFilter != null && !groupFilter.isBlank()) {
            try {
                Pattern pattern = Pattern.compile(groupFilter.trim());
                // This realm-wide stream includes nested groups, not just top-level groups.
                try (var groups = session.groups().getGroupsStream(realm)) {
                    if (groups.noneMatch(group -> pattern.matcher(group.getName()).matches())) {
                        throw new ComponentValidationException(
                            OLD_GROUP_FILTER + " does not match any existing group in this realm. "
                            + "Create or import a matching group first.");
                    }
                }
            } catch (PatternSyntaxException e) {
                throw new ComponentValidationException(
                    OLD_GROUP_FILTER + " is not a valid Java regular expression: " + e.getMessage(), e);
            }
        }

        String subgroupOf = model.get(OLD_GROUP_SUBGROUP_OF);
        if (subgroupOf != null && !subgroupOf.isBlank()) {
            String container = subgroupOf.trim();
            boolean matchPath = container.startsWith("/");
            try (var groups = session.groups().getGroupsStream(realm)) {
                if (groups.noneMatch(group -> container.equals(
                        matchPath ? KeycloakModelUtils.buildGroupPath(group) : group.getName()))) {
                    throw new ComponentValidationException(
                        OLD_GROUP_SUBGROUP_OF + " does not match any existing group in this realm. "
                        + "Create or import a matching group first.");
                }
            }
        }

        String rollback = model.get("rollback-strategy", "never");
        if (!"never".equals(rollback) && model.get("bulk-enabled", false)) {
            throw new ComponentValidationException(
                "rollback-strategy=" + rollback + " is incompatible with bulk-enabled: "
                + "bulk creates are deferred post-commit and cannot participate in rollback");
        }

        String authMode = model.get("auth-mode");
        if ("CLIENT_CREDENTIALS".equals(authMode)) {
            requireNonBlank(model, "oauth-client-id");
            requireNonBlank(model, "oauth-client-secret");
            String endpoint = requireNonBlank(model, "oauth-token-endpoint");
            try {
                URI uri = URI.create(endpoint);
                String scheme = uri.getScheme();
                if (scheme == null
                    || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
                    throw new ComponentValidationException(
                        "oauth-token-endpoint must be an absolute http(s) URL");
                }
                if (uri.getHost() == null || uri.getHost().isBlank()) {
                    throw new ComponentValidationException(
                        "oauth-token-endpoint must be an absolute http(s) URL with a host");
                }
            } catch (IllegalArgumentException e) {
                throw new ComponentValidationException(
                    "oauth-token-endpoint must be an absolute http(s) URL", e);
            }
        }
    }

    /** Returns the trimmed value of {@code name}, or throws ComponentValidationException if absent or blank. */
    private static String requireNonBlank(ComponentModel m, String name) {
        String v = m.get(name);
        if (v == null || v.isBlank()) {
            throw new ComponentValidationException(
                name + " is required when auth-mode is CLIENT_CREDENTIALS");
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
                scheduleReconcilersForExistingComponents(factory);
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
                        .forEach(c -> ReconcilerScheduler.scheduleIfEnabled(
                            factory, session, realm.getId(), c))
                )
            );
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Reconciler boot-time scan failed; will rely on onCreate/onUpdate/next-restart to schedule");
        }
    }

}
