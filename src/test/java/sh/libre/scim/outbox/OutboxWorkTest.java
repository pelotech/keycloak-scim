package sh.libre.scim.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import sh.libre.scim.jpa.ScimOutboxRow;
import sh.libre.scim.outbox.OutboxWork.Change;
import sh.libre.scim.outbox.OutboxWork.Delete;
import sh.libre.scim.outbox.OutboxWork.Key;
import sh.libre.scim.outbox.OutboxWork.Members;
import sh.libre.scim.outbox.OutboxWork.Upsert;

class OutboxWorkTest {

    private long nextId = 1;
    private final List<ScimOutboxRow> rows = new ArrayList<>();

    private ScimOutboxRow row(String type, String resourceId, String op, String memberId, String state) {
        var row = new ScimOutboxRow("r", "c", type, resourceId, op, memberId, 1000 + nextId);
        row.setId(nextId++);
        row.setState(state);
        rows.add(row);
        return row;
    }

    private ScimOutboxRow row(String type, String resourceId, String op) {
        return row(type, resourceId, op, null, ScimOutboxRow.READY);
    }

    private ScimOutboxRow member(String groupId, String userId, String op) {
        return row(ScimOutboxRow.MEMBERS, groupId, op, userId, ScimOutboxRow.READY);
    }

    @Test
    void theUpsertsOfOneUserAreOneSend() {
        row(ScimOutboxRow.USER, "u1", ScimOutboxRow.REPLACE);
        row(ScimOutboxRow.USER, "u2", ScimOutboxRow.REPLACE);
        row(ScimOutboxRow.USER, "u1", ScimOutboxRow.REPLACE);

        assertThat(OutboxWork.collapse(rows)).containsExactly(
            new Upsert(new Key("c", "User", "u1"), "replace", List.of(1L, 3L)),
            new Upsert(new Key("c", "User", "u2"), "replace", List.of(2L)));
    }

    @Test
    void theStrongestOpOfOneUserWins() {
        row(ScimOutboxRow.USER, "u", ScimOutboxRow.IF_CHANGED);
        row(ScimOutboxRow.USER, "u", ScimOutboxRow.CREATE);
        row(ScimOutboxRow.USER, "u", ScimOutboxRow.REPLACE_ONLY);

        assertThat(OutboxWork.collapse(rows)).containsExactly(
            new Upsert(new Key("c", "User", "u"), "create", List.of(1L, 2L, 3L)));
    }

    @Test
    void compactionKeepsTheStrongestOp() {
        row(ScimOutboxRow.USER, "u", ScimOutboxRow.IF_CHANGED);
        row(ScimOutboxRow.USER, "u", ScimOutboxRow.REPLACE);
        row(ScimOutboxRow.USER, "u", ScimOutboxRow.IF_CHANGED);

        assertThat(OutboxWork.redundant(rows)).containsExactly(1L, 3L);
    }

    @Test
    void aDeleteWinsOverTheUpsertsBeforeAndAfterIt() {
        row(ScimOutboxRow.GROUP, "g", ScimOutboxRow.REPLACE);
        row(ScimOutboxRow.GROUP, "g", ScimOutboxRow.DELETE);
        row(ScimOutboxRow.GROUP, "g", ScimOutboxRow.REPLACE);

        assertThat(OutboxWork.collapse(rows)).containsExactly(
            new Delete(new Key("c", "Group", "g"), List.of(1L, 2L, 3L)));
    }

    @Test
    void theMembershipChangesOfOneGroupKeepTheirOrder() {
        member("g", "u1", ScimOutboxRow.ADD);
        row(ScimOutboxRow.GROUP, "g", ScimOutboxRow.REPLACE);
        member("g", "u1", ScimOutboxRow.REMOVE);
        member("g", "u2", ScimOutboxRow.ADD);

        assertThat(OutboxWork.collapse(rows)).containsExactly(
            new Members(new Key("c", "Members", "g"),
                List.of(new Change("u1", true), new Change("u1", false), new Change("u2", true)),
                List.of(1L, 3L, 4L), 1001),
            new Upsert(new Key("c", "Group", "g"), "replace", List.of(2L)));
    }

    @Test
    void compactionKeepsOneRowOfTheSameOp() {
        row(ScimOutboxRow.USER, "u", ScimOutboxRow.REPLACE);
        row(ScimOutboxRow.USER, "u", ScimOutboxRow.REPLACE);
        row(ScimOutboxRow.USER, "u", ScimOutboxRow.REPLACE);

        assertThat(OutboxWork.redundant(rows)).containsExactly(2L, 3L);
    }

    @Test
    void compactionKeepsADelete() {
        row(ScimOutboxRow.USER, "u", ScimOutboxRow.REPLACE);
        row(ScimOutboxRow.USER, "u", ScimOutboxRow.DELETE);
        row(ScimOutboxRow.USER, "u", ScimOutboxRow.REPLACE);

        assertThat(OutboxWork.redundant(rows)).containsExactly(1L, 3L);
    }

    @Test
    void compactionKeepsTheLastChangeOfEachMember() {
        member("g", "u1", ScimOutboxRow.ADD);
        member("g", "u2", ScimOutboxRow.ADD);
        member("g", "u1", ScimOutboxRow.REMOVE);
        member("g", "u1", ScimOutboxRow.ADD);

        assertThat(OutboxWork.redundant(rows)).containsExactlyInAnyOrder(1L, 3L);
    }

    @Test
    void compactionKeepsANewReadyRowNextToAFailedOne() {
        row(ScimOutboxRow.USER, "u", ScimOutboxRow.REPLACE, null, ScimOutboxRow.FAILED);
        row(ScimOutboxRow.USER, "u", ScimOutboxRow.REPLACE, null, ScimOutboxRow.FAILED);
        row(ScimOutboxRow.USER, "u", ScimOutboxRow.REPLACE, null, ScimOutboxRow.READY);

        assertThat(OutboxWork.redundant(rows)).containsExactly(2L);
    }

    @Test
    void anErrorIsCutToTheColumnLength() {
        assertThat(OutboxStore.cut(null)).isNull();
        assertThat(OutboxStore.cut("short")).isEqualTo("short");
        assertThat(OutboxStore.cut("x".repeat(2000))).hasSize(ScimOutboxRow.ERROR_LENGTH);
    }

    @Test
    void aSentRemoveCoversAnOlderAddOfTheSameMemberOnly() {
        member("g", "u1", ScimOutboxRow.ADD);
        member("g", "u2", ScimOutboxRow.ADD);
        var sent = member("g", "u1", ScimOutboxRow.REMOVE);
        member("g", "u1", ScimOutboxRow.ADD); // added during the send
        var send = new Members(new Key("c", "Members", "g"), List.of(new Change("u1", false)), List.of(sent.getId()), 0);

        assertThat(OutboxWork.coveredBy(send, rows)).containsExactly(1L);
    }

    @Test
    void aSentUpsertCoversOlderUpsertsOfTheSameOrAWeakerOp() {
        row(ScimOutboxRow.USER, "u", ScimOutboxRow.CREATE);
        row(ScimOutboxRow.USER, "u", ScimOutboxRow.REPLACE);
        row(ScimOutboxRow.USER, "u", ScimOutboxRow.IF_CHANGED);
        row(ScimOutboxRow.USER, "u", ScimOutboxRow.DELETE);
        var sent = row(ScimOutboxRow.USER, "u", ScimOutboxRow.REPLACE);
        var send = new Upsert(new Key("c", "User", "u"), ScimOutboxRow.REPLACE, List.of(sent.getId()));

        assertThat(OutboxWork.coveredBy(send, rows)).containsExactly(2L, 3L);
    }

    @Test
    void aSentDeleteCoversEveryOlderRow() {
        row(ScimOutboxRow.USER, "u", ScimOutboxRow.CREATE);
        row(ScimOutboxRow.USER, "u", ScimOutboxRow.REPLACE, null, ScimOutboxRow.FAILED);
        var sent = row(ScimOutboxRow.USER, "u", ScimOutboxRow.DELETE);
        row(ScimOutboxRow.USER, "u", ScimOutboxRow.REPLACE);
        var send = new Delete(new Key("c", "User", "u"), List.of(sent.getId()));

        assertThat(OutboxWork.coveredBy(send, rows)).containsExactly(1L, 2L);
    }
}
