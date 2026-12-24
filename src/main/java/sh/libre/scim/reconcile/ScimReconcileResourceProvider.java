package sh.libre.scim.reconcile;

import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Response;
import org.keycloak.models.KeycloakSession;
import org.keycloak.services.resource.RealmResourceProvider;

/**
 * The removed routes under {@code /realms/{realm}/scim-reconcile}. Each
 * request gets {@code 410 Gone}, with a JSON body that names the new route
 * of the admin API. So a caller that breaks sees why. Release 3.0 removes
 * this class.
 */
public class ScimReconcileResourceProvider implements RealmResourceProvider {

    private final KeycloakSession session;

    public ScimReconcileResourceProvider(KeycloakSession session) {
        this.session = session;
    }

    @Override
    public Object getResource() {
        return this;
    }

    @GET
    @Path("{any:.*}")
    public Response get() {
        return gone();
    }

    @POST
    @Path("{any:.*}")
    public Response post() {
        return gone();
    }

    @PUT
    @Path("{any:.*}")
    public Response put() {
        return gone();
    }

    @DELETE
    @Path("{any:.*}")
    public Response delete() {
        return gone();
    }

    private Response gone() {
        String realm = session.getContext().getRealm().getName();
        return ScimAdminResource.error(Response.Status.GONE,
            "this route is removed; use POST /admin/realms/" + realm
                + "/scim/components/{componentId}/reconcile with an admin token");
    }

    @Override
    public void close() {
        // no-op
    }
}
