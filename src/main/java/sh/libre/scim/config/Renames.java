package sh.libre.scim.config;

import static sh.libre.scim.config.ScimSettings.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;

import org.keycloak.common.util.MultivaluedHashMap;

/**
 * The old setting keys and how their values map to the new keys. Remove this
 * class, with {@link KeyMove}, in the release that drops the old keys.
 */
public final class Renames {

    /** One new key and the old key, or keys, it comes from. */
    public interface Rename {
        String newKey();
        List<String> oldKeys();
        /** Whether this rename is used for this config. Read after earlier renames ran. */
        default boolean applies(MultivaluedHashMap<String, String> cfg) { return true; }
        /** The new value from the old keys, or null when the old keys are not set. */
        List<String> toNew(MultivaluedHashMap<String, String> cfg);
        /** Writes the old keys so that {@link #toNew} gives {@code value}. */
        void writeOld(MultivaluedHashMap<String, String> cfg, List<String> value);
        /** Removes the old keys, when the admin clears the new key. */
        default void clearOld(MultivaluedHashMap<String, String> cfg) { oldKeys().forEach(cfg::remove); }
        /** Every valid new value, for tests. */
        List<List<String>> validNewValues();
        /** The canonical form of a new value, for example "TRUE" → "true". An unknown value is kept. */
        default List<String> normalize(List<String> value) { return value; }
    }

    /**
     * One old key, one value, with an optional value map (old → new).
     * {@code ignoreCase}: read the old value without regard to case. Only for
     * keys the old code read with {@code model.get(key, boolean)}; the old code
     * matched the other keys exactly.
     */
    private record Single(String newKey, String oldKey, Map<String, String> toNewMap,
                          String unknownNew, Predicate<MultivaluedHashMap<String, String>> when,
                          boolean ignoreCase)
            implements Rename {
        public List<String> oldKeys() { return List.of(oldKey); }
        public boolean applies(MultivaluedHashMap<String, String> cfg) { return when.test(cfg); }
        public List<String> toNew(MultivaluedHashMap<String, String> cfg) {
            String old = cfg.getFirst(oldKey);
            if (old == null) {
                return null;
            }
            if (toNewMap == null) {
                return one(old);
            }
            String key = ignoreCase ? old.toLowerCase(java.util.Locale.ROOT) : old;
            return one(toNewMap.getOrDefault(key, unknownNew));
        }
        public List<String> normalize(List<String> value) {
            if (toNewMap == null || value.isEmpty()) {
                return value;
            }
            String lower = value.get(0).toLowerCase(java.util.Locale.ROOT);
            return toNewMap.containsValue(lower) ? one(lower) : value;
        }
        public void writeOld(MultivaluedHashMap<String, String> cfg, List<String> value) {
            if (value.isEmpty()) {
                return;
            }
            String v = value.get(0);
            if (toNewMap == null) {
                cfg.putSingle(oldKey, v);
                return;
            }
            toNewMap.entrySet().stream()
                .filter(e -> e.getValue().equals(v))
                .findFirst()
                .ifPresent(e -> cfg.putSingle(oldKey, e.getKey()));
        }
        public List<List<String>> validNewValues() {
            return toNewMap == null
                ? List.of(List.of("x"))
                : toNewMap.values().stream().distinct().map(v -> List.of(v)).toList();
        }
    }

    /** A mutable list, so a caller can add to the value in a config map. */
    private static List<String> one(String value) {
        return new ArrayList<>(List.of(value));
    }

    private static final Predicate<MultivaluedHashMap<String, String>> ALWAYS = c -> true;

    private static Single same(String oldKey, String newKey) {
        return new Single(newKey, oldKey, null, null, ALWAYS, false);
    }

    /** A boolean. Any case of "true" is true, as ComponentModel.get(key, false) reads it. */
    private record Bool(String newKey, String oldKey) implements Rename {
        public List<String> oldKeys() { return List.of(oldKey); }
        public List<String> toNew(MultivaluedHashMap<String, String> cfg) {
            String old = cfg.getFirst(oldKey);
            return old == null ? null : one(Boolean.toString("true".equalsIgnoreCase(old)));
        }
        public void writeOld(MultivaluedHashMap<String, String> cfg, List<String> value) {
            if (!value.isEmpty()) {
                cfg.putSingle(oldKey, value.get(0));
            }
        }
        public List<List<String>> validNewValues() { return List.of(List.of("true"), List.of("false")); }
        public List<String> normalize(List<String> value) {
            return value.isEmpty() ? value : one(Boolean.toString("true".equalsIgnoreCase(value.get(0))));
        }
    }

    /** A multivalued key with the same values. */
    private record Multi(String newKey, String oldKey) implements Rename {
        public List<String> oldKeys() { return List.of(oldKey); }
        public List<String> toNew(MultivaluedHashMap<String, String> cfg) {
            List<String> old = cfg.get(oldKey);
            return old == null || old.isEmpty() ? null : new ArrayList<>(old);
        }
        public void writeOld(MultivaluedHashMap<String, String> cfg, List<String> value) {
            if (!value.isEmpty()) {
                cfg.put(oldKey, new ArrayList<>(value));
            }
        }
        public List<List<String>> validNewValues() { return List.of(List.of("a = urn:x:a", "b = urn:x:b")); }
    }

    /** sync-import (boolean) + sync-import-action → sync-import-mode. */
    private record SyncImport() implements Rename {
        private static final Map<String, String> ACTION_TO_MODE = Map.of(
            "NOTHING", "match-only", "CREATE_LOCAL", "create-local", "DELETE_REMOTE", "delete-remote");
        public String newKey() { return SYNC_IMPORT_MODE; }
        public List<String> oldKeys() { return List.of("sync-import", "sync-import-action"); }
        public List<String> toNew(MultivaluedHashMap<String, String> cfg) {
            String on = cfg.getFirst("sync-import");
            if (on == null) {
                return null;
            }
            if (!"true".equalsIgnoreCase(on)) {
                return one("off");
            }
            // No action, or an unknown one, made the old code fail each
            // unmatched resource and change nothing. match-only keeps that.
            String action = cfg.getFirst("sync-import-action");
            return one(action == null ? "match-only" : ACTION_TO_MODE.getOrDefault(action, "match-only"));
        }
        public void writeOld(MultivaluedHashMap<String, String> cfg, List<String> value) {
            if (value.isEmpty()) {
                return;
            }
            String mode = value.get(0);
            if ("off".equals(mode)) {
                cfg.putSingle("sync-import", "false");
                return;
            }
            cfg.putSingle("sync-import", "true");
            ACTION_TO_MODE.entrySet().stream()
                .filter(e -> e.getValue().equals(mode))
                .findFirst()
                .ifPresent(e -> cfg.putSingle("sync-import-action", e.getKey()));
        }
        public List<List<String>> validNewValues() {
            return List.of(List.of("off"), List.of("match-only"), List.of("create-local"), List.of("delete-remote"));
        }
    }

    private static final Single AUTH_METHOD_RENAME = new Single(AUTH_METHOD, "auth-mode", Map.of(
        "NONE", "none", "BASIC_AUTH", "basic", "BEARER", "bearer",
        "CLIENT_CREDENTIALS", "oauth-client-credentials"), "none", ALWAYS, false);

    /** The auth method: the new key, or else the old key mapped. A component that is not moved yet has only the old key. */
    public static String authMethodOf(MultivaluedHashMap<String, String> cfg) {
        String m = cfg.getFirst(AUTH_METHOD);
        if (m != null) {
            return m;
        }
        List<String> fromOld = AUTH_METHOD_RENAME.toNew(cfg);
        return fromOld == null ? null : fromOld.get(0);
    }

    private static Predicate<MultivaluedHashMap<String, String>> method(String m) {
        return c -> m.equals(authMethodOf(c));
    }

    /** In order: auth-method comes before the renames that depend on it. */
    public static final List<Rename> ALL = List.of(
        AUTH_METHOD_RENAME,
        same("auth-user", AUTH_BASIC_USERNAME),
        new Single(AUTH_BASIC_PASSWORD, "auth-pass", null, null, method("basic"), false),
        new Single(AUTH_BEARER_TOKEN, "auth-pass", null, null, method("bearer"), false),
        same("oauth-token-endpoint", AUTH_OAUTH_TOKEN_URL),
        same("oauth-client-id", AUTH_OAUTH_CLIENT_ID),
        same("oauth-client-secret", AUTH_OAUTH_CLIENT_SECRET),
        same("oauth-scope", AUTH_OAUTH_SCOPE),
        new Bool(USERS_ENABLED, "propagation-user"),
        same("propagation-role", USERS_REQUIRED_ROLE),
        same("username-source", USERS_USERNAME_SOURCE),
        new Single(USERS_UPDATE_METHOD, "user-patchOp",
            Map.of("true", "patch", "false", "put"), "put", ALWAYS, true),
        new Bool(USERS_CREATE_ON_UPDATE, "user-provision-on-update"),
        same("delete-mode", USERS_REMOVAL),
        new Multi(USERS_EXTENSION_ATTRIBUTES, "user-extension-mappings"),
        new Bool(USERS_BULK_CREATE, "bulk-enabled"),
        new Bool(GROUPS_ENABLED, "propagation-group"),
        same("group-filter", GROUPS_NAME_REGEX),
        same("group-subgroup-of", GROUPS_UNDER),
        new Single(GROUPS_UPDATE_METHOD, "group-patchOp",
            // Old code: model.get(key, true), so any value but "true" meant PUT.
            Map.of("true", "patch", "false", "put"), "put", ALWAYS, true),
        new Single(ADMIN_ON_FAILURE, "rollback-strategy", Map.of(
            "never", "keep-change", "always", "undo-change", "critical-only", "undo-if-temporary"),
            "keep-change", ALWAYS, false),
        new SyncImport(),
        new Bool(SYNC_EXPORT, "sync-refresh"),
        same("sync-page-size", SYNC_EXPORT_PAGE_SIZE),
        same("sync-page-max-seconds", SYNC_EXPORT_PAGE_MAX_SECONDS),
        same("sync-on-error", SYNC_ON_FAILURE),
        new Bool(LDAP_RECONCILER_ENABLED, "reconciler-enabled"),
        same("reconciler-interval-seconds", LDAP_RECONCILER_INTERVAL_SECONDS),
        same("reconciler-stale-threshold-seconds", LDAP_RECONCILER_STALE_THRESHOLD_SECONDS));

    public static Optional<Rename> forKey(String newKey) {
        return ALL.stream().filter(r -> r.newKey().equals(newKey)).findFirst();
    }

    /** The new key for an old key, given the config (auth-pass depends on the auth method). */
    public static String newKeyFor(String oldKey, MultivaluedHashMap<String, String> cfg) {
        return ALL.stream()
            .filter(r -> r.oldKeys().contains(oldKey) && r.applies(cfg))
            .map(Rename::newKey).findFirst().orElse(oldKey);
    }

    /** Whether the config has any old key. */
    public static boolean hasOldKeys(MultivaluedHashMap<String, String> cfg) {
        return ALL.stream().flatMap(r -> r.oldKeys().stream()).anyMatch(cfg::containsKey);
    }

    private Renames() {}
}
