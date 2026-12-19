package sh.libre.scim.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.keycloak.representations.idm.SynchronizationResultRepresentation;

/**
 * The changed-users sync sends new users and the mapped users whose SCIM body
 * changed. The full sync still sends every user.
 *
 * <p>Nothing enables the SCIM event listener, so an admin change here fires no
 * SCIM call. That is the case the changed sync exists for: a change that no
 * event sends.
 */
class ScimChangedSyncIT extends IntegrationTestBase {

    private SynchronizationResultRepresentation sync(TestRealm r, String action) {
        return r.realm().userStorage().syncUsers(scimComponent(r.realm()).getId(), action);
    }

    private SynchronizationResultRepresentation changedSync(TestRealm r) {
        return sync(r, "triggerChangedUsersSync");
    }

    private int postsFor(String userName) {
        return wireMock.countRequestsMatching(postRequestedFor(urlPathEqualTo("/Users"))
            .withRequestBody(matchingJsonPath("$.userName", equalTo(userName))).build()).getCount();
    }

    private int putsFor(String userName) {
        return wireMock.countRequestsMatching(putRequestedFor(urlPathMatching("/Users/.*"))
            .withRequestBody(matchingJsonPath("$.userName", equalTo(userName))).build()).getCount();
    }

    private void update(TestRealm r, String userId, java.util.function.Consumer<
            org.keycloak.representations.idm.UserRepresentation> change) {
        var resource = r.realm().users().get(userId);
        var rep = resource.toRepresentation();
        change.accept(rep);
        resource.update(rep);
    }

    @Test
    void aChangedSyncSendsOnlyNewAndChangedUsers() {
        stubScimUserCreateOk();
        stubScimUserUpdateOk();
        var r = newRealmWithScimAndLdapAndConfig(cfg -> cfg.putSingle("sync-refresh", "true"));
        String aId = createAdminUser(r.realm(), "cs-a", "cs-a@test.local");
        createAdminUser(r.realm(), "cs-b", "cs-b@test.local");

        changedSync(r);
        assertEquals(1, postsFor("cs-a"), "the changed sync creates a new user");
        assertEquals(1, postsFor("cs-b"), "the changed sync creates a new user");

        changedSync(r);
        assertEquals(0, putsFor("cs-a") + putsFor("cs-b"),
            "the create stored the hash, so an unchanged user is not sent again");

        update(r, aId, u -> u.setFirstName("Changed"));
        changedSync(r);
        assertEquals(1, putsFor("cs-a"), "a changed user is sent once");
        assertEquals(0, putsFor("cs-b"), "an unchanged user is not sent");

        sync(r, "triggerFullSync");
        assertEquals(2, putsFor("cs-a"), "the full sync sends every user");
        assertEquals(1, putsFor("cs-b"), "the full sync sends every user");
    }

    @Test
    void aUserDisabledWithoutAnEventIsSentOnceAsInactive() {
        stubScimUserCreateOk();
        stubScimUserUpdateOk();
        var r = newRealmWithScimAndLdapAndConfig(cfg -> cfg.putSingle("sync-refresh", "true"));
        String dId = createAdminUser(r.realm(), "cs-d", "cs-d@test.local");
        String eId = createAdminUser(r.realm(), "cs-e", "cs-e@test.local");
        update(r, eId, u -> u.setEnabled(false));

        changedSync(r);
        assertEquals(1, postsFor("cs-d"));
        assertEquals(0, postsFor("cs-e"), "a disabled user with no mapping is never created");

        update(r, dId, u -> u.setEnabled(false));
        changedSync(r);
        assertEquals(1, wireMock.countRequestsMatching(putRequestedFor(urlPathMatching("/Users/.*"))
            .withRequestBody(matchingJsonPath("$.userName", equalTo("cs-d")))
            .withRequestBody(matchingJsonPath("$.active", equalTo("false"))).build()).getCount(),
            "the disabled mapped user is sent with active=false");

        changedSync(r);
        assertEquals(1, putsFor("cs-d"), "the next changed sync does not send it again");
    }
}
