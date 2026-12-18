package org.fuin.porelo.planner.store.files;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;

/**
 * A shared {@code flock(2)} on the lock file of a feature of this computer, which keeps the feature
 * from being taken out until it is closed or the process ends. The descriptor is closed in every
 * program the process starts, so none of them keeps the lock on.
 */
public final class FeatureLockFile implements AutoCloseable {

    /** What became of one try; nothing ever waits. */
    public sealed interface Outcome {}

    /**
     * The lock is held.
     *
     * @param lock the lock
     */
    public record Locked(FeatureLockFile lock) implements Outcome {}

    /** There is no such lock file, or its feature's removal ended just now. */
    public record Missing() implements Outcome {}

    /** The feature's removal holds the lock. */
    public record Refused() implements Outcome {}

    private final int descriptor;

    private boolean closed;

    private FeatureLockFile(final int descriptor) {
        this.descriptor = descriptor;
    }

    /**
     * Tries once to share a feature's lock.
     *
     * @param file the feature's lock file
     * @return what became of it
     * @throws IOException when it cannot be told
     * @throws IllegalStateException when the file is a link or the system is not supported
     */
    public static Outcome share(final Path file) throws IOException {
        final int descriptor;
        try {
            descriptor = LinuxFiles.share(file);
        } catch (final NoSuchFileException none) {
            return new Missing();
        }
        if (descriptor < 0) {
            return new Refused();
        }
        final FeatureLockFile lock = new FeatureLockFile(descriptor);
        boolean kept = false;
        try {
            // A removal that ended between the open and the lock left this lock on no feature.
            kept = named(Path.of("/proc/self/fd/" + descriptor)).equals(namedNow(file));
        } finally {
            if (!kept) {
                lock.close();
            }
        }
        return kept ? new Locked(lock) : new Missing();
    }

    private static java.util.Map<String, Object> namedNow(final Path file) throws IOException {
        try {
            return named(file, LinkOption.NOFOLLOW_LINKS);
        } catch (final NoSuchFileException gone) {
            return java.util.Map.of();
        }
    }

    /** The device and inode a path names. */
    private static java.util.Map<String, Object> named(final Path file, final LinkOption... options)
            throws IOException {
        return Files.readAttributes(file, "unix:dev,ino", options);
    }

    /**
     * Lets the lock go.
     *
     * @throws IOException when the descriptor cannot be closed
     */
    @Override
    public synchronized void close() throws IOException {
        if (!closed) {
            closed = true;
            LinuxFiles.unlock(descriptor);
        }
    }
}
