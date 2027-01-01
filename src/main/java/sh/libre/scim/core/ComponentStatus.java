package sh.libre.scim.core;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;

import jakarta.persistence.EntityManager;
import org.jboss.logging.Logger;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.utils.KeycloakModelUtils;
import sh.libre.scim.outbox.OutboxLease;
import sh.libre.scim.outbox.OutboxStore;
import sh.libre.scim.jpa.ScimSyncLease;

/**
 * The status of one SCIM component, for the admin status route.
 *
 * <p>The lease and the last results come from the {@code SCIM_SYNC_LEASE}
 * row, so each node gives the same answer. The {@link Node} part is the
 * memory of the node that answers.
 */
public final class ComponentStatus {

    private static final Logger LOGGER = Logger.getLogger(ComponentStatus.class);

    /** The longest result text that the database keeps. */
    static final int MAX_RESULT_LENGTH = 1000;

    /**
     * @param holder the token of the run that holds the lease, or null
     * @param stale true when the holder stopped renewing, so the next run takes the lease
     */
    public record Lease(String holder, String acquiredAt, String renewedAt, Long heldSeconds, boolean stale) {}

    /** @param at the time the run ended, ISO 8601 */
    public record LastRun(String at, String result) {}

    /**
     * The outbox rows of the component, from the database, so each node shows
     * the same values.
     *
     * @param ready the rows that wait to be sent, also those in their backoff
     * @param failed the rows that the sender no longer sends; the retry route sends them again
     * @param oldestAgeSeconds the age of the oldest ready row, or null when there is none
     * @param holder the node that sends the rows, or null when no node holds a lease that is not stale
     */
    public record Outbox(long ready, long failed, Long oldestAgeSeconds, String holder) {}

    /**
     * @param roleRefresh the role refresh state of this component on this node, or null when idle
     * @param serviceProviderConfig what this node read from {@code /ServiceProviderConfig}, or null
     */
    public record Node(String roleRefresh, Map<String, Object> serviceProviderConfig) {}

    public record Status(String componentId, Lease lease, LastRun lastSync, LastRun lastReconcile,
                         LastRun lastDriftCheck, LastRun lastRoleRefresh, Outbox outbox, Node node) {}

    private ComponentStatus() {
    }

    /** Reads the status. Sends no SCIM request. */
    public static Status read(KeycloakSession session, String componentId) {
        return read(em(session).find(ScimSyncLease.class, componentId), componentId,
            new OutboxStore(em(session)).counts(componentId), Clock.systemUTC());
    }

    // package-private for tests
    static Status read(ScimSyncLease row, String componentId, OutboxStore.Counts counts, Clock clock) {
        var state = RoleRefreshScheduler.stateOf(componentId);
        var node = new Node(state == null ? null : state.name(), ServerCapabilities.cachedFields(componentId));
        long now = clock.millis();
        String holder = row == null || row.getOutboxRenewedAt() == null
            || now - row.getOutboxRenewedAt() > OutboxLease.STALE_MS ? null : row.getOutboxHolder();
        var outbox = new Outbox(counts.ready(), counts.failed(),
            counts.oldestCreatedAt() == null ? null : Math.max(0, now - counts.oldestCreatedAt()) / 1000, holder);
        if (row == null) {
            return new Status(componentId, null, null, null, null, null, outbox, node);
        }
        Lease lease = null;
        if (row.getHolder() != null) {
            Long renewed = row.getRenewedAt();
            boolean stale = renewed == null || now - renewed > SyncLease.STALE_THRESHOLD.toMillis();
            lease = new Lease(row.getHolder(), iso(row.getAcquiredAt()), iso(renewed),
                row.getAcquiredAt() == null ? null : (now - row.getAcquiredAt()) / 1000, stale);
        }
        return new Status(componentId, lease,
            lastRun(row.getLastSyncAt(), row.getLastSyncResult()),
            lastRun(row.getLastReconcileAt(), row.getLastReconcileResult()),
            lastRun(row.getLastDriftAt(), row.getLastDriftResult()),
            lastRun(row.getLastRoleRefreshAt(), row.getLastRoleRefreshResult()), outbox, node);
    }

    /** Stores the end of a sync run. A failure is logged, and never fails the run. */
    public static void recordSync(KeycloakSessionFactory sessionFactory, String componentId, String result) {
        record(sessionFactory, componentId, "Sync", result);
    }

    /** Stores the end of a reconcile pass. A failure is logged, and never fails the pass. */
    public static void recordReconcile(KeycloakSessionFactory sessionFactory, String componentId, String result) {
        record(sessionFactory, componentId, "Reconcile", result);
    }

    /** Stores the end of a drift check. A failure is logged, and never fails the check. */
    public static void recordDrift(KeycloakSessionFactory sessionFactory, String componentId, String result) {
        record(sessionFactory, componentId, "Drift", result);
    }

    /** Stores the end of a role refresh. A failure is logged, and never fails the refresh. */
    public static void recordRoleRefresh(KeycloakSessionFactory sessionFactory, String componentId, String result) {
        record(sessionFactory, componentId, "RoleRefresh", result);
    }

    private static void record(KeycloakSessionFactory sessionFactory, String componentId, String kind,
                               String result) {
        try {
            new JpaLeaseStore(sessionFactory).ensureRow(componentId);
            // A bulk update of two columns only. Loading the row and setting
            // fields would write every column, and could undo a lease change
            // that another node made in between.
            KeycloakModelUtils.runJobInTransaction(sessionFactory, session ->
                em(session).createQuery("update ScimSyncLease l set l.last" + kind + "At = :at, l.last" + kind
                        + "Result = :result where l.componentId = :component")
                    .setParameter("at", System.currentTimeMillis())
                    .setParameter("result", truncate(result))
                    .setParameter("component", componentId)
                    .executeUpdate());
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Cannot store the %s result of component %s for the status route",
                kind.toLowerCase(), componentId);
        }
    }

    static String truncate(String result) {
        return result == null || result.length() <= MAX_RESULT_LENGTH ? result
            : result.substring(0, MAX_RESULT_LENGTH - 3) + "...";
    }

    private static LastRun lastRun(Long at, String result) {
        return at == null ? null : new LastRun(iso(at), result);
    }

    private static String iso(Long epochMillis) {
        return epochMillis == null ? null : Instant.ofEpochMilli(epochMillis).toString();
    }

    private static EntityManager em(KeycloakSession session) {
        return session.getProvider(JpaConnectionProvider.class).getEntityManager();
    }
}
