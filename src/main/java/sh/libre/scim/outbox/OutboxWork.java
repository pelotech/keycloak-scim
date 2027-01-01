package sh.libre.scim.outbox;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import sh.libre.scim.jpa.ScimOutboxRow;

/**
 * The rules that turn outbox rows into sends. No database access, so that
 * the rules have unit tests of their own.
 */
public final class OutboxWork {

    private OutboxWork() {
    }

    /** The key of a resource: all rows of one key become one send. */
    public record Key(String componentId, String type, String resourceId) {
        public static Key of(ScimOutboxRow row) {
            return new Key(row.getComponentId(), row.getType(), row.getResourceId());
        }
    }

    /** One membership change, in the order of the rows. */
    public record Change(String userId, boolean isAdd) {}

    /** One send, and the rows it covers. A success deletes exactly these rows. */
    public sealed interface Send {
        Key key();
        List<Long> rowIds();
    }

    /**
     * A create or a replace from the current Keycloak state.
     *
     * @param op the strongest op of the rows: {@code create}, {@code replace},
     *     {@code replace-only}, or {@code if-changed}
     */
    public record Upsert(Key key, String op, List<Long> rowIds) implements Send {}

    /** The ops of an upsert, strongest first. */
    static final List<String> STRENGTH = List.of(
        ScimOutboxRow.CREATE, ScimOutboxRow.REPLACE, ScimOutboxRow.REPLACE_ONLY, ScimOutboxRow.IF_CHANGED);

    /** A delete. It wins over any upsert of the same key: a deleted Keycloak id does not come back. */
    public record Delete(Key key, List<Long> rowIds) implements Send {}

    /**
     * Membership changes of one group, in row order.
     *
     * @param oldestCreatedAt the time of the oldest row, for the coalesce wait
     */
    public record Members(Key key, List<Change> changes, List<Long> rowIds, long oldestCreatedAt) implements Send {}

    /**
     * The sends for some rows: one for each key, in the order of the first
     * row of each key. The rows must be in id order.
     */
    public static List<Send> collapse(List<ScimOutboxRow> rows) {
        var byKey = new LinkedHashMap<Key, List<ScimOutboxRow>>();
        for (var row : rows) {
            byKey.computeIfAbsent(Key.of(row), k -> new ArrayList<>()).add(row);
        }
        var sends = new ArrayList<Send>(byKey.size());
        byKey.forEach((key, keyRows) -> sends.add(send(key, keyRows)));
        return sends;
    }

    private static Send send(Key key, List<ScimOutboxRow> rows) {
        var ids = rows.stream().map(ScimOutboxRow::getId).toList();
        if (ScimOutboxRow.MEMBERS.equals(key.type())) {
            var changes = rows.stream()
                .map(r -> new Change(r.getMemberId(), ScimOutboxRow.ADD.equals(r.getOp())))
                .toList();
            long oldest = rows.stream().mapToLong(ScimOutboxRow::getCreatedAt).min().orElse(0);
            return new Members(key, changes, ids, oldest);
        }
        boolean delete = rows.stream().anyMatch(r -> ScimOutboxRow.DELETE.equals(r.getOp()));
        if (delete) {
            return new Delete(key, ids);
        }
        return new Upsert(key, strongest(rows), ids);
    }

    /** The stronger of two User or Group ops: delete, then the {@link #STRENGTH} order. */
    public static String stronger(String a, String b) {
        if (ScimOutboxRow.DELETE.equals(a) || ScimOutboxRow.DELETE.equals(b)) {
            return ScimOutboxRow.DELETE;
        }
        return STRENGTH.indexOf(a) <= STRENGTH.indexOf(b) ? a : b;
    }

    private static String strongest(List<ScimOutboxRow> rows) {
        return rows.stream().map(ScimOutboxRow::getOp)
            .min(Comparator.comparingInt(op -> STRENGTH.indexOf(op) < 0 ? STRENGTH.size() : STRENGTH.indexOf(op)))
            .orElseThrow();
    }

    /**
     * The rows of the key, older than the last row of {@code sent}, that a
     * successful {@code sent} makes redundant. Each send reads the state of
     * the time of the send, so it covers an older row that would send the same
     * or less: a delete covers all, an upsert covers the upserts of the same or
     * a weaker op, a member send covers the rows of the same members. A row
     * newer than the sent rows stays.
     */
    public static List<Long> coveredBy(Send sent, List<ScimOutboxRow> keyRows) {
        long last = java.util.Collections.max(sent.rowIds());
        var ids = Set.copyOf(sent.rowIds());
        java.util.function.Predicate<ScimOutboxRow> covers = switch (sent) {
            case Delete d -> r -> true;
            case Upsert u -> r -> !ScimOutboxRow.DELETE.equals(r.getOp()) && rank(r.getOp()) >= rank(u.op());
            case Members m -> {
                var users = m.changes().stream().map(Change::userId).collect(java.util.stream.Collectors.toSet());
                yield r -> users.contains(r.getMemberId());
            }
        };
        return keyRows.stream()
            .filter(r -> r.getId() < last && !ids.contains(r.getId()) && covers.test(r))
            .map(ScimOutboxRow::getId)
            .toList();
    }

    private static int rank(String op) {
        int i = STRENGTH.indexOf(op);
        return i < 0 ? STRENGTH.size() : i;
    }

    /**
     * The rows of one key that compaction can delete, because another row of
     * the key gives the same send. Each state is compacted on its own, so
     * that a new ready row never goes away behind a failed one.
     *
     * <ul>
     *   <li>User and Group: keep one delete row when there is one, else one
     *       row with the strongest op.
     *   <li>Members: keep the newest row of each member, which is its last
     *       change.
     * </ul>
     */
    public static List<Long> redundant(List<ScimOutboxRow> keyRows) {
        var byState = new LinkedHashMap<String, List<ScimOutboxRow>>();
        for (var row : keyRows) {
            byState.computeIfAbsent(row.getState(), s -> new ArrayList<>()).add(row);
        }
        var drop = new ArrayList<Long>();
        for (var rows : byState.values()) {
            var keep = ScimOutboxRow.MEMBERS.equals(rows.get(0).getType()) ? newestOfEachMember(rows) : Set.of(oneRow(rows));
            rows.stream().filter(r -> !keep.contains(r)).map(ScimOutboxRow::getId).forEach(drop::add);
        }
        return drop;
    }

    private static ScimOutboxRow oneRow(List<ScimOutboxRow> rows) {
        String op = rows.stream().anyMatch(r -> ScimOutboxRow.DELETE.equals(r.getOp()))
            ? ScimOutboxRow.DELETE : strongest(rows);
        return rows.stream().filter(r -> op.equals(r.getOp())).findFirst().orElseThrow();
    }

    private static Set<ScimOutboxRow> newestOfEachMember(List<ScimOutboxRow> rows) {
        Map<String, ScimOutboxRow> newest = new LinkedHashMap<>();
        for (var row : rows) {
            newest.merge(row.getMemberId(), row, (a, b) -> a.getId() > b.getId() ? a : b);
        }
        return Set.copyOf(newest.values());
    }
}
