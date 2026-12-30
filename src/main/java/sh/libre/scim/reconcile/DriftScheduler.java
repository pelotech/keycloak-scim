package sh.libre.scim.reconcile;

import org.jboss.logging.Logger;
import org.keycloak.component.ComponentModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.services.scheduled.ClusterAwareScheduledTaskRunner;
import org.keycloak.timer.ScheduledTask;
import org.keycloak.timer.TimerProvider;

import sh.libre.scim.config.ScimSettings;
import sh.libre.scim.core.DriftCheck;
import sh.libre.scim.storage.ScimStorageProviderFactory;

/**
 * Runs the drift check of a component at {@code drift-check-interval-seconds}.
 * Keycloak's cluster-aware runner lets one node of the cluster run each
 * interval, so the server is listed once, not once per node. The check
 * changes nothing; the status endpoint and the drift gauge show the result.
 */
public final class DriftScheduler {

    private static final Logger LOGGER = Logger.getLogger(DriftScheduler.class);

    private DriftScheduler() {}

    static String taskName(String componentId) {
        return "scim-drift-" + componentId;
    }

    public static void scheduleIfEnabled(KeycloakSessionFactory sessionFactory, KeycloakSession session,
                                         String realmId, ComponentModel component) {
        long interval = ScimSettings.of(component).driftCheckIntervalSeconds();
        if (interval == 0 || !ScimSettings.of(component).enabled()) {
            cancel(session, component);
            return;
        }
        String componentId = component.getId();
        String name = taskName(componentId);
        ScheduledTask task = new ScheduledTask() {
            @Override
            public void run(KeycloakSession s) {
                var realm = s.realms().getRealm(realmId);
                var latest = realm == null ? null : realm.getComponent(componentId);
                if (latest == null || !ScimStorageProviderFactory.ID.equals(latest.getProviderId())
                        || ScimSettings.of(latest).driftCheckIntervalSeconds() == 0) {
                    return;
                }
                s.getContext().setRealm(realm);
                try {
                    var report = DriftCheck.run(s, realm, latest);
                    LOGGER.infof("Drift check of component %s: %s", componentId, DriftCheck.summary(report));
                } catch (RuntimeException e) {
                    LOGGER.errorf(e, "Drift check of component %s failed", componentId);
                }
            }

            @Override
            public String getTaskName() {
                return name;
            }
        };
        var timer = session.getProvider(TimerProvider.class);
        timer.schedule(new ClusterAwareScheduledTaskRunner(sessionFactory, task, interval * 1000L),
            interval * 1000L, name);
        LOGGER.infof("Drift check %s scheduled: interval=%ds", name, interval);
    }

    public static void cancel(KeycloakSession session, ComponentModel component) {
        if (component == null) return;
        var timer = session.getProvider(TimerProvider.class);
        if (timer != null && timer.cancelTask(taskName(component.getId())) != null) {
            LOGGER.infof("Drift check %s cancelled", taskName(component.getId()));
        }
    }
}
