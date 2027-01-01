package sh.libre.scim.core;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * Sorts the listed resources of a server that does not sort, by server id,
 * with bounded memory. It keeps a run of resources in memory. A full run goes
 * to a temporary file, sorted. At the end, a merge reads the files together
 * and gives each server id once. So the drift check can merge the server
 * side with the mapping rows, as for a server that sorts.
 */
final class DriftSpill implements AutoCloseable {

    /** The most ids (resource ids and member ids) that one run keeps in memory. */
    static final int RUN_IDS = 50_000;

    private static final Comparator<DriftCheck.Listed> BY_ID = Comparator.comparing(DriftCheck.Listed::serverId);

    private final int runIds;
    private final List<DriftCheck.Listed> run = new ArrayList<>();
    private int ids;
    private final List<Path> files = new ArrayList<>();
    private final List<DataInputStream> readers = new ArrayList<>();

    DriftSpill(int runIds) {
        this.runIds = runIds;
    }

    /** Reads all of {@code listed} and gives the resources in ascending server id order, each id once. */
    Iterator<DriftCheck.Listed> sort(Iterator<DriftCheck.Listed> listed) {
        listed.forEachRemaining(this::add);
        if (files.isEmpty()) {
            run.sort(BY_ID);
            return distinct(run.iterator());
        }
        spill();
        return distinct(mergeFiles());
    }

    private void add(DriftCheck.Listed l) {
        if (l.serverId() == null) {
            return;
        }
        run.add(l);
        ids += 1 + (l.members() == null ? 0 : l.members().size());
        if (ids >= runIds) {
            spill();
        }
    }

    private void spill() {
        run.sort(BY_ID);
        try {
            Path file = Files.createTempFile("scim-drift-", ".run");
            files.add(file);
            try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(file)))) {
                for (var l : run) {
                    write(out, l);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("cannot write a drift check run to the temporary directory", e);
        }
        run.clear();
        ids = 0;
    }

    private static void write(DataOutputStream out, DriftCheck.Listed l) throws IOException {
        out.writeUTF(l.serverId());
        out.writeBoolean(l.externalId() != null);
        if (l.externalId() != null) {
            out.writeUTF(l.externalId());
        }
        out.writeInt(l.members() == null ? -1 : l.members().size());
        if (l.members() != null) {
            for (String m : l.members()) {
                out.writeUTF(m);
            }
        }
    }

    /** The next resource of a file, or null at its end. */
    private static DriftCheck.Listed read(DataInputStream in) {
        try {
            String serverId;
            try {
                serverId = in.readUTF();
            } catch (EOFException end) {
                return null;
            }
            String externalId = in.readBoolean() ? in.readUTF() : null;
            int count = in.readInt();
            Set<String> members = null;
            if (count >= 0) {
                members = new HashSet<>();
                for (int i = 0; i < count; i++) {
                    members.add(in.readUTF());
                }
            }
            return new DriftCheck.Listed(serverId, externalId, members);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read a drift check run", e);
        }
    }

    private record Head(DriftCheck.Listed listed, DataInputStream in) {}

    // shortcut: one open file per run (about 1 per RUN_IDS ids); add a merge in levels if a server has many millions.
    private Iterator<DriftCheck.Listed> mergeFiles() {
        var heads = new PriorityQueue<Head>(Comparator.comparing(h -> h.listed().serverId()));
        try {
            for (Path file : files) {
                var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)));
                readers.add(in);
                var first = read(in);
                if (first != null) {
                    heads.add(new Head(first, in));
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read a drift check run", e);
        }
        return new Iterator<>() {
            @Override
            public boolean hasNext() {
                return !heads.isEmpty();
            }

            @Override
            public DriftCheck.Listed next() {
                var head = heads.poll();
                if (head == null) {
                    throw new NoSuchElementException();
                }
                var following = read(head.in());
                if (following != null) {
                    heads.add(new Head(following, head.in()));
                }
                return head.listed();
            }
        };
    }

    /** Drops a resource whose server id is the same as the one before: pages without a sort can repeat one. */
    private static Iterator<DriftCheck.Listed> distinct(Iterator<DriftCheck.Listed> sorted) {
        return new Iterator<>() {
            private DriftCheck.Listed pending;
            private String last;

            @Override
            public boolean hasNext() {
                while (pending == null && sorted.hasNext()) {
                    var l = sorted.next();
                    if (!l.serverId().equals(last)) {
                        pending = l;
                        last = l.serverId();
                    }
                }
                return pending != null;
            }

            @Override
            public DriftCheck.Listed next() {
                if (!hasNext()) {
                    throw new NoSuchElementException();
                }
                var l = pending;
                pending = null;
                return l;
            }
        };
    }

    /** Closes the files and deletes them. */
    @Override
    public void close() {
        for (var in : readers) {
            try {
                in.close();
            } catch (IOException ignored) {
                // The file goes next.
            }
        }
        for (Path file : files) {
            try {
                Files.deleteIfExists(file);
            } catch (IOException ignored) {
                // The temporary directory is cleared at some point.
            }
        }
    }
}
