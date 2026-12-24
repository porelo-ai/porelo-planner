package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.fuin.porelo.planner.client.PlannerSockets;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.jspecify.annotations.Nullable;

/**
 * Where the planner listens: {@code porelo-planner/planner.sock} for the person and {@code
 * tasks.sock} for tasks, in the account's runtime directory, which only the account may enter.
 *
 * <p>One planner per account: it holds a lock on {@code planner.lock} beside the sockets for as
 * long as it runs, which the kernel lets go when it dies, so a socket found while holding the lock
 * is a dead planner's and is removed before the planner binds its own. The folder of the files in
 * transfer lies beside them and is emptied under the same lock.
 */
public final class SocketFolder implements AutoCloseable {

    /** The directory under the runtime directory. */
    static final String DIRECTORY = "porelo-planner";

    /** The person's socket. */
    static final String PLANNER = PlannerSockets.PLANNER;

    /** The tasks' socket. */
    static final String TASKS = PlannerSockets.TASKS;

    private static final String LOCK = "planner.lock";

    /** The lock files this process holds. */
    private static final Set<Path> HELD = ConcurrentHashMap.newKeySet();

    private final Path directory;

    private final Path lockFile;

    private final FileChannel lockChannel;

    private final FileLock lock;

    private @Nullable TransferFolder transfers;

    /** Deletes the sockets at the process's end, before Spring waits for the calls in flight. */
    private final Thread atEnd;

    /**
     * Set once {@link #close()} began, so the end's deletion never takes a later planner's sockets.
     */
    private boolean closed;

    private SocketFolder(
            final Path directory,
            final Path lockFile,
            final FileChannel lockChannel,
            final FileLock lock) {
        this.directory = directory;
        this.lockFile = lockFile;
        this.lockChannel = lockChannel;
        this.lock = lock;
        // A planner is given a few seconds after SIGTERM, then killed; the sockets go first, so a
        // killed planner leaves none a caller would wait on. Spring's own hook runs beside this
        // one.
        this.atEnd = Thread.ofPlatform().name("planner-sockets-end").unstarted(this::deleteAtEnd);
        try {
            Runtime.getRuntime().addShutdownHook(atEnd);
        } catch (final IllegalStateException ending) {
            // The process ends already; close deletes the file.
        }
    }

    private synchronized void deleteAtEnd() {
        if (closed) {
            return;
        }
        try {
            deleteSockets();
        } catch (final IOException | RuntimeException e) {
            // Close tries again, if Spring gets to it.
        }
    }

    /**
     * Checks the runtime directory and takes this account's one planner lock.
     *
     * @param runtimeDirectory The account's runtime directory, {@code XDG_RUNTIME_DIR}; may be
     *     empty when it is not set.
     * @return The folder, its lock held and no socket in it.
     * @throws IllegalStateException When the directory is not the account's alone, or a planner
     *     already runs.
     */
    public static SocketFolder open(final String runtimeDirectory) {
        return open(runtimeDirectory, Path.of("/run/user"), PrivateFiles.ofSystem());
    }

    /**
     * Checks the runtime directory and takes the lock with this platform's files.
     *
     * @param runtimeDirectory The account's runtime directory; may be empty when it is not set.
     * @param runUser Where the system makes each account's runtime directory, named by its uid.
     * @return The folder, its lock held and no socket in it.
     */
    static SocketFolder open(final String runtimeDirectory, final Path runUser) {
        return open(runtimeDirectory, runUser, PrivateFiles.ofSystem());
    }

    /**
     * Refuses the account's own runtime directory, so a planner started for tests is never found by
     * the person's own window.
     *
     * @param runtimeDirectory The runtime directory given; may be empty when it is not set.
     * @param runUser Where the system makes each account's runtime directory, named by its uid.
     * @throws IllegalStateException when none is given or it is the account's own
     */
    static void requireApartFromTheAccount(final String runtimeDirectory, final Path runUser) {
        final Path own;
        try {
            own = runUser.resolve(String.valueOf(ownUid()));
        } catch (IOException e) {
            throw new IllegalStateException("this account's uid cannot be read: " + e, e);
        }
        if (runtimeDirectory.isBlank() || same(Path.of(runtimeDirectory), own)) {
            throw new IllegalStateException(
                    "--mock needs a runtime directory of its own: XDG_RUNTIME_DIR is '"
                            + runtimeDirectory
                            + "', not one apart from "
                            + own);
        }
    }

    /**
     * The runtime directory in use, the account's own under {@code runUser} when none is set.
     *
     * @param runtimeDirectory The account's runtime directory; may be empty when it is not set.
     * @param runUser Where the system makes each account's runtime directory, named by its uid.
     * @return The directory, not yet checked.
     */
    static Path runtime(final String runtimeDirectory, final Path runUser) {
        final Path runtime;
        if (!runtimeDirectory.isBlank()) {
            runtime = Path.of(runtimeDirectory);
        } else {
            // The window reads the same place when XDG_RUNTIME_DIR is unset; the checks below
            // still hold for it.
            try {
                runtime = runUser.resolve(String.valueOf(ownUid()));
            } catch (IOException e) {
                throw new IllegalStateException("this account's uid cannot be read: " + e, e);
            }
        }
        if (!runtime.isAbsolute()) {
            throw new IllegalStateException(
                    "XDG_RUNTIME_DIR is '" + runtimeDirectory + "', not an absolute path");
        }
        return runtime;
    }

    /**
     * Checks the runtime directory and takes the lock, falling back to the account's own directory
     * under {@code runUser} when none is set.
     *
     * @param runtimeDirectory The account's runtime directory; may be empty when it is not set.
     * @param runUser Where the system makes each account's runtime directory, named by its uid.
     * @param files The platform's private files.
     * @return The folder, its lock held and no socket in it.
     */
    static SocketFolder open(
            final String runtimeDirectory, final Path runUser, final PrivateFiles files) {
        final Path runtime = runtime(runtimeDirectory, runUser);
        try {
            final Path directory =
                    files.directories(
                            runtime,
                            false,
                            PrivateFiles.Kind.RUNTIME,
                            files.steps(PrivateFiles.Kind.RUNTIME));
            checkLengths(directory);
            final Path lockFile = directory.resolve(LOCK);
            // A second channel on the lock file, even one closed at once, would let go of this
            // process's lock; so a start here is refused before it opens one.
            if (!HELD.add(lockFile)) {
                throw alreadyRuns(directory);
            }
            try {
                final FileChannel channel = openLock(lockFile, files);
                final FileLock lock = lockOrClose(channel);
                if (lock == null) {
                    throw alreadyRuns(directory);
                }
                final SocketFolder folder = new SocketFolder(directory, lockFile, channel, lock);
                try {
                    // Held, so a socket here is a dead planner's; gone before this one binds.
                    folder.deleteSockets();
                    folder.transfers = TransferFolder.open(directory, files);
                } catch (IOException | RuntimeException e) {
                    // A start that never began lets go of its lock and its hook, and deletes no
                    // more.
                    folder.release();
                    throw e;
                }
                return folder;
            } catch (IOException | RuntimeException e) {
                HELD.remove(lockFile);
                throw e;
            }
        } catch (IOException | RuntimeException e) {
            throw new IllegalStateException(
                    "the planner's runtime directory " + runtime + " cannot be used: " + e, e);
        }
    }

    /**
     * The person's socket.
     *
     * @return Its path.
     */
    Path planner() {
        return directory.resolve(PLANNER);
    }

    /**
     * The tasks' socket.
     *
     * @return Its path.
     */
    Path tasks() {
        return directory.resolve(TASKS);
    }

    /** The folder of the sockets. */
    Path path() {
        return directory;
    }

    /** The folder of the files in transfer, empty since this start took the lock. */
    TransferFolder transfers() {
        return Objects.requireNonNull(transfers, "transfers");
    }

    /** Refuses the start when a socket's path cannot be a socket's address, naming it. */
    private static void checkLengths(final Path directory) {
        for (final Path socket : List.of(directory.resolve(PLANNER), directory.resolve(TASKS))) {
            if (socket.toString().getBytes(StandardCharsets.UTF_8).length
                    > PlannerSockets.MOST_PATH) {
                throw new IllegalStateException(
                        "the planner's socket "
                                + socket
                                + " is longer than a socket's address holds ("
                                + PlannerSockets.MOST_PATH
                                + " bytes); start it with a shorter XDG_RUNTIME_DIR");
            }
        }
    }

    private void deleteSockets() throws IOException {
        Files.deleteIfExists(planner());
        Files.deleteIfExists(tasks());
    }

    /** Deletes the sockets while the lock is still held, then lets the lock go. */
    @Override
    public void close() {
        synchronized (this) {
            if (closed) {
                // The start's lock and the bean close one file; the first close lets it go.
                return;
            }
            closed = true;
        }
        try {
            Runtime.getRuntime().removeShutdownHook(atEnd);
        } catch (final IllegalStateException ending) {
            // The process ends; the hook runs or ran, and found the file closed or deleted it.
        }
        org.slf4j.LoggerFactory.getLogger(SocketFolder.class)
                .info("The planner ends; its sockets in {} are removed", directory);
        try {
            deleteSockets();
        } catch (IOException e) {
            throw new IllegalStateException(
                    "the planner's sockets in " + directory + " cannot be deleted: " + e, e);
        } finally {
            letGo();
        }
    }

    /** Lets go of the lock and the end hook of a start that never began; no socket is touched. */
    private void release() {
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
        }
        try {
            Runtime.getRuntime().removeShutdownHook(atEnd);
        } catch (final IllegalStateException ending) {
            // The process ends; the hook finds the folder closed.
        }
        letGo();
    }

    private void letGo() {
        try {
            lock.release();
            lockChannel.close();
        } catch (IOException e) {
            // The kernel lets the lock go when the process ends, which is about to happen.
        } finally {
            HELD.remove(lockFile);
        }
    }

    /**
     * Whether two paths name one directory: by the file system where both exist, so a link or
     * another spelling of the account's own directory is told for what it is.
     */
    private static boolean same(final Path given, final Path own) {
        final Path plain = given.toAbsolutePath().normalize();
        if (plain.equals(own)) {
            return true;
        }
        try {
            return Files.exists(plain) && Files.exists(own) && Files.isSameFile(plain, own);
        } catch (IOException e) {
            // Not told apart: refused as the account's own.
            return true;
        }
    }

    private static int ownUid() throws IOException {
        return (Integer) Files.getAttribute(Path.of("/proc/self"), "unix:uid");
    }

    private static AlreadyRuns alreadyRuns(final Path directory) {
        return new AlreadyRuns(
                "a planner already runs for this account; its sockets are in " + directory);
    }

    /** The refusal of a start while another planner holds the account's lock. */
    public static final class AlreadyRuns extends IllegalStateException {

        private static final long serialVersionUID = 1L;

        AlreadyRuns(final String message) {
            super(message);
        }
    }

    private static FileChannel openLock(final Path file, final PrivateFiles files)
            throws IOException {
        final FileChannel channel =
                FileChannel.open(
                        file,
                        Set.of(
                                StandardOpenOption.CREATE,
                                StandardOpenOption.WRITE,
                                LinkOption.NOFOLLOW_LINKS),
                        files.ownerOnlyFile());
        try {
            files.requireOwnFile(file, true);
            return channel;
        } catch (RuntimeException e) {
            channel.close();
            throw e;
        }
    }

    /** The lock, or {@code null} with the channel closed when another planner holds it. */
    private static @Nullable FileLock lockOrClose(final FileChannel channel) throws IOException {
        try {
            final FileLock lock = channel.tryLock();
            if (lock == null) {
                channel.close();
            }
            return lock;
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
    }
}
