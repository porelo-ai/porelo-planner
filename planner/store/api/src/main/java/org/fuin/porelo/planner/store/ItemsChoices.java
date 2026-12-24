package org.fuin.porelo.planner.store;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import org.jspecify.annotations.Nullable;

/** The directory the person chose for each local project's stories and issues. */
public interface ItemsChoices {

    /** A project's kept choice. */
    sealed interface Kept {}

    /** No directory was chosen: the default is used. */
    record Default() implements Kept {}

    /**
     * A directory was chosen.
     *
     * @param directory the directory, absolute and in its plain form
     */
    record Chosen(Path directory) implements Kept {}

    /**
     * The kept choice cannot be read, so no directory is used, the default neither; the window is
     * told that the planner did not write it.
     *
     * @param reason why, in fixed words for the log
     */
    record Unusable(String reason) implements Kept {}

    /** A choice stands in its file, but its directory could not be forced to the disk. */
    final class NotForced extends UncheckedIOException {

        private static final long serialVersionUID = 1L;

        /**
         * Tells it.
         *
         * @param cause why it could not be forced
         */
        public NotForced(final IOException cause) {
            super("The choice of directory is kept but may not survive a power cut", cause);
        }
    }

    /**
     * Reads a project's kept choice.
     *
     * @param project the project's name
     * @return the choice
     */
    Kept kept(String project);

    /**
     * Keeps a project's choice, replacing the one before at once, or drops it for the default.
     *
     * @param project the project's name
     * @param directory the directory, checked by {@link #checked}, or null for the default
     * @throws NotForced when the choice stands but may not survive a power cut
     * @throws UncheckedIOException when it cannot be written; the choice before stands
     * @throws IllegalStateException when the state directory is not the account's alone
     */
    void keep(String project, @Nullable Path directory);

    /**
     * Forces a choice kept before to the disk again, for one whose {@link #keep} could not.
     *
     * @param project the project's name
     * @throws NotForced when it cannot be forced; the choice stands
     * @throws IllegalStateException when the state directory is not the account's alone
     */
    void force(String project);

    /**
     * Checks a directory the person chose: a text of the shape {@link
     * ItemsDirectoryShape#shapeFault} takes, that exists, is a directory, is reached through no
     * link and is the account's alone. It is never made.
     *
     * @param text the directory as the window sent it
     * @return the directory
     * @throws StoreException.ItemsDirectoryRefused naming it when it is such a path but cannot be
     *     used, or naming none when it is no such path
     */
    Path checked(String text);
}
