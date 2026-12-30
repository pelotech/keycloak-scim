package sh.libre.scim.reconcile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.keycloak.component.ComponentModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.services.resources.admin.fgap.AdminPermissionEvaluator;
import org.keycloak.services.resources.admin.fgap.UserPermissionEvaluator;

import sh.libre.scim.config.ScimSettings;

class ScimAdminResourceTest {

    private static ComponentModel component(String threshold) {
        var component = new ComponentModel();
        if (threshold != null) {
            component.put(ScimSettings.LDAP_RECONCILER_STALE_THRESHOLD_SECONDS, threshold);
        }
        return component;
    }

    @Test
    void theQueryParameterWins() {
        assertThat(ScimAdminResource.staleThresholdSeconds(60L, component("604800"))).isEqualTo(60L);
    }

    @Test
    void withoutTheParameterTheComponentSettingApplies() {
        assertThat(ScimAdminResource.staleThresholdSeconds(null, component("604800"))).isEqualTo(604800L);
    }

    @Test
    void withoutTheSettingItsDefaultApplies() {
        assertThat(ScimAdminResource.staleThresholdSeconds(null, component(null))).isEqualTo(172800L);
    }

    // The route needs a JAX-RS runtime, which unit tests do not have. So the
    // check throws a plain exception, and the test sees it before the route.
    @Test
    void theProviderChecksManageUsersBeforeTheRoute() {
        var users = mock(UserPermissionEvaluator.class);
        doThrow(new IllegalStateException("forbidden")).when(users).requireManage();
        var auth = mock(AdminPermissionEvaluator.class);
        when(auth.users()).thenReturn(users);
        var session = mock(KeycloakSession.class);
        var realm = mock(RealmModel.class);

        var provider = new ScimAdminResourceProviderFactory().create(session);
        var resource = (ScimAdminResource) provider.getResource(session, realm, auth, null);

        assertThatThrownBy(() -> resource.reconcile("c1", null, false, false)).hasMessage("forbidden");
    }

    @Test
    void theStatusRouteChecksViewUsers() {
        var users = mock(UserPermissionEvaluator.class);
        doThrow(new IllegalStateException("forbidden")).when(users).requireView();
        var auth = mock(AdminPermissionEvaluator.class);
        when(auth.users()).thenReturn(users);
        var session = mock(KeycloakSession.class);
        var realm = mock(RealmModel.class);

        var provider = new ScimAdminResourceProviderFactory().create(session);
        var resource = (ScimAdminResource) provider.getResource(session, realm, auth, null);

        assertThatThrownBy(() -> resource.status("c1")).hasMessage("forbidden");
    }

    @Test
    void theTestBodyReadsStringsListsAndNulls() {
        var overrides = ScimAdminResource.overrides(
            "{\"config\": {\"endpoint\": \"https://x.test\", \"users-enabled\": [\"true\"], \"auth-bearer-token\": null}}");

        assertThat(overrides).containsEntry("endpoint", "https://x.test").containsEntry("users-enabled", "true")
            .containsKey("auth-bearer-token");
        assertThat(overrides.get("auth-bearer-token")).isNull();
        assertThat(ScimAdminResource.overrides("")).isEmpty();
        assertThat(ScimAdminResource.overrides("{}")).isEmpty();
    }

    @Test
    void aBadTestBodyIsRefused() {
        assertThatThrownBy(() -> ScimAdminResource.overrides("not json")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ScimAdminResource.overrides("{\"config\": [1]}"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ScimAdminResource.overrides("{\"config\": {\"a\": [\"1\", \"2\"]}}"))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
