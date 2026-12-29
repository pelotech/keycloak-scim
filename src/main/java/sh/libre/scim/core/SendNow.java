package sh.libre.scim.core;

import org.keycloak.component.ComponentModel;
import org.keycloak.models.GroupModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import sh.libre.scim.config.ScimSettings;
import sh.libre.scim.core.exceptions.ScimPropagationException;

/**
 * Sends one user or group to one SCIM component at once, for the admin
 * send route. It sends a create when the resource has no mapping, else a
 * replace, whatever the body hash says.
 *
 * @param sent true when the request reached the server and succeeded
 * @param action {@code create}, {@code replace}, or {@code none} when nothing was sent
 * @param detail why nothing was sent, or what failed; null on success
 * @param remoteId the server's id of the resource after the send, or null without a mapping
 * @param bodyHash the stored body hash after the send, or null
 * @param deactivated true when the mapping is flagged as deactivated on the server
 */
public record SendNow(String type, String id, boolean sent, String action, String detail,
                      String remoteId, String bodyHash, boolean deactivated) {

    /** What the route answers: not found, not enabled on the component, or a send result. */
    public enum Outcome { NOT_FOUND, NOT_ENABLED, DONE }

    public record Result(Outcome outcome, SendNow send) {}

    /** @param type {@code User} or {@code Group} */
    public static Result run(KeycloakSession session, RealmModel realm, ComponentModel model, String type,
                             String id) {
        var settings = ScimSettings.of(model);
        boolean user = "User".equals(type);
        if (user ? !settings.usersEnabled() : !settings.groupsEnabled()) {
            return new Result(Outcome.NOT_ENABLED, null);
        }
        var client = ScimClient.forInteractive(model, session);
        if (user) {
            UserModel u = session.users().getUserById(realm, id);
            if (u == null) {
                return new Result(Outcome.NOT_FOUND, null);
            }
            return new Result(Outcome.DONE, send(client, client.getAdapter(UserAdapter::new), u, type, id));
        }
        GroupModel g = session.groups().getGroupById(realm, id);
        if (g == null) {
            return new Result(Outcome.NOT_FOUND, null);
        }
        return new Result(Outcome.DONE, send(client, client.getAdapter(GroupAdapter::new), g, type, id));
    }

    private static <M extends org.keycloak.models.RoleMapperModel> SendNow send(
            ScimClient client, Adapter<M, ?> adapter, M kcModel, String type, String id) {
        adapter.apply(kcModel);
        if (Boolean.TRUE.equals(adapter.skip)) {
            return new SendNow(type, id, false, "none",
                "the component's filters exclude this " + type.toLowerCase(), null, null, false);
        }
        var before = adapter.getMapping();
        String action = before == null ? "create" : "replace";
        boolean sent;
        String detail = null;
        try {
            if (before == null) {
                sent = client.createApplied(adapter);
            } else {
                sent = client.replaceBody(adapter, () -> { }, before, false);
                if (sent) {
                    // As an admin change does: the next role refresh sends the user again.
                    client.clearBodyHash(adapter);
                }
            }
            if (!sent) {
                detail = "nothing reached the server; see the Keycloak log";
            }
        } catch (ScimPropagationException e) {
            sent = false;
            detail = e.getMessage();
        }
        var after = adapter.getMapping();
        return new SendNow(type, id, sent, action, detail,
            after == null ? null : after.getExternalId(),
            after == null ? null : after.getBodyHash(),
            after != null && after.getDeactivatedAt() != null);
    }
}
