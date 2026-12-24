package org.fuin.porelo.planner.store.local;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import org.fuin.porelo.planner.store.files.DiskForce;
import org.fuin.porelo.planner.store.files.PrivateFiles;

/** A disk that takes no directory while a test says so, under the choices of items directories. */
public final class UnforcedDirectories extends DiskForce {

    /** Whether a directory cannot be forced. */
    public boolean fails;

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

    @Override
    public void directory(final Path directory) throws IOException {
        forced++;
        if (fails) {
            throw new IOException("the disk takes no directory");
        }
        super.directory(directory);
    }
}
