package sh.libre.scim.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import de.captaingoldfish.scim.sdk.common.constants.enums.PatchOp;
import de.captaingoldfish.scim.sdk.common.request.PatchOpRequest;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PatchDiffTest {

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private static PatchOpRequest patch(String email, String givenName) {
        var ops = new java.util.ArrayList<>(List.of(
            ScimPatchOps.replace("userName", NODES.textNode("alice")),
            ScimPatchOps.replace("active", NODES.booleanNode(true))));
        if (email != null) {
            ops.add(ScimPatchOps.replace("emails", NODES.arrayNode().add(NODES.objectNode().put("value", email))));
        }
        if (givenName != null) {
            ops.add(ScimPatchOps.replace("name.givenName", NODES.textNode(givenName)));
        }
        return new PatchOpRequest(ops);
    }

    private static List<String> paths(PatchOpRequest patch) {
        return patch.getOperations().stream()
            .map(op -> op.getOp() + " " + op.getPath().orElse("")).toList();
    }

    @Test
    void onlyAChangedAttributeIsSent() {
        var old = PatchDiff.stateOf(patch("a@test.local", "Alice"));

        var diff = PatchDiff.diff(patch("b@test.local", "Alice"), old);

        assertThat(paths(diff)).containsExactly(PatchOp.REPLACE + " emails");
    }

    @Test
    void aGoneAttributeIsRemoved() {
        var old = PatchDiff.stateOf(patch("a@test.local", "Alice"));

        var diff = PatchDiff.diff(patch(null, "Alice"), old);

        assertThat(paths(diff)).containsExactly(PatchOp.REMOVE + " emails");
        assertThat(diff.getOperations().get(0).has("value")).isFalse();
    }

    @Test
    void nothingChangedGivesNoOperation() {
        var old = PatchDiff.stateOf(patch("a@test.local", "Alice"));

        assertThat(PatchDiff.diff(patch("a@test.local", "Alice"), old).getOperations()).isEmpty();
    }

    @Test
    void aNewAttributeIsSent() {
        var old = PatchDiff.stateOf(patch("a@test.local", null));

        assertThat(paths(PatchDiff.diff(patch("a@test.local", "Alice"), old)))
            .containsExactly(PatchOp.REPLACE + " name.givenName");
    }

    @Test
    void theStateHasNoValuesAndRoundTrips() {
        var state = PatchDiff.stateOf(patch("secret@test.local", "Alice"));
        String text = PatchDiff.encode(state);

        assertThat(text).doesNotContain("secret").doesNotContain("Alice");
        assertThat(PatchDiff.decode(text)).isEqualTo(state);
    }

    @Test
    void aStateTooLongForTheColumnIsNotStored() {
        var state = new java.util.TreeMap<String, String>();
        for (int i = 0; i < 200; i++) {
            state.put("urn:example:extension:attribute" + i, "0123456789abcdef");
        }
        assertThat(PatchDiff.encode(state)).isNull();
    }

    @Test
    void aMissingOrBadStateIsNull() {
        assertThat(PatchDiff.decode(null)).isNull();
        assertThat(PatchDiff.decode("not json")).isNull();
        assertThat(PatchDiff.decode("{\"a\":\"b\"}")).isEqualTo(Map.of("a", "b"));
    }
}
