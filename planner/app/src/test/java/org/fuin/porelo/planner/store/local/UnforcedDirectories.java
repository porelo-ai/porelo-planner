package org.fuin.porelo.planner.store.local;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.files.DiskForce;
import org.fuin.porelo.planner.store.files.PrivateFiles;

/** A disk that takes no directory while a test says so, under the choices of items directories. */
public final class UnforcedDirectories extends DiskForce {

    /** Whether a directory cannot be forced. */
    public boolean fails;

    /** The number of the force from which on every one fails, or 0 for none. */
    public int failsFrom;

    /** How often a directory was to be forced. */
    public int forced;

    /**
     * The choices kept over this disk.
     *
     * @param environment names the state directory
     * @return the choices
     */
    public ItemsDirectories itemsDirectories(final Map<String, String> environment) {
        return new ItemsDirectories(PrivateFiles.ofSystem(), environment, "", this);
    }

    /**
     * A local store over this disk.
     *
     * @param items the project's items directory
     * @param project the project
     * @param read runs before each read of the project's files
     * @return the store
     */
    public LocalDirectoryStore store(
            final Path items, final TrackedProject project, final Runnable read) {
        return new LocalDirectoryStore(
                items,
                items,
                PrivateFiles.ofSystem(),
                project,
                () -> {
                    read.run();
                    return project;
                },
                Clock.systemUTC(),
                Duration.ofSeconds(10),
                message -> {},
                this);
    }

    @Override
    public void directory(final Path directory) throws IOException {
        forced++;
        if (fails || failsFrom > 0 && forced >= failsFrom) {
            throw new IOException("the disk takes no directory");
        }
        super.directory(directory);
    }
}
