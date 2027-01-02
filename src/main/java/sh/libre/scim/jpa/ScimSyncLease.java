package sh.libre.scim.jpa;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * One row per SCIM component, holding the lease for the sync run in
 * progress.
 *
 * <p>A run takes the row under a row lock, renews {@code renewedAt} with a
 * heartbeat, and clears {@code holder} at the end. A row whose {@code
 * renewedAt} is old belongs to a run that died, and the next run takes it.
 *
 * <p>See {@code sh.libre.scim.core.SyncLease} for the rules.
 */
@Entity
@Table(name = "SCIM_SYNC_LEASE")
public class ScimSyncLease {

    @Id
    @Column(name = "COMPONENT_ID", nullable = false)
    private String componentId;

    /** Token of the run that holds the lease, or null when nobody does. */
    @Column(name = "HOLDER")
    private String holder;

    /** Epoch milliseconds when the current holder took the lease, or null. */
    @Column(name = "ACQUIRED_AT")
    private Long acquiredAt;

    /** Epoch milliseconds of the last successful renewal, or null. */
    @Column(name = "RENEWED_AT")
    private Long renewedAt;

    /** Epoch milliseconds when the last sync run ended, or null. */
    @Column(name = "LAST_SYNC_AT")
    private Long lastSyncAt;

    /** The result of the last sync run, or null. */
    @Column(name = "LAST_SYNC_RESULT", length = 1000)
    private String lastSyncResult;

    /** Epoch milliseconds when the last reconcile pass ended, or null. */
    @Column(name = "LAST_RECONCILE_AT")
    private Long lastReconcileAt;

    /** The result of the last reconcile pass, or null. */
    @Column(name = "LAST_RECONCILE_RESULT", length = 1000)
    private String lastReconcileResult;

    /** Epoch milliseconds when the last drift check ended, or null. */
    @Column(name = "LAST_DRIFT_AT")
    private Long lastDriftAt;

    /** The summary of the last drift check, or null. */
    @Column(name = "LAST_DRIFT_RESULT", length = 1000)
    private String lastDriftResult;

    /** Epoch milliseconds when the last role refresh ended, or null. */
    @Column(name = "LAST_ROLE_REFRESH_AT")
    private Long lastRoleRefreshAt;

    /** The result of the last role refresh, or null. */
    @Column(name = "LAST_ROLE_REFRESH_RESULT", length = 1000)
    private String lastRoleRefreshResult;

    /** The node that sends the outbox rows of the component, or null. See {@code OutboxLease}. */
    @Column(name = "OUTBOX_HOLDER")
    private String outboxHolder;

    /** Epoch milliseconds of the last outbox lease renewal, or null. */
    @Column(name = "OUTBOX_RENEWED_AT")
    private Long outboxRenewedAt;

    /** Epoch milliseconds of the newest read of /ServiceProviderConfig by any node, or null. */
    @Column(name = "SPC_READ_AT")
    private Long spcReadAt;

    /** The fields of that read as a JSON object, by their document names, or null. */
    @Column(name = "SPC_FIELDS", length = 1000)
    private String spcFields;

    public String getComponentId() {
        return componentId;
    }

    public void setComponentId(String componentId) {
        this.componentId = componentId;
    }

    public String getHolder() {
        return holder;
    }

    public void setHolder(String holder) {
        this.holder = holder;
    }

    public Long getAcquiredAt() {
        return acquiredAt;
    }

    public void setAcquiredAt(Long acquiredAt) {
        this.acquiredAt = acquiredAt;
    }

    public Long getRenewedAt() {
        return renewedAt;
    }

    public void setRenewedAt(Long renewedAt) {
        this.renewedAt = renewedAt;
    }

    public Long getLastSyncAt() {
        return lastSyncAt;
    }

    public void setLastSyncAt(Long lastSyncAt) {
        this.lastSyncAt = lastSyncAt;
    }

    public String getLastSyncResult() {
        return lastSyncResult;
    }

    public void setLastSyncResult(String lastSyncResult) {
        this.lastSyncResult = lastSyncResult;
    }

    public Long getLastReconcileAt() {
        return lastReconcileAt;
    }

    public void setLastReconcileAt(Long lastReconcileAt) {
        this.lastReconcileAt = lastReconcileAt;
    }

    public String getLastReconcileResult() {
        return lastReconcileResult;
    }

    public void setLastReconcileResult(String lastReconcileResult) {
        this.lastReconcileResult = lastReconcileResult;
    }

    public Long getLastDriftAt() {
        return lastDriftAt;
    }

    public void setLastDriftAt(Long lastDriftAt) {
        this.lastDriftAt = lastDriftAt;
    }

    public String getLastDriftResult() {
        return lastDriftResult;
    }

    public void setLastDriftResult(String lastDriftResult) {
        this.lastDriftResult = lastDriftResult;
    }

    public Long getLastRoleRefreshAt() {
        return lastRoleRefreshAt;
    }

    public void setLastRoleRefreshAt(Long lastRoleRefreshAt) {
        this.lastRoleRefreshAt = lastRoleRefreshAt;
    }

    public String getLastRoleRefreshResult() {
        return lastRoleRefreshResult;
    }

    public void setLastRoleRefreshResult(String lastRoleRefreshResult) {
        this.lastRoleRefreshResult = lastRoleRefreshResult;
    }

    public String getOutboxHolder() {
        return outboxHolder;
    }

    public void setOutboxHolder(String outboxHolder) {
        this.outboxHolder = outboxHolder;
    }

    public Long getOutboxRenewedAt() {
        return outboxRenewedAt;
    }

    public void setOutboxRenewedAt(Long outboxRenewedAt) {
        this.outboxRenewedAt = outboxRenewedAt;
    }

    public Long getSpcReadAt() {
        return spcReadAt;
    }

    public void setSpcReadAt(Long spcReadAt) {
        this.spcReadAt = spcReadAt;
    }

    public String getSpcFields() {
        return spcFields;
    }

    public void setSpcFields(String spcFields) {
        this.spcFields = spcFields;
    }
}
