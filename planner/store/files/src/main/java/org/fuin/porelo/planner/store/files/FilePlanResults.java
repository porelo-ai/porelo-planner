package org.fuin.porelo.planner.store.files;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.fuin.porelo.planner.store.PlanResults;
import org.fuin.porelo.planner.store.PlanStore;

/**
 * Project-level results in an owner-only file beside plans/, forced and atomically replaced under
 * the work record's project lock. Every line is decoded before any result is answered.
 */
public final class FilePlanResults implements PlanResults {

    private static final String FILE = "plan-results.jsonl";
    private final PlanDisk disk;
    private final Function<byte[], Key> identity;
    private boolean checked;

    /**
     * Makes a store in the checked project directory.
     *
     * @param project the project's private directory
     * @param files the checked private-file operations
     * @param identity validates a whole result and returns its plan id
     */
    public FilePlanResults(
            final Path project, final PrivateFiles files, final Function<byte[], Key> identity) {
        this(new SystemPlanDisk(project, files), identity);
    }

    FilePlanResults(final PlanDisk disk, final Function<byte[], Key> identity) {
        this.disk = disk;
        this.identity = identity;
    }

    @Override
    public synchronized List<byte[]> results() {
        return List.copyOf(read().values());
    }

    private Map<Key, byte[]> read() {
        final Map<Key, byte[]> kept = new java.util.TreeMap<>();
        try {
            if (!disk.exists(FILE)) {
                return kept;
            }
            // Asked for no more than the file holds, so a read allocates the file's own size; the
            // one byte more the read takes tells a file over the bound or grown since.
            final long size = disk.size(FILE);
            final int most = (int) Math.min(size, MOST_BYTES);
            final byte[] bytes = disk.read(FILE, most);
            if (bytes.length > most) {
                throw new IllegalArgumentException(
                        "The plan results are over " + MOST_BYTES + " bytes");
            }
            int start = 0;
            for (int at = 0; at < bytes.length; at++) {
                if (bytes[at] == '\n') {
                    if (at - start > MOST_RESULT) {
                        throw new IllegalArgumentException(
                                "A plan result is over " + MOST_RESULT + " bytes");
                    }
                    final byte[] line = Arrays.copyOfRange(bytes, start, at);
                    final Key id = identity.apply(line);
                    if (kept.keySet().stream().anyMatch(prior -> prior.id().equals(id.id()))
                            || kept.putIfAbsent(id, line) != null
                            || kept.size() > MOST) {
                        throw new IllegalArgumentException("Duplicate or excess plan results");
                    }
                    start = at + 1;
                }
            }
            if (start != bytes.length) {
                throw new IllegalArgumentException("A plan result ends in a half line");
            }
            if (!checked) {
                disk.force(FILE);
                disk.forceDirectory();
                checked = true;
            }
            return kept;
        } catch (final IOException | IllegalArgumentException failed) {
            throw new PlanStore.Unavailable(
                    "The plan results cannot be read: " + failed.getMessage(), failed);
        }
    }

    @Override
    public synchronized void keep(final byte[] result) {
        final Map<Key, byte[]> kept = read();
        try {
            // Each result within its share keeps the fifty within the file's bound.
            if (result.length > MOST_RESULT) {
                throw new IllegalArgumentException(
                        "A plan result is over " + MOST_RESULT + " bytes");
            }
            final Key id = identity.apply(result);
            for (final byte value : result) {
                if (value == '\n' || value == '\r') {
                    throw new IllegalArgumentException("A plan result must occupy one line");
                }
            }
            // The read above forced what it found, so a result kept before needs no write.
            if (kept.keySet().stream().anyMatch(prior -> prior.id().equals(id.id()))) {
                return;
            }
            kept.put(id, result.clone());
            while (kept.size() > MOST) {
                kept.remove(kept.keySet().iterator().next());
            }
            // A result older than the fifty kept, kept again at an open, leaves the file as it is.
            if (!kept.containsKey(id)) {
                return;
            }
            final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            for (final byte[] line : kept.values()) {
                bytes.writeBytes(line);
                bytes.write('\n');
            }
            checked = false;
            disk.replace(FILE, bytes.toByteArray());
            disk.forceDirectory();
            checked = true;
        } catch (final IOException | IllegalArgumentException failed) {
            throw new PlanStore.Unavailable(
                    "The plan result cannot be kept: " + failed.getMessage(), failed);
        }
    }
}
