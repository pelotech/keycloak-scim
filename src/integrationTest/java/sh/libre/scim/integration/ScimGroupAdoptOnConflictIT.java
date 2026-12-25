package sh.libre.scim.integration;

import org.junit.jupiter.api.Test;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.patchRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * groups-adopt-on-conflict (default external-id): the server answers 409 to a
 * group create and lists one group with the Keycloak group id as externalId.
 * The plugin adopts that server group: it saves the mapping and sends the
 * group with its member list to the server id. A later membership change goes
 * to the same id, with no second create.
 */
class ScimGroupAdoptOnConflictIT extends IntegrationTestBase {

    private static final String SERVER_ID = "srv-group-adopt";

    private int groupPostCount() {
        return wireMock.countRequestsMatching(postRequestedFor(urlPathEqualTo("/Groups")).build()).getCount();
    }

    private int patchCount(String bodyPart) {
        return wireMock.countRequestsMatching(patchRequestedFor(urlPathEqualTo("/Groups/" + SERVER_ID))
            .withRequestBody(containing(bodyPart)).build()).getCount();
    }

    @Test
    void aGroupCreateThatGets409AdoptsTheServerGroup() {
        stubScimUserCreateOk();
        stubScimUserUpdateOk();
        stubScimGroupPatchOk();
        wireMock.stubFor(post(urlPathEqualTo("/Groups")).willReturn(aResponse()
            .withStatus(409)
            .withHeader("Content-Type", "application/scim+json")
            .withBody("""
                {"schemas": ["urn:ietf:params:scim:api:messages:2.0:Error"],
                 "status": "409", "scimType": "uniqueness"}""")));
        // The server group carries the externalId the filter asks for.
        wireMock.stubFor(get(urlPathEqualTo("/Groups"))
            .withQueryParam("filter", matching("externalId eq \".+\""))
            .willReturn(aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/scim+json")
                .withTransformers("response-template")
                .withBody("""
                    {"schemas": ["urn:ietf:params:scim:api:messages:2.0:ListResponse"],
                     "totalResults": 1,
                     "Resources": [{
                       "schemas": ["urn:ietf:params:scim:schemas:core:2.0:Group"],
                       "id": "%s",
                       "displayName": "adopted",
                       "externalId": "{{regexExtract request.query.filter 'eq "(.+)"' 'm'}}{{m.0}}"
                     }]}""".formatted(SERVER_ID))));

        var r = newRealmWithScimAndLdapAndConfig(cfg -> cfg.putSingle("groups-enabled", "true"));
        enableScimEventListener(r.realm());
        String userId = createAdminUser(r.realm(), "member1", "member1@test.local");
        awaitUserPostFor("member1");

        String groupId = createGroup(r.realm(), "adopted");

        // The new group has no members, so the adopt sends a remove of all members.
        await().atMost(20, SECONDS).untilAsserted(() ->
            assertEquals(1, patchCount("\"members\""), "the adopt sends the group to the server id"));
        wireMock.verify(getRequestedFor(urlPathEqualTo("/Groups"))
            .withQueryParam("filter", equalTo("externalId eq \"" + groupId + "\"")));

        // The mapping is saved: a membership change goes to the same id, with no new create.
        r.realm().users().get(userId).joinGroup(groupId);
        await().atMost(20, SECONDS).untilAsserted(() -> assertEquals(1, patchCount("\"add\"")));
        assertEquals(1, groupPostCount(), "no second create");
    }
}
