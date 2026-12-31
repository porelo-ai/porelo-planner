package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.fuin.porelo.planner.analysis.Event;
import org.fuin.porelo.planner.analysis.Journal;
import org.fuin.porelo.planner.analysis.Result;
import org.fuin.porelo.planner.store.LogText;
import org.fuin.porelo.planner.store.files.DiskForce;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A project's analyses as files {@code analyses/<id>.jsonl} beside its plans in its state
 * directory, one event a line, each file the account's alone and forced to disk at every append.
 */
final class AnalysisJournal implements Journal {

    private static final Logger LOG = LoggerFactory.getLogger(AnalysisJournal.class);

    private static final Pattern FILE = Pattern.compile("([a-z0-9][a-z0-9-]{0,38})\\.jsonl");

    private final PrivateFiles files;

    private final Supplier<Path> project;

    private final Supplier<Path> directory;

    private final DiskForce force;

    /**
     * Keeps a project's analyses.
     *
     * @param files the platform's private files
     * @param project answers the project's state directory, made when missing
     */
    AnalysisJournal(final PrivateFiles files, final Supplier<Path> project) {
        this(files, project, new DiskForce());
    }

    /** Keeps a project's analyses, forcing them to disk as told. */
    AnalysisJournal(final PrivateFiles files, final Supplier<Path> project, final DiskForce force) {
        this.force = force;
        this.files = files;
        this.project = project;
        this.directory =
                () ->
                        files.directories(
                                project.get(), true, PrivateFiles.Kind.STATE, List.of("analyses"));
    }

    @Override
    public void append(final String analysis, final Event event) {
        final byte[] line = (AnalysisCodec.write(event) + "\n").getBytes(StandardCharsets.UTF_8);
        final Path path = file(analysis);
        try {
            final boolean fresh = !Files.exists(path, LinkOption.NOFOLLOW_LINKS);
            if (!fresh) {
                files.requireOwnFile(path, true);
            }
            final long before = fresh ? 0 : Files.size(path);
            boolean whole = false;
            try (FileChannel channel =
                    FileChannel.open(
                            path,
                            Set.of(
                                    StandardOpenOption.CREATE,
                                    StandardOpenOption.WRITE,
                                    StandardOpenOption.APPEND,
                                    LinkOption.NOFOLLOW_LINKS),
                            files.ownerOnlyFile())) {
                final ByteBuffer buffer = ByteBuffer.wrap(line);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                whole = true;
                force.file(path);
            } catch (final IOException failed) {
                // A whole later line may be all that names an issue the board just got.
                if (fresh || !whole) {
                    undo(path, fresh, before, failed);
                }
                throw failed;
            }
        } catch (final IOException failed) {
            throw new UncheckedIOException(
                    "The analysis " + analysis + " could not be written: " + failed.getMessage(),
                    failed);
        }
    }

    @Override
    public String text(final Result.Point point) {
        return AnalysisCodec.text(point);
    }

    @Override
    public String text(final Result.Question question) {
        return AnalysisCodec.text(question);
    }

    @Override
    public List<String> analyses() {
        final List<String> ids = new ArrayList<>();
        // A project that never had an analysis keeps no directory of them.
        if (!Files.isDirectory(project.get().resolve("analyses"), LinkOption.NOFOLLOW_LINKS)) {
            return ids;
        }
        try (DirectoryStream<Path> listed = Files.newDirectoryStream(directory.get())) {
            for (final Path path : listed) {
                final var named = FILE.matcher(path.getFileName().toString());
                if (named.matches()) {
                    files.requireOwnFile(path, true);
                    ids.add(named.group(1));
                }
            }
        } catch (final IOException failed) {
            throw new UncheckedIOException(
                    "The analyses could not be listed: " + failed.getMessage(), failed);
        }
        ids.sort(null);
        return ids;
    }

    /**
     * {@inheritDoc}
     *
     * <p>A last line without its line break is an append a stop cut short, whose event was never
     * applied: it is left out with a warning and cut back, so the next append follows the last
     * whole line. Any other line that cannot be read fails the whole analysis, which the log names
     * with its line, and never what stands in it.
     */
    @Override
    public List<Event> events(final String analysis) {
        final Path path = file(analysis);
        final List<Event> events = new ArrayList<>();
        try {
            files.requireOwnFile(path, true);
            final byte[] bytes = Files.readAllBytes(path);
            int whole = bytes.length;
            while (whole > 0 && bytes[whole - 1] != '\n') {
                whole--;
            }
            if (whole < bytes.length) {
                LOG.warn(
                        "The analysis {} ends in a half line of {} bytes, an append that did not"
                                + " finish; it is left out",
                        LogText.of(analysis),
                        bytes.length - whole);
                cut(path, whole);
            }
            int number = 0;
            for (final String line :
                    new String(bytes, 0, whole, StandardCharsets.UTF_8).split("\n")) {
                number++;
                if (!line.isBlank()) {
                    events.add(event(analysis, number, line));
                }
            }
        } catch (final IllegalStateException refused) {
            unread(analysis, String.valueOf(refused.getMessage()));
            throw refused;
        } catch (final IOException failed) {
            unread(analysis, failed.getClass().getSimpleName() + ": " + failed.getMessage());
            throw new UncheckedIOException(
                    "The analysis " + analysis + " could not be read: " + failed.getMessage(),
                    failed);
        }
        return events;
    }

    private static Event event(final String analysis, final int number, final String line) {
        try {
            return AnalysisCodec.read(line);
        } catch (final RuntimeException broken) {
            // The words of the failure may quote the line, which holds the person's own.
            final Throwable cause = broken.getCause() == null ? broken : broken.getCause();
            unread(
                    analysis,
                    "line "
                            + number
                            + " is no event this planner reads ("
                            + cause.getClass().getSimpleName()
                            + ")");
            throw broken;
        }
    }

    private static void unread(final String analysis, final String why) {
        LOG.warn(
                "The analysis {} cannot be read, so no list shows it: {}",
                LogText.of(analysis),
                LogText.of(why));
    }

    /**
     * Takes back what a failed append left: a file it made is removed, so no analysis answered as
     * failed is there after a restart, and half a line is cut off, so the next append follows a
     * whole one.
     */
    private void undo(
            final Path path, final boolean fresh, final long before, final IOException failed) {
        try {
            if (fresh) {
                Files.deleteIfExists(path);
                force.directory(directory.get());
            } else {
                cut(path, before);
            }
        } catch (final IOException cutting) {
            failed.addSuppressed(cutting);
        }
    }

    /** Cuts a file back to its given length. */
    private static void cut(final Path path, final long length) throws IOException {
        try (FileChannel channel =
                FileChannel.open(path, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            channel.truncate(length);
            channel.force(true);
        }
    }

    private Path file(final String analysis) {
        if (!FILE.matcher(analysis + ".jsonl").matches()) {
            throw new IllegalArgumentException("No analysis has the id " + analysis + ".");
        }
        return directory.get().resolve(analysis + ".jsonl");
    }
}
