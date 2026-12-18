package org.fuin.porelo.planner.store.git;

import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * A project's own repository as the opener needs it: whether it moved, fetching it, and its files
 * at a commit.
 */
public interface Remote {

    /**
     * Asks a repository's remote for its branch's commit, without fetching anything.
     *
     * @param repository the repository's name
     * @param url its clone URL
     * @param branch its branch, or {@code null} for the remote's default
     * @return the commit id
     */
    String head(String repository, CloneUrl url, @Nullable String branch);

    /**
     * A branch's commit and the remote's default branch's commit, the one its {@code HEAD} names.
     *
     * @param branch the branch's commit
     * @param defaults the default branch's commit, or null when the remote names none
     */
    record Heads(String branch, @Nullable String defaults) {}

    /**
     * Asks a repository's remote for a branch's commit and its default branch's commit in one call,
     * without fetching anything, so the person's login is asked for once.
     *
     * @param repository the repository's name
     * @param url its clone URL
     * @param branch the branch
     * @return both commit ids, the default branch's null when the remote names none
     */
    default Heads heads(final String repository, final CloneUrl url, final String branch) {
        return new Heads(head(repository, url, branch), head(repository, url, null));
    }

    /**
     * Fetches a repository's branch into the planner's own clone.
     *
     * @param repository the repository's name
     * @param url its clone URL
     * @param branch its branch, or {@code null} for the remote's default
     * @return the commit id fetched
     */
    String fetch(String repository, CloneUrl url, @Nullable String branch);

    /**
     * Fetches a repository's branch to read the project's file as a project is opened.
     *
     * @param repository the repository's name
     * @param url its clone URL
     * @param branch its branch, or {@code null} for the remote's default
     * @return the commit id fetched
     */
    default String fetchToOpen(
            final String repository, final CloneUrl url, final @Nullable String branch) {
        return fetch(repository, url, branch);
    }

    /**
     * Fetches the remote's default branch into the planner's own clone, beside the branch the
     * project is read from and without moving it: a file that says what a task may do counts only
     * from the default branch, where only a person lets a change in.
     *
     * @param repository the repository's name
     * @param url its clone URL
     * @return the default branch's commit id
     * @throws GitFailure when the remote names no default branch or the fetch fails
     */
    default String fetchDefault(final String repository, final CloneUrl url) {
        throw new UnsupportedOperationException("This remote reads no default branch");
    }

    /**
     * Answers whether {@link #fetchDefault} checks the remote's default branch; a remote read as
     * last opened answers the branch as it was last fetched and says false.
     *
     * @return true when the default branch is checked at each call
     */
    default boolean checksDefault() {
        return true;
    }

    /**
     * Reads a file of a fetched commit.
     *
     * @param repository the repository's name
     * @param commit the commit id
     * @param path the file's path in the repository
     * @return its text, or empty when the commit has no such file
     */
    Optional<String> read(String repository, String commit, String path);
}
