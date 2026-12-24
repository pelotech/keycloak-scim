package sh.libre.scim.event;

import java.time.Duration;
import java.util.List;

import org.jboss.logging.Logger;
import org.keycloak.Config.Scope;
import org.keycloak.events.EventListenerProvider;
import org.keycloak.events.EventListenerProviderFactory;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.provider.ProviderConfigProperty;

import sh.libre.scim.config.NodeSettings;

import sh.libre.scim.core.RoleRefreshScheduler;
import sh.libre.scim.core.ScimDispatcher;
import sh.libre.scim.core.ScimMetrics;

public class ScimEventListenerProviderFactory implements EventListenerProviderFactory {

    private static final Logger LOGGER = Logger.getLogger(ScimEventListenerProviderFactory.class);

    @Override
    public EventListenerProvider create(KeycloakSession session) {
        return new ScimEventListenerProvider(session);
    }

    @Override
    public void init(Scope config) {
        // Keycloak calls init before it accepts requests. A bad value stops the start.
        var settings = NodeSettings.read(config::get, System::getProperty);
        NodeSettings.install(settings);
        LOGGER.info(settings.summary());
        ScimMetrics.register();
    }

    @Override
    public List<ProviderConfigProperty> getConfigMetadata() {
        return NodeSettings.metadata();
    }

    @Override
    public void postInit(KeycloakSessionFactory factory) {
        // postInit, not init: a refresh needs the session factory.
        RoleRefreshScheduler.start(factory,
            Duration.ofSeconds(NodeSettings.require().roleRefreshDelaySeconds()));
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
        // The first factory of the plugin to close drains the SCIM queues.
        ScimDispatcher.drainOnShutdown();
        RoleRefreshScheduler.stop();
    }

    @Override
    public String getId() {
        return "scim";
    }
}
