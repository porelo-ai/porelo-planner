package org.fuin.porelo.planner.app;

import java.time.Duration;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.git.LogText;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Opens the kept projects when the planner starts, each on its own virtual thread, and follows each
 * with no window, so its board is read and polled before any window asks for it. A project whose
 * open meets a locked vault, an unreachable remote or a busy store is tried again after a pause
 * until it opens; one removed or given anew meanwhile is left to that call; any other failure is
 * logged and the project is not opened.
 */
final class GivenProjectsStart {

    private static final Logger LOG = LoggerFactory.getLogger(GivenProjectsStart.class);

    private final GivenProjects kept;

    private final Projects projects;

    private final ChangesRegistry changes;

    private final Duration pause;

    /**
     * Makes the start.
     *
     * @param kept the kept projects
     * @param projects the registry they are given to
     * @param changes follows each project opened
     * @param pause the pause before a project whose open failed for now is tried again
     */
    GivenProjectsStart(
            final GivenProjects kept,
            final Projects projects,
            final ChangesRegistry changes,
            final Duration pause) {
        this.kept = kept;
        this.projects = projects;
        this.changes = changes;
        this.pause = pause;
    }

    /**
     * Reads the file and starts opening each project; a file refused opens none and says why.
     *
     * @return the threads started, one per project
     */
    java.util.List<Thread> start() {
        final GivenProjects.Read read = kept.read();
        if (read.refused() != null) {
            LOG.warn("No kept project is opened: {}", read.refused());
            return java.util.List.of();
        }
        return read.projects().stream()
                .map(
                        project ->
                                Thread.ofVirtual()
                                        .name("kept-project")
                                        .start(() -> opened(project)))
                .toList();
    }

    /** Opens one kept project, trying again while its failure is one that passes. */
    void opened(final GivenProjects.Project project) {
        final String name = project.name();
        @Nullable String said = null;
        while (true) {
            if (!stillKept(project)) {
                // Removed, or given anew by a window, which opened it itself.
                return;
            }
            try {
                if (!projects.known(name)) {
                    projects.put(name, project.repository(), project.branch());
                }
                changes.keep(name);
                LOG.info("Kept project {} is opened and followed", LogText.of(name));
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
            } catch (final IllegalStateException stopping) {
                // The planner stops.
                return;
            } catch (final RuntimeException e) {
                LOG.warn(
                        "Kept project {} is not opened: {} {}",
                        LogText.of(name),
                        e.getClass().getSimpleName(),
                        LogText.of(String.valueOf(e.getMessage())));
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

    private boolean stillKept(final GivenProjects.Project project) {
        return kept.read().projects().contains(project);
    }
}
