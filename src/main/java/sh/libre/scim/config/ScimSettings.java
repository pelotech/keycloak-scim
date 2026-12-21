package sh.libre.scim.config;

/** Reads the SCIM component settings. The only class that knows their keys. */
public final class ScimSettings {
    public static final String ENDPOINT = "endpoint";
    public static final String CONTENT_TYPE = "content-type";
    public static final String AUTH_METHOD = "auth-method";
    public static final String AUTH_BASIC_USERNAME = "auth-basic-username";
    public static final String AUTH_BASIC_PASSWORD = "auth-basic-password";
    public static final String AUTH_BEARER_TOKEN = "auth-bearer-token";
    public static final String AUTH_OAUTH_TOKEN_URL = "auth-oauth-token-url";
    public static final String AUTH_OAUTH_CLIENT_ID = "auth-oauth-client-id";
    public static final String AUTH_OAUTH_CLIENT_SECRET = "auth-oauth-client-secret";
    public static final String AUTH_OAUTH_SCOPE = "auth-oauth-scope";
    public static final String USERS_ENABLED = "users-enabled";
    public static final String USERS_REQUIRED_ROLE = "users-required-role";
    public static final String USERS_USERNAME_SOURCE = "users-username-source";
    public static final String USERS_UPDATE_METHOD = "users-update-method";
    public static final String USERS_CREATE_ON_UPDATE = "users-create-on-update";
    public static final String USERS_REMOVAL = "users-removal";
    public static final String USERS_EXTENSION_ATTRIBUTES = "users-extension-attributes";
    public static final String USERS_BULK_CREATE = "users-bulk-create";
    public static final String GROUPS_ENABLED = "groups-enabled";
    public static final String GROUPS_NAME_REGEX = "groups-name-regex";
    public static final String GROUPS_UNDER = "groups-under";
    public static final String GROUPS_UPDATE_METHOD = "groups-update-method";
    public static final String ADMIN_ON_FAILURE = "admin-on-failure";
    public static final String SYNC_IMPORT_MODE = "sync-import-mode";
    public static final String SYNC_IMPORT_PAGE_SIZE = "sync-import-page-size";
    public static final String SYNC_EXPORT = "sync-export";
    public static final String SYNC_EXPORT_PAGE_SIZE = "sync-export-page-size";
    public static final String SYNC_EXPORT_PAGE_MAX_SECONDS = "sync-export-page-max-seconds";
    public static final String SYNC_ON_FAILURE = "sync-on-failure";
    public static final String LDAP_RECONCILER_ENABLED = "ldap-reconciler-enabled";
    public static final String LDAP_RECONCILER_INTERVAL_SECONDS = "ldap-reconciler-interval-seconds";
    public static final String LDAP_RECONCILER_STALE_THRESHOLD_SECONDS = "ldap-reconciler-stale-threshold-seconds";

    private ScimSettings() {}
}
