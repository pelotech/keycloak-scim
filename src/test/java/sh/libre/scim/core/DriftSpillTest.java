package sh.libre.scim.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

class DriftSpillTest {

    private static List<DriftCheck.Listed> sorted(List<DriftCheck.Listed> listed, int runIds) {
        try (var spill = new DriftSpill(runIds)) {
            var out = new ArrayList<DriftCheck.Listed>();
            spill.sort(listed.iterator()).forEachRemaining(out::add);
            return out;
        }
    }

    @Test
    void theIdsComeSortedAndEachOnceWithTheirFields() {
        var random = new Random(3);
        var listed = new ArrayList<DriftCheck.Listed>();
        var first = new TreeMap<String, DriftCheck.Listed>();
        for (int i = 0; i < 500; i++) {
            String id = "s" + random.nextInt(300);
            Set<String> members = random.nextInt(3) == 0 ? null : Set.of("m" + random.nextInt(5), "m9");
            var l = new DriftCheck.Listed(id, random.nextBoolean() ? null : "k" + i, members);
            listed.add(l);
            first.putIfAbsent(id, l);
        }
        listed.add(new DriftCheck.Listed(null, "k-none", null));

        for (int runIds : new int[] {7, 100, Integer.MAX_VALUE}) {
            var out = sorted(listed, runIds);
            assertThat(out).extracting(DriftCheck.Listed::serverId).containsExactlyElementsOf(first.keySet());
            // A repeated id can keep any of its copies; each copy must come back whole.
            assertThat(out).allMatch(l -> listed.contains(l));
        }
    }

    @Test
    void theSortedSpillMergesAsTheCompareInMemory() {
        var random = new Random(11);
        var listed = new ArrayList<DriftCheck.Listed>();
        var kcByServer = new HashMap<String, String>();
        for (int i = 0; i < 200; i++) {
            String serverId = "s" + i;
            if (random.nextInt(4) > 0) {
                kcByServer.put(serverId, "k" + i);
            }
            if (random.nextInt(4) > 0) {
                listed.add(new DriftCheck.Listed(serverId, (random.nextBoolean() ? "k" : "x") + i, null));
            }
        }
        java.util.Collections.shuffle(listed, random);
        var rows = new TreeMap<>(kcByServer).entrySet().stream()
            .map(e -> new DriftCheck.Item(e.getValue(), e.getKey())).iterator();

        DriftCheck.Part merged;
        try (var spill = new DriftSpill(10)) {
            merged = DriftCheck.merge(spill.sort(listed.iterator()), rows, id -> id.startsWith("k"), null,
                Integer.MAX_VALUE);
        }
        var inMemory = DriftCheck.compare(listed, kcByServer, id -> id.startsWith("k"), null, Integer.MAX_VALUE);

        assertThat(merged.onServer()).isEqualTo(inMemory.onServer());
        assertThat(merged.unmappedListed()).containsExactlyInAnyOrderElementsOf(inMemory.unmappedListed());
        assertThat(merged.goneListed()).containsExactlyInAnyOrderElementsOf(inMemory.goneListed());
    }

    @Test
    void closeDeletesTheRunFiles() throws IOException {
        Path tmp = Path.of(System.getProperty("java.io.tmpdir"));
        var before = runFiles(tmp);
        var listed = new ArrayList<DriftCheck.Listed>();
        for (int i = 0; i < 50; i++) {
            listed.add(new DriftCheck.Listed("s" + i, null, null));
        }
        try (var spill = new DriftSpill(5)) {
            spill.sort(listed.iterator()).next();
            assertThat(runFiles(tmp)).hasSizeGreaterThan(before.size());
        }
        assertThat(runFiles(tmp)).containsExactlyInAnyOrderElementsOf(before);
    }

    private static List<Path> runFiles(Path dir) throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(f -> f.getFileName().toString().startsWith("scim-drift-")).toList();
        }
    }
}
