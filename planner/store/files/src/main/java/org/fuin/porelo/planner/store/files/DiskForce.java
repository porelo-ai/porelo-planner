package org.fuin.porelo.planner.store.files;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * The two steps that let a written file survive a power cut: its contents are forced before it is
 * moved into place, and its directory's entries after the move.
 */
public class DiskForce {

    /** The system's own steps. */
    public DiskForce() {}

    /**
     * Forces a written file's contents to the disk.
     *
     * @param file the file, never followed through a link
     * @throws IOException when it fails
     */
    public void file(final Path file) throws IOException {
        force(file, StandardOpenOption.WRITE);
    }

    /**
     * Forces a directory's entries to the disk: the files made in it, moved into it and removed.
     *
     * @param directory the directory, never followed through a link
     * @throws IOException when it fails
     */
    public void directory(final Path directory) throws IOException {
        force(directory, StandardOpenOption.READ);
    }

    private static void force(final Path path, final StandardOpenOption way) throws IOException {
        try (FileChannel channel = FileChannel.open(path, way, LinkOption.NOFOLLOW_LINKS)) {
            channel.force(true);
        }
    }
}
