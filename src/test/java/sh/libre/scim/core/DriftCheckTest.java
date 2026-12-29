package sh.libre.scim.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

class DriftCheckTest {

    private static DriftCheck.Listed user(String serverId, String externalId) {
        return new DriftCheck.Listed(serverId, externalId, null);
    }

    @Test
    void aMatchingServerHasNoDrift() {
        var part = DriftCheck.compare(List.of(user("s1", "k1"), user("s2", "k2")),
            Map.of("s1", "k1", "s2", "k2"), id -> true, null);

        assertThat(part.onServer()).isEqualTo(2);
        assertThat(part.unmapped()).isZero();
        assertThat(part.gone()).isZero();
        assertThat(part.membersDiffer()).isNull();
    }

    @Test
    void aServerResourceWithAKeycloakExternalIdButNoMappingIsUnmapped() {
        var part = DriftCheck.compare(List.of(user("s1", "k1"), user("s9", "k9"), user("s8", "not-ours")),
            Map.of("s1", "k1"), id -> id.startsWith("k"), null);

        assertThat(part.unmapped()).isEqualTo(1);
        assertThat(part.unmappedListed()).containsExactly(new DriftCheck.Item("k9", "s9"));
    }

    @Test
    void aMappingThatTheServerDidNotListIsGone() {
        var part = DriftCheck.compare(List.of(user("s1", "k1")), Map.of("s1", "k1", "s2", "k2"), id -> true, null);

        assertThat(part.gone()).isEqualTo(1);
        assertThat(part.goneListed()).containsExactly(new DriftCheck.Item("k2", "s2"));
    }

    @Test
    void groupMembersThatDifferAreCounted() {
        var listed = List.of(
            new DriftCheck.Listed("g1", "kg1", Set.of("s1", "s2")),
            new DriftCheck.Listed("g2", "kg2", Set.of("s1")),
            new DriftCheck.Listed("g3", "kg3", null));
        Map<String, Set<String>> expected = Map.of("kg1", Set.of("s1", "s2"), "kg2", Set.of("s1", "s3"),
            "kg3", Set.of("s9"));

        var part = DriftCheck.compare(listed, Map.of("g1", "kg1", "g2", "kg2", "g3", "kg3"), id -> true,
            expected::get);

        assertThat(part.membersDiffer()).isEqualTo(1);
        assertThat(part.membersDifferListed()).containsExactly(new DriftCheck.Item("kg2", "g2"));
    }

    @Test
    void theListsAreCutButTheCountsAreWhole() {
        var listed = new ArrayList<DriftCheck.Listed>();
        for (int i = 0; i < DriftCheck.MAX_LISTED + 50; i++) {
            listed.add(user("s" + i, "k" + i));
        }

        var part = DriftCheck.compare(listed, Map.of(), id -> true, null);

        assertThat(part.unmapped()).isEqualTo(DriftCheck.MAX_LISTED + 50);
        assertThat(part.unmappedListed()).hasSize(DriftCheck.MAX_LISTED);
    }
}
