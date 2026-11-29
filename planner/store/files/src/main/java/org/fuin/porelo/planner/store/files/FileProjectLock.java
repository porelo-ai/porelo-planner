package org.fuin.porelo.planner.store.files;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.EnumSet;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import org.jspecify.annotations.Nullable;

/**
 * A {@link ProjectLock} that is a lock in the process and a lock on a file in the project's cache
 * directory. The file is opened and judged as the account's own regular file with one name through
 * the system's own calls, so a pipe, a link or another account's file in its place is refused at
 * once and never waited on.
 */
public final class FileProjectLock implements ProjectLock {

    /** One process lock per lock file, so every store of a project shares it. */
    private static final ConcurrentHashMap<Path, Shared> IN_PROCESS = new ConcurrentHashMap<>();

    /**
     * What the stores of one project in this process share: the process lock and who has the file.
     */
    private static final class Shared {

        private final ReentrantLock lock = new ReentrantLock();

        /** Whether a thread of this process holds the file lock, not one that only waits for it. */
        private volatile boolean filed;
    }

    private static final java.security.SecureRandom RANDOM = new java.security.SecureRandom();

    private static final Duration POLL = Duration.ofMillis(50);

    private final Shared shared;

    private final ReentrantLock inProcess;

    private final Path file;

    /** Names the process that holds the file lock, as that process wrote it. */
    private final Path holderFile;

    /** The most of the holder file that is read. */
    private static final int MOST_HOLDER = 64;

    /**
     * Makes a lock.
     *
     * @param project the project's cache directory
     */
    public FileProjectLock(final Path project) {
        this.file = project.toAbsolutePath().normalize().resolve("lock");
        this.holderFile = file.resolveSibling("lock.holder");
        this.shared = IN_PROCESS.computeIfAbsent(file, any -> new Shared());
        this.inProcess = shared.lock;
    }

    @Override
    public Held acquire() {
        // The process lock comes first, so one process asks the system for the file lock once.
        inProcess.lock();
        return taken(null)
                .orElseThrow(() -> new IllegalStateException("the project's lock was not taken"));
    }

    @Override
    public Optional<Held> acquire(final Duration most) {
        final long deadline = System.nanoTime() + most.toNanos();
        try {
            if (!inProcess.tryLock(most.toNanos(), TimeUnit.NANOSECONDS)) {
                return Optional.empty();
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
        return taken(deadline);
    }

    /**
     * Takes the file lock, the process lock held: until the deadline when one is given, otherwise
     * as long as another holds it. The process lock is let go unless the file lock is taken.
     */
    private Optional<Held> taken(final @Nullable Long deadline) {
        try {
            while (true) {
                final OptionalLong held = Platform.take(file, deadline == null);
                if (held.isPresent()) {
                    final long token = held.getAsLong();
                    shared.filed = true;
                    noteHolder();
                    return Optional.of(
                            () -> {
                                try {
                                    forgetHolder();
                                    shared.filed = false;
                                    Platform.release(token);
                                } catch (final IOException e) {
                                    throw new UncheckedIOException(e);
                                } finally {
                                    inProcess.unlock();
                                }
                            });
                }
                if (deadline == null || System.nanoTime() >= deadline) {
                    inProcess.unlock();
                    return Optional.empty();
                }
                Thread.sleep(POLL.toMillis());
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            inProcess.unlock();
            return Optional.empty();
        } catch (final IOException e) {
            inProcess.unlock();
            throw new UncheckedIOException("the project's lock could not be taken", e);
        } catch (final RuntimeException | Error e) {
            inProcess.unlock();
            throw e;
        }
    }

    @Override
    public Optional<String> holder() {
        // Only a thread that holds the file lock is the holder; one waiting behind another process
        // holds the process lock too and is not.
        if (shared.filed && !inProcess.isHeldByCurrentThread()) {
            return Optional.of("this planner");
        }
        final String named = holderNamed();
        return Optional.of(named == null ? "another process" : "process " + named);
    }

    /**
     * Writes this process's id beside the lock file. The holder file is never opened in place: the
     * name is written to a new file of its own in the same folder and moved over the holder file,
     * so a pipe, a link or a hard link standing there is replaced and never opened, truncated or
     * written through. A failure leaves no temporary file and never fails or blocks the lock.
     */
    private void noteHolder() {
        @Nullable Path temporary = null;
        try {
            temporary =
                    holderFile.resolveSibling(
                            "lock.holder." + Long.toHexString(RANDOM.nextLong()) + ".tmp");
            try {
                // Owner-only from its creation, where the file system has such permissions.
                Files.createFile(
                        temporary,
                        PosixFilePermissions.asFileAttribute(
                                EnumSet.of(
                                        PosixFilePermission.OWNER_READ,
                                        PosixFilePermission.OWNER_WRITE)));
            } catch (final UnsupportedOperationException e) {
                Files.createFile(temporary);
            }
            Files.write(
                    temporary,
                    Long.toString(ProcessHandle.current().pid()).getBytes(StandardCharsets.UTF_8));
            Files.move(
                    temporary,
                    holderFile,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (final IOException | RuntimeException e) {
            // The name is a courtesy: the lock is held whether or not it is written.
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (final IOException | RuntimeException again) {
                    // Nothing more can be done for a courtesy file.
                }
            }
        }
    }

    private void forgetHolder() {
        try {
            // Deleting never follows a link: it removes the link itself.
            Files.deleteIfExists(holderFile);
        } catch (final IOException | RuntimeException e) {
            // A stale name is read only while the lock is held elsewhere, and then overwritten.
        }
    }

    /**
     * The process id the holder file names, or null when it is no regular file, is longer than the
     * bound or names none. The file is judged and then read by two opens of its name; the gap
     * between them is accepted, since the read is bounded and interruptible and only a log line
     * depends on it.
     */
    private @Nullable String holderNamed() {
        try {
            final BasicFileAttributes found =
                    Files.readAttributes(
                            holderFile, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!found.isRegularFile() || found.size() > MOST_HOLDER) {
                return null;
            }
            final byte[] bytes;
            try (var in = Files.newInputStream(holderFile, LinkOption.NOFOLLOW_LINKS)) {
                bytes = in.readNBytes(MOST_HOLDER + 1);
            }
            if (bytes.length > MOST_HOLDER) {
                return null;
            }
            final String text = new String(bytes, StandardCharsets.UTF_8).strip();
            return text.matches("[0-9]{1,18}") ? text : null;
        } catch (final IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * The system's own lock, which Java's own file lock also keeps to: an open file's {@code fcntl}
     * lock on Linux, {@code LockFileEx} on Windows.
     */
    enum Platform {
        LINUX,
        WINDOWS,
        OTHER;

        /** The system the lock is taken on, told once. */
        static final Platform CURRENT = current();

        /** The system as {@link HostSystem} tells it, as every other reader asks. */
        static Platform current() {
            if (HostSystem.LINUX) {
                return LINUX;
            }
            return HostSystem.WINDOWS ? WINDOWS : OTHER;
        }

        /** The lock's token, or none while another holds it and no wait was asked. */
        static OptionalLong take(final Path file, final boolean wait) throws IOException {
            return switch (CURRENT) {
                case LINUX -> {
                    final int fd = LinuxFiles.lock(file, wait);
                    yield fd < 0 ? OptionalLong.empty() : OptionalLong.of(fd);
                }
                case WINDOWS -> {
                    final long handle = WindowsFiles.lock(file, wait);
                    yield handle == 0 ? OptionalLong.empty() : OptionalLong.of(handle);
                }
                case OTHER ->
                        throw new IllegalStateException(
                                "The project's lock cannot be taken on this system ("
                                        + System.getProperty("os.name", "unknown")
                                        + "); only Linux and Windows are supported");
            };
        }

        static void release(final long token) throws IOException {
            switch (CURRENT) {
                case LINUX -> LinuxFiles.unlock((int) token);
                case WINDOWS -> WindowsFiles.unlock(token);
                case OTHER -> throw new IllegalStateException("No lock is taken on this system");
            }
        }
    }
}
