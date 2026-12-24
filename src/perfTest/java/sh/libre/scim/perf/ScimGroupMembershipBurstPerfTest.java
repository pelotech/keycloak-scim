package sh.libre.scim.perf;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.util.ArrayList;
import java.util.LinkedHashMap;

import com.github.tomakehurst.wiremock.matching.RequestPatternBuilder;

import static com.github.tomakehurst.wiremock.client.WireMock.patchRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;

/**
 * Counts the SCIM writes that a burst of group membership changes produces,
 * with and without {@code groups-coalesce-seconds}.
 *
 * <p>Adding N members to one group fires N {@code GROUP_MEMBERSHIP} events.
 * Without coalescing, each one produces a group write: a one-member PATCH
 * with {@code groups-update-method=patch}, or a PUT of the whole member list
 * with {@code put}. With coalescing, the group lane collects the changes and
 * sends far fewer writes. A user PUT follows a change only when the group
 * gives a role that SCIM sends, so this burst has none.
 *
 * <p>Run: {@code ./gradlew performanceTest --tests
 * 'sh.libre.scim.perf.ScimGroupMembershipBurstPerfTest'}. Override the burst
 * size with {@code -Dperf.membershipCount=N} (default 100).
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ScimGroupMembershipBurstPerfTest extends PerfTestBase {

    private static final int N = Integer.getInteger("perf.membershipCount", 100);
    private static final PerfReport report = new PerfReport("ScimGroupMembershipBurstPerfTest");

    @AfterEach
    void writeReport() {
        try { report.write(); } catch (Exception e) { e.printStackTrace(); }
    }

    @Test
    @Order(1)
    void bulkMembershipAdd_deltaPatch() {
        runBurst(true, "delta-patch", 0);
    }

    @Test
    @Order(2)
    void bulkMembershipAdd_fullPut() {
        runBurst(false, "full-put", 0);
    }

    @Test
    @Order(3)
    void bulkMembershipAdd_deltaPatchCoalesced() {
        runBurst(true, "delta-patch-coalesce-1s", 1);
    }

    @Test
    @Order(4)
    void bulkMembershipAdd_fullPutCoalesced() {
        runBurst(false, "full-put-coalesce-1s", 1);
    }

    private void runBurst(boolean groupPatchOp, String label, int coalesceSeconds) {
        stubScimUserCreateOk();
        stubScimUserUpdateOk();
        stubScimGroupCreateOk();
        stubScimGroupUpdateOk();
        stubScimGroupPatchOk();

        var r = newRealmWithScimAndLdapAndConfig(cfg -> {
            cfg.putSingle("groups-enabled", "true");
            cfg.putSingle("groups-update-method", groupPatchOp ? "patch" : "put");
            cfg.putSingle("groups-coalesce-seconds", String.valueOf(coalesceSeconds));
        });
        enableScimEventListener(r.realm());

        // Setup (not measured): one group + N users, all propagated first so
        // their SCIM mappings exist before the membership burst.
        String groupId = createGroup(r.realm(), "burst-group");
        var userIds = new ArrayList<String>();
        for (int i = 0; i < N; i++) {
            userIds.add(createAdminUser(r.realm(), "burst-u" + i, "burst-u" + i + "@test.local"));
        }
        awaitUserPostFor("burst-u" + (N - 1));

        long groupPatchBefore = count(patchRequestedFor(urlPathMatching("/Groups/.*")));
        long groupPutBefore = count(putRequestedFor(urlPathMatching("/Groups/.*")));
        long userPutBefore = count(putRequestedFor(urlPathMatching("/Users/.*")));

        var notes = new LinkedHashMap<String, String>();
        notes.put("membershipCount", String.valueOf(N));
        notes.put("groups-update-method", groupPatchOp ? "patch" : "put");
        notes.put("groups-coalesce-seconds", String.valueOf(coalesceSeconds));

        report.timedWithNotes("bulkMembershipAdd", label, N, notes, () -> {
            for (String uid : userIds) {
                r.realm().users().get(uid).joinGroup(groupId);
            }
            // With coalescing the group writes go out after the commit, from the
            // group lane. Idle means that every write is done.
            awaitScimIdle();

            long groupPatch = count(patchRequestedFor(urlPathMatching("/Groups/.*"))) - groupPatchBefore;
            long groupPut = count(putRequestedFor(urlPathMatching("/Groups/.*"))) - groupPutBefore;
            long userPut = count(putRequestedFor(urlPathMatching("/Users/.*"))) - userPutBefore;
            long groupWrites = groupPatch + groupPut;
            long ceiling = (groupWrites > 0 ? 1 : 0) + userPut;

            notes.put("groupPatch", String.valueOf(groupPatch));
            notes.put("groupPut", String.valueOf(groupPut));
            notes.put("userPut", String.valueOf(userPut));
            notes.put("totalWrites", String.valueOf(groupWrites + userPut));
            notes.put("coalesceCeiling", ceiling + " (group writes -> 1; user PUTs unchanged)");

            System.out.printf("[perf] membership burst (%s, N=%d): groupPatch=%d groupPut=%d "
                + "userPut=%d total=%d -> coalescing floor %d (group writes %d->1; %d user PUTs "
                + "not coalesceable)%n",
                label, N, groupPatch, groupPut, userPut, groupWrites + userPut, ceiling,
                groupWrites, userPut);
            return null;
        });
    }

    private long count(RequestPatternBuilder pattern) {
        return wireMock.countRequestsMatching(pattern.build()).getCount();
    }
}
