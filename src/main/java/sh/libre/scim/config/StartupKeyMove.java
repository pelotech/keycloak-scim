package sh.libre.scim.config;

import java.util.ArrayList;
import java.util.List;

import org.jboss.logging.Logger;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.utils.KeycloakModelUtils;

import sh.libre.scim.storage.ScimStorageProviderFactory;

/** Saves each SCIM component that still lacks new keys, once, at startup. */
public final class StartupKeyMove {
    private static final Logger LOGGER = Logger.getLogger(StartupKeyMove.class);

    public static void run(KeycloakSessionFactory factory) {
        List<String[]> todo = new ArrayList<>(); // {realmId, componentId}
        KeycloakModelUtils.runJobInTransaction(factory, session ->
            session.realms().getRealmsStream().forEach(realm ->
                realm.getComponentsStream()
                    .filter(c -> ScimStorageProviderFactory.ID.equals(c.getProviderId()))
                    .filter(c -> KeyMove.needsMove(c.getConfig()))
                    .forEach(c -> todo.add(new String[] {realm.getId(), c.getId()}))));
        for (String[] t : todo) {
            try {
                KeycloakModelUtils.runJobInTransaction(factory, session -> {
                    var realm = session.realms().getRealm(t[0]);
                    var c = realm == null ? null : realm.getComponent(t[1]);
                    if (c == null || !KeyMove.needsMove(c.getConfig())) {
                        return; // gone, or another node moved it
                    }
                    session.setAttribute(ScimStorageProviderFactory.KEY_MOVE_ATTRIBUTE, Boolean.TRUE);
                    realm.updateComponent(c); // validateConfiguration does the move
                    LOGGER.infof("Moved the setting keys of SCIM component %s", t[1]);
                });
            } catch (RuntimeException e) {
                LOGGER.warnf(e, "Could not move the setting keys of SCIM component %s. "
                    + "The next startup or save moves them if they still need it", t[1]);
            }
        }
    }

    private StartupKeyMove() {}
}
