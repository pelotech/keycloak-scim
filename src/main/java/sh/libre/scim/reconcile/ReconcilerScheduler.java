package sh.libre.scim.reconcile;

import org.jboss.logging.Logger;
import org.keycloak.component.ComponentModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.utils.KeycloakModelUtils;
import org.keycloak.timer.TimerProvider;

import java.time.Duration;

import sh.libre.scim.config.ScimSettings;
import sh.libre.scim.core.ComponentStatus;
import sh.libre.scim.storage.ScimStorageProviderFactory;

/**
 * Ties reconciler config (on each SCIM provider component) to Keycloak's
 * {@link TimerProvider}. Call {@link #scheduleIfEnabled} when a component is
 * added, updated, or observed at startup; call {@link #cancel} when a
 * component is removed.
 *
 * <p>The scheduled task runs in its own {@link KeycloakSession} via
 * {@code KeycloakModelUtils.runJobInTransaction}. Reconciliation is idempotent
 * (SCIM DELETE on a missing mapping is a no-op), so two JVMs scheduling the
 * same task in a clustered deployment is safe — just slightly wasteful.
 */
public final class ReconcilerScheduler {

    private static final Logger LOGGER = Logger.getLogger(ReconcilerScheduler.class);

    private ReconcilerScheduler() {}

    public static void scheduleIfEnabled(
            KeycloakSessionFactory sessionFactory,
            KeycloakSession session,
            String realmId,
            ComponentModel component) {
        if (!ScimSettings.of(component).ldapReconcilerEnabled()) {
            cancel(session, component);
            return;
        }

        long intervalSeconds = parseLong(
            ScimSettings.of(component).ldapReconcilerIntervalSeconds(), 86400L);
        long thresholdSeconds = staleThresholdSeconds(component);
        Duration threshold = Duration.ofSeconds(thresholdSeconds);

        String componentId = component.getId();
        String taskName = ScimStorageProviderFactory.reconcilerTaskName(componentId);
        long intervalMillis = intervalSeconds * 1000L;

        Runnable task = () -> KeycloakModelUtils.runJobInTransaction(sessionFactory, innerSession -> {
            var realm = innerSession.realms().getRealm(realmId);
            if (realm == null) {
                LOGGER.debugf("Reconciler task %s: realm %s is gone; skipping", taskName, realmId);
                return;
            }
            innerSession.getContext().setRealm(realm);
            var latest = realm.getComponent(componentId);
            if (latest == null
                || !ScimStorageProviderFactory.ID.equals(latest.getProviderId())
                || !ScimSettings.of(latest).ldapReconcilerEnabled()) {
                LOGGER.debugf("Reconciler task %s: component missing or disabled; skipping", taskName);
                return;
            }
            try {
                var runner = new ReconcilerRunner(innerSession, latest, threshold);
                var plan = runner.plan();
                var refusal = ReconcilerRunner.guardRefusal(plan,
                    ScimSettings.of(latest).ldapReconcilerMaxRemovalPercent());
                if (refusal.isPresent()) {
                    LOGGER.errorf("Reconciler %s removed nothing: %s", taskName, refusal.get());
                    ComponentStatus.recordReconcile(sessionFactory, componentId,
                        "timed pass removed nothing: " + refusal.get());
                    return;
                }
                var result = runner.execute(plan);
                LOGGER.infof("Reconciler %s: %d user(s) deprovisioned (mode=%s), %d group(s) deleted",
                    taskName, result.usersDeprovisioned(), result.userDeleteMode(), result.groupsDeleted());
                ComponentStatus.recordReconcile(sessionFactory, componentId, "timed pass " + result.describe());
            } catch (Exception e) {
                LOGGER.errorf(e, "Reconciler %s failed", taskName);
                ComponentStatus.recordReconcile(sessionFactory, componentId, "timed pass failed: " + e);
            }
        });

        var timer = session.getProvider(TimerProvider.class);
        timer.schedule(task, intervalMillis, taskName);
        LOGGER.infof("Reconciler %s scheduled: interval=%ds threshold=%ds",
            taskName, intervalSeconds, thresholdSeconds);
    }

    public static void cancel(KeycloakSession session, ComponentModel component) {
        if (component == null) return;
        var timer = session.getProvider(TimerProvider.class);
        if (timer == null) return;
        String taskName = ScimStorageProviderFactory.reconcilerTaskName(component.getId());
        if (timer.cancelTask(taskName) != null) {
            LOGGER.infof("Reconciler %s cancelled", taskName);
        }
    }

    /** The component's stale threshold in seconds. Default 172800 (48 hours). */
    static long staleThresholdSeconds(ComponentModel component) {
        return parseLong(ScimSettings.of(component).ldapReconcilerStaleThresholdSeconds(), 172800L);
    }

    private static long parseLong(String s, long fallback) {
        if (s == null || s.isBlank()) return fallback;
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
