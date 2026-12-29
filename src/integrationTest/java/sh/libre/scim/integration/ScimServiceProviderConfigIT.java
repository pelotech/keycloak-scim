package sh.libre.scim.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.patchRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

import sh.libre.scim.config.ScimSettings;

/**
 * The server's /ServiceProviderConfig wins over the component settings: a
 * server that says it has no PATCH gets PUT, and a server that says it has no
 * filter gets no lookup.
 */
class ScimServiceProviderConfigIT extends IntegrationTestBase {

    private void stubServiceProviderConfig(String parts) {
        wireMock.stubFor(get(urlPathEqualTo("/ServiceProviderConfig")).willReturn(aResponse()
            .withStatus(200)
            .withHeader("Content-Type", "application/scim+json")
            .withBody("""
                {"schemas":["urn:ietf:params:scim:schemas:core:2.0:ServiceProviderConfig"],%s}""".formatted(parts))));
    }

    private int count(com.github.tomakehurst.wiremock.matching.RequestPatternBuilder pattern) {
        return wireMock.countRequestsMatching(pattern.build()).getCount();
    }

    @Test
    void aServerWithoutPatchGetsPutWhenTheSettingSaysPatch() {
        stubServiceProviderConfig("\"patch\":{\"supported\":false}");
        stubScimUserCreateOk();
        stubScimUserUpdateOk();
        var r = newRealmWithScimAndLdapAndConfig(cfg -> cfg.putSingle(ScimSettings.USERS_UPDATE_METHOD, "patch"));
        enableScimEventListener(r.realm());
        String userId = createAdminUser(r.realm(), "spc-put", "spc-put@test.local");
        awaitUserPostFor("spc-put");

        var resource = r.realm().users().get(userId);
        var rep = resource.toRepresentation();
        rep.setFirstName("Changed");
        resource.update(rep);

        await().atMost(30, SECONDS).until(() -> count(putRequestedFor(urlPathMatching("/Users/.*"))) > 0);
        awaitScimIdle();
        assertEquals(0, count(patchRequestedFor(urlPathMatching("/Users/.*"))), "the server says it has no PATCH");
    }

    @Test
    void aServerWithoutFilterGetsNoLookupAfterA409() {
        stubServiceProviderConfig("\"filter\":{\"supported\":false,\"maxResults\":0}");
        wireMock.stubFor(post(urlPathEqualTo("/Users")).willReturn(aResponse()
            .withStatus(409)
            .withHeader("Content-Type", "application/scim+json")
            .withBody("""
                {"schemas": ["urn:ietf:params:scim:api:messages:2.0:Error"],
                 "status": "409", "scimType": "uniqueness"}""")));
        var r = newRealmWithScimAndLdap();
        enableScimEventListener(r.realm());

        createAdminUser(r.realm(), "spc-nofilter", "spc-nofilter@test.local");

        await().atMost(30, SECONDS).until(() -> count(postRequestedFor()) > 0);
        awaitScimIdle();
        assertEquals(1, count(getRequestedFor(urlPathEqualTo("/ServiceProviderConfig"))), "the document is read");
        assertEquals(0, count(getRequestedFor(urlPathEqualTo("/Users"))), "no filter lookup");
    }

    private static com.github.tomakehurst.wiremock.matching.RequestPatternBuilder postRequestedFor() {
        return com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor(urlPathEqualTo("/Users"));
    }
}
