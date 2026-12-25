package sh.libre.scim.integration;

import org.junit.jupiter.api.Test;
import org.keycloak.representations.idm.UserRepresentation;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * users-adopt-on-conflict (default external-id): the server answers 409 to a
 * user create and lists one user with the Keycloak user id as externalId. The
 * plugin adopts that server user: it saves the mapping and sends the replace to
 * the server id.
 */
class ScimAdoptOnConflictIT extends IntegrationTestBase {

    private static final String SERVER_ID = "srv-adopt";

    private int userPostCount() {
        return wireMock.countRequestsMatching(postRequestedFor(urlPathEqualTo("/Users")).build()).getCount();
    }

    @Test
    void aCreateThatGets409AdoptsTheServerUser() {
        wireMock.stubFor(post(urlPathEqualTo("/Users")).willReturn(aResponse()
            .withStatus(409)
            .withHeader("Content-Type", "application/scim+json")
            .withBody("""
                {"schemas": ["urn:ietf:params:scim:api:messages:2.0:Error"],
                 "status": "409", "scimType": "uniqueness"}""")));
        // The server user carries the externalId the filter asks for.
        wireMock.stubFor(get(urlPathEqualTo("/Users"))
            .withQueryParam("filter", matching("externalId eq \".+\""))
            .willReturn(aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/scim+json")
                .withTransformers("response-template")
                .withBody("""
                    {"schemas": ["urn:ietf:params:scim:api:messages:2.0:ListResponse"],
                     "totalResults": 1,
                     "Resources": [{
                       "schemas": ["urn:ietf:params:scim:schemas:core:2.0:User"],
                       "id": "%s",
                       "userName": "adopt1",
                       "externalId": "{{regexExtract request.query.filter 'eq "(.+)"' 'm'}}{{m.0}}"
                     }]}""".formatted(SERVER_ID))));
        stubScimUserUpdateOk();

        var r = newRealmWithScimAndLdap();
        enableScimEventListener(r.realm());
        String userId = createAdminUser(r.realm(), "adopt1", "adopt1@test.local");

        await().atMost(20, SECONDS).untilAsserted(() ->
            assertEquals(1, userPutCountFor(SERVER_ID), "the adopt sends a replace to the server id"));
        wireMock.verify(getRequestedFor(urlPathEqualTo("/Users"))
            .withQueryParam("filter", equalTo("externalId eq \"" + userId + "\"")));

        // The mapping is saved: a later update goes to the same id, with no new create.
        var rep = new UserRepresentation();
        rep.setFirstName("Later");
        r.realm().users().get(userId).update(rep);
        await().atMost(20, SECONDS).untilAsserted(() -> assertEquals(2, userPutCountFor(SERVER_ID)));
        assertEquals(1, userPostCount(), "no second create");
    }
}
