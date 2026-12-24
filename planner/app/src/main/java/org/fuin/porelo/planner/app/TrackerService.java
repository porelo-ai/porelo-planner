package org.fuin.porelo.planner.app;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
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
     * and opens the project's store on it; the directory in use chosen again opens nothing.
     *
     * @param name the project's checked name
     * @param chosen the checked directory, or null for the default
     * @return where the project's stories and issues are kept now
     * @throws WorkRefusal {@code SavesUnavailable} saying nothing was saved when the choice cannot
     *     be kept, or that something may have been when the choice is kept and in use but may not
     *     survive a power cut; the same choice again then tries to make it last
     */
    public Tracker setItemsDirectory(final String name, final @Nullable Path chosen) {
        final ItemsDirectories.Kept now = directories.kept(name);
        final boolean same =
                chosen == null
                        ? now instanceof ItemsDirectories.Default
                        : now.equals(new ItemsDirectories.Chosen(chosen));
        final AtomicBoolean lasts = new AtomicBoolean(true);
        if (same) {
            lasts.set(forced(name));
        } else {
            projects.reopen(name, () -> lasts.set(keep(name, chosen)));
            LOG.info(
                    "Project {} keeps its items in {}",
                    LogText.of(name),
                    chosen == null ? "its default directory" : "a directory the person chose");
        }
        if (!lasts.get()) {
            // Told only now, so the store is open on the directory the kept choice names.
            throw WorkRefusal.savesUnavailable(
                    name,
                    "The choice of directory is in use but may not survive a power cut, since the"
                            + " planner's state directory could not be forced to the disk.",
                    false);
        }
        final PlanningStore opened = projects.store(name);
        final Tracker tracker = opened.tracker();
        if (tracker.items() == null) {
            // The store's directories are refused, the default too: its read says why.
            opened.board();
        }
        return tracker;
    }

    /** Forces the choice kept before again; whether it survives a power cut now. */
    private boolean forced(final String name) {
        try {
            directories.force(name);
            return true;
        } catch (final UncheckedIOException | IllegalStateException e) {
            return false;
        }
    }

    /**
     * Keeps the choice, or refuses the call with the project as it was.
     *
     * @return whether the choice kept survives a power cut
     */
    private boolean keep(final String name, final @Nullable Path chosen) {
        try {
            directories.keep(name, chosen);
            return true;
        } catch (final ItemsDirectories.NotForced e) {
            return false;
        } catch (final UncheckedIOException | IllegalStateException e) {
            // The words name paths, which may name the person's account.
            throw WorkRefusal.savesUnavailable(
                    name,
                    "The choice of directory cannot be kept in the planner's state directory.",
                    true);
        }
    }
}
