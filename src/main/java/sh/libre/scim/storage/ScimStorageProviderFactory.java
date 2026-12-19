package sh.libre.scim.storage;

import java.net.URI;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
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

import sh.libre.scim.core.ExtensionAttributeMappings;
import sh.libre.scim.core.OAuthClientCredentialsTokenSource;
import sh.libre.scim.core.ScimSync;
import sh.libre.scim.reconcile.ReconcilerConfigValidator;
import sh.libre.scim.reconcile.ReconcilerScheduler;

import de.captaingoldfish.scim.sdk.common.constants.HttpHeader;

public class ScimStorageProviderFactory
        implements UserStorageProviderFactory<ScimStorageProvider>, ImportSynchronization {
    private static final Logger LOGGER = Logger.getLogger(ScimStorageProviderFactory.class);
    public final static String ID = "scim";

    public static final String RECONCILER_ENABLED = "reconciler-enabled";
    public static final String RECONCILER_INTERVAL_SECONDS = "reconciler-interval-seconds";
    public static final String RECONCILER_STALE_THRESHOLD_SECONDS = "reconciler-stale-threshold-seconds";
    public static final String GROUP_FILTER = "group-filter";
    public static final String GROUP_SUBGROUP_OF = "group-subgroup-of";
    public static final String DELETE_MODE = "delete-mode";
    /** The values {@link #DELETE_MODE} accepts. */
    static final List<String> DELETE_MODES = List.of("delete", "deactivate");
    /**
     * Deactivate is the default because it can be undone. A deactivated user
     * can be reactivated under the same remote id. A deleted user cannot come
     * back.
     */
    public static final String DEFAULT_DELETE_MODE = "deactivate";
    /** Components and bad values already reported, so a sync logs each once. */
    private static final Set<String> WARNED_DELETE_MODES = ConcurrentHashMap.newKeySet();
    public static final String SYNC_PAGE_SIZE = "sync-page-size";
    public static final String SYNC_PAGE_MAX_SECONDS = "sync-page-max-seconds";
    public static final int DEFAULT_SYNC_PAGE_SIZE = 50;
    public static final int DEFAULT_SYNC_PAGE_MAX_SECONDS = 45;
    public static final String SYNC_IMPORT_PAGE_SIZE = "sync-import-page-size";
    public static final int DEFAULT_SYNC_IMPORT_PAGE_SIZE = 100;

    /**
     * Reads a whole-number setting that must be greater than zero, and falls
     * back to {@code fallback} when the stored value cannot serve.
     *
     * <p>{@link #validateConfiguration} rejects a bad value on the admin
     * console and REST paths, but a realm import creates a component without
     * calling it. A stored value can therefore be anything, and a running sync
     * must not fail on it.
     */
    public static int positiveIntSetting(ComponentModel model, String name, int fallback) {
        String value = model.get(name);
        if (value == null) {
            return fallback;
        }
        try {
            // No trim, so this accepts exactly what the validator accepts. A
            // value the admin console refuses to save must not work either.
            int parsed = Integer.parseInt(value);
            if (parsed > 0) {
                return parsed;
            }
        } catch (NumberFormatException e) {
            // The warning below reports it; the cause adds nothing.
        }
        LOGGER.warnf("Component %s has an unusable %s of '%s'; using %d instead",
            model.getId(), name, forMessage(value), fallback);
        return fallback;
    }

    /**
     * Reads {@link #DELETE_MODE}. Only the exact value {@code delete} deletes
     * users. An unset value, and any value the validator rejects, reads as
     * {@code deactivate}: a realm import skips the validator, and a typo must
     * not hard-delete users.
     */
    public static String deleteMode(ComponentModel model) {
        String value = model.get(DELETE_MODE);
        if (value == null || DELETE_MODES.contains(value)) {
            return value == null ? DEFAULT_DELETE_MODE : value;
        }
        if (WARNED_DELETE_MODES.add(model.getId() + "\0" + value)) {
            LOGGER.warnf("Component %s has an unknown %s of '%s'; using %s instead",
                model.getId(), DELETE_MODE, forMessage(value), DEFAULT_DELETE_MODE);
        }
        return DEFAULT_DELETE_MODE;
    }

    public static String reconcilerTaskName(String componentId) {
        return "scim-reconciler-" + componentId;
    }

    protected static final List<ProviderConfigProperty> configMetadata;
    static {
        configMetadata = ProviderConfigurationBuilder.create()
                .property()
                .name("endpoint")
                .type(ProviderConfigProperty.STRING_TYPE)
                .label("SCIM 2.0 endpoint")
                .helpText("""
                        External SCIM 2.0 base \
                        URL (/ServiceProviderConfig  /Schemas and /ResourcesTypes should be accessible)\
                        """)
                .add()
                .property()
                .name("content-type")
                .type(ProviderConfigProperty.LIST_TYPE)
                .label("Endpoint content type")
                .helpText("Only used when endpoint doesn't support application/scim+json")
                .options(MediaType.APPLICATION_JSON.toString(), HttpHeader.SCIM_CONTENT_TYPE)
                .defaultValue(HttpHeader.SCIM_CONTENT_TYPE)
                .add()
                .property()
                .name("auth-mode")
                .type(ProviderConfigProperty.LIST_TYPE)
                .label("Auth mode")
                .helpText("Select the authorization mode")
                .options("NONE", "BASIC_AUTH", "BEARER", "CLIENT_CREDENTIALS")
                .defaultValue("NONE")
                .add()
                .property()
                .name("auth-user")
                .type(ProviderConfigProperty.STRING_TYPE)
                .label("Auth username")
                .helpText("Required for basic authentification.")
                .add()
                .property()
                .name("auth-pass")
                .type(ProviderConfigProperty.PASSWORD)
                .label("Auth password/token")
                .helpText("Password or token required for basic or bearer authentification.")
                .add()
                .property()
                .name("oauth-client-id")
                .type(ProviderConfigProperty.STRING_TYPE)
                .label("OAuth client ID")
                .helpText("Required when auth-mode is CLIENT_CREDENTIALS.")
                .add()
                .property()
                .name("oauth-client-secret")
                .type(ProviderConfigProperty.PASSWORD)
                .label("OAuth client secret")
                .helpText("Required when auth-mode is CLIENT_CREDENTIALS. Stored via Keycloak Vault Provider where configured.")
                .add()
                .property()
                .name("oauth-token-endpoint")
                .type(ProviderConfigProperty.STRING_TYPE)
                .label("OAuth token endpoint")
                .helpText("Full URL of the OAuth 2.0 token endpoint (e.g. https://keycloak.example.com/realms/main/protocol/openid-connect/token). Required when auth-mode is CLIENT_CREDENTIALS.")
                .add()
                .property()
                .name("oauth-scope")
                .type(ProviderConfigProperty.STRING_TYPE)
                .label("OAuth scope")
                .helpText("Optional space-separated OAuth scopes. Sent as the 'scope' parameter on the token request when set; omitted when blank.")
                .add()
                .property()
                .name("propagation-user")
                .type(ProviderConfigProperty.BOOLEAN_TYPE)
                .label("Enable user propagation")
                .defaultValue("true")
                .add()
                .property()
                .name("user-provision-on-update")
                .type(ProviderConfigProperty.BOOLEAN_TYPE)
                .label("Provision unmapped users on update")
                .helpText("When on, an eligible user update with no mapping attempts POST /Users for this destination, "
                    + "including disabled users with active=false. Default off: a missing mapping remains an error. "
                    + "Enable only after reviewing the destination's identity and repeated-create behavior; "
                    + "an existing remote user may cause a conflict or duplicate. Mapped updates are unchanged.")
                .defaultValue("false")
                .add()
                .property()
                .name("bulk-enabled")
                .type(ProviderConfigProperty.BOOLEAN_TYPE)
                .label("Batch user creates via SCIM /Bulk")
                .helpText("When on, federation-sync user CREATE operations are coalesced into SCIM /Bulk requests. "
                    + "Requires the SCIM server to support /Bulk; set scim.dispatch.bulkBatchSize <= the server's "
                    + "maxOperations. Default off.")
                .defaultValue("false")
                .add()
                .property()
                .name("rollback-strategy")
                .type(ProviderConfigProperty.LIST_TYPE)
                .label("On SCIM failure (interactive events)")
                .helpText("never = log and keep the Keycloak change (default, async-safe). "
                    + "always = roll back the Keycloak operation on any SCIM failure. "
                    + "critical-only = roll back only on transient failures (endpoint down/5xx/429). "
                    + "Applies to interactive console/account events only; never affects LDAP "
                    + "federation imports or batch sync. Incompatible with bulk.")
                .options("never", "always", "critical-only")
                .defaultValue("never")
                .add()
                .property()
                .name("propagation-group")
                .type(ProviderConfigProperty.BOOLEAN_TYPE)
                .label("Enable group propagation")
                .defaultValue("true")
                .add()
                .property()
                .name(GROUP_FILTER)
                .type(ProviderConfigProperty.STRING_TYPE)
                .label("Group filter (regex)")
                .helpText("Optional Java regular expression (full match). When set, only groups "
                    + "whose display name matches this pattern are propagated to SCIM. Leave "
                    + "empty (default) to propagate all groups. The pattern must match the "
                    + "entire group name: 'engineering' matches only a group named exactly "
                    + "'engineering'. Use 'engineering.*' to match any name that starts with "
                    + "that prefix. Saving requires at least one existing group in this realm "
                    + "to match, including nested groups. Applied on all paths: admin-REST events, LDAP federation "
                    + "import, group membership changes, and sync. Groups that do not match "
                    + "are silently skipped, including their membership changes. Memberships "
                    + "skipped while the filter is active are not backfilled automatically; "
                    + "trigger a sync-refresh after removing or changing the filter to "
                    + "reconcile missing memberships.")
                .add()
                .property()
                .name(GROUP_SUBGROUP_OF)
                .type(ProviderConfigProperty.STRING_TYPE)
                .label("Group sub-group-of filter")
                .helpText("Optional group display name or absolute path (e.g. /customers/customer1). "
                    + "Values starting with '/' match the exact full path; other values match "
                    + "the exact display name. Surrounding whitespace is trimmed. "
                    + "When set, only groups that are a direct or indirect descendant of the matching group are "
                    + "propagated to SCIM. The check walks the full ancestor chain upward "
                    + "(unlimited depth). The named container group itself is NOT propagated "
                    + "— only its children, grandchildren, and deeper descendants are. Leave "
                    + "empty (default) to propagate all groups regardless of their position "
                    + "in the hierarchy. Saving requires an existing group with this exact "
                    + "name or path in this realm, including nested groups. When both this setting and 'group-filter' are set, "
                    + "a group must satisfy both conditions to be propagated. Applied on all "
                    + "paths: admin-REST events, LDAP federation import, group membership "
                    + "changes, and sync. Memberships skipped while the filter is active are "
                    + "not backfilled automatically; trigger a sync-refresh after removing or "
                    + "changing the filter to reconcile missing memberships.")
                .add()
                .property()
                .name(DELETE_MODE)
                .type(ProviderConfigProperty.LIST_TYPE)
                .label("User deprovisioning mode")
                .helpText("deactivate (default) sets active:false on the remote user and keeps the "
                    + "mapping, so a returning user reactivates under the same remote id. delete "
                    + "sends DELETE /Users/{id} and drops the local mapping. Users only; groups are "
                    + "always deleted with DELETE /Groups/{id}.")
                .options(DELETE_MODES)
                .defaultValue(DEFAULT_DELETE_MODE)
                .add()
                .property()
                .name("sync-import")
                .type(ProviderConfigProperty.BOOLEAN_TYPE)
                .label("Enable import during sync")
                .defaultValue("false")
                .add()
                .property()
                .name("sync-import-action")
                .type(ProviderConfigProperty.LIST_TYPE)
                .label("Import action")
                .helpText("What to do when the user don\'t exists in Keycloak.")
                .options("NOTHING", "CREATE_LOCAL", "DELETE_REMOTE")
                .defaultValue("CREATE_LOCAL")
                .add()
                .property()
                .name(SYNC_IMPORT_PAGE_SIZE)
                .type(ProviderConfigProperty.STRING_TYPE)
                .label("Import page size")
                .helpText("Resources asked for in each page of the remote list during sync-import. "
                    + "Set it at or below the SCIM server's page limit. A server may send fewer; "
                    + "the import then reads on from where the page stopped. Default "
                    + DEFAULT_SYNC_IMPORT_PAGE_SIZE + ".")
                .defaultValue(String.valueOf(DEFAULT_SYNC_IMPORT_PAGE_SIZE))
                .add()
                .property()
                .name("sync-refresh")
                .type(ProviderConfigProperty.BOOLEAN_TYPE)
                .label("Enable refresh during sync")
                .defaultValue("false")
                .add()
                .property()
                .name("sync-on-error")
                .type(ProviderConfigProperty.LIST_TYPE)
                .label("On batch-sync failure")
                .helpText("auto (default) = skip a record that fails for a permanent reason or is throttled "
                    + "(429), stop the run if the endpoint is unreachable or returns a 5xx. continue = always "
                    + "skip and keep going. stop = abort the run on the first failure.")
                .options("auto", "continue", "stop")
                .defaultValue("auto")
                .add()
                .property()
                .name(SYNC_PAGE_SIZE)
                .type(ProviderConfigProperty.STRING_TYPE)
                .label("Sync page size")
                .helpText("Users examined per transaction during sync-refresh, and how many throttled "
                    + "users in a row will stop the run. Each page commits on its own, so a failure "
                    + "costs one page rather than the whole run. Default " + DEFAULT_SYNC_PAGE_SIZE + ".")
                .defaultValue(String.valueOf(DEFAULT_SYNC_PAGE_SIZE))
                .add()
                .property()
                .name(SYNC_PAGE_MAX_SECONDS)
                .type(ProviderConfigProperty.STRING_TYPE)
                .label("Sync page time limit (seconds)")
                .helpText("Wall-clock limit for one sync-refresh page, checked between users. A page "
                    + "that exceeds it commits what it has done and the next page carries on. Keep it "
                    + "well under Keycloak's default transaction timeout of 300 seconds. Default "
                    + DEFAULT_SYNC_PAGE_MAX_SECONDS + ".")
                .defaultValue(String.valueOf(DEFAULT_SYNC_PAGE_MAX_SECONDS))
                .add()
                .property()
                .name("group-patchOp")
                .type(ProviderConfigProperty.BOOLEAN_TYPE)
                .label("Use PATCH for groups")
                .helpText("When enabled (the default), use PATCH operations for groups, and send one PATCH per membership change. When disabled, use PUT (with automatic PATCH fallback on 405). Group membership from a federated (LDAP) provider is sent only when enabled.")
                .defaultValue(true)
                .add()
                .property()
                .name("user-patchOp")
                .type(ProviderConfigProperty.BOOLEAN_TYPE)
                .label("Use PATCH for users")
                .helpText("When enabled, use PATCH operations for users. When disabled, use PUT.")
                .defaultValue(false)
                .add()
                .property()
                .name("username-source")
                .type(ProviderConfigProperty.LIST_TYPE)
                .label("Username source")
                .helpText("The user attribute to use as the SCIM userName field.")
                .options("username", "email")
                .defaultValue("username")
                .add()
                .property()
                .name("propagation-role")
                .type(ProviderConfigProperty.STRING_TYPE)
                .label("Propagation role")
                .helpText("Optional realm role name. When set, only users who have this role are "
                    + "propagated to SCIM, on both events and sync. Leave empty to propagate all "
                    + "users. If the named role does not exist in the realm, no users are "
                    + "propagated (fail-closed). To exclude an individual user or group, use the "
                    + "scim-skip attribute.")
                .add()
                .property()
                .name("user-extension-mappings")
                .type(ProviderConfigProperty.MULTIVALUED_STRING_TYPE)
                .label("User extension attribute mappings")
                .helpText("One mapping per row: '<keycloakAttr> = <scimSchemaUrn>:<attr> [; type=<t>] [; multi]'. "
                    + "type is one of string (default), boolean, integer, decimal, dateTime, reference. "
                    + "Add ';multi' for multivalued attributes. Example: "
                    + "'dept = urn:ietf:params:scim:schemas:extension:enterprise:2.0:User:department'.")
                .add()
                .property()
                .name(RECONCILER_ENABLED)
                .type(ProviderConfigProperty.BOOLEAN_TYPE)
                .label("Enable LDAP-deletion reconciler")
                .helpText("When enabled, a periodic task issues SCIM DELETE for mapped users whose local UserModel is gone or whose 'ldap-federation-last-seen' attribute is older than the stale threshold. Opt-in because it's a workaround for upstream Keycloak #35235.")
                .defaultValue(false)
                .add()
                .property()
                .name(RECONCILER_INTERVAL_SECONDS)
                .type(ProviderConfigProperty.STRING_TYPE)
                .label("Reconciler interval (seconds)")
                .helpText("How often the reconciler task runs, in seconds. Default 86400 (24h).")
                .defaultValue("86400")
                .add()
                .property()
                .name(RECONCILER_STALE_THRESHOLD_SECONDS)
                .type(ProviderConfigProperty.STRING_TYPE)
                .label("Stale threshold (seconds)")
                .helpText("Users whose 'ldap-federation-last-seen' attribute is older than this are considered absent. Must be larger than the federation's periodic sync period. Default 172800 (48h).")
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

        requirePositiveIntIfSet(model, SYNC_PAGE_SIZE);
        requirePositiveIntIfSet(model, SYNC_PAGE_MAX_SECONDS);
        requirePositiveIntIfSet(model, SYNC_IMPORT_PAGE_SIZE);

        // The client reads any value other than "deactivate" as delete, so a
        // typo would hard-delete users. Accept only the exact option values.
        String deleteMode = model.get(DELETE_MODE);
        if (deleteMode != null && !DELETE_MODES.contains(deleteMode)) {
            throw new ComponentValidationException(
                DELETE_MODE + " must be one of " + DELETE_MODES + " (got '" + forMessage(deleteMode) + "')");
        }

        try {
            // Map.get rather than MultivaluedMap.getList — see UserAdapter.apply.
            var rows = model.getConfig().get("user-extension-mappings");
            ExtensionAttributeMappings.parse(rows == null ? List.of() : rows);
        } catch (IllegalArgumentException e) {
            throw new ComponentValidationException(
                "Invalid user-extension-mappings: " + e.getMessage(), e);
        }

        String groupFilter = model.get(GROUP_FILTER);
        if (groupFilter != null && !groupFilter.isBlank()) {
            try {
                Pattern pattern = Pattern.compile(groupFilter.trim());
                // This realm-wide stream includes nested groups, not just top-level groups.
                try (var groups = session.groups().getGroupsStream(realm)) {
                    if (groups.noneMatch(group -> pattern.matcher(group.getName()).matches())) {
                        throw new ComponentValidationException(
                            GROUP_FILTER + " does not match any existing group in this realm. "
                            + "Create or import a matching group first.");
                    }
                }
            } catch (PatternSyntaxException e) {
                throw new ComponentValidationException(
                    GROUP_FILTER + " is not a valid Java regular expression: " + e.getMessage(), e);
            }
        }

        String subgroupOf = model.get(GROUP_SUBGROUP_OF);
        if (subgroupOf != null && !subgroupOf.isBlank()) {
            String container = subgroupOf.trim();
            boolean matchPath = container.startsWith("/");
            try (var groups = session.groups().getGroupsStream(realm)) {
                if (groups.noneMatch(group -> container.equals(
                        matchPath ? KeycloakModelUtils.buildGroupPath(group) : group.getName()))) {
                    throw new ComponentValidationException(
                        GROUP_SUBGROUP_OF + " does not match any existing group in this realm. "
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
