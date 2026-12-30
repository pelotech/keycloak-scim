package sh.libre.scim.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import de.captaingoldfish.scim.sdk.common.resources.Group;
import de.captaingoldfish.scim.sdk.common.resources.ResourceNode;
import de.captaingoldfish.scim.sdk.common.resources.User;
import de.captaingoldfish.scim.sdk.common.resources.multicomplex.Member;
import de.captaingoldfish.scim.sdk.common.response.ListResponse;
import org.keycloak.component.ComponentModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import sh.libre.scim.config.ScimSettings;
import sh.libre.scim.core.exceptions.InvalidResponseFromScimEndpointException;
import sh.libre.scim.jpa.ScimResource;
import sh.libre.scim.wire.ScimWire;
import sh.libre.scim.wire.WireIOException;
import sh.libre.scim.wire.WireResult;

/**
 * A read-only check that pages through the server's {@code /Users} and
 * {@code /Groups} and compares them with the mapping table. It sends no
 * write and changes no mapping.
 */
public final class DriftCheck {

    /** The most items that a report lists for each kind. The counts are always whole. */
    static final int MAX_LISTED = 100;

    /** One resource: its Keycloak id, or null, and its server id, or null. */
    public record Item(String keycloakId, String serverId) {}

    /**
     * The result for one resource type.
     *
     * @param onServer the resources that the server listed
     * @param mappings the mapping rows of the component for the type
     * @param unmapped server resources whose externalId is a Keycloak id, but which have no mapping
     * @param gone mappings whose server resource the server did not list
     * @param membersDiffer mapped groups whose server members differ from Keycloak's mapped
     *     members; null when not compared
     */
    public record Part(int onServer, int mappings, int unmapped, List<Item> unmappedListed, int gone,
                       List<Item> goneListed, Integer membersDiffer, List<Item> membersDifferListed) {

        /** The same part with at most {@link #MAX_LISTED} items in each list. */
        Part trimmed() {
            return new Part(onServer, mappings, unmapped, first(unmappedListed), gone, first(goneListed),
                membersDiffer, membersDifferListed == null ? null : first(membersDifferListed));
        }

        private static List<Item> first(List<Item> items) {
            return items.size() <= MAX_LISTED ? items : List.copyOf(items.subList(0, MAX_LISTED));
        }
    }

    /**
     * @param complete false when a list request failed; then the parts are left out
     * @param sorted true when the server sorts the list, so the pages cannot skip or repeat a resource
     * @param notes what the check could not compare
     */
    public record Report(boolean complete, String error, boolean sorted, Part users, Part groups,
                         List<String> notes, long millis) {

        /** The same report with at most {@link #MAX_LISTED} items in each list. */
        Report trimmed() {
            return new Report(complete, error, sorted, users == null ? null : users.trimmed(),
                groups == null ? null : groups.trimmed(), notes, millis);
        }
    }

    /** A listed server resource. {@code members} is null when the resource has no members attribute. */
    record Listed(String serverId, String externalId, Set<String> members) {}

    private DriftCheck() {
    }

    public static Report run(KeycloakSession session, RealmModel realm, ComponentModel model) {
        return check(session, realm, model, MAX_LISTED);
    }

    /**
     * Runs the check. The repair passes no limit, so that it sees every item.
     *
     * @param maxListed the most items that each list keeps
     */
    static Report check(KeycloakSession session, RealmModel realm, ComponentModel model, int maxListed) {
        long start = System.nanoTime();
        var settings = ScimSettings.of(model);
        var client = ScimClient.forBatchSync(model, session);
        boolean sorted = false;
        var notes = new ArrayList<String>();
        try {
            sorted = client.serverCapabilities().sorts();
            if (!sorted) {
                notes.add("The server does not sort its lists. A resource that is added or removed during the "
                    + "check can move a page, so some results can be wrong. Run the check again to confirm.");
            }
            Map<String, String> userKcByServer = mappings(client, realm, model, "User");
            Part users = null;
            if (settings.usersEnabled()) {
                var listed = listAll(client, "Users", User.class, sorted,
                    u -> new Listed(u.getId().orElse(null), u.getExternalId().orElse(null), null));
                users = compare(listed, userKcByServer, id -> session.users().getUserById(realm, id) != null, null,
                    maxListed);
            }
            Part groups = null;
            if (settings.groupsEnabled()) {
                var listed = listAll(client, "Groups", Group.class, sorted, DriftCheck::listedGroup);
                var groupMappings = mappings(client, realm, model, "Group");
                boolean hasMembers = listed.stream().anyMatch(l -> l.members() != null);
                if (!hasMembers && !listed.isEmpty()) {
                    int reads = readMembers(client, listed, groupMappings);
                    notes.add("The server's group list has no members attribute, so the check read each mapped "
                        + "group by id (" + reads + " requests).");
                    hasMembers = true;
                }
                Map<String, String> serverByKcUser = new HashMap<>();
                userKcByServer.forEach((server, kc) -> serverByKcUser.put(kc, server));
                Function<String, Set<String>> expected = hasMembers ? kcGroupId -> {
                    var group = session.groups().getGroupById(realm, kcGroupId);
                    if (group == null) {
                        return Set.of();
                    }
                    return session.users().getGroupMembersStream(realm, group)
                        .map(u -> serverByKcUser.get(u.getId()))
                        .filter(java.util.Objects::nonNull)
                        .collect(Collectors.toSet());
                } : null;
                groups = compare(listed, groupMappings,
                    id -> session.groups().getGroupById(realm, id) != null, expected, maxListed);
            }
            var report = new Report(true, null, sorted, users, groups, notes, millis(start));
            ScimMetrics.recordDrift(realm.getName(), model.getId(), report);
            ComponentStatus.recordDrift(session.getKeycloakSessionFactory(), model.getId(), summary(report));
            return report;
        } catch (InvalidResponseFromScimEndpointException | WireIOException e) {
            var report = new Report(false, e.getMessage(), sorted, null, null, notes, millis(start));
            ComponentStatus.recordDrift(session.getKeycloakSessionFactory(), model.getId(), summary(report));
            return report;
        }
    }

    /** One line for a log and the status endpoint: the counts, or the failure. */
    public static String summary(Report report) {
        if (!report.complete()) {
            return "failed: " + report.error();
        }
        var parts = new ArrayList<String>();
        if (report.users() != null) {
            parts.add("users: " + report.users().unmapped() + " unmapped, " + report.users().gone() + " gone");
        }
        if (report.groups() != null) {
            var g = report.groups();
            parts.add("groups: " + g.unmapped() + " unmapped, " + g.gone() + " gone"
                + (g.membersDiffer() == null ? "" : ", " + g.membersDiffer() + " with other members"));
        }
        return parts.isEmpty() ? "nothing to check" : String.join("; ", parts);
    }

    /**
     * Compares the listed server resources with the mapping rows.
     *
     * @param kcByServer the mapping rows: server id to Keycloak id
     * @param keycloakHas true when the id is a Keycloak user or group of the realm
     * @param expectedMembers for a Keycloak group id, the server ids of its mapped members; null to skip
     */
    // package-private for tests
    static Part compare(List<Listed> listed, Map<String, String> kcByServer, Predicate<String> keycloakHas,
                        Function<String, Set<String>> expectedMembers) {
        return compare(listed, kcByServer, keycloakHas, expectedMembers, MAX_LISTED);
    }

    static Part compare(List<Listed> listed, Map<String, String> kcByServer, Predicate<String> keycloakHas,
                        Function<String, Set<String>> expectedMembers, int maxListed) {
        var seen = new HashSet<String>();
        var unmapped = new ArrayList<Item>();
        int unmappedCount = 0;
        var differ = new ArrayList<Item>();
        int differCount = 0;
        for (var l : listed) {
            if (l.serverId() == null) {
                continue;
            }
            seen.add(l.serverId());
            String kcId = kcByServer.get(l.serverId());
            if (kcId == null) {
                if (l.externalId() != null && keycloakHas.test(l.externalId())) {
                    unmappedCount++;
                    addListed(unmapped, new Item(l.externalId(), l.serverId()), maxListed);
                }
                continue;
            }
            if (expectedMembers != null && l.members() != null && !l.members().equals(expectedMembers.apply(kcId))) {
                differCount++;
                addListed(differ, new Item(kcId, l.serverId()), maxListed);
            }
        }
        var gone = new ArrayList<Item>();
        int goneCount = 0;
        for (var e : kcByServer.entrySet()) {
            if (!seen.contains(e.getKey())) {
                goneCount++;
                addListed(gone, new Item(e.getValue(), e.getKey()), maxListed);
            }
        }
        return new Part(seen.size(), kcByServer.size(), unmappedCount, unmapped, goneCount, gone,
            expectedMembers == null ? null : differCount, expectedMembers == null ? null : differ);
    }

    /**
     * Reads each mapped group by id, for a server whose list leaves out
     * {@code members}, and puts the members into {@code listed}. A group read
     * by id with no {@code members} attribute has no members. A group that is
     * gone by now keeps no members value, so it is not compared.
     *
     * @return the number of requests sent
     */
    private static int readMembers(ScimClient client, List<Listed> listed, Map<String, String> groupMappings) {
        var retry = client.registry.retry("get");
        int reads = 0;
        for (int i = 0; i < listed.size(); i++) {
            var l = listed.get(i);
            if (l.serverId() == null || !groupMappings.containsKey(l.serverId())) {
                continue;
            }
            reads++;
            WireResult<Group> response = client.sendRetried("Group", "get", retry,
                () -> ScimWire.get("Groups", l.serverId()), Group.class);
            if (response.status() == 404) {
                continue;
            }
            if (!response.isOk() || response.resource() == null) {
                throw new InvalidResponseFromScimEndpointException(response.status(),
                    "get Groups/" + l.serverId() + ": " + response.detail());
            }
            var read = listedGroup(response.resource());
            listed.set(i, new Listed(l.serverId(), l.externalId(), read.members() == null ? Set.of() : read.members()));
        }
        return reads;
    }

    private static Listed listedGroup(Group g) {
        Set<String> members = null;
        if (g.has("members")) {
            members = new HashSet<>();
            for (Member m : g.getMembers()) {
                m.getValue().ifPresent(members::add);
            }
        }
        return new Listed(g.getId().orElse(null), g.getExternalId().orElse(null), members);
    }

    private static Map<String, String> mappings(ScimClient client, RealmModel realm, ComponentModel model,
                                                String type) {
        var rows = client.getEM().createNamedQuery("findByComponentAndType", ScimResource.class)
            .setParameter("realmId", realm.getId())
            .setParameter("componentId", model.getId())
            .setParameter("type", type)
            .getResultList();
        var map = new HashMap<String, String>(rows.size() * 2);
        for (var row : rows) {
            map.put(row.getExternalId(), row.getId());
        }
        return map;
    }

    private static <S extends ResourceNode> List<Listed> listAll(ScimClient client, String endpoint, Class<S> type,
                                                                 boolean sorted, Function<S, Listed> read) {
        var retry = client.registry.retry("list");
        int pageSize = ScimSettings.of(client.model).syncImportPageSize();
        var out = new ArrayList<Listed>();
        long startIndex = 1;
        while (true) {
            long start = startIndex;
            var request = ScimWire.list(endpoint, start, pageSize, sorted);
            WireResult<ListResponse<S>> response = client.auth.sendWithAuthRefresh(() -> retry.executeSupplier(
                () -> ScimWire.parseList(request, client.transport().send(request, client.timeouts), type)),
                WireResult::status);
            if (!response.isOk() || response.resource() == null) {
                throw new InvalidResponseFromScimEndpointException(response.status(),
                    "list " + endpoint + " from " + start + ": " + response.detail());
            }
            var page = response.resource();
            for (S resource : page.getListedResources()) {
                out.add(read.apply(resource));
            }
            var next = ScimWire.nextStartIndex(start, page);
            if (next.isEmpty()) {
                return out;
            }
            startIndex = next.getAsLong();
        }
    }

    private static void addListed(List<Item> list, Item item, int maxListed) {
        if (list.size() < maxListed) {
            list.add(item);
        }
    }

    private static long millis(long start) {
        return (System.nanoTime() - start) / 1_000_000L;
    }
}
