package sh.libre.scim.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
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

    /** The most Keycloak ids in one mapping query for the members of a group. */
    static final int MEMBER_CHUNK = 500;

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
            Part users = null;
            Part groups = null;
            boolean streamed = false;
            // A server that does not sort gets its ids sorted on disk, so memory stays bounded.
            try (var userSpill = new DriftSpill(DriftSpill.RUN_IDS); var groupSpill = new DriftSpill(DriftSpill.RUN_IDS)) {
                if (settings.usersEnabled()) {
                    users = streamUsers(session, realm, model, client, sorted ? null : userSpill, maxListed);
                }
                if (settings.groupsEnabled()) {
                    groups = streamGroups(session, realm, model, client, notes, sorted ? null : groupSpill, maxListed);
                }
                streamed = true;
            } catch (OrderMismatch e) {
                notes.add("The server and the database do not sort the ids in the same order (" + e.getMessage()
                    + "), so the check read all ids into memory.");
                users = null;
                groups = null;
            }
            if (!streamed) {
                Map<String, String> userKcByServer = mappings(client, realm, model, "User");
                if (settings.usersEnabled()) {
                    users = compareInMemory(session, realm, client, sorted, userKcByServer, maxListed);
                }
                if (settings.groupsEnabled()) {
                    groups = compareGroupsInMemory(session, realm, model, client, sorted, notes, userKcByServer,
                        maxListed);
                }
            }
            var report = new Report(true, null, sorted, users, groups, notes, millis(start));
            ScimMetrics.recordDrift(realm.getName(), model.getId(), report);
            ComponentStatus.recordDrift(session.getKeycloakSessionFactory(), model.getId(), summary(report));
            return report;
        } catch (InvalidResponseFromScimEndpointException | WireIOException | java.io.UncheckedIOException e) {
            var report = new Report(false, e.getMessage(), sorted, null, null, notes, millis(start));
            ComponentStatus.recordDrift(session.getKeycloakSessionFactory(), model.getId(), summary(report));
            return report;
        }
    }

    /** The old compare of the users: all server ids and all mappings in memory. */
    private static Part compareInMemory(KeycloakSession session, RealmModel realm, ScimClient client, boolean sorted,
                                        Map<String, String> userKcByServer, int maxListed) {
        var listed = listAll(client, "Users", User.class, sorted,
            u -> new Listed(u.getId().orElse(null), u.getExternalId().orElse(null), null));
        return compare(listed, userKcByServer, id -> session.users().getUserById(realm, id) != null, null,
            maxListed);
    }

    /** The old compare of the groups: all server groups, their members, and all mappings in memory. */
    private static Part compareGroupsInMemory(KeycloakSession session, RealmModel realm, ComponentModel model,
                                              ScimClient client, boolean sorted, List<String> notes,
                                              Map<String, String> userKcByServer, int maxListed) {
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
        return compare(listed, groupMappings,
            id -> session.groups().getGroupById(realm, id) != null, expected, maxListed);
    }

    /**
     * Thrown when the server ids or the mapping rows do not come in ascending
     * {@link String#compareTo} order. Then a merge would give wrong results.
     */
    static final class OrderMismatch extends RuntimeException {
        OrderMismatch(String message) {
            super(message, null, false, false);
        }
    }

    /**
     * Compares the users page by page. Memory holds about one page of each
     * side, or one run of {@code spill}.
     *
     * @param spill sorts the server ids of a server that does not sort; null for a server that sorts
     */
    private static Part streamUsers(KeycloakSession session, RealmModel realm, ComponentModel model,
                                    ScimClient client, DriftSpill spill, int maxListed) {
        var server = serverIds(client, "Users", User.class, spill,
            u -> new Listed(u.getId().orElse(null), u.getExternalId().orElse(null), null));
        return merge(server, mappingRows(client.getEM(), realm.getId(), model.getId(), "User", pageSize(client)),
            id -> session.users().getUserById(realm, id) != null, null, maxListed);
    }

    /**
     * Compares the groups page by page. Memory holds about one page of each
     * side, or one run of {@code spill}, and the members of one group. A
     * mapped group that the list gives with no members attribute is read by id.
     */
    private static Part streamGroups(KeycloakSession session, RealmModel realm, ComponentModel model,
                                     ScimClient client, List<String> notes, DriftSpill spill, int maxListed) {
        var em = client.getEM();
        var retry = client.registry.retry("get");
        int[] reads = {0};
        MembersDiffer differ = (listed, kcGroupId) -> {
            Set<String> onServer = listed.members();
            if (onServer == null) {
                reads[0]++;
                WireResult<Group> response = client.sendRetried("Group", "get", retry,
                    () -> ScimWire.get("Groups", listed.serverId()), Group.class);
                if (response.status() == 404) {
                    return false;
                }
                if (!response.isOk() || response.resource() == null) {
                    throw new InvalidResponseFromScimEndpointException(response.status(),
                        "get Groups/" + listed.serverId() + ": " + response.detail());
                }
                var read = listedGroup(response.resource()).members();
                onServer = read == null ? Set.of() : read;
            }
            return !onServer.equals(mappedMembers(session, realm, model, em, kcGroupId));
        };
        var server = serverIds(client, "Groups", Group.class, spill, DriftCheck::listedGroup);
        var part = merge(server, mappingRows(em, realm.getId(), model.getId(), "Group", pageSize(client)),
            id -> session.groups().getGroupById(realm, id) != null, differ, maxListed);
        if (reads[0] > 0) {
            notes.add(reads[0] + " mapped groups had no members attribute in the server's list, so the check "
                + "read them by id.");
        }
        return part;
    }

    /** The server ids of the mapped members of a Keycloak group. */
    private static Set<String> mappedMembers(KeycloakSession session, RealmModel realm, ComponentModel model,
                                             jakarta.persistence.EntityManager em, String kcGroupId) {
        var group = session.groups().getGroupById(realm, kcGroupId);
        if (group == null) {
            return Set.of();
        }
        var out = new HashSet<String>();
        var chunk = new ArrayList<String>(MEMBER_CHUNK);
        Runnable flush = () -> {
            if (!chunk.isEmpty()) {
                out.addAll(em.createNamedQuery("findExternalIdsByIds", String.class)
                    .setParameter("realmId", realm.getId())
                    .setParameter("componentId", model.getId())
                    .setParameter("type", "User")
                    .setParameter("ids", chunk)
                    .getResultList());
                chunk.clear();
            }
        };
        session.users().getGroupMembersStream(realm, group).forEach(u -> {
            chunk.add(u.getId());
            if (chunk.size() == MEMBER_CHUNK) {
                flush.run();
            }
        });
        flush.run();
        return out;
    }

    /** Whether the members of a mapped server group differ from Keycloak's. */
    @FunctionalInterface
    interface MembersDiffer {
        boolean test(Listed listed, String kcGroupId);
    }

    /**
     * Merges the server resources and the mapping rows, both in ascending
     * server id order. It gives the same part as {@link #compare} for the
     * same data.
     *
     * @param mappings the mapping rows, as Keycloak id and server id
     * @param differ for a mapped group, whether its members differ; null to skip
     * @throws OrderMismatch when a side is not in strictly ascending order
     */
    // package-private for tests
    static Part merge(Iterator<Listed> server, Iterator<Item> mappings, Predicate<String> keycloakHas,
                      MembersDiffer differ, int maxListed) {
        var serverSide = new Ascending<>(server, Listed::serverId, "server");
        var mappingSide = new Ascending<>(mappings, Item::serverId, "database");
        var unmapped = new ArrayList<Item>();
        var gone = new ArrayList<Item>();
        var differList = new ArrayList<Item>();
        int onServer = 0;
        int mappingCount = 0;
        int unmappedCount = 0;
        int goneCount = 0;
        int differCount = 0;
        Listed s = serverSide.next();
        Item m = mappingSide.next();
        while (s != null || m != null) {
            int c = s == null ? 1 : m == null ? -1 : s.serverId().compareTo(m.serverId());
            if (c < 0) {
                onServer++;
                if (s.externalId() != null && keycloakHas.test(s.externalId())) {
                    unmappedCount++;
                    addListed(unmapped, new Item(s.externalId(), s.serverId()), maxListed);
                }
                s = serverSide.next();
            } else if (c > 0) {
                mappingCount++;
                goneCount++;
                addListed(gone, m, maxListed);
                m = mappingSide.next();
            } else {
                onServer++;
                mappingCount++;
                if (differ != null && differ.test(s, m.keycloakId())) {
                    differCount++;
                    addListed(differList, m, maxListed);
                }
                s = serverSide.next();
                m = mappingSide.next();
            }
        }
        return new Part(onServer, mappingCount, unmappedCount, unmapped, goneCount, gone,
            differ == null ? null : differCount, differ == null ? null : differList);
    }

    /** Gives the items with a key, in order, and throws when a key is not above the one before. */
    private static final class Ascending<T> {
        private final Iterator<T> items;
        private final Function<T, String> key;
        private final String side;
        private String last;

        Ascending(Iterator<T> items, Function<T, String> key, String side) {
            this.items = items;
            this.key = key;
            this.side = side;
        }

        /** The next item with a key, or null at the end. */
        T next() {
            while (items.hasNext()) {
                T item = items.next();
                String k = key.apply(item);
                if (k == null) {
                    continue;
                }
                if (last != null && k.compareTo(last) <= 0) {
                    throw new OrderMismatch("the " + side + " gave " + k + " after " + last);
                }
                last = k;
                return item;
            }
            return null;
        }
    }

    /** The mapping rows of a type, in ascending server id order, one page at a time. */
    // package-private for tests
    static Iterator<Item> mappingRows(jakarta.persistence.EntityManager em, String realmId, String componentId,
                                      String type, int pageSize) {
        return new Iterator<>() {
            private final java.util.ArrayDeque<Item> page = new java.util.ArrayDeque<>();
            private String after;
            private boolean end;

            @Override
            public boolean hasNext() {
                if (page.isEmpty() && !end) {
                    // No "> ''" for the first page: some databases read '' as null.
                    // shortcut: with a case-insensitive collation, "> :after" can skip a server id that
                    // differs from the last one only in case; add the row id to the key if a server does that.
                    var query = em.createNamedQuery(after == null ? "findMappingPage" : "findMappingPageAfter",
                            Object[].class)
                        .setParameter("realmId", realmId)
                        .setParameter("componentId", componentId)
                        .setParameter("type", type)
                        .setMaxResults(pageSize);
                    if (after != null) {
                        query.setParameter("after", after);
                    }
                    var rows = query.getResultList();
                    for (Object[] row : rows) {
                        page.add(new Item((String) row[1], (String) row[0]));
                    }
                    end = rows.size() < pageSize;
                    if (!rows.isEmpty()) {
                        after = (String) rows.get(rows.size() - 1)[0];
                    }
                }
                return !page.isEmpty();
            }

            @Override
            public Item next() {
                if (!hasNext()) {
                    throw new java.util.NoSuchElementException();
                }
                return page.poll();
            }
        };
    }

    private static int pageSize(ScimClient client) {
        return ScimSettings.of(client.model).syncImportPageSize();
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
        var out = new ArrayList<Listed>();
        pages(client, endpoint, type, sorted, read).forEachRemaining(out::add);
        return out;
    }

    /**
     * The server resources in ascending id order, each id once. A server that
     * sorts gives them one page at a time. For a server that does not sort,
     * {@code spill} reads all pages first and sorts them.
     */
    private static <S extends ResourceNode> Iterator<Listed> serverIds(ScimClient client, String endpoint,
                                                                       Class<S> type, DriftSpill spill,
                                                                       Function<S, Listed> read) {
        return spill == null ? pages(client, endpoint, type, true, read)
            : spill.sort(pages(client, endpoint, type, false, read));
    }

    /** The server resources, read one page at a time when the caller asks for the next one. */
    private static <S extends ResourceNode> Iterator<Listed> pages(ScimClient client, String endpoint, Class<S> type,
                                                                   boolean sorted, Function<S, Listed> read) {
        var retry = client.registry.retry("list");
        int pageSize = pageSize(client);
        return new Iterator<>() {
            private final java.util.ArrayDeque<Listed> page = new java.util.ArrayDeque<>();
            private Long startIndex = 1L;

            @Override
            public boolean hasNext() {
                while (page.isEmpty() && startIndex != null) {
                    long start = startIndex;
                    var request = ScimWire.list(endpoint, start, pageSize, sorted);
                    WireResult<ListResponse<S>> response = client.auth.sendWithAuthRefresh(() -> retry.executeSupplier(
                        () -> ScimWire.parseList(request, client.transport().send(request, client.timeouts), type)),
                        WireResult::status);
                    if (!response.isOk() || response.resource() == null) {
                        throw new InvalidResponseFromScimEndpointException(response.status(),
                            "list " + endpoint + " from " + start + ": " + response.detail());
                    }
                    var listResponse = response.resource();
                    for (S resource : listResponse.getListedResources()) {
                        page.add(read.apply(resource));
                    }
                    var next = ScimWire.nextStartIndex(start, listResponse);
                    startIndex = next.isEmpty() ? null : next.getAsLong();
                }
                return !page.isEmpty();
            }

            @Override
            public Listed next() {
                if (!hasNext()) {
                    throw new java.util.NoSuchElementException();
                }
                return page.poll();
            }
        };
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
