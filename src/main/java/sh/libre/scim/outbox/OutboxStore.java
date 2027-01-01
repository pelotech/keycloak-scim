package sh.libre.scim.outbox;

import java.util.List;

import jakarta.persistence.EntityManager;

import sh.libre.scim.jpa.ScimOutboxRow;

/**
 * The queries on {@code SCIM_OUTBOX}. Each method runs in the transaction of
 * the entity manager it gets. A producer calls {@link #add} in the
 * transaction of the Keycloak change, so the row commits or rolls back with
 * it.
 */
public final class OutboxStore {

    private final EntityManager em;

    public OutboxStore(EntityManager em) {
        this.em = em;
    }

    /** The counts of one component, for the status. */
    /** @param oldestCreatedAt the time of the oldest ready row, or null when there is none */
    public record Counts(long ready, long failed, Long oldestCreatedAt) {}

    /** Adds one row. Only an insert, so it never conflicts with another producer. */
    public void add(String realmId, String componentId, String type, String resourceId, String op,
            String memberId, long now) {
        em.persist(new ScimOutboxRow(realmId, componentId, type, resourceId, op, memberId, now));
    }

    /**
     * At most {@code limit} ready rows of one component whose time has come,
     * oldest first. A membership row counts only when it was written at
     * {@code membersBefore} or earlier.
     */
    public List<ScimOutboxRow> ready(String componentId, long now, long membersBefore, int limit) {
        return em.createNamedQuery("outboxReady", ScimOutboxRow.class)
            .setParameter("componentId", componentId)
            .setParameter("now", now)
            .setParameter("membersBefore", membersBefore)
            .setMaxResults(limit)
            .getResultList();
    }

    /** The realm and component ids that have ready rows whose time has come. */
    public List<String[]> dueComponents(long now) {
        return em.createNamedQuery("outboxDueComponents", Object[].class).setParameter("now", now)
            .getResultList().stream().map(r -> new String[] {(String) r[0], (String) r[1]}).toList();
    }

    /** The ready rows of all components whose time has come. Rows in their backoff do not count. */
    public long dueCount(long now) {
        return em.createNamedQuery("outboxDueCount", Long.class).setParameter("now", now).getSingleResult();
    }

    /** Deletes the rows of a send that succeeded. A row added during the send stays. */
    public int delete(List<Long> ids) {
        if (ids.isEmpty()) {
            return 0;
        }
        return em.createNamedQuery("outboxDelete").setParameter("ids", ids).executeUpdate();
    }

    /**
     * Counts one failed try for the rows of a send. A row that reaches
     * {@code maxAttempts} becomes failed.
     */
    public int fail(List<Long> ids, String error, long nextAt, int maxAttempts) {
        if (ids.isEmpty()) {
            return 0;
        }
        return em.createNamedQuery("outboxFail")
            .setParameter("ids", ids)
            .setParameter("error", cut(error))
            .setParameter("nextAt", nextAt)
            .setParameter("maxAttempts", maxAttempts)
            .executeUpdate();
    }

    /** Holds all ready rows of a component until {@code until}, for a Retry-After. */
    public int pause(String componentId, long until) {
        return em.createNamedQuery("outboxPause")
            .setParameter("componentId", componentId)
            .setParameter("until", until)
            .executeUpdate();
    }

    /** Deletes the rows of one key that another row of the key makes redundant. See {@link OutboxWork#redundant}. */
    public int compact(OutboxWork.Key key) {
        return delete(OutboxWork.redundant(keyRows(key)));
    }

    /** After a successful send: deletes the older rows of its key that it covers. See {@link OutboxWork#coveredBy}. */
    public int deleteCovered(OutboxWork.Send sent) {
        return delete(OutboxWork.coveredBy(sent, keyRows(sent.key())));
    }

    private List<ScimOutboxRow> keyRows(OutboxWork.Key key) {
        return em.createNamedQuery("outboxKeyRows", ScimOutboxRow.class)
            .setParameter("componentId", key.componentId())
            .setParameter("type", key.type())
            .setParameter("resourceId", key.resourceId())
            .getResultList();
    }

    /** The rows of one component. */
    public Counts counts(String componentId) {
        return counts(em.createNamedQuery("outboxCounts", Object[].class)
            .setParameter("componentId", componentId).getResultList());
    }

    /** The rows of all components. */
    public Counts counts() {
        return counts(em.createNamedQuery("outboxCountsAll", Object[].class).getResultList());
    }

    private static Counts counts(List<Object[]> byState) {
        long ready = 0;
        long failed = 0;
        Long oldest = null;
        for (var row : byState) {
            long count = ((Number) row[1]).longValue();
            if (ScimOutboxRow.FAILED.equals(row[0])) {
                failed = count;
            } else {
                ready = count;
                oldest = row[2] == null ? null : ((Number) row[2]).longValue();
            }
        }
        return new Counts(ready, failed, oldest);
    }

    /** A page of the failed rows of one component, oldest first. */
    public List<ScimOutboxRow> failed(String componentId, int first, int max) {
        return em.createNamedQuery("outboxFailed", ScimOutboxRow.class)
            .setParameter("componentId", componentId)
            .setFirstResult(first)
            .setMaxResults(max)
            .getResultList();
    }

    /** Sets all failed rows of a component back to ready. */
    public int retry(String componentId) {
        return em.createNamedQuery("outboxRetry").setParameter("componentId", componentId).executeUpdate();
    }

    /** Sets the failed rows of one resource back to ready. */
    public int retry(String componentId, String type, String resourceId) {
        return em.createNamedQuery("outboxRetryKey")
            .setParameter("componentId", componentId)
            .setParameter("type", type)
            .setParameter("resourceId", resourceId)
            .executeUpdate();
    }

    static String cut(String error) {
        if (error == null || error.length() <= ScimOutboxRow.ERROR_LENGTH) {
            return error;
        }
        return error.substring(0, ScimOutboxRow.ERROR_LENGTH);
    }
}
