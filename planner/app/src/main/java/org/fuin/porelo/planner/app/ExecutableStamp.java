package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Optional;

/**
 * What identifies the executable a planner runs from, so that a replaced file is told from the same
 * one: its size and time, and its file key, which holds the device and inode on Linux.
 */
final class ExecutableStamp {

    private ExecutableStamp() {}

    /**
     * The stamp of the executable this process runs from.
     *
     * @return the stamp, empty while it cannot be read
     */
    static Optional<String> ofThisProcess() {
        return ProcessHandle.current().info().command().flatMap(ExecutableStamp::of);
    }

    /**
     * The stamp of the file a command names. The kernel names a replaced executable with a trailing
     * {@code (deleted)}, which is read as the file of that name now.
     *
     * @param command the path the process was started from
     * @return the stamp, empty while the file cannot be read
     */
    static Optional<String> of(final String command) {
        try {
            final Path file = Path.of(command.replaceFirst(" \\(deleted\\)$", ""));
            final BasicFileAttributes attributes =
                    Files.readAttributes(file, BasicFileAttributes.class);
            // The file key holds the device and inode on Linux, which a package that replaces the
            // file always changes, whatever size and time it gives the new one.
            return Optional.of(
                    attributes.size()
                            + " "
                            + attributes.lastModifiedTime().toMillis()
                            + " "
                            + attributes.fileKey());
        } catch (final IOException | RuntimeException unreadable) {
            return Optional.empty();
        }
    }
}
