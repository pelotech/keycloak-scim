package sh.libre.scim.outbox;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.jboss.logging.Logger;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.utils.KeycloakModelUtils;

import sh.libre.scim.jpa.ScimSyncLease;

/**
 * The outbox lease of each component: only the node that holds it sends the
 * outbox rows of the component. Two columns on the component's
 * {@code SCIM_SYNC_LEASE} row.
 *
 * <p>One conditional update takes a free or stale lease, or renews this
 * node's own lease. On PostgreSQL, two nodes that run it on one row at the
 * same time are serialized on the row, and the second one sees the first
 * one's holder, so only one of them wins.
 *
 * <p>A holder that could not renew for {@link #FENCE_MS} stops sending on
 * its own, before another node may take the lease after {@link #STALE_MS}.
 */
public final class OutboxLease {

    private static final Logger LOGGER = Logger.getLogger(OutboxLease.class);

    /** How often the sender renews a lease that it holds. */
    static final long RENEW_MS = 10_000;
    /** A lease not renewed for this long is free for another node. */
    public static final long STALE_MS = 60_000;
    /** A holder stops sending when its last renewal is this old. 15 s before another node may take over. */
    static final long FENCE_MS = 45_000;

    /** This node. A restart is a new holder, so the old lease goes stale and is taken again. */
    static final String NODE = UUID.randomUUID().toString();

    private final KeycloakSessionFactory factory;
    /** Component id to the time of this node's last successful take or renewal. */
    private final Map<String, Long> held = new ConcurrentHashMap<>();

    OutboxLease(KeycloakSessionFactory factory) {
        this.factory = factory;
    }

    /**
     * Whether this node may send the rows of the component now. Takes or
     * renews the lease when the last renewal is older than {@link #RENEW_MS}.
     */
    boolean hold(String componentId, long now) {
        Long last = held.get(componentId);
        if (last != null && now - last < RENEW_MS) {
            return true;
        }
        boolean ok;
        try {
            ok = KeycloakModelUtils.runJobInTransactionWithResult(factory, s -> takeOrRenew(s, componentId, now));
        } catch (RuntimeException e) {
            LOGGER.debugf(e, "SCIM outbox: could not take or renew the lease of component %s", componentId);
            ok = false;
        }
        if (ok) {
            held.put(componentId, now);
            return true;
        }
        // A failed renewal keeps the lease until the fence time, so one slow query does not stop the sends.
        if (last != null && now - last < FENCE_MS) {
            return true;
        }
        held.remove(componentId);
        return false;
    }

    private static boolean takeOrRenew(KeycloakSession session, String componentId, long now) {
        var em = session.getProvider(JpaConnectionProvider.class).getEntityManager();
        int rows = update(em, componentId, now);
        if (rows == 0 && em.find(ScimSyncLease.class, componentId) == null) {
            var row = new ScimSyncLease();
            row.setComponentId(componentId);
            em.persist(row);
            em.flush();
            rows = update(em, componentId, now);
        }
        return rows == 1;
    }

    private static int update(jakarta.persistence.EntityManager em, String componentId, long now) {
        return em.createQuery("update ScimSyncLease l set l.outboxHolder = :node, l.outboxRenewedAt = :now"
                + " where l.componentId = :component and (l.outboxHolder is null or l.outboxHolder = :node"
                + " or l.outboxRenewedAt < :stale)")
            .setParameter("node", NODE)
            .setParameter("now", now)
            .setParameter("stale", now - STALE_MS)
            .setParameter("component", componentId)
            .executeUpdate();
    }

    /** Gives back all leases of this node, at shutdown, so that another node takes over at once. */
    void releaseAll() {
        if (held.isEmpty()) {
            return;
        }
        try {
            KeycloakModelUtils.runJobInTransaction(factory, s -> s.getProvider(JpaConnectionProvider.class)
                .getEntityManager()
                .createQuery("update ScimSyncLease l set l.outboxHolder = null where l.outboxHolder = :node")
                .setParameter("node", NODE)
                .executeUpdate());
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "SCIM outbox: could not give back the leases; they go stale in %d s", STALE_MS / 1000);
        }
        held.clear();
    }
}
