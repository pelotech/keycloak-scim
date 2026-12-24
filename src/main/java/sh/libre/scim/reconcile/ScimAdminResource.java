package sh.libre.scim.reconcile;

import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.keycloak.component.ComponentModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;

import java.time.Duration;
import java.util.Map;

import sh.libre.scim.storage.ScimStorageProviderFactory;

/**
 * The SCIM routes of Keycloak's admin API, under
 * {@code /admin/realms/{realm}/scim}. Keycloak checks the bearer token before
 * a request gets here. Each route then calls {@code requireManageUsers},
 * which applies the {@code manage-users} rule of the realm.
 */
public class ScimAdminResource {

    /** The response of a reconcile pass. Jackson writes it as JSON. */
    public record ReconcileResponse(
        int usersRemoved, String usersRemoval, int groupsRemoved, long staleThresholdSeconds) {}

    private final KeycloakSession session;
    private final RealmModel realm;
    private final Runnable requireManageUsers;

    ScimAdminResource(KeycloakSession session, RealmModel realm, Runnable requireManageUsers) {
        this.session = session;
        this.realm = realm;
        this.requireManageUsers = requireManageUsers;
    }

    /**
     * Runs one reconcile pass.
     *
     * <p>Route: {@code POST /admin/realms/{realm}/scim/components/{componentId}/reconcile}.
     * The optional query parameter {@code staleThresholdSeconds} replaces the
     * component's {@code ldap-reconciler-stale-threshold-seconds} for this pass.
     */
    @POST
    @Path("components/{componentId}/reconcile")
    public Response reconcile(
            @PathParam("componentId") String componentId,
            @QueryParam("staleThresholdSeconds") Long staleThresholdSeconds) {
        requireManageUsers.run();

        var component = realm.getComponent(componentId);
        if (component == null || !ScimStorageProviderFactory.ID.equals(component.getProviderId())) {
            return error(Response.Status.NOT_FOUND, "no SCIM provider component with id " + componentId);
        }
        long seconds = staleThresholdSeconds(staleThresholdSeconds, component);
        if (seconds < 1) {
            return error(Response.Status.BAD_REQUEST,
                "the stale threshold must be 1 second or more, got " + seconds);
        }

        var result = new ReconcilerRunner(session, component, Duration.ofSeconds(seconds)).run();
        return Response.ok(new ReconcileResponse(
                result.usersDeprovisioned(), result.userDeleteMode(), result.groupsDeleted(), seconds))
            .type(MediaType.APPLICATION_JSON)
            .build();
    }

    /** The query parameter if the caller sent one, else the component setting, as the timed pass reads it. */
    static long staleThresholdSeconds(Long queryParam, ComponentModel component) {
        return queryParam != null ? queryParam : ReconcilerScheduler.staleThresholdSeconds(component);
    }

    static Response error(Response.Status status, String message) {
        return Response.status(status)
            .entity(Map.of("error", message))
            .type(MediaType.APPLICATION_JSON)
            .build();
    }
}
