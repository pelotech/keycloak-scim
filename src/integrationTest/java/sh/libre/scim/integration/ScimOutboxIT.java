package sh.libre.scim.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.patch;
import static com.github.tomakehurst.wiremock.client.WireMock.patchRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlMatching;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * The outbox: a change that goes through it is sent after the commit, and a
 * send that fails stays in the outbox and is tried again on a later pass.
 */
class ScimOutboxIT extends IntegrationTestBase {

    private TestRealm coalescingRealm() {
        var r = newRealmWithScimAndLdapAndConfig(cfg -> {
            cfg.putSingle("groups-enabled", "true");
            cfg.putSingle("groups-update-method", "patch");
            cfg.putSingle("groups-coalesce-seconds", "1");
        });
        enableScimEventListener(r.realm());
        return r;
    }

    private int groupPatches() {
        return wireMock.countRequestsMatching(patchRequestedFor(urlPathMatching("/Groups/.*")).build()).getCount();
    }

    @Test
    void aFailedSendStaysInTheOutboxAndIsSentOnALaterPass() {
        stubScimGroupCreateOk();
        var r = coalescingRealm();
        stubScimUserCreateOkFor("ob-user");
        String userId = createAdminUser(r.realm(), "ob-user", "ob-user@test.local");
        String groupId = createGroup(r.realm(), "ob-group");
        awaitGroupPostFor("ob-group");
        // The server fails each PATCH, more often than the three tries of one send.
        wireMock.stubFor(patch(urlMatching("/Groups/.*")).willReturn(aResponse().withStatus(503)));

        r.realm().users().get(userId).joinGroup(groupId);

        // One send makes three tries. More than three means that a later pass tried again.
        await().atMost(30, SECONDS).until(() -> groupPatches() > 3);

        stubScimGroupPatchOk();
        int before = groupPatches();
        await().atMost(30, SECONDS).until(() -> groupPatches() > before);
        awaitScimIdle();

        // The send worked, so its row is gone, and no later pass sends it again.
        int after = groupPatches();
        sleepQuietly(3);
        assertEquals(after, groupPatches(), "no PATCH after the one that worked");
    }

    /**
     * A newer change of a key is sent while an older row of the key waits for
     * its backoff. The older add must not put the member back after the newer
     * remove.
     */
    @Test
    void aSentChangeDropsAnOlderRowThatWaitsForItsBackoff() {
        stubScimGroupCreateOk();
        var r = coalescingRealm();
        stubScimUserCreateOkFor("ob-order");
        String userId = createAdminUser(r.realm(), "ob-order", "ob-order@test.local");
        String groupId = createGroup(r.realm(), "ob-order-group");
        awaitGroupPostFor("ob-order-group");
        wireMock.stubFor(patch(urlMatching("/Groups/.*")).willReturn(aResponse().withStatus(503)));

        r.realm().users().get(userId).joinGroup(groupId);
        // Three failed sends of three tries each: the add now waits 4 seconds,
        // longer than the 1-second coalesce wait of the remove.
        await().atMost(30, SECONDS).until(() -> groupPatches() >= 9);
        stubScimGroupPatchOk();
        int before = groupPatches();
        r.realm().users().get(userId).leaveGroup(groupId);

        // Past the 4-second backoff and the 5-second idle poll of the sender.
        sleepQuietly(10);
        awaitScimIdle();
        var after = wireMock.findAll(patchRequestedFor(urlPathMatching("/Groups/.*")));
        if (after.size() > before) {
            String last = after.getLast().getBodyAsString();
            assertTrue(!last.contains("\"op\":\"add\""), "the last PATCH does not add the member back: " + last);
        }
    }
}
