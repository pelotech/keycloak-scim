package sh.libre.scim.config;

import static sh.libre.scim.config.ScimSettings.GROUPS_ENABLED;
import static sh.libre.scim.config.ScimSettings.USERS_ENABLED;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.keycloak.common.util.MultivaluedHashMap;

/**
 * Moves old setting keys to new keys when a component is saved. Keeps both
 * keys equal, so that nodes on the old version read the same values during a
 * rolling upgrade. See the design, section "Moving stored keys".
 */
public final class KeyMove {

    /**
     * Applies the save rules to {@code incoming} in place.
     *
     * @param stored the saved config, or null when the component is new
     * @return the old keys that were copied to new keys, for a WARN each
     */
    public static List<String> apply(MultivaluedHashMap<String, String> incoming,
                                     MultivaluedHashMap<String, String> stored) {
        // Each save on this release stores both switches. So a stored
        // component without them comes from an older release.
        boolean legacy = stored != null || Renames.hasOldKeys(incoming);
        List<String> copied = new ArrayList<>();
        for (var rename : Renames.ALL) {
            if (!rename.applies(incoming)) {
                continue;
            }
            List<String> fromOld = rename.toNew(incoming);
            List<String> current = incoming.get(rename.newKey());
            // An empty list is the same as no value, unless a value was stored.
            // Then the admin cleared it: clear the old keys too.
            if (current != null && current.isEmpty()) {
                List<String> was = stored == null ? null : stored.get(rename.newKey());
                if (was != null && !was.isEmpty()) {
                    incoming.remove(rename.newKey());
                    rename.clearOld(incoming);
                    continue;
                }
                current = null;
            }
            if (current != null) {
                List<String> canonical = rename.normalize(current);
                if (!canonical.equals(current)) {
                    current = new ArrayList<>(canonical);
                    incoming.put(rename.newKey(), current);
                }
            }
            if (fromOld == null && current == null) {
                continue;
            }
            if (current == null) {
                // The auth method changed: the old key holds the other method's secret.
                if (stored != null && !rename.applies(stored)) {
                    continue;
                }
                incoming.put(rename.newKey(), new ArrayList<>(fromOld));
                copied.addAll(rename.oldKeys());
            } else if (fromOld == null) {
                rename.writeOld(incoming, current);
            } else if (!fromOld.equals(current)) {
                // A rename that did not apply to the stored config (the auth
                // method changed) has no stored value to compare with.
                boolean newChanged = stored == null
                    || !rename.applies(stored)
                    || !Objects.equals(stored.get(rename.newKey()), current);
                if (newChanged) {
                    rename.writeOld(incoming, current);
                } else {
                    incoming.put(rename.newKey(), new ArrayList<>(fromOld));
                }
            }
        }
        pinSwitch(incoming, stored, USERS_ENABLED, legacy);
        pinSwitch(incoming, stored, GROUPS_ENABLED, legacy);
        return copied;
    }

    /**
     * Keycloak removes a key that an update sends blank, and keeps each
     * old key, because the form does not show it. So a new key that was
     * stored before and is missing now was cleared. Mark it with an empty
     * list, which {@link #apply} reads as a clear. Call this before apply.
     * A new key that was never stored is not a clear: the move adds it.
     *
     * @param rawStored the stored config before the move
     */
    public static void markCleared(MultivaluedHashMap<String, String> incoming,
                                   MultivaluedHashMap<String, String> rawStored) {
        for (var rename : Renames.ALL) {
            List<String> was = rawStored.get(rename.newKey());
            if (rename.applies(incoming) && was != null && !was.isEmpty()
                    && incoming.get(rename.newKey()) == null) {
                incoming.put(rename.newKey(), new ArrayList<>());
            }
        }
    }

    /**
     * A missing switch was read as off before this release, and the form
     * showed on. Store the value, so a later save never has to guess.
     * An update that leaves out a switch keeps the stored value.
     */
    private static void pinSwitch(MultivaluedHashMap<String, String> cfg,
                                  MultivaluedHashMap<String, String> stored, String key, boolean legacy) {
        if (cfg.getFirst(key) == null) {
            String was = stored == null ? null : stored.getFirst(key);
            cfg.putSingle(key, was != null ? was : legacy ? "false" : "true");
            Renames.forKey(key).orElseThrow().writeOld(cfg, cfg.get(key));
        }
    }

    /** Whether a save would add a new key. The startup move saves only these components. */
    public static boolean needsMove(MultivaluedHashMap<String, String> cfg) {
        if (cfg.getFirst(USERS_ENABLED) == null || cfg.getFirst(GROUPS_ENABLED) == null) {
            return true;
        }
        return Renames.ALL.stream().anyMatch(r -> r.applies(cfg)
            && r.toNew(cfg) != null
            && (cfg.get(r.newKey()) == null || cfg.get(r.newKey()).isEmpty()));
    }

    private KeyMove() {}
}
