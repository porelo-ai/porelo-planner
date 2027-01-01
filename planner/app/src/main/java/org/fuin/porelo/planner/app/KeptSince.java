package org.fuin.porelo.planner.app;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The time each project's task records are read from, kept in the planner's state directory: one
 * line per project, its name and the time. Without it a start reads one day back.
 */
final class KeptSince implements RunAccounts.Since {

    private static final Logger LOG = LoggerFactory.getLogger(KeptSince.class);

    /** The file's name in the state directory. */
    static final String FILE = "accounted";

    private static final int MOST = 1_048_576;

    private final PrivateFiles files;

    private final Map<String, String> environment;

    private final String base;

    private final DurableFile durable;

    /**
     * Keeps the times in the state directory.
     *
     * @param files the platform's private files
     * @param environment the planner's environment
     * @param base a state directory given instead of the account's; empty for none
     */
    KeptSince(final PrivateFiles files, final Map<String, String> environment, final String base) {
        this.files = files;
        this.environment = environment;
        this.base = base;
        this.durable = new DurableFile(files);
    }

    @Override
    public Map<String, Instant> read() {
        final Map<String, Instant> times = new HashMap<>();
        try {
            final Path file = directory().resolve(FILE);
            durable.removeLeftovers(file);
            final byte[] kept = durable.read(file, MOST);
            if (kept == null) {
                return times;
            }
            for (final String line : new String(kept, UTF_8).split("\n")) {
                final int space = line.indexOf(' ');
                if (space > 0) {
                    times.put(line.substring(0, space), Instant.parse(line.substring(space + 1)));
                }
            }
            return times;
        } catch (final IOException | RuntimeException bad) {
            LOG.warn(
                    "How far tasks are accounted for cannot be read from {}, so each project is"
                            + " read one day back: {}",
                    FILE,
                    bad instanceof DateTimeException ? "a line holds no time" : bad.getMessage());
            return new HashMap<>();
        }
    }

    @Override
    public void write(final Map<String, Instant> times) {
        final StringBuilder lines = new StringBuilder();
        new TreeMap<>(times)
                .forEach(
                        (project, time) ->
                                lines.append(project).append(' ').append(time).append('\n'));
        try {
            durable.write(directory().resolve(FILE), lines.toString().getBytes(UTF_8));
        } catch (final IOException failed) {
            throw new UncheckedIOException(failed);
        }
    }

    private Path directory() {
        return files.directories(
                base.isBlank() ? files.base(PrivateFiles.Kind.STATE, environment) : Path.of(base),
                true,
                PrivateFiles.Kind.STATE,
                files.steps(PrivateFiles.Kind.STATE));
    }
}
