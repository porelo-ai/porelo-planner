package org.fuin.porelo.planner.store.files;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttribute;
import java.util.List;
import java.util.Map;

/**
 * The planner's directories and files that only its account may read or change - the address file
 * with its token, the work record, the clones and the log - made and checked by owner and mode.
 */
public interface PrivateFiles {

    /**
     * The system's own.
     *
     * @return owner and mode, as Linux keeps files to one account
     */
    static PrivateFiles ofSystem() {
        return new PosixPrivateFiles();
    }

    /**
     * The base the planner's directories of a kind lie under, before any is made or checked.
     *
     * @param kind which of them
     * @param environment the planner's environment
     * @return an absolute path
     * @throws IllegalStateException when the environment names no absolute directory for it
     */
    Path base(Kind kind, Map<String, String> environment);

    /**
     * The steps below {@link #base} to the planner's own directory of a kind.
     *
     * @param kind which of them
     * @return the names: below {@code porelo-planner}, or for {@link Kind#LOGS} below {@code
     *     porelo}, which other parts of Porelo share
     */
    List<String> steps(Kind kind);

    /**
     * Checks the way to a base and makes each step below it the account's alone, or checks the one
     * already there; for {@link Kind#LOGS} only the last step must be the account's alone, and a
     * step above it, which other parts of Porelo share, is held only to the rules of a directory on
     * the way.
     *
     * @param base the base, absolute and in its plain form
     * @param create whether a missing base is made; otherwise it must exist
     * @param kind which of them, as the base of each kind is held to its own rule
     * @param steps the names below it, each made if missing
     * @return the deepest directory
     * @throws IllegalStateException when the base, a directory above it or a step could be read,
     *     changed or swapped by another account
     */
    Path directories(Path base, boolean create, Kind kind, List<String> steps);

    /**
     * The attributes a new file of the planner's own is made with, inside a directory of {@link
     * #directories}.
     *
     * @return the attributes; none where the directory's own entries are inherited
     */
    FileAttribute<?>[] ownerOnlyFile();

    /**
     * Refuses a file inside a directory of {@link #directories} that is a link or another
     * account's.
     *
     * @param file the file
     * @param alone whether it must also be closed to others and have one name only
     * @throws IllegalStateException when it is not the account's own
     */
    void requireOwnFile(Path file, boolean alone);

    /**
     * Checks an existing absolute directory and its ancestors without creating anything.
     *
     * @param directory the account's private directory, reached through no link
     * @throws IllegalStateException when it is missing, shared or reached through a link
     */
    default void requireExistingDirectory(final Path directory) {
        throw new IllegalStateException("Existing directory checks are not available");
    }

    /**
     * Reads an item a person placed in a checked private directory, judged on the file opened
     * itself, so the file read is the one judged: a regular file of the account's with one name,
     * never reached through a link and never waited on as a pipe.
     *
     * @param file the file
     * @param most the most bytes wanted; one more is read to tell a larger file
     * @return its bytes, at most {@code most + 1}
     * @throws java.nio.file.NoSuchFileException when it is gone
     * @throws IllegalStateException when it is a link, no regular file, another account's or has a
     *     second name
     * @throws IOException when it cannot be read
     */
    byte[] readItemFile(Path file, int most) throws IOException;

    /** The planner's kinds of private directories. */
    enum Kind {
        /** The address file and its lock, which the window reads. */
        RUNTIME,
        /** The local work record. */
        STATE,
        /** The clones. */
        CACHE,
        /** The local planning items. */
        DATA,
        /** The log, in the directory the window keeps its own log in. */
        LOGS
    }
}
