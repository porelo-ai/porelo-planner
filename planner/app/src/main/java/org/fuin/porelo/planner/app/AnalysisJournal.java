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
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.planner.store.git.LogText;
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

    /**
     * Keeps a project's analyses.
     *
     * @param files the platform's private files
     * @param project answers the project's state directory, made when missing
     */
    AnalysisJournal(final PrivateFiles files, final Supplier<Path> project) {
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
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                files.requireOwnFile(path, true);
            }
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
                channel.force(true);
            }
        } catch (final IOException failed) {
            throw new UncheckedIOException(
                    "The analysis " + analysis + " could not be written: " + failed.getMessage(),
                    failed);
        }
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
     * whole line. Any other line that cannot be read fails the whole analysis.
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
            for (final String line :
                    new String(bytes, 0, whole, StandardCharsets.UTF_8).split("\n")) {
                if (!line.isBlank()) {
                    events.add(AnalysisCodec.read(line));
                }
            }
        } catch (final IOException failed) {
            throw new UncheckedIOException(
                    "The analysis " + analysis + " could not be read: " + failed.getMessage(),
                    failed);
        }
        return events;
    }

    /** Cuts a half last line back. */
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
