package sh.libre.scim.reconcile;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import org.keycloak.component.ComponentModel;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import sh.libre.scim.config.ScimSettings;
import sh.libre.scim.core.ComponentStatus;
import sh.libre.scim.core.ConnectionTest;
import sh.libre.scim.core.DriftCheck;
import sh.libre.scim.core.DriftRepair;
import sh.libre.scim.core.SendNow;
import sh.libre.scim.jpa.ScimOutboxRow;
import sh.libre.scim.outbox.OutboxSender;
import sh.libre.scim.outbox.OutboxStore;
import sh.libre.scim.storage.ScimStorageProviderFactory;

/**
 * The SCIM routes of Keycloak's admin API, under
 * {@code /admin/realms/{realm}/scim}. Keycloak checks the bearer token before
 * a request gets here. The reconcile route then calls {@code requireManageUsers},
 * which applies the {@code manage-users} rule of the realm. The status route
 * reads only, and calls {@code requireViewUsers}. The test-connection route
 * sends the component's credentials, so it needs {@code manage-users}, as the
 * send routes do.
 */
public class ScimAdminResource {

    private static final Logger LOGGER = Logger.getLogger(ScimAdminResource.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    /** The response of a reconcile pass. Jackson writes it as JSON. */
    public record ReconcileResponse(
        int usersRemoved, String usersRemoval, int groupsRemoved, long staleThresholdSeconds) {}

    /**
     * The response of a dry run: what the pass would remove. Jackson writes
     * it as JSON.
     *
     * @param usersToRemove all the ids. Deprecated: it can be very long. Use the count and {@code users}.
     * @param users the first {@link ReconcilerRunner#MAX_NAMED} users, with their names
     * @param guard null when the mass-removal guard lets the pass run, else why it stops the pass
     */
    public record DryRunResponse(boolean dryRun, String usersRemoval, int usersToRemoveCount, List<Named> users,
        List<String> usersToRemove, int usersChecked,
        int groupsToRemoveCount, List<Named> groups, List<String> groupsToRemove, int groupsChecked,
        long staleThresholdSeconds, int maxRemovalPercent, String guard) {}

    /** A user or a group in a dry run. {@code name} is null when the Keycloak resource is gone. */
    public record Named(String id, String name) {}

    private static List<Named> named(Map<String, String> names) {
        return names.entrySet().stream().map(e -> new Named(e.getKey(), e.getValue())).toList();
    }

    private final KeycloakSession session;
    private final RealmModel realm;
    private final Runnable requireManageUsers;
    private final Runnable requireViewUsers;
    private final Runnable requireManageRealm;

    ScimAdminResource(KeycloakSession session, RealmModel realm, Runnable requireManageUsers,
                      Runnable requireViewUsers, Runnable requireManageRealm) {
        this.session = session;
        this.realm = realm;
        this.requireManageUsers = requireManageUsers;
        this.requireViewUsers = requireViewUsers;
        this.requireManageRealm = requireManageRealm;
    }

    /**
     * Runs one reconcile pass.
     *
     * <p>Route: {@code POST /admin/realms/{realm}/scim/components/{componentId}/reconcile}.
     * The optional query parameter {@code staleThresholdSeconds} replaces the
     * component's {@code ldap-reconciler-stale-threshold-seconds} for this pass.
     *
     * <p>{@code dryRun=true} returns what the pass would remove, and sends
     * nothing. Without it, a pass that the mass-removal guard stops returns
     * 409 and sends nothing; {@code force=true} skips the guard.
     */
    @POST
    @Path("components/{componentId}/reconcile")
    public Response reconcile(
            @PathParam("componentId") String componentId,
            @QueryParam("staleThresholdSeconds") Long staleThresholdSeconds,
            @QueryParam("dryRun") boolean dryRun,
            @QueryParam("force") boolean force) {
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

        var runner = new ReconcilerRunner(session, component, Duration.ofSeconds(seconds));
        var plan = runner.plan();
        int maxPercent = ScimSettings.of(component).ldapReconcilerMaxRemovalPercent();
        var refusal = ReconcilerRunner.guardRefusal(plan, maxPercent);
        if (dryRun) {
            return Response.ok(new DryRunResponse(true, plan.userRemoval(),
                    plan.users().size(), named(plan.userNames()), plan.users(), plan.usersChecked(),
                    plan.groups().size(), named(plan.groupNames()), plan.groups(), plan.groupsChecked(),
                    seconds, maxPercent, refusal.orElse(null)))
                .type(MediaType.APPLICATION_JSON)
                .build();
        }
        var sessionFactory = session.getKeycloakSessionFactory();
        if (refusal.isPresent() && !force) {
            LOGGER.errorf("Reconcile of component %s removed nothing: %s", componentId, refusal.get());
            ComponentStatus.recordReconcile(sessionFactory, componentId,
                "admin call removed nothing: " + refusal.get());
            return error(Response.Status.CONFLICT, "removed nothing: " + refusal.get());
        }
        if (refusal.isPresent()) {
            LOGGER.warnf("Reconcile of component %s runs with force=true: %s", componentId, refusal.get());
        }
        var result = runner.execute(plan);
        ComponentStatus.recordReconcile(sessionFactory, componentId,
            "admin call" + (refusal.isPresent() ? " with force=true " : " ") + result.describe());
        return Response.ok(new ReconcileResponse(
                result.usersDeprovisioned(), result.userDeleteMode(), result.groupsDeleted(), seconds))
            .type(MediaType.APPLICATION_JSON)
            .build();
    }

    /**
     * The status of a SCIM provider component: the sync lease, the last sync
     * and reconcile, and what this node knows. Sends no SCIM request.
     *
     * <p>Route: {@code GET /admin/realms/{realm}/scim/components/{componentId}/status}.
     */
    @GET
    @Path("components/{componentId}/status")
    public Response status(@PathParam("componentId") String componentId) {
        requireViewUsers.run();
        var component = realm.getComponent(componentId);
        if (component == null || !ScimStorageProviderFactory.ID.equals(component.getProviderId())) {
            return error(Response.Status.NOT_FOUND, "no SCIM provider component with id " + componentId);
        }
        return Response.ok(ComponentStatus.read(session, componentId)).type(MediaType.APPLICATION_JSON).build();
    }

    /** The most failed rows that one page of the failed route gives. */
    static final int MAX_FAILED_PAGE = 1000;

    /**
     * One failed outbox row.
     *
     * @param memberId the user of a membership row, or null
     * @param createdAt when the Keycloak change wrote the row, ISO 8601
     */
    public record FailedRow(long id, String type, String resourceId, String op, String memberId, int attempts,
                            String lastError, String createdAt) {}

    /**
     * The failed outbox rows of a component, oldest first: the rows that the
     * sender no longer sends after 10 failed tries. Sends no SCIM request.
     *
     * <p>Route: {@code GET /admin/realms/{realm}/scim/components/{componentId}/outbox/failed?first=0&max=100}.
     */
    @GET
    @Path("components/{componentId}/outbox/failed")
    public Response failedRows(@PathParam("componentId") String componentId, @QueryParam("first") Integer first,
                               @QueryParam("max") Integer max) {
        requireViewUsers.run();
        if (!isScimComponent(componentId)) {
            return error(Response.Status.NOT_FOUND, "no SCIM provider component with id " + componentId);
        }
        int from = first == null ? 0 : first;
        int size = max == null ? 100 : max;
        if (from < 0 || size < 1 || size > MAX_FAILED_PAGE) {
            return error(Response.Status.BAD_REQUEST,
                "first must be 0 or more, and max from 1 to " + MAX_FAILED_PAGE);
        }
        var rows = outbox().failed(componentId, from, size).stream()
            .map(r -> new FailedRow(r.getId(), r.getType(), r.getResourceId(), r.getOp(), r.getMemberId(),
                r.getAttempts(), r.getLastError(), java.time.Instant.ofEpochMilli(r.getCreatedAt()).toString()))
            .toList();
        return Response.ok(rows).type(MediaType.APPLICATION_JSON).build();
    }

    /** @param retried the failed rows set back to ready */
    public record RetryResponse(int retried) {}

    /**
     * Sets the failed outbox rows of a component back to ready, so the
     * sender sends them again with a new count of tries. With {@code type}
     * and {@code resourceId}, only the rows of that resource.
     *
     * <p>Route: {@code POST /admin/realms/{realm}/scim/components/{componentId}/outbox/retry?type=User&resourceId=...}.
     */
    @POST
    @Path("components/{componentId}/outbox/retry")
    public Response retryFailed(@PathParam("componentId") String componentId, @QueryParam("type") String type,
                                @QueryParam("resourceId") String resourceId) {
        requireManageUsers.run();
        if (!isScimComponent(componentId)) {
            return error(Response.Status.NOT_FOUND, "no SCIM provider component with id " + componentId);
        }
        if ((type == null) != (resourceId == null)) {
            return error(Response.Status.BAD_REQUEST, "give both type and resourceId, or neither");
        }
        if (type != null && !OUTBOX_TYPES.contains(type)) {
            return error(Response.Status.BAD_REQUEST, "type must be one of " + OUTBOX_TYPES);
        }
        int retried = type == null ? outbox().retry(componentId) : outbox().retry(componentId, type, resourceId);
        if (retried > 0) {
            // After the commit, so the sender of this node finds the rows.
            session.getTransactionManager().enlistAfterCompletion(new org.keycloak.models.AbstractKeycloakTransaction() {
                @Override protected void commitImpl() { OutboxSender.wakeUp(); }
                @Override protected void rollbackImpl() { }
            });
        }
        return Response.ok(new RetryResponse(retried)).type(MediaType.APPLICATION_JSON).build();
    }

    private static final List<String> OUTBOX_TYPES = List.of(
        ScimOutboxRow.USER, ScimOutboxRow.GROUP, ScimOutboxRow.MEMBERS, ScimOutboxRow.LDAP_GROUPS);

    private boolean isScimComponent(String componentId) {
        var component = realm.getComponent(componentId);
        return component != null && ScimStorageProviderFactory.ID.equals(component.getProviderId());
    }

    private OutboxStore outbox() {
        return new OutboxStore(session.getProvider(JpaConnectionProvider.class).getEntityManager());
    }

    /**
     * Sends one request with auth to the server's {@code /ServiceProviderConfig},
     * and says what failed. It changes nothing. A failed test is still a 200:
     * the body says what failed.
     *
     * <p>Route: {@code POST /admin/realms/{realm}/scim/components/{componentId}/test-connection}.
     */
    @POST
    @Path("components/{componentId}/test-connection")
    public Response testConnection(@PathParam("componentId") String componentId, String body) {
        requireManageUsers.run();
        var component = realm.getComponent(componentId);
        if (component == null || !ScimStorageProviderFactory.ID.equals(component.getProviderId())) {
            return error(Response.Status.NOT_FOUND, "no SCIM provider component with id " + componentId);
        }
        try {
            var overrides = overrides(body);
            if (!overrides.isEmpty()) {
                // Testing unsaved settings is part of editing the component.
                requireManageRealm.run();
            }
            return Response.ok(ConnectionTest.run(component, session, overrides))
                .type(MediaType.APPLICATION_JSON).build();
        } catch (IllegalArgumentException e) {
            return error(Response.Status.BAD_REQUEST, e.getMessage());
        }
    }

    /**
     * Reads the optional test body {@code {"config": {"key": "value", ...}}}. A
     * value can be a string, a one-item list (as the admin API writes a
     * component config), or null.
     */
    // package-private for tests
    static Map<String, String> overrides(String body) {
        if (body == null || body.isBlank()) {
            return Map.of();
        }
        JsonNode config;
        try {
            config = JSON.readTree(body).path("config");
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException("the body is not JSON: " + e.getMessage());
        }
        if (config.isMissingNode()) {
            return Map.of();
        }
        if (!config.isObject()) {
            throw new IllegalArgumentException("config must be an object of setting keys and values");
        }
        var out = new java.util.HashMap<String, String>();
        for (var field : config.properties()) {
            JsonNode v = field.getValue();
            if (v.isArray()) {
                if (v.size() > 1) {
                    throw new IllegalArgumentException(field.getKey() + " must have one value");
                }
                v = v.isEmpty() ? com.fasterxml.jackson.databind.node.NullNode.getInstance() : v.get(0);
            }
            if (!v.isNull() && !v.isValueNode()) {
                throw new IllegalArgumentException(field.getKey() + " must be a string");
            }
            out.put(field.getKey(), v.isNull() ? null : v.asText());
        }
        return out;
    }

    /**
     * Sends one user to the component at once: a create without a mapping,
     * else a replace. Returns the mapping after the send. A failed send
     * gives 502 with the same body.
     *
     * <p>Route: {@code POST /admin/realms/{realm}/scim/components/{componentId}/users/{userId}/send}.
     */
    @POST
    @Path("components/{componentId}/users/{userId}/send")
    public Response sendUser(@PathParam("componentId") String componentId, @PathParam("userId") String userId) {
        return send(componentId, "User", userId);
    }

    /**
     * Sends one group to the component at once, as {@link #sendUser} does for a user.
     *
     * <p>Route: {@code POST /admin/realms/{realm}/scim/components/{componentId}/groups/{groupId}/send}.
     */
    @POST
    @Path("components/{componentId}/groups/{groupId}/send")
    public Response sendGroup(@PathParam("componentId") String componentId, @PathParam("groupId") String groupId) {
        return send(componentId, "Group", groupId);
    }

    private Response send(String componentId, String type, String id) {
        requireManageUsers.run();
        var component = realm.getComponent(componentId);
        if (component == null || !ScimStorageProviderFactory.ID.equals(component.getProviderId())) {
            return error(Response.Status.NOT_FOUND, "no SCIM provider component with id " + componentId);
        }
        var result = SendNow.run(session, realm, component, type, id);
        return switch (result.outcome()) {
            case NOT_FOUND -> error(Response.Status.NOT_FOUND, "no " + type.toLowerCase() + " with id " + id);
            case NOT_ENABLED -> error(Response.Status.CONFLICT,
                "component " + componentId + " does not send " + type.toLowerCase() + "s");
            case DONE -> Response.status(result.send().sent() || "none".equals(result.send().action())
                    ? Response.Status.OK : Response.Status.BAD_GATEWAY)
                .entity(result.send())
                .type(MediaType.APPLICATION_JSON)
                .build();
        };
    }

    /**
     * One component's part of a send to every component.
     *
     * @param skipped why the route did not send to this component, or null
     * @param send the send result, or null when skipped
     */
    public record ComponentSend(String componentId, String componentName, String skipped, SendNow send) {}

    /** The answer of a send to every component. */
    public record SendAllResponse(String type, String id, List<ComponentSend> components) {}

    /**
     * Sends one user to each enabled SCIM component of the realm that sends
     * users. A failed send on any component gives 502; the body has each result.
     *
     * <p>Route: {@code POST /admin/realms/{realm}/scim/users/{userId}/send}.
     */
    @POST
    @Path("users/{userId}/send")
    public Response sendUserToAll(@PathParam("userId") String userId) {
        return sendToAll("User", userId);
    }

    /**
     * Sends one group to each enabled SCIM component of the realm that sends groups.
     *
     * <p>Route: {@code POST /admin/realms/{realm}/scim/groups/{groupId}/send}.
     */
    @POST
    @Path("groups/{groupId}/send")
    public Response sendGroupToAll(@PathParam("groupId") String groupId) {
        return sendToAll("Group", groupId);
    }

    private Response sendToAll(String type, String id) {
        requireManageUsers.run();
        boolean exists = "User".equals(type)
            ? session.users().getUserById(realm, id) != null
            : session.groups().getGroupById(realm, id) != null;
        if (!exists) {
            return error(Response.Status.NOT_FOUND, "no " + type.toLowerCase() + " with id " + id);
        }
        var components = realm.getComponentsStream()
            .filter(m -> ScimStorageProviderFactory.ID.equals(m.getProviderId()))
            .toList();
        if (components.isEmpty()) {
            return error(Response.Status.NOT_FOUND, "the realm has no SCIM provider component");
        }
        var results = new java.util.ArrayList<ComponentSend>();
        boolean failed = false;
        for (var component : components) {
            if (!ScimSettings.of(component).enabled()) {
                results.add(new ComponentSend(component.getId(), component.getName(), "the component is disabled", null));
                continue;
            }
            var result = SendNow.run(session, realm, component, type, id);
            switch (result.outcome()) {
                case NOT_ENABLED -> results.add(new ComponentSend(component.getId(), component.getName(),
                    "the component does not send " + type.toLowerCase() + "s", null));
                case NOT_FOUND -> results.add(new ComponentSend(component.getId(), component.getName(),
                    "no " + type.toLowerCase() + " with id " + id, null));
                case DONE -> {
                    var send = result.send();
                    failed |= !send.sent() && !"none".equals(send.action());
                    results.add(new ComponentSend(component.getId(), component.getName(), null, send));
                }
            }
        }
        return Response.status(failed ? Response.Status.BAD_GATEWAY : Response.Status.OK)
            .entity(new SendAllResponse(type, id, results))
            .type(MediaType.APPLICATION_JSON)
            .build();
    }

    /**
     * Pages through the server's users and groups, and compares them with the
     * mapping table. It sends no write and changes no mapping. A failed list
     * request gives 502 with the report.
     *
     * <p>Route: {@code POST /admin/realms/{realm}/scim/components/{componentId}/drift}.
     * With {@code repair=true}, it then repairs what it found; see {@link DriftRepair}.
     * A repair that the guard stops gives 409 and changes nothing; {@code force=true}
     * skips the guard. {@code duplicates=delete} lets the repair delete server duplicates.
     */
    @POST
    @Path("components/{componentId}/drift")
    public Response drift(@PathParam("componentId") String componentId, @QueryParam("repair") boolean repair,
                          @QueryParam("force") boolean force, @QueryParam("duplicates") String duplicates) {
        requireManageUsers.run();
        if (duplicates != null && !"delete".equals(duplicates)) {
            return error(Response.Status.BAD_REQUEST, "duplicates must be \"delete\" or left out");
        }
        var component = realm.getComponent(componentId);
        if (component == null || !ScimStorageProviderFactory.ID.equals(component.getProviderId())) {
            return error(Response.Status.NOT_FOUND, "no SCIM provider component with id " + componentId);
        }
        if (repair) {
            var fixed = DriftRepair.run(session, realm, component, force, "delete".equals(duplicates));
            Response.Status status = !fixed.check().complete() ? Response.Status.BAD_GATEWAY
                : fixed.refused() != null ? Response.Status.CONFLICT : Response.Status.OK;
            if (fixed.refused() != null) {
                LOGGER.errorf("Drift repair of component %s changed nothing: %s", componentId, fixed.refused());
            }
            return Response.status(status).entity(fixed).type(MediaType.APPLICATION_JSON).build();
        }
        var report = DriftCheck.run(session, realm, component);
        return Response.status(report.complete() ? Response.Status.OK : Response.Status.BAD_GATEWAY)
            .entity(report)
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
