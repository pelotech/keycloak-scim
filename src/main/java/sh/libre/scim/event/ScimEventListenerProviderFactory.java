package sh.libre.scim.event;

import org.jboss.logging.Logger;
import org.keycloak.Config.Scope;
import org.keycloak.events.EventListenerProvider;
import org.keycloak.events.EventListenerProviderFactory;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;

import sh.libre.scim.core.RoleRefreshScheduler;

public class ScimEventListenerProviderFactory implements EventListenerProviderFactory {

    private static final Logger LOGGER = Logger.getLogger(ScimEventListenerProviderFactory.class);

    @Override
    public EventListenerProvider create(KeycloakSession session) {
        return new ScimEventListenerProvider(session);
    }

    @Override
    public void init(Scope config) {
    }

    @Override
    public void postInit(KeycloakSessionFactory factory) {
        // postInit, not init: a refresh needs the session factory.
        RoleRefreshScheduler.start(factory);
        factory.register(ScimInternalEvents::onEvent);
        if (!ScimInternalEvents.supported()) {
            LOGGER.info("SCIM: this Keycloak version does not name the user in group membership events, "
                + "so only admin API membership changes are sent");
        }
        if (!ScimInternalEvents.roleEventsSupported()) {
            LOGGER.info("SCIM: this Keycloak version has no role grant events, "
                + "so a direct role change without an admin event waits for the next sync");
        }
        if (!ScimInternalEvents.workflowEventsSupported()) {
            LOGGER.info("SCIM: this Keycloak version has no workflow step events, "
                + "so a workflow change waits for the next sync");
        }
    }

    @Override
    public void close() {
        RoleRefreshScheduler.stop();
    }

    @Override
    public String getId() {
        return "scim";
    }
}
