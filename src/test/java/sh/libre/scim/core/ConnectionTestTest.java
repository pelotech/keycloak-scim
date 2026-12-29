package sh.libre.scim.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import sh.libre.scim.wire.WireIOException;
import sh.libre.scim.wire.WireResult;

class ConnectionTestTest {

    private static final String URL = "https://scim.example.test/scim/v2";

    private static ObjectNode json(String text) throws Exception {
        return (ObjectNode) new ObjectMapper().readTree(text);
    }

    @Test
    void aServiceProviderConfigIsOkAndShowsItsFields() throws Exception {
        var doc = json("""
            {"schemas": ["urn:ietf:params:scim:schemas:core:2.0:ServiceProviderConfig"],
             "patch": {"supported": true}, "filter": {"supported": true, "maxResults": 50}}""");

        var test = ConnectionTest.classify(URL, new WireResult.Ok<>(200, doc));

        assertThat(test.ok()).isTrue();
        assertThat(test.problem()).isNull();
        assertThat(test.serviceProviderConfig()).containsEntry("patch.supported", true)
            .containsEntry("filter.maxResults", 50);
    }

    @Test
    void aRefusedCredentialIsAnAuthProblem() {
        var test = ConnectionTest.classify(URL, new WireResult.Rejected<>(401, null, "{\"detail\":\"bad token\"}"));

        assertThat(test.ok()).isFalse();
        assertThat(test.problem()).isEqualTo("auth");
        assertThat(test.status()).isEqualTo(401);
        assertThat(test.detail()).contains("bad token");
    }

    @Test
    void a404IsAUrlProblem() {
        assertThat(ConnectionTest.classify(URL, new WireResult.Rejected<>(404, null, "")).problem()).isEqualTo("url");
    }

    @Test
    void aServerErrorIsAServerProblem() {
        assertThat(ConnectionTest.classify(URL, new WireResult.Rejected<>(500, null, "")).problem())
            .isEqualTo("server");
    }

    @Test
    void htmlIsAContentProblemAndALongBodyIsCut() {
        var test = ConnectionTest.classify(URL,
            new WireResult.Invalid<>(200, "the body is not JSON", "<html>" + "x".repeat(1000)));

        assertThat(test.problem()).isEqualTo("content");
        assertThat(test.detail()).contains("<html>").hasSizeLessThan(600);
    }

    @Test
    void jsonWithoutTheSchemaIsAContentProblem() throws Exception {
        var test = ConnectionTest.classify(URL, new WireResult.Ok<>(200, json("{\"status\":\"up\"}")));

        assertThat(test.problem()).isEqualTo("content");
    }

    @Test
    void transportFaultsNameTheirStep() {
        assertThat(ConnectionTest.transportFailure(URL,
            new WireIOException(WireIOException.Reason.TLS, "PKIX path building failed", null)).problem())
            .isEqualTo("tls");
        assertThat(ConnectionTest.transportFailure(URL,
            new WireIOException(WireIOException.Reason.UNKNOWN_HOST, "nohost", null)).problem())
            .isEqualTo("url");
        assertThat(ConnectionTest.transportFailure(URL,
            new WireIOException(WireIOException.Reason.OTHER, "Connection refused", null)).problem())
            .isEqualTo("connect");
        assertThat(ConnectionTest.transportFailure(URL,
            new WireIOException(WireIOException.Reason.READ_TIMEOUT, "Read timed out", null)).problem())
            .isEqualTo("timeout");
    }

    private static org.keycloak.component.ComponentModel saved() {
        var model = new org.keycloak.component.ComponentModel();
        model.setId("c1");
        model.put("endpoint", "https://scim.example.test/scim/v2");
        model.put("auth-method", "bearer");
        model.put("auth-bearer-token", "saved-token");
        return model;
    }

    @Test
    void overridesUseAnOwnIdAndKeepAMaskedSecret() {
        var model = ConnectionTest.withOverrides(saved(), java.util.Map.of(
            "auth-bearer-token", "**********", "users-enabled", "true"));

        assertThat(model.getId()).isEqualTo("c1" + ConnectionTest.TEST_ID_SUFFIX);
        assertThat(model.get("auth-bearer-token")).isEqualTo("saved-token");
        assertThat(model.get("users-enabled")).isEqualTo("true");
    }

    @Test
    void aNullOverrideRemovesTheSetting() {
        var overrides = new java.util.HashMap<String, String>();
        overrides.put("auth-bearer-token", null);

        assertThat(ConnectionTest.withOverrides(saved(), overrides).get("auth-bearer-token")).isNull();
    }

    @Test
    void aNewEndpointNeedsTheSecretAgain() {
        var masked = java.util.Map.of("endpoint", "https://other.example.test", "auth-bearer-token", "**********");

        assertThatThrownBy(() -> ConnectionTest.withOverrides(saved(), masked))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("auth-bearer-token");
        assertThatThrownBy(() -> ConnectionTest.withOverrides(saved(),
                java.util.Map.of("endpoint", "https://other.example.test")))
            .isInstanceOf(IllegalArgumentException.class);

        var given = ConnectionTest.withOverrides(saved(),
            java.util.Map.of("endpoint", "https://other.example.test", "auth-bearer-token", "new-token"));
        assertThat(given.get("auth-bearer-token")).isEqualTo("new-token");
    }

    @Test
    void theSameEndpointKeepsTheSavedSecret() {
        var model = ConnectionTest.withOverrides(saved(), java.util.Map.of("endpoint", "https://scim.example.test/scim/v2"));

        assertThat(model.get("auth-bearer-token")).isEqualTo("saved-token");
    }

    @Test
    void noOverridesTestTheSavedModel() {
        var saved = saved();

        assertThat(ConnectionTest.withOverrides(saved, java.util.Map.of())).isSameAs(saved);
    }

    @Test
    void aRefusedUserReadIsAnAuthProblem() {
        var test = ConnectionTest.classifyUsers(URL, new WireResult.Rejected<>(403, null, "insufficient scope"));

        assertThat(test.problem()).isEqualTo("auth");
        assertThat(test.detail()).contains("/Users").contains("insufficient scope");
        assertThat(ConnectionTest.classifyUsers(URL, new WireResult.Ok<>(200, null))).isNull();
    }
}
