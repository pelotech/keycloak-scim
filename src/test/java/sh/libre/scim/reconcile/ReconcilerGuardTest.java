package sh.libre.scim.reconcile;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Collections;
import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import sh.libre.scim.reconcile.ReconcilerRunner.Plan;

/** The mass-removal guard of a reconcile pass. */
class ReconcilerGuardTest {

    private static List<String> ids(int count) {
        return IntStream.range(0, count).mapToObj(i -> "id-" + i).toList();
    }

    private static Plan plan(int users, int usersChecked, int groups, int groupsChecked) {
        return new Plan(ids(users), usersChecked, ids(groups), groupsChecked, "delete");
    }

    @Test
    void aPassAtTheLimitRuns() {
        assertThat(ReconcilerRunner.guardRefusal(plan(20, 200, 0, 0), 10)).isEmpty();
    }

    @Test
    void aPassAboveTheLimitIsStopped() {
        var refusal = ReconcilerRunner.guardRefusal(plan(21, 200, 0, 0), 10);

        assertThat(refusal).isPresent();
        assertThat(refusal.get()).contains("21 of 200 users").contains("ldap-reconciler-max-removal-percent is 10")
            .contains("force=true");
    }

    @Test
    void anEmptyDirectoryIsStopped() {
        // An LDAP outage: every one of 1,000 users looks stale.
        assertThat(ReconcilerRunner.guardRefusal(plan(1000, 1000, 0, 0), 10)).isPresent();
    }

    @Test
    void tenRemovalsOrFewerAreNeverStopped() {
        assertThat(ReconcilerRunner.guardRefusal(plan(ReconcilerRunner.GUARD_FLOOR, ReconcilerRunner.GUARD_FLOOR,
            ReconcilerRunner.GUARD_FLOOR, ReconcilerRunner.GUARD_FLOOR), 10)).isEmpty();
        assertThat(ReconcilerRunner.guardRefusal(plan(11, 11, 0, 0), 10)).isPresent();
    }

    @Test
    void groupsAreCheckedOnTheirOwn() {
        var refusal = ReconcilerRunner.guardRefusal(plan(1, 1000, 50, 60), 10);

        assertThat(refusal).isPresent();
        assertThat(refusal.get()).contains("50 of 60 groups").doesNotContain("users");
    }

    @Test
    void oneHundredPercentTurnsTheGuardOff() {
        assertThat(ReconcilerRunner.guardRefusal(plan(1000, 1000, 500, 500), 100)).isEmpty();
    }

    @Test
    void anEmptyPlanRuns() {
        assertThat(ReconcilerRunner.guardRefusal(new Plan(Collections.emptyList(), 0, List.of(), 0, "delete"), 10))
            .isEmpty();
    }
}
