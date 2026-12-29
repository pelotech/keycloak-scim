package sh.libre.scim.reconcile;

import org.keycloak.Config;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.RealmModel;
import org.keycloak.services.resources.admin.AdminEventBuilder;
import org.keycloak.services.resources.admin.ext.AdminRealmResourceProvider;
import org.keycloak.services.resources.admin.ext.AdminRealmResourceProviderFactory;
import org.keycloak.services.resources.admin.fgap.AdminPermissionEvaluator;

/**
 * Adds the SCIM routes to Keycloak's admin API, at
 * {@code /admin/realms/{realm}/scim}. See {@link ScimAdminResource}.
 */
public class ScimAdminResourceProviderFactory implements AdminRealmResourceProviderFactory {

    public static final String ID = "scim";

    @Override
    public String getId() {
        return ID;
    }

    @Override
    public AdminRealmResourceProvider create(KeycloakSession session) {
        return new AdminRealmResourceProvider() {
            @Override
            public Object getResource(KeycloakSession session, RealmModel realm, AdminPermissionEvaluator auth,
                    AdminEventBuilder adminEvent) {
                // Each throws a 403 error when the caller cannot manage, or view, the realm's users.
                return new ScimAdminResource(session, realm, () -> auth.users().requireManage(),
                    () -> auth.users().requireView(), () -> auth.realm().requireManageRealm());
            }

            @Override
            public void close() {
                // no-op
            }
        };
    }

    @Override
    public void init(Config.Scope config) {
        // no-op
    }

    @Override
    public void postInit(KeycloakSessionFactory factory) {
        // no-op
    }

    @Override
    public void close() {
        // no-op
    }
}
