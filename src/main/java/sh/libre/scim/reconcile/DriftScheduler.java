package sh.libre.scim.reconcile;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.jboss.logging.Logger;
import org.keycloak.cluster.ClusterProvider;
import org.keycloak.component.ComponentModel;
import org.keycloak.executors.ExecutorsProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.utils.KeycloakModelUtils;
import org.keycloak.timer.ScheduledTask;
import org.keycloak.timer.TimerProvider;

import sh.libre.scim.config.ScimSettings;
import sh.libre.scim.core.ComponentStatus;
import sh.libre.scim.core.DriftCheck;
import sh.libre.scim.core.DriftRepair;
import sh.libre.scim.outbox.OutboxSender;
import sh.libre.scim.storage.ScimStorageProviderFactory;

/**
 * Runs the drift check of a component at {@code drift-check-interval-seconds}.
 * A cluster lock for each component lets one node at a time run the check.
 * The check changes nothing; the status endpoint and the drift gauge show
 * the result.
 *
 * <p>A repair from the admin route runs in the background with the same
 * lock, so a check and a repair of one component never run at once.
 */
public final class DriftScheduler {

    private static final Logger LOGGER = Logger.getLogger(DriftScheduler.class);

    /**
     * How long the lock of a repair stays when its node stops in the repair.
     * A repair that runs longer loses its lock, so a timed check can run next to it.
     */
    static final int REPAIR_LOCK_SECONDS = 3600;

    private DriftScheduler() {}

    /**
     * Starts a drift repair of the component in the background on this node.
     * The status route shows its result in {@code lastDriftCheck}.
     *
     * @return false when a drift check or repair of the component runs on any node
     */
    public static boolean startRepair(KeycloakSession session, String realmId, String componentId, boolean force,
                                      boolean deleteDuplicates) {
        var factory = session.getKeycloakSessionFactory();
        var started = new CompletableFuture<Boolean>();
        session.getProvider(ExecutorsProvider.class).getExecutor("scim-drift-repair").execute(() -> {
            try {
                KeycloakModelUtils.runJobInTransaction(factory, s -> s.getProvider(ClusterProvider.class)
                    .executeIfNotExecuted(taskName(componentId), REPAIR_LOCK_SECONDS, () -> {
                        started.complete(true);
                        repair(factory, realmId, componentId, force, deleteDuplicates);
                        return null;
                    }));
                started.complete(false);
            } catch (RuntimeException e) {
                LOGGER.errorf(e, "Drift repair of component %s did not start", componentId);
                started.completeExceptionally(e);
            }
        });
        try {
            return started.get(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while the drift repair starts", e);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            throw new IllegalStateException("the drift repair of component " + componentId + " did not start", e);
        }
    }

    /** Runs the repair in its own transaction, then stores its result. Holds the lock until then. */
    private static void repair(KeycloakSessionFactory factory, String realmId, String componentId, boolean force,
                               boolean deleteDuplicates) {
        String result;
        try {
            var report = KeycloakModelUtils.runJobInTransactionWithResult(factory, s -> {
                var realm = s.realms().getRealm(realmId);
                var component = realm == null ? null : realm.getComponent(componentId);
                if (component == null || !ScimStorageProviderFactory.ID.equals(component.getProviderId())) {
                    return null;
                }
                s.getContext().setRealm(realm);
                return DriftRepair.run(s, realm, component, force, deleteDuplicates);
            });
            if (report == null) {
                return;
            }
            result = DriftRepair.summary(report);
            if (report.refused() != null) {
                LOGGER.errorf("Drift repair of component %s changed nothing: %s", componentId, report.refused());
            } else {
                LOGGER.infof("Drift repair of component %s: %s", componentId, result);
            }
        } catch (RuntimeException e) {
            LOGGER.errorf(e, "Drift repair of component %s failed", componentId);
            result = "repair failed: " + e.getMessage();
        }
        ComponentStatus.recordDrift(factory, componentId, result);
        OutboxSender.wakeUp();
    }

    static String taskName(String componentId) {
        return "scim-drift-" + componentId;
    }

    public static void scheduleIfEnabled(KeycloakSession session, String realmId, ComponentModel component) {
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
                var ran = s.getProvider(ClusterProvider.class).executeIfNotExecuted(name,
                    (int) Math.min(interval, Integer.MAX_VALUE), () -> {
                        try {
                            var report = DriftCheck.run(s, realm, latest);
                            LOGGER.infof("Drift check of component %s: %s", componentId, DriftCheck.summary(report));
                        } catch (RuntimeException e) {
                            LOGGER.errorf(e, "Drift check of component %s failed", componentId);
                        }
                        return null;
                    });
                if (!ran.isExecuted()) {
                    LOGGER.debugf("Drift check of component %s skipped: a check or repair runs", componentId);
                }
            }

            @Override
            public String getTaskName() {
                return name;
            }
        };
        var timer = session.getProvider(TimerProvider.class);
        // Keycloak's cluster-aware runner keys its lock by the class name, which is one key for all components.
        timer.scheduleTask(task, interval * 1000L, name);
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
