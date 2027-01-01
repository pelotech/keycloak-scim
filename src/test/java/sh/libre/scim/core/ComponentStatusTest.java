package sh.libre.scim.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;
import sh.libre.scim.jpa.ScimSyncLease;
import sh.libre.scim.outbox.OutboxStore;

class ComponentStatusTest {

    private static final Instant NOW = Instant.parse("2026-01-01T00:10:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final OutboxStore.Counts NONE = new OutboxStore.Counts(0, 0, null);

    private static ScimSyncLease row() {
        var row = new ScimSyncLease();
        row.setComponentId("c1");
        return row;
    }

    @Test
    void noRowGivesOnlyTheNodePart() {
        var status = ComponentStatus.read(null, "c1", NONE, CLOCK);

        assertThat(status.lease()).isNull();
        assertThat(status.lastSync()).isNull();
        assertThat(status.lastReconcile()).isNull();
        assertThat(status.lastDriftCheck()).isNull();
        assertThat(status.lastRoleRefresh()).isNull();
        assertThat(status.node()).isNotNull();
    }

    @Test
    void aHeldLeaseShowsItsAge() {
        var row = row();
        row.setHolder("run-1");
        row.setAcquiredAt(NOW.minusSeconds(120).toEpochMilli());
        row.setRenewedAt(NOW.minusSeconds(5).toEpochMilli());

        var lease = ComponentStatus.read(row, "c1", NONE, CLOCK).lease();

        assertThat(lease.holder()).isEqualTo("run-1");
        assertThat(lease.heldSeconds()).isEqualTo(120L);
        assertThat(lease.acquiredAt()).isEqualTo("2026-01-01T00:08:00Z");
        assertThat(lease.stale()).isFalse();
    }

    @Test
    void aLeaseNotRenewedForTheThresholdIsStale() {
        var row = row();
        row.setHolder("run-1");
        row.setAcquiredAt(NOW.minusSeconds(600).toEpochMilli());
        row.setRenewedAt(NOW.minus(SyncLease.STALE_THRESHOLD).minusSeconds(1).toEpochMilli());

        assertThat(ComponentStatus.read(row, "c1", NONE, CLOCK).lease().stale()).isTrue();
    }

    @Test
    void aFreeLeaseIsNullAndTheLastRunsShow() {
        var row = row();
        row.setLastSyncAt(NOW.minusSeconds(60).toEpochMilli());
        row.setLastSyncResult("1 imported users");
        row.setLastReconcileAt(NOW.toEpochMilli());
        row.setLastReconcileResult("removed nothing");
        row.setLastDriftAt(NOW.toEpochMilli());
        row.setLastDriftResult("users: 0 unmapped, 1 gone");
        row.setLastRoleRefreshAt(NOW.toEpochMilli());
        row.setLastRoleRefreshResult("finished: 2 updated users");

        var status = ComponentStatus.read(row, "c1", NONE, CLOCK);

        assertThat(status.lease()).isNull();
        assertThat(status.lastSync()).isEqualTo(new ComponentStatus.LastRun("2026-01-01T00:09:00Z", "1 imported users"));
        assertThat(status.lastReconcile().result()).isEqualTo("removed nothing");
        assertThat(status.lastDriftCheck().result()).isEqualTo("users: 0 unmapped, 1 gone");
        assertThat(status.lastRoleRefresh().result()).isEqualTo("finished: 2 updated users");
    }

    @Test
    void aLongResultIsCut() {
        assertThat(ComponentStatus.truncate("x".repeat(2000))).hasSize(ComponentStatus.MAX_RESULT_LENGTH).endsWith("...");
        assertThat(ComponentStatus.truncate("short")).isEqualTo("short");
        assertThat(ComponentStatus.truncate(null)).isNull();
    }

    @Test
    void theOutboxShowsItsCountsTheOldestAgeAndALiveHolder() {
        var row = row();
        row.setOutboxHolder("node-a");
        row.setOutboxRenewedAt(NOW.toEpochMilli() - 5_000);
        var counts = new OutboxStore.Counts(3, 1, NOW.toEpochMilli() - 42_500);

        var outbox = ComponentStatus.read(row, "c1", counts, CLOCK).outbox();

        assertThat(outbox).isEqualTo(new ComponentStatus.Outbox(3, 1, 42L, "node-a"));
    }

    @Test
    void aStaleOutboxLeaseHasNoHolder() {
        var row = row();
        row.setOutboxHolder("node-a");
        row.setOutboxRenewedAt(NOW.toEpochMilli() - 61_000);

        assertThat(ComponentStatus.read(row, "c1", NONE, CLOCK).outbox())
            .isEqualTo(new ComponentStatus.Outbox(0, 0, null, null));
    }

    @Test
    void theStoredServiceProviderConfigShowsWithItsReadTime() {
        var row = row();
        row.setSpcReadAt(NOW.minusSeconds(60).toEpochMilli());
        row.setSpcFields("{\"bulk.tried\":true,\"etag.supported\":true}");

        var fields = ComponentStatus.read(row, "c1", NONE, CLOCK).serviceProviderConfig();

        assertThat(fields).containsEntry("bulk.tried", true).containsEntry("etag.supported", true)
            .containsEntry("readAt", "2026-01-01T00:09:00Z");
        assertThat(ComponentStatus.read(row(), "c1", NONE, CLOCK).serviceProviderConfig()).isNull();
    }
}
