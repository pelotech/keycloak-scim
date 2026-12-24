package sh.libre.scim.integration;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The plugin's meters show on Keycloak's /metrics. */
class ScimMetricsIT extends IntegrationTestBase {

    @Test
    void aUserCreateCountsOneSuccessfulCreate() throws Exception {
        stubScimUserCreateOk();
        var r = newRealmWithScimAndLdap();
        enableScimEventListener(r.realm());
        String series = "keycloak_scim_requests_seconds_count{component=\"" + scimComponent(r.realm()).getId()
            + "\",operation=\"create\",outcome=\"success\",realm=\"" + r.name() + "\",resource=\"User\"}";

        createAdminUser(r.realm(), "metrics-user", "metrics-user@test.local");
        awaitUserPostFor("metrics-user");
        awaitScimIdle();

        assertEquals(1.0, scimMetrics().get(series), "expected one create in " + scimMetrics());
    }
}
