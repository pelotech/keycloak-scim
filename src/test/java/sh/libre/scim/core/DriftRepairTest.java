package sh.libre.scim.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

class DriftRepairTest {

    private static DriftCheck.Part gone(int gone, int mappings) {
        return new DriftCheck.Part(mappings - gone, mappings, 0, List.of(), gone, List.of(), null, null);
    }

    @Test
    void tenGoneAlwaysPass() {
        assertThat(DriftRepair.guard("users", gone(10, 10), 10)).isEmpty();
    }

    @Test
    void moreThanTheFloorAndThePercentIsRefused() {
        assertThat(DriftRepair.guard("users", gone(11, 100), 10)).isEqualTo("11 of 100 users. ");
        assertThat(DriftRepair.guard("users", gone(11, 200), 10)).isEmpty();
    }

    @Test
    void aMissingPartPasses() {
        assertThat(DriftRepair.guard("groups", null, 10)).isEmpty();
    }

    @Test
    void duplicatesToDeleteAreGuardedAsGoneResourcesAre() {
        assertThat(DriftRepair.guardDuplicates("users", gone(0, 100), 10, 10)).isEmpty();
        assertThat(DriftRepair.guardDuplicates("users", gone(0, 100), 11, 10))
            .isEqualTo("It would delete 11 duplicate users for 100 mappings. ");
        assertThat(DriftRepair.guardDuplicates("users", gone(0, 200), 11, 10)).isEmpty();
        assertThat(DriftRepair.guardDuplicates("groups", null, 50, 10)).isEmpty();
    }

    @Test
    void theSummaryGivesTheCheckAndTheRepairCounts() {
        var check = new DriftCheck.Report(true, null, true, gone(1, 5), null, List.of(), 0);
        var users = new DriftRepair.Fixed(2, 0, 0, 1, 0, 0, 1, 0,
            List.of(new DriftRepair.Problem("kc-1", "srv-1", "the Keycloak resource is gone")));

        assertThat(DriftRepair.summary(new DriftRepair.Report(check, null, users, null, List.of())))
            .isEqualTo("repair done. Before it: users: 0 unmapped, 1 gone. Repaired users: 2 adopted, 0 moved, "
                + "0 duplicates deleted, 1 re-creates queued, 0 dropped, 0 group sends queued, 1 skipped, "
                + "0 failed (first: kc-1: the Keycloak resource is gone)");
        assertThat(DriftRepair.summary(new DriftRepair.Report(check, "too many", null, null, List.of())))
            .isEqualTo("repair refused: too many");
        var failed = new DriftCheck.Report(false, "403", false, null, null, List.of(), 0);
        assertThat(DriftRepair.summary(new DriftRepair.Report(failed, null, null, null, List.of())))
            .isEqualTo("repair failed: 403");
    }
}
