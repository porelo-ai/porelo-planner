package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Map;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Removes the {@code projects.json} an earlier planner kept in its state directory: Porelo's list
 * is the only source of the projects now, and a file left behind would only mislead a person who
 * finds it.
 */
final class LeftoverProjects {

    /** The file's name in the state directory. */
    static final String FILE = "projects.json";

    private static final Logger LOG = LoggerFactory.getLogger(LeftoverProjects.class);

    private LeftoverProjects() {}

    /**
     * Deletes the file once, if it is there and is the account's own.
     *
     * @param files the planner's private files
     * @param environment the planner's environment
     * @param base a base for the state directory instead of the platform's, or blank
     * @return whether a file was deleted
     */
    static boolean remove(
            final PrivateFiles files, final Map<String, String> environment, final String base) {
        final Path directory =
                files.directories(
                        base.isBlank()
                                ? files.base(PrivateFiles.Kind.STATE, environment)
                                : Path.of(base),
                        true,
                        PrivateFiles.Kind.STATE,
                        files.steps(PrivateFiles.Kind.STATE));
        final Path file = directory.resolve(FILE);
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        try {
            files.requireOwnFile(file, false);
            Files.delete(file);
        } catch (final IllegalStateException refused) {
            // Nothing reads it, so a file that is not the account's own is left where it lies.
            LOG.warn(
                    "The projects file an earlier planner left is not this account's own file, left");
            return false;
        } catch (final IOException e) {
            throw new UncheckedIOException(
                    "The projects file an earlier planner left did not go", e);
        }
        LOG.info("The projects file an earlier planner left in its state directory is deleted");
        return true;
    }
}
