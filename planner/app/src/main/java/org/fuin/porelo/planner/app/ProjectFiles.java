package org.fuin.porelo.planner.app;

import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.planner.store.git.LogText;
import org.fuin.porelo.wire.LimitFactors;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Where the tracker keeps each project's saves: the project's private state directory, held by one
 * planner alone through a lock file of its own, and the one time a stop leaves for what is being
 * written.
 */
final class ProjectFiles implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(ProjectFiles.class);

    /** The lock file that keeps a second planner off a project's saves. */
    static final String LOCK = "saves.lock";

    /**
     * How long a close waits for the saves being written, and a stop of the planner for every one
     * of them; the factor {@code services} shortens it and never lengthens it. It ends 15 s before
     * systemd's fixed wait of 90 s for the planner, so the planner says which save it leaves begun
     * and closes its files before it would be killed.
     */
    static final Duration DRAIN = Duration.ofSeconds(75);

    private final Map<String, String> environment;

    private final boolean memory;

    private final PrivateFiles files;

    /** A state directory given instead of the account's, or empty. */
    private final String base;

    private final Duration drain;

    private final Map<String, Held> held = new ConcurrentHashMap<>();

    private volatile @Nullable Long endsAt;

    /** One project's directory and the lock on it. */
    private record Held(Path directory, FileChannel channel, FileLock lock) {}

    /**
     * Keeps the projects' files.
     *
     * @param environment the planner's environment
     * @param memory whether nothing is kept on disk, as in the mock mode
     * @param files the platform's private files
     * @param drain how long a close waits for the saves being written
     * @param base a state directory given instead of the account's; empty for none
     */
    ProjectFiles(
            final Map<String, String> environment,
            final boolean memory,
            final PrivateFiles files,
            final Duration drain,
            final String base) {
        this.environment = Map.copyOf(environment);
        this.memory = memory;
        this.files = files;
        this.drain = drain;
        this.base = base;
    }

    /** Keeps nothing on disk. */
    static ProjectFiles inMemory() {
        return new ProjectFiles(Map.of(), true, PrivateFiles.ofSystem(), DRAIN, "");
    }

    /** {@link #DRAIN} under the planner's factors, never longer. */
    static Duration drain(final LimitFactors limits) {
        final Duration scaled = limits.services(DRAIN);
        return scaled.compareTo(DRAIN) < 0 ? scaled : DRAIN;
    }

    /** Whether the saves are kept on disk. */
    boolean durable() {
        return !memory;
    }

    /**
     * Takes a project's directory for this planner alone, until {@link #letGo}; one held already
     * stays held.
     *
     * @param project the project's name, already checked
     * @param repository its own repository's clone URL
     * @param branch the own repository's branch, or null
     * @return where its saves are kept
     * @throws WorkRefusal {@code SavesUnavailable} when another planner holds it, or it is refused
     */
    synchronized ProjectQueues.Place hold(
            final String project, final String repository, final @Nullable String branch) {
        if (memory) {
            throw new IllegalStateException("Nothing is kept on disk.");
        }
        // Asked only once its queue from before drained.
        kept.remove(project);
        Held known = held.get(project);
        if (known == null) {
            known = taken(project);
            held.put(project, known);
        }
        return new ProjectQueues.Place(
                environment, known.directory(), project, repository, branch, files);
    }

    private Held taken(final String project) {
        try {
            final Path directory = directory(files, environment, base, project);
            final FileChannel channel = lockFile(files, directory, LOCK);
            try {
                final @Nullable FileLock lock = channel.tryLock();
                if (lock != null) {
                    return new Held(directory, channel, lock);
                }
            } catch (final OverlappingFileLockException inThisProcess) {
                // Held by another registry of this process: refused as another planner's.
                LOG.debug("The lock is held in this process");
            } catch (final IOException failed) {
                channel.close();
                throw failed;
            }
            channel.close();
        } catch (final IOException
                | IllegalArgumentException
                | UnsupportedOperationException failed) {
            throw refused(project, "The directory of its saves cannot be taken", failed);
        }
        throw WorkRefusal.savesUnavailable(
                project, "Another planner holds the saves of " + project + ".", true);
    }

    private WorkRefusal refused(final String project, final String step, final Exception failed) {
        final @Nullable String words = failed.getMessage();
        final String why =
                LocalPaths.of(environment)
                        .relative(
                                step
                                        + ": "
                                        + (words == null || words.isBlank()
                                                ? failed.getClass().getSimpleName()
                                                : words));
        LOG.warn("The saves of project {} are unavailable: {}", LogText.of(project), why);
        return WorkRefusal.savesUnavailable(project, why, true);
    }

    /** Lets go of a project's directory, with no save of it that can still run. */
    synchronized void letGo(final String project) {
        final @Nullable Held known = held.remove(project);
        if (known == null) {
            return;
        }
        try {
            closed(known.lock()::close, known.channel()::close);
        } catch (final IOException failed) {
            LOG.warn(
                    "The lock on the saves of project {} was not let go: {}",
                    LogText.of(project),
                    LogText.of(String.valueOf(failed.getMessage())));
        }
    }

    /**
     * Keeps a project's directory until the planner ends: a command of it may still be at the
     * store, so no second planner may open its saves.
     *
     * @param project the project
     */
    synchronized void keep(final String project) {
        if (held.containsKey(project)) {
            kept.add(project);
        }
    }

    private final java.util.Set<String> kept = ConcurrentHashMap.newKeySet();

    /**
     * Begins the planner's stop: from now on all closes share the time given. A second call changes
     * nothing.
     *
     * @param within the time for every close in all
     */
    synchronized void ending(final Duration within) {
        if (endsAt == null) {
            endsAt = System.nanoTime() + within.toNanos();
        }
    }

    /** How long a close waits for the saves being written: in a stop, what is left of its time. */
    Duration drainBound() {
        final @Nullable Long end = endsAt;
        if (end == null) {
            return drain;
        }
        final Duration left = Duration.ofNanos(Math.max(0, end - System.nanoTime()));
        return left.compareTo(drain) < 0 ? left : drain;
    }

    /** Lets go of every directory but those kept until the planner ends. */
    @Override
    public void close() {
        for (final String project : List.copyOf(held.keySet())) {
            if (!kept.contains(project)) {
                letGo(project);
            }
        }
    }

    /**
     * A project's private state directory, made when missing.
     *
     * @param files the platform's private files
     * @param environment the planner's environment
     * @param base a state directory given instead of the account's; empty for none
     * @param project the project's name
     * @return the directory
     * @throws IOException when it is refused, saying why
     */
    static Path directory(
            final PrivateFiles files,
            final Map<String, String> environment,
            final String base,
            final String project)
            throws IOException {
        try {
            final List<String> steps = new ArrayList<>(files.steps(PrivateFiles.Kind.STATE));
            steps.add(project);
            return files.directories(
                    base.isBlank()
                            ? files.base(PrivateFiles.Kind.STATE, environment)
                            : Path.of(base),
                    true,
                    PrivateFiles.Kind.STATE,
                    steps);
        } catch (final IllegalStateException | UncheckedIOException refused) {
            throw new IOException(refused.getMessage(), refused);
        }
    }

    /**
     * Opens a lock file of a state directory, made when missing, once it is checked as the
     * account's own.
     *
     * @param files the platform's private files
     * @param directory the state directory
     * @param name the file's name, which survives every replacement of the files it guards
     * @return the channel its lock is taken on
     * @throws IOException when it is refused
     */
    static FileChannel lockFile(final PrivateFiles files, final Path directory, final String name)
            throws IOException {
        final Path path = directory.resolve(name);
        try {
            Files.createFile(path, files.ownerOnlyFile());
        } catch (final FileAlreadyExistsException exists) {
            LOG.debug("The lock file stands already");
        }
        try {
            files.requireOwnFile(path, true);
        } catch (final IllegalStateException | UncheckedIOException refused) {
            throw new IOException(refused.getMessage(), refused);
        }
        // A directory made here survives a crash only once its parent is forced too.
        forced(directory);
        final @Nullable Path parent = directory.getParent();
        if (parent != null) {
            forced(parent);
        }
        return FileChannel.open(path, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
    }

    private static void forced(final Path directory) throws IOException {
        try (FileChannel channel =
                FileChannel.open(directory, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            channel.force(true);
        }
    }

    /**
     * Closes a lock, then the channel it was taken on even when the lock's close failed, since an
     * open channel holds the lock until the process exits.
     *
     * @param lock closes the lock, or null for none
     * @param channel closes the channel, or null for none
     * @throws IOException the first failure
     */
    static void closed(final @Nullable Closeable lock, final @Nullable Closeable channel)
            throws IOException {
        @Nullable IOException failed = null;
        if (lock != null) {
            try {
                lock.close();
            } catch (final IOException refused) {
                failed = refused;
            }
        }
        if (channel != null) {
            try {
                channel.close();
            } catch (final IOException refused) {
                if (failed == null) {
                    failed = refused;
                } else {
                    failed.addSuppressed(refused);
                }
            }
        }
        if (failed != null) {
            throw failed;
        }
    }
}
