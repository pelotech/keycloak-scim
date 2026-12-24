package sh.libre.scim.reconcile;

import org.keycloak.Config;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.RealmModel;
import org.keycloak.services.resources.admin.ext.AdminRealmResourceProvider;
import org.keycloak.services.resources.admin.ext.AdminRealmResourceProviderFactory;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;

/**
 * Adds the SCIM routes to Keycloak's admin API, at
 * {@code /admin/realms/{realm}/scim}. See {@link ScimAdminResource}.
 *
 * <p>The provider is a {@link Proxy}. In Keycloak 26.0,
 * {@code AdminRealmResourceProvider.getResource} takes an
 * {@code AdminPermissionEvaluator} from the package
 * {@code ...admin.permissions}. Newer versions moved that type to
 * {@code ...admin.fgap}. A class compiled against one version does not
 * implement the method of the other. The proxy implements the interface of
 * the running Keycloak, and it calls the evaluator through reflection.
 */
public class ScimAdminResourceProviderFactory implements AdminRealmResourceProviderFactory {

    public static final String ID = "scim";

    @Override
    public String getId() {
        return ID;
    }

    @Override
    public AdminRealmResourceProvider create(KeycloakSession session) {
        return (AdminRealmResourceProvider) Proxy.newProxyInstance(
            AdminRealmResourceProvider.class.getClassLoader(),
            new Class<?>[] {AdminRealmResourceProvider.class},
            (proxy, method, args) -> switch (method.getName()) {
                // getResource(session, realm, auth, adminEvent)
                case "getResource" -> new ScimAdminResource((KeycloakSession) args[0], (RealmModel) args[1],
                    () -> requireManageUsers(method.getParameterTypes()[2], args[2]));
                case "close" -> null;
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                case "toString" -> "ScimAdminResourceProvider";
                default -> throw new UnsupportedOperationException(method.getName());
            });
    }

    /**
     * Calls {@code auth.users().requireManage()}. That call throws a 403
     * error when the caller cannot manage the realm's users.
     *
     * @param evaluatorType the {@code AdminPermissionEvaluator} type of the running Keycloak
     */
    static void requireManageUsers(Class<?> evaluatorType, Object auth) {
        try {
            var users = evaluatorType.getMethod("users");
            users.getReturnType().getMethod("requireManage").invoke(users.invoke(auth));
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException cause) {
                throw cause;
            }
            throw new IllegalStateException("the admin permission check failed", e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("cannot call the admin permission check", e);
        }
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
