package org.fuin.porelo.planner.app;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.git.LogText;
import org.fuin.porelo.planner.store.git.PoreloProgram;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Opens the kept projects when the planner starts, each on its own virtual thread, and follows each
 * with no window, so its board is read and polled before any window asks for it. A project whose
 * open meets a locked vault, an unreachable remote or a busy store is tried again after a pause
 * until it opens; one removed or given anew meanwhile is left to that call; any other failure is
 * logged and the project is not opened. Once stopped it opens no project.
 */
final class GivenProjectsStart {

    private static final Logger LOG = LoggerFactory.getLogger(GivenProjectsStart.class);

    /** How long a stop waits for the opens under way, before the factor {@code machines}. */
    static final Duration STOP_WAIT = Duration.ofSeconds(5);

    private final GivenProjects kept;

    private final Projects projects;

    private final ChangesRegistry changes;

    private final Duration pause;

    private final Duration stopWait;

    /** The threads started, guarded by this start. */
    private final List<Thread> threads = new ArrayList<>();

    private volatile boolean stopped;

    /**
     * Makes the start.
     *
     * @param kept the kept projects
     * @param projects the registry they are given to
     * @param changes follows each project opened
     * @param pause the pause before a project whose open failed for now is tried again
     * @param stopWait how long a stop waits in all for the opens under way
     */
    GivenProjectsStart(
            final GivenProjects kept,
            final Projects projects,
            final ChangesRegistry changes,
            final Duration pause,
            final Duration stopWait) {
        this.kept = kept;
        this.projects = projects;
        this.changes = changes;
        this.pause = pause;
        this.stopWait = stopWait;
    }

    /**
     * Reads the file and starts opening each project; a file refused opens none and says why.
     *
     * @return the threads started, one per project
     */
    synchronized List<Thread> start() {
        if (stopped) {
            return List.of();
        }
        final GivenProjects.Read read = kept.read();
        if (read.refused() != null) {
            LOG.warn("No kept project is opened: {}", read.refused());
            return List.of();
        }
        final List<Thread> started =
                read.projects().stream()
                        .map(
                                project ->
                                        Thread.ofVirtual()
                                                .name("kept-project")
                                                .start(() -> opened(project)))
                        .toList();
        threads.addAll(started);
        return started;
    }

    /**
     * Ends the opening before the registry and the work record close: no project is opened from now
     * on, a pause ends at once, and an open under way is waited for, for the stop's wait in all;
     * one that outlasts it makes its project unknown again when it ends.
     */
    void stop() {
        final List<Thread> running;
        synchronized (this) {
            stopped = true;
            running = List.copyOf(threads);
        }
        running.forEach(Thread::interrupt);
        final long deadline = System.nanoTime() + stopWait.toNanos();
        for (final Thread thread : running) {
            final long left = deadline - System.nanoTime();
            if (left <= 0) {
                return;
            }
            try {
                thread.join(Duration.ofNanos(left));
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** Opens one kept project, trying again while its failure is one that passes. */
    void opened(final GivenProjects.Project project) {
        final String name = project.name();
        @Nullable String said = null;
        while (!stopped) {
            try {
                // Not wanted once removed, or given anew by a window, which opened it itself.
                if (projects.openKept(
                        name,
                        project.repository(),
                        project.branch(),
                        () -> !stopped && kept.keeps(project),
                        () -> followed(name))) {
                    LOG.info("Kept project {} is opened and followed", LogText.of(name));
                }
                return;
            } catch (final StoreException.VaultLocked
                    | StoreException.Unreachable
                    | StoreException.Busy
                    | StoreException.Loading
                    | WorkRefusal e) {
                // Said once per kind of failure, so a vault locked for hours fills no log.
                final String kind = e.getClass().getSimpleName();
                if (!kind.equals(said)) {
                    said = kind;
                    LOG.info(
                            "Kept project {} is not opened yet ({}); it is tried again every {} s",
                            LogText.of(name),
                            kind,
                            pause.toSeconds());
                }
            } catch (final RuntimeException e) {
                if (stopped && e instanceof IllegalStateException) {
                    return;
                }
                LOG.warn(
                        "Kept project {} is not opened: {} {}",
                        LogText.of(name),
                        e.getClass().getSimpleName(),
                        LogText.of(PoreloProgram.scrubbed(String.valueOf(e.getMessage()))));
                return;
            }
            if (stopped) {
                // The open may have taken the stop's interrupt, which then ends no pause.
                return;
            }
            try {
                Thread.sleep(pause);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** Follows a project just opened, unless the planner stops, which leaves none open. */
    private void followed(final String name) {
        if (stopped) {
            throw new IllegalStateException("The planner is stopping");
        }
        changes.keep(name);
    }
}
