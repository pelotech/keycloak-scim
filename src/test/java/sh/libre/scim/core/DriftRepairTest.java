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
}
