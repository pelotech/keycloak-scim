package sh.libre.scim.core;

import static org.assertj.core.api.Assertions.assertThat;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;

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

    private static DriftCheck.Part merge(List<DriftCheck.Listed> listed, Map<String, String> kcByServer,
                                         Map<String, Set<String>> expected) {
        var rows = new TreeMap<>(kcByServer).entrySet().stream()
            .map(e -> new DriftCheck.Item(e.getValue(), e.getKey())).iterator();
        DriftCheck.MembersDiffer differ = expected == null ? null
            : (l, kcId) -> l.members() != null && !l.members().equals(expected.get(kcId));
        return DriftCheck.merge(listed.iterator(), rows, id -> id.startsWith("k"), differ, Integer.MAX_VALUE);
    }

    @Test
    void theMergeGivesTheSameCountsAsTheCompareInMemory() {
        var random = new Random(7);
        for (int round = 0; round < 200; round++) {
            var listed = new ArrayList<DriftCheck.Listed>();
            var kcByServer = new HashMap<String, String>();
            var expected = new HashMap<String, Set<String>>();
            for (int i = 0; i < 40; i++) {
                String serverId = String.format("s%03d", i);
                boolean onServer = random.nextInt(4) > 0;
                boolean mapped = random.nextInt(4) > 0;
                String kcId = (random.nextBoolean() ? "k" : "x") + i;
                if (mapped) {
                    kcByServer.put(serverId, kcId);
                    expected.put(kcId, random.nextBoolean() ? Set.of("m1") : Set.of("m2"));
                }
                if (onServer) {
                    listed.add(new DriftCheck.Listed(serverId, kcId, random.nextInt(5) == 0 ? null : Set.of("m1")));
                }
            }
            var inMemory = DriftCheck.compare(listed, kcByServer, id -> id.startsWith("k"), expected::get,
                Integer.MAX_VALUE);
            var merged = merge(listed, kcByServer, expected);

            assertThat(merged.onServer()).isEqualTo(inMemory.onServer());
            assertThat(merged.mappings()).isEqualTo(inMemory.mappings());
            assertThat(merged.unmappedListed()).containsExactlyInAnyOrderElementsOf(inMemory.unmappedListed());
            assertThat(merged.goneListed()).containsExactlyInAnyOrderElementsOf(inMemory.goneListed());
            assertThat(merged.membersDifferListed())
                .containsExactlyInAnyOrderElementsOf(inMemory.membersDifferListed());
        }
    }

    @Test
    void aServerListOutOfOrderStopsTheMerge() {
        var listed = List.of(user("s2", "k2"), user("s1", "k1"));

        assertThatThrownBy(() -> merge(listed, Map.of(), null))
            .isInstanceOf(DriftCheck.OrderMismatch.class)
            .hasMessageContaining("server gave s1 after s2");
    }

    @Test
    void mappingRowsOutOfOrderStopTheMerge() {
        var rows = List.of(new DriftCheck.Item("k2", "s2"), new DriftCheck.Item("k1", "s1")).iterator();

        assertThatThrownBy(() -> DriftCheck.merge(List.<DriftCheck.Listed>of().iterator(), rows, id -> true, null, 10))
            .isInstanceOf(DriftCheck.OrderMismatch.class)
            .hasMessageContaining("database gave s1 after s2");
    }

    @Test
    void aRepeatedServerIdStopsTheMerge() {
        var listed = List.of(user("s1", "k1"), user("s1", "k1"));

        assertThatThrownBy(() -> merge(listed, Map.of("s1", "k1"), null))
            .isInstanceOf(DriftCheck.OrderMismatch.class);
    }
}
