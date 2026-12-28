package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.jspecify.annotations.Nullable;

/**
 * One project's record on disk: its private directory, the lock file that keeps a second planner
 * out, the record's bytes read as the account's own and bounded, and the record put in place
 * atomically and synced. It knows no run and no JSON.
 */
final class RecordFile {

    private final WorkRecord owner;
    private final String project;
    private final Map<String, String> environment;
    private final String base;
    private final PrivateFiles files;
    private final DurableFile.Replace replace;

    private @Nullable FileChannel lockChannel;
    private @Nullable FileLock fileLock;
    private @Nullable Path directory;

    /**
     * Keeps the record file of one project.
     *
     * @param owner the work record, which words a refusal
     * @param project the project
     * @param environment the planner's environment
     * @param base a state directory given instead of the account's; empty for none
     * @param files the platform's private files
     * @param replace how a written record is put in place
     */
    RecordFile(
            final WorkRecord owner,
            final String project,
            final Map<String, String> environment,
            final String base,
            final PrivateFiles files,
            final DurableFile.Replace replace) {
        this.owner = owner;
        this.project = project;
        this.environment = environment;
        this.base = base;
        this.files = files;
        this.replace = replace;
    }

    /** Refuses a record file that is a link, another account's, open to others or linked twice. */
    private void privateFile(final Path path) throws IOException {
        try {
            files.requireOwnFile(path, true);
        } catch (final IllegalStateException | UncheckedIOException refused) {
            throw new IOException(refused.getMessage(), refused);
        }
    }

    /** Takes the record's file guard once, at open; refused while another planner holds it. */
    void acquire() {
        try {
            final Path dir;
            try {
                dir = ProjectFiles.directory(files, environment, base, project);
            } catch (final IOException | IllegalArgumentException failed) {
                throw owner.unavailable(project, "The work record's directory is refused", failed);
            }
            directory = dir;
            final FileChannel before = lockChannel;
            if (before != null) {
                // A channel whose lock went is closed, not left open until the process exits.
                lockChannel = null;
                fileLock = null;
                before.close();
            }
            final FileChannel channel = ProjectFiles.lockFile(files, dir, "work.lock");
            final FileLock acquired;
            try {
                acquired = channel.tryLock();
            } catch (final IOException failed) {
                channel.close();
                throw failed;
            } catch (final OverlappingFileLockException inThisProcess) {
                channel.close();
                throw heldElsewhere();
            }
            if (acquired == null) {
                channel.close();
                throw heldElsewhere();
            }
            lockChannel = channel;
            fileLock = acquired;
        } catch (final IOException
                | IllegalArgumentException
                | UnsupportedOperationException failed) {
            throw owner.unavailable(project, "The work record's lock cannot be taken", failed);
        }
    }

    private WorkRefusal heldElsewhere() {
        return owner.unavailable(
                project, "Another planner holds the work record of " + project + ".");
    }

    /** The record's directory, once it is open. */
    Path opened() {
        final Path dir = directory;
        if (dir == null) {
            throw owner.unavailable(project, "The work record of " + project + " is not open.");
        }
        return dir;
    }

    /**
     * The record's bytes, read only once the file is checked as the account's own and bounded.
     *
     * @return the bytes, or null when there is no record yet
     */
    byte @Nullable [] recorded() {
        final Path path = opened().resolve("work.json");
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        return recorded(path);
    }

    /** Reads the record's bytes only once it is checked as the account's and bounded. */
    private byte[] recorded(final Path path) {
        final byte[] bytes;
        try {
            privateFile(path);
            if (Files.size(path) > WorkRecord.MOST_RECORD) {
                throw tooLarge();
            }
            try (var in =
                    java.nio.channels.Channels.newInputStream(
                            FileChannel.open(
                                    path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
                bytes = in.readNBytes(WorkRecord.MOST_RECORD + 1);
            }
        } catch (final IOException | IllegalArgumentException failed) {
            throw owner.unavailable(project, "The work record cannot be read", failed);
        }
        if (bytes.length > WorkRecord.MOST_RECORD) {
            throw tooLarge();
        }
        return bytes;
    }

    private WorkRefusal tooLarge() {
        return owner.unavailable(project, "The work record is larger than 256 MB.");
    }

    /**
     * Flushes a new private sibling, atomically replaces the record and syncs its directory.
     *
     * @param bytes the new record
     * @throws WorkRefusal when a step fails, naming the step
     */
    void write(final byte[] bytes) {
        final Path dir = opened();
        Path temporary = null;
        String step = "The work record cannot be replaced";
        try {
            final Path target = dir.resolve("work.json");
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                privateFile(target);
            }
            step = "The work record cannot be written";
            temporary = dir.resolve("work-" + UUID.randomUUID() + ".tmp");
            try (FileChannel channel =
                    FileChannel.open(
                            temporary,
                            Set.of(
                                    StandardOpenOption.CREATE_NEW,
                                    StandardOpenOption.WRITE,
                                    LinkOption.NOFOLLOW_LINKS),
                            files.ownerOnlyFile())) {
                final ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            final Path written = temporary;
            step = "The work record cannot be put in place";
            replace.move(written, target);
            temporary = null;
            step = "The work record's directory cannot be synced";
            try (FileChannel channel =
                    FileChannel.open(dir, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                channel.force(true);
            }
        } catch (final IOException | UnsupportedOperationException failed) {
            throw owner.unavailable(project, step, failed);
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (final IOException ignored) {
                    // A temporary file is left only after a failed write, whose own reason is the
                    // one the person must see.
                }
            }
        }
    }

    /** Lets go of the file guard; called with no save that can still run. */
    void release() {
        final FileLock held = fileLock;
        final FileChannel channel = lockChannel;
        try {
            ProjectFiles.closed(
                    held == null ? null : held::close, channel == null ? null : channel::close);
        } catch (final IOException failed) {
            throw owner.unavailable(project, "The work record's lock cannot be released", failed);
        }
    }
}
