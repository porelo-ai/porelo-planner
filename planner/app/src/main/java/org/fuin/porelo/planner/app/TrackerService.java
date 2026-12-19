package org.fuin.porelo.planner.app;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Tracker;
import org.fuin.porelo.planner.store.git.LogText;
import org.fuin.porelo.planner.store.local.ItemsDirectories;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Where a local project's stories and issues are kept, a whole use case: the directory the person
 * chooses is checked, kept in the planner's own state on this computer, and the project's store is
 * opened anew on it. It knows no HTTP; every refusal is the core's or the store's.
 */
@Service
public class TrackerService {

    private static final Logger LOG = LoggerFactory.getLogger(TrackerService.class);

    private final BoardProjects projects;

    private final ItemsDirectories directories;

    /**
     * Makes the service.
     *
     * @param projects the projects the planner plans
     * @param directories the directories the person chose, by project
     */
    public TrackerService(final BoardProjects projects, final ItemsDirectories directories) {
        this.projects = projects;
        this.directories = directories;
    }

    /**
     * Refuses a project not kept locally, for which the planner keeps no directory.
     *
     * @param name the project's checked name
     * @throws WorkRefusal {@code NotOffered} for a project not kept locally
     */
    public void keepsItemsDirectory(final String name) {
        if (projects.store(name).tracker().kind() != Tracker.Kind.LOCAL) {
            throw WorkRefusal.notOffered(
                    name, "This planner keeps no directory for a project not kept locally.");
        }
    }

    /**
     * Checks a directory the person chose, keeping nothing.
     *
     * @param directory the directory as the person named it, or null for the default
     * @return the directory as it would be kept, or null for the default
     * @throws StoreException.ItemsDirectoryRefused when the directory cannot hold the items
     */
    public @Nullable Path checked(final @Nullable String directory) {
        return directory == null ? null : directories.checked(directory);
    }

    /**
     * Keeps the directory a local project's stories and issues are kept in, or the default again,
     * and opens the project's store on it; nothing is kept on a refusal, and the directory in use
     * chosen again changes nothing.
     *
     * @param name the project's checked name
     * @param chosen the checked directory, or null for the default
     * @return where the project's stories and issues are kept now
     */
    public Tracker setItemsDirectory(final String name, final @Nullable Path chosen) {
        final ItemsDirectories.Kept now = directories.kept(name);
        final boolean same =
                chosen == null
                        ? now instanceof ItemsDirectories.Default
                        : now.equals(new ItemsDirectories.Chosen(chosen));
        if (!same) {
            projects.reopen(name, () -> keep(name, chosen));
            LOG.info(
                    "Project {} keeps its items in {}",
                    LogText.of(name),
                    chosen == null ? "its default directory" : "a directory the person chose");
        }
        final PlanningStore opened = projects.store(name);
        final Tracker tracker = opened.tracker();
        if (tracker.items() == null) {
            // The store's directories are refused, the default too: its read says why.
            opened.board();
        }
        return tracker;
    }

    /** Keeps the choice, or refuses the call with the project as it was. */
    private void keep(final String name, final @Nullable Path chosen) {
        try {
            directories.keep(name, chosen);
        } catch (final UncheckedIOException | IllegalStateException e) {
            // The words name paths, which may name the person's account.
            throw WorkRefusal.savesUnavailable(
                    name,
                    "The choice of directory cannot be kept in the planner's state directory.",
                    true);
        }
    }
}
