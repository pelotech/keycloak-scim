package sh.libre.scim.reconcile;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.jboss.logging.Logger;
import org.keycloak.component.ComponentModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.timer.TimerProvider;

import sh.libre.scim.config.ScimSettings;
import sh.libre.scim.storage.ScimStorageProviderFactory;

/**
 * Keeps the timed tasks of this node (the LDAP reconciler and the drift
 * check) in step with the component settings. Keycloak calls onCreate and
 * onUpdate only on the node that saved the component. So each node checks
 * the components at {@link #WATCH_INTERVAL_MILLIS}, and schedules again each
 * component whose schedule settings differ from the ones it applied.
 *
 * <p>Keycloak clears the realm cache on all nodes when a component changes,
 * so the check reads the new settings. It sends no SCIM request.
 */
public final class ScheduleWatcher {

    private static final Logger LOGGER = Logger.getLogger(ScheduleWatcher.class);

    static final long WATCH_INTERVAL_MILLIS = 60_000L;
    static final String TASK_NAME = "scim-schedule-watch";

    /** The schedule settings that this node applied, by component id. */
    private static final Map<String, String> APPLIED = new ConcurrentHashMap<>();

    private ScheduleWatcher() {}

    /** Schedules the component's tasks on this node, and keeps the settings that it applied. */
    public static void apply(KeycloakSessionFactory sessionFactory, KeycloakSession session, String realmId,
                             ComponentModel component) {
        ReconcilerScheduler.scheduleIfEnabled(sessionFactory, session, realmId, component);
        DriftScheduler.scheduleIfEnabled(sessionFactory, session, realmId, component);
        APPLIED.put(component.getId(), scheduleSettings(component));
    }

    /** Cancels the component's tasks on this node. */
    public static void remove(KeycloakSession session, ComponentModel component) {
        ReconcilerScheduler.cancel(session, component);
        DriftScheduler.cancel(session, component);
        APPLIED.remove(component.getId());
    }

    /** Starts the check on this node. Call it once, after the startup scan. */
    public static void start(KeycloakSessionFactory sessionFactory, KeycloakSession session) {
        session.getProvider(TimerProvider.class).scheduleTask(
            s -> check(sessionFactory, s), WATCH_INTERVAL_MILLIS, TASK_NAME);
    }

    // package-private for tests
    static void check(KeycloakSessionFactory sessionFactory, KeycloakSession session) {
        var seen = new HashSet<String>();
        session.realms().getRealmsStream().forEach(realm ->
            realm.getComponentsStream()
                .filter(c -> ScimStorageProviderFactory.ID.equals(c.getProviderId()))
                .forEach(c -> {
                    seen.add(c.getId());
                    if (scheduleSettings(c).equals(APPLIED.get(c.getId()))) {
                        return;
                    }
                    LOGGER.infof("Component %s: the schedule settings changed, scheduling again on this node",
                        c.getId());
                    try {
                        apply(sessionFactory, session, realm.getId(), c);
                    } catch (RuntimeException e) {
                        // The next check tries again, because the settings are not marked as applied.
                        LOGGER.warnf(e, "Component %s: cannot schedule its tasks on this node", c.getId());
                    }
                }));
        for (String id : List.copyOf(APPLIED.keySet())) {
            if (!seen.contains(id)) {
                var gone = new ComponentModel();
                gone.setId(id);
                remove(session, gone);
            }
        }
    }

    /** The settings that the scheduled tasks keep from the time they were scheduled. */
    // package-private for tests
    static String scheduleSettings(ComponentModel component) {
        var s = ScimSettings.of(component);
        return String.join("|",
            String.valueOf(s.enabled()),
            String.valueOf(s.driftCheckIntervalSeconds()),
            String.valueOf(s.ldapReconcilerEnabled()),
            String.valueOf(s.ldapReconcilerIntervalSeconds()),
            String.valueOf(s.ldapReconcilerStaleThresholdSeconds()));
    }

    // package-private for tests
    static void clearForTests() {
        APPLIED.clear();
    }
}
