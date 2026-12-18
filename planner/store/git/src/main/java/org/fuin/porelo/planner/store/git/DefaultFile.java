package org.fuin.porelo.planner.store.git;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * One more file of a tracked project's own repository, read beside the files that shape its board:
 * it counts from the default branch alone, where a person lets a change in, and nothing about it
 * refuses the project. What the file means is its reader's to say.
 *
 * @param repositories the names of the project's repositories, its own first
 * @param text the file's text, or null when the default branch holds no such file or it could not
 *     be read
 * @param failure why the default branch or the file could not be read, free of paths and
 *     credentials, or null when it was
 * @param checked whether the remote was asked for the default branch; false for a project read as
 *     last opened from another branch, whose default branch may have moved since
 */
public record DefaultFile(
        List<String> repositories,
        @Nullable String text,
        @Nullable String failure,
        boolean checked) {

    /** Copies the list and refuses a text beside a failure. */
    public DefaultFile {
        repositories = List.copyOf(repositories);
        if (text != null && failure != null) {
            throw new IllegalArgumentException("A file that could not be read has no text");
        }
    }
}
