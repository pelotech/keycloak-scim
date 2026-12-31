package sh.libre.scim.config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.jboss.logging.Logger;
import org.keycloak.common.util.MultivaluedHashMap;
import org.keycloak.component.ComponentModel;

/** Reads the SCIM component settings. The only class that knows their keys. */
public final class ScimSettings {
    public static final String ENDPOINT = "endpoint";
    public static final String CONTENT_TYPE = "content-type";
    public static final String AUTH_METHOD = "auth-method";
    public static final String AUTH_BASIC_USERNAME = "auth-basic-username";
    public static final String AUTH_BASIC_PASSWORD = "auth-basic-password";
    public static final String AUTH_BEARER_TOKEN = "auth-bearer-token";
    public static final String AUTH_OAUTH_TOKEN_URL = "auth-oauth-token-url";
    public static final String AUTH_OAUTH_ISSUER_URL = "auth-oauth-issuer-url";
    public static final String AUTH_OAUTH_CLIENT_ID = "auth-oauth-client-id";
    public static final String AUTH_OAUTH_CLIENT_SECRET = "auth-oauth-client-secret";
    public static final String AUTH_OAUTH_SCOPE = "auth-oauth-scope";
    public static final String AUTH_OAUTH_CLIENT_AUTH = "auth-oauth-client-auth";
    public static final String USERS_ENABLED = "users-enabled";
    public static final String USERS_REQUIRED_ROLE = "users-required-role";
    public static final String USERS_USERNAME_SOURCE = "users-username-source";
    public static final String USERS_UPDATE_METHOD = "users-update-method";
    public static final String USERS_PATCH_CHANGED_ONLY = "users-patch-changed-only";
    public static final String USERS_CREATE_ON_UPDATE = "users-create-on-update";
    public static final String USERS_REMOVAL = "users-removal";
    public static final String USERS_ADOPT_ON_CONFLICT = "users-adopt-on-conflict";
    public static final String USERS_EXTENSION_ATTRIBUTES = "users-extension-attributes";
    public static final String USERS_BULK_CREATE = "users-bulk-create";
    public static final String USERS_BULK_REPLACE = "users-bulk-replace";
    public static final String REPLACE_IF_MATCH = "replace-if-match";
    public static final String PATCH_IF_MATCH = "patch-if-match";
    public static final String USERS_BULK_DELETE = "users-bulk-delete";
    public static final String USERS_BULK_BATCH_SIZE = "users-bulk-batch-size";
    public static final String GROUPS_ENABLED = "groups-enabled";
    public static final String GROUPS_BULK_DELETE = "groups-bulk-delete";
    public static final String GROUPS_NAME_REGEX = "groups-name-regex";
    public static final String GROUPS_UNDER = "groups-under";
    public static final String GROUPS_UPDATE_METHOD = "groups-update-method";
    public static final String GROUPS_COALESCE_SECONDS = "groups-coalesce-seconds";
    public static final String DRIFT_CHECK_INTERVAL_SECONDS = "drift-check-interval-seconds";
    /** The shortest interval of the timed drift check. Each check lists the whole server. */
    public static final int MIN_DRIFT_CHECK_INTERVAL_SECONDS = 300;
    public static final String GROUPS_PATCH_BATCH_SIZE = "groups-patch-batch-size";
    public static final String GROUPS_ADOPT_ON_CONFLICT = "groups-adopt-on-conflict";
    public static final String ADMIN_ON_FAILURE = "admin-on-failure";
    public static final String SYNC_IMPORT_MODE = "sync-import-mode";
    public static final String SYNC_IMPORT_PAGE_SIZE = "sync-import-page-size";
    public static final String SYNC_EXPORT = "sync-export";
    public static final String SYNC_EXPORT_CHANGED_GROUPS = "sync-export-changed-groups";
    public static final String SYNC_EXPORT_PAGE_SIZE = "sync-export-page-size";
    public static final String SYNC_EXPORT_PAGE_MAX_SECONDS = "sync-export-page-max-seconds";
    public static final String SYNC_ON_FAILURE = "sync-on-failure";
    public static final String LDAP_RECONCILER_ENABLED = "ldap-reconciler-enabled";
    public static final String LDAP_RECONCILER_INTERVAL_SECONDS = "ldap-reconciler-interval-seconds";
    public static final String LDAP_RECONCILER_STALE_THRESHOLD_SECONDS = "ldap-reconciler-stale-threshold-seconds";
    public static final String LDAP_RECONCILER_MAX_REMOVAL_PERCENT = "ldap-reconciler-max-removal-percent";
    public static final int DEFAULT_LDAP_RECONCILER_MAX_REMOVAL_PERCENT = 10;

    public enum AuthMethod { NONE, BASIC, BEARER, OAUTH_CLIENT_CREDENTIALS }
    public enum OAuthClientAuth { BASIC, POST }
    public enum UpdateMethod { PUT, PATCH }
    public enum AdminOnFailure { KEEP_CHANGE, UNDO_CHANGE, UNDO_IF_TEMPORARY }
    /** What a user create does when the server answers 409. See {@code ScimClient.adoptOnConflict}. */
    public enum AdoptOnConflict { OFF, EXTERNAL_ID, EXTERNAL_ID_OR_USERNAME }
    /** What a group create does when the server answers 409. See {@code ScimClient.adoptOnConflict}. */
    public enum GroupAdoptOnConflict { OFF, EXTERNAL_ID, EXTERNAL_ID_OR_DISPLAY_NAME }
    public enum SyncImportMode { OFF, MATCH_ONLY, CREATE_LOCAL, DELETE_REMOTE }

    public static final int DEFAULT_SYNC_EXPORT_PAGE_SIZE = 50;
    public static final int DEFAULT_SYNC_EXPORT_PAGE_MAX_SECONDS = 45;
    public static final int DEFAULT_SYNC_IMPORT_PAGE_SIZE = 100;
    public static final int DEFAULT_USERS_BULK_BATCH_SIZE = 20;
    /** The longest coalesce wait. A longer wait holds more changes in memory and delays them more. */
    public static final int MAX_GROUPS_COALESCE_SECONDS = 60;
    public static final int DEFAULT_GROUPS_PATCH_BATCH_SIZE = 100;
    public static final String DEFAULT_CONTENT_TYPE = "application/scim+json";

    private static final Logger LOGGER = Logger.getLogger(ScimSettings.class);
    /** The values {@link #USERS_REMOVAL} accepts. */
    static final List<String> DELETE_MODES = List.of("delete", "deactivate");
    /**
     * Deactivate is the default because it can be undone. A deactivated user
     * can be reactivated under the same remote id. A deleted user cannot come
     * back.
     */
    public static final String DEFAULT_DELETE_MODE = "deactivate";
    /** Components and bad values already reported, so a sync logs each once. */
    private static final Set<String> WARNED_DELETE_MODES = ConcurrentHashMap.newKeySet();
    /** Longest value {@link #forMessage} will show before it cuts the rest. */
    private static final int MAX_MESSAGE_VALUE_LENGTH = 40;

    private final ComponentModel model;
    private final MultivaluedHashMap<String, String> cfg;

    private ScimSettings(ComponentModel model) {
        this.model = model;
        this.cfg = model.getConfig() == null ? new MultivaluedHashMap<>() : model.getConfig();
    }

    public static ScimSettings of(ComponentModel model) { return new ScimSettings(model); }

    /** The value of a new key, or of its old key, or null. */
    String raw(String key) {
        String v = cfg.getFirst(key);
        if (v != null) {
            return v;
        }
        return Renames.forKey(key)
            .filter(r -> r.applies(cfg))
            .map(r -> r.toNew(cfg))
            .map(l -> l.get(0))
            .orElse(null);
    }

    /** A read-only copy, so a caller cannot change the stored config. */
    List<String> rawList(String key) {
        List<String> v = cfg.get(key);
        if (v == null || v.isEmpty()) {
            v = Renames.forKey(key).map(r -> r.toNew(cfg)).orElse(List.of());
        }
        return Collections.unmodifiableList(new ArrayList<>(v));
    }

    private boolean bool(String key, boolean dflt) {
        String v = raw(key);
        return v == null ? dflt : "true".equalsIgnoreCase(v);
    }

    private <E extends Enum<E>> E choice(String key, Class<E> type, E dflt) {
        String v = raw(key);
        if (v == null) {
            return dflt;
        }
        try {
            return Enum.valueOf(type, v.toUpperCase(Locale.ROOT).replace('-', '_'));
        } catch (IllegalArgumentException e) {
            return dflt;
        }
    }

    public boolean enabled() { return bool("enabled", true); }
    public String endpoint() { return raw(ENDPOINT); }
    public String contentType() { String v = raw(CONTENT_TYPE); return v == null ? DEFAULT_CONTENT_TYPE : v; }
    public AuthMethod authMethod() { return choice(AUTH_METHOD, AuthMethod.class, AuthMethod.NONE); }
    public String basicUsername() { return raw(AUTH_BASIC_USERNAME); }
    public String basicPassword() { return raw(AUTH_BASIC_PASSWORD); }
    public String bearerToken() { return raw(AUTH_BEARER_TOKEN); }
    public String oauthTokenUrl() { return raw(AUTH_OAUTH_TOKEN_URL); }
    public String oauthClientId() { return raw(AUTH_OAUTH_CLIENT_ID); }
    public String oauthClientSecret() { return raw(AUTH_OAUTH_CLIENT_SECRET); }
    public String oauthScope() { return raw(AUTH_OAUTH_SCOPE); }
    public String oauthIssuerUrl() { return raw(AUTH_OAUTH_ISSUER_URL); }
    public OAuthClientAuth oauthClientAuth() { return choice(AUTH_OAUTH_CLIENT_AUTH, OAuthClientAuth.class, OAuthClientAuth.BASIC); }
    public boolean usersEnabled() { return bool(USERS_ENABLED, false); }
    public String usersRequiredRole() { return raw(USERS_REQUIRED_ROLE); }
    public String usernameSource() { return raw(USERS_USERNAME_SOURCE); }
    public boolean usersPatchChangedOnly() { return bool(USERS_PATCH_CHANGED_ONLY, false); }
    public UpdateMethod usersUpdateMethod() { return choice(USERS_UPDATE_METHOD, UpdateMethod.class, UpdateMethod.PUT); }
    public boolean usersCreateOnUpdate() { return bool(USERS_CREATE_ON_UPDATE, false); }
    public AdoptOnConflict usersAdoptOnConflict() {
        return choice(USERS_ADOPT_ON_CONFLICT, AdoptOnConflict.class, AdoptOnConflict.EXTERNAL_ID);
    }
    public List<String> usersExtensionAttributes() { return rawList(USERS_EXTENSION_ATTRIBUTES); }
    public boolean usersBulkCreate() { return bool(USERS_BULK_CREATE, false); }
    public boolean usersBulkReplace() { return bool(USERS_BULK_REPLACE, false); }
    public boolean replaceIfMatch() { return bool(REPLACE_IF_MATCH, false); }
    public boolean patchIfMatch() { return bool(PATCH_IF_MATCH, false); }
    /** Whether the mapping rows keep the server's version, for If-Match on a PUT or a PATCH. */
    public boolean keepsVersions() { return replaceIfMatch() || patchIfMatch(); }
    public boolean usersBulkDelete() { return bool(USERS_BULK_DELETE, false); }
    public boolean groupsBulkDelete() { return bool(GROUPS_BULK_DELETE, false); }
    /** When unset: the old -Dscim.dispatch.bulkBatchSize, then 20. Startup rejects a bad -D value. */
    public int usersBulkBatchSize() {
        return positiveInt(USERS_BULK_BATCH_SIZE,
            NodeSettings.oldBulkBatchSize(DEFAULT_USERS_BULK_BATCH_SIZE));
    }
    public boolean groupsEnabled() { return bool(GROUPS_ENABLED, false); }
    public String groupsNameRegex() { return raw(GROUPS_NAME_REGEX); }
    public String groupsUnder() { return raw(GROUPS_UNDER); }
    public UpdateMethod groupsUpdateMethod() { return choice(GROUPS_UPDATE_METHOD, UpdateMethod.class, UpdateMethod.PATCH); }
    public GroupAdoptOnConflict groupsAdoptOnConflict() {
        return choice(GROUPS_ADOPT_ON_CONFLICT, GroupAdoptOnConflict.class, GroupAdoptOnConflict.EXTERNAL_ID);
    }
    public int groupsPatchBatchSize() { return positiveInt(GROUPS_PATCH_BATCH_SIZE, DEFAULT_GROUPS_PATCH_BATCH_SIZE); }

    /**
     * Seconds that the group lane waits to collect membership changes. 0, the
     * default, sends each change at once. A stored value that the save checks
     * reject reads as 0.
     */
    /** The interval of the timed drift check, or 0 when it is off. A value that the save check would reject reads as 0. */
    public long driftCheckIntervalSeconds() {
        String value = raw(DRIFT_CHECK_INTERVAL_SECONDS);
        if (value == null) {
            return 0;
        }
        try {
            long parsed = Long.parseLong(value);
            if (parsed == 0 || parsed >= MIN_DRIFT_CHECK_INTERVAL_SECONDS) {
                return parsed;
            }
        } catch (NumberFormatException e) {
            // The warning below reports it; the cause adds nothing.
        }
        LOGGER.warnf("Component %s has an unusable %s of '%s'; the timed drift check is off",
            model.getId(), DRIFT_CHECK_INTERVAL_SECONDS, forMessage(value));
        return 0;
    }

    public int groupsCoalesceSeconds() {
        String value = raw(GROUPS_COALESCE_SECONDS);
        if (value == null) {
            return 0;
        }
        try {
            int parsed = Integer.parseInt(value);
            if (parsed >= 0 && parsed <= MAX_GROUPS_COALESCE_SECONDS) {
                return parsed;
            }
        } catch (NumberFormatException e) {
            // The warning below reports it; the cause adds nothing.
        }
        LOGGER.warnf("Component %s has an unusable %s of '%s'; using 0 instead",
            model.getId(), GROUPS_COALESCE_SECONDS, forMessage(value));
        return 0;
    }
    public AdminOnFailure adminOnFailure() { return choice(ADMIN_ON_FAILURE, AdminOnFailure.class, AdminOnFailure.KEEP_CHANGE); }
    public SyncImportMode syncImportMode() { return choice(SYNC_IMPORT_MODE, SyncImportMode.class, SyncImportMode.OFF); }
    public boolean syncExport() { return bool(SYNC_EXPORT, false); }
    public boolean syncExportChangedGroups() { return bool(SYNC_EXPORT_CHANGED_GROUPS, true); }
    /** Stays a string because {@code SyncErrorPolicy.fromConfig(String)} parses it. */
    public String syncOnFailure() { return raw(SYNC_ON_FAILURE); }
    public boolean ldapReconcilerEnabled() { return bool(LDAP_RECONCILER_ENABLED, false); }
    public String ldapReconcilerIntervalSeconds() { return raw(LDAP_RECONCILER_INTERVAL_SECONDS); }
    public String ldapReconcilerStaleThresholdSeconds() { return raw(LDAP_RECONCILER_STALE_THRESHOLD_SECONDS); }
    /** 1 to 100. 100 turns the mass-removal guard off. A stored value above 100 counts as 100. */
    public int ldapReconcilerMaxRemovalPercent() {
        return Math.min(100, positiveInt(LDAP_RECONCILER_MAX_REMOVAL_PERCENT, DEFAULT_LDAP_RECONCILER_MAX_REMOVAL_PERCENT));
    }
    public int syncImportPageSize() { return positiveInt(SYNC_IMPORT_PAGE_SIZE, DEFAULT_SYNC_IMPORT_PAGE_SIZE); }
    public int syncExportPageSize() { return positiveInt(SYNC_EXPORT_PAGE_SIZE, DEFAULT_SYNC_EXPORT_PAGE_SIZE); }
    public int syncExportPageMaxSeconds() { return positiveInt(SYNC_EXPORT_PAGE_MAX_SECONDS, DEFAULT_SYNC_EXPORT_PAGE_MAX_SECONDS); }

    /**
     * Reads a whole-number setting that must be greater than zero, and falls
     * back to {@code fallback} when the stored value cannot serve.
     *
     * <p>The save checks reject a bad value on the admin console and REST
     * paths, but a stored value can predate the checks. A stored value can
     * therefore be anything, and a running sync must not fail on it.
     */
    private int positiveInt(String name, int fallback) {
        String value = raw(name);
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
     * Reads {@link #USERS_REMOVAL}. Only the exact value {@code delete} deletes
     * users. An unset value, and any value the validator rejects, reads as
     * {@code deactivate}: a stored value can skip the validator, and a typo
     * must not hard-delete users.
     */
    public String usersRemoval() {
        String value = raw(USERS_REMOVAL);
        if (value == null || DELETE_MODES.contains(value)) {
            return value == null ? DEFAULT_DELETE_MODE : value;
        }
        if (WARNED_DELETE_MODES.add(model.getId() + "\0" + value)) {
            LOGGER.warnf("Component %s has an unknown %s of '%s'; using %s instead",
                model.getId(), USERS_REMOVAL, forMessage(value), DEFAULT_DELETE_MODE);
        }
        return DEFAULT_DELETE_MODE;
    }

    /**
     * Cleans a value before it goes into a log message. The value came from an
     * operator, so a control character must not break the line and a long
     * value must not make the message too long.
     */
    private static String forMessage(String value) {
        String cleaned = value.replaceAll("\\p{Cntrl}", "?");
        if (cleaned.length() <= MAX_MESSAGE_VALUE_LENGTH) {
            return cleaned;
        }
        return cleaned.substring(0, MAX_MESSAGE_VALUE_LENGTH) + "...";
    }
}
