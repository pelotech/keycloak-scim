package sh.libre.scim.config;

import org.jboss.logging.Logger;
import org.keycloak.common.util.MultivaluedHashMap;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.utils.KeycloakModelUtils;

import sh.libre.scim.storage.ScimStorageProviderFactory;

/** Logs a WARN at startup for each SCIM component with a setting that 3.0 no longer reads. */
public final class StartupWarnings {
    private static final Logger LOGGER = Logger.getLogger(StartupWarnings.class);

    public static void run(KeycloakSessionFactory factory) {
        KeycloakModelUtils.runJobInTransaction(factory, session ->
            session.realms().getRealmsStream().forEach(realm ->
                realm.getComponentsStream()
                    .filter(c -> ScimStorageProviderFactory.ID.equals(c.getProviderId()))
                    .forEach(c -> {
                        warnRemovedUndo(c.getId(), c.getConfig());
                        warnOldKeys(c.getId(), c.getConfig());
                    })));
    }

    /**
     * 3.0 removed admin-on-failure: a failed send no longer undoes the admin
     * change. Say so once at startup for each component that asked for an undo.
     * Returns true if it warned.
     */
    static boolean warnRemovedUndo(String componentId, MultivaluedHashMap<String, String> cfg) {
        String value = cfg.getFirst("admin-on-failure");
        String old = cfg.getFirst("rollback-strategy");
        boolean undo = (value != null && !"keep-change".equals(value))
            || (value == null && old != null && !"never".equals(old));
        if (undo) {
            LOGGER.warnf("SCIM component %s asks to undo an admin change when its send fails "
                + "(admin-on-failure=%s). 3.0 removed this setting. The change is kept, and the outbox "
                + "retries the send. See docs/upgrading-to-3.0.md", componentId, value != null ? value : old);
        }
        return undo;
    }

    /**
     * 3.0 reads only the setting keys of 2.0. Each save on 2.x stores both
     * switches, so a component without them has only the keys from before 2.0.
     * Returns true if it warned.
     */
    static boolean warnOldKeys(String componentId, MultivaluedHashMap<String, String> cfg) {
        boolean old = cfg.getFirst(ScimSettings.USERS_ENABLED) == null
            || cfg.getFirst(ScimSettings.GROUPS_ENABLED) == null;
        if (old) {
            LOGGER.warnf("SCIM component %s has the setting keys from before 2.0. 3.0 does not read them. "
                + "Enter the settings of the component again in the admin console, and save it. "
                + "See docs/upgrading-to-3.0.md", componentId);
        }
        return old;
    }

    private StartupWarnings() {}
}
