package org.fuin.porelo.planner.store.files;

import java.io.IOException;
import java.time.Instant;
import java.util.List;

/**
 * The few file steps the plan's store takes, each one a point where a crash may stop it; the
 * system's own calls in the planner, a model of what survives a crash in the tests.
 */
interface PlanDisk {

    /**
     * The names of the regular files in the directory.
     *
     * @return the names
     * @throws IOException when the directory cannot be listed
     */
    List<String> list() throws IOException;

    /**
     * Whether a file of that name exists.
     *
     * @param name the file's name
     * @return whether it exists
     * @throws IOException when it cannot be checked
     */
    boolean exists(String name) throws IOException;

    /**
     * A file's bytes, read only once it is the account's own, alone, and at most {@code most}.
     *
     * @param name the file's name
     * @param most the most bytes it may hold
     * @return the bytes
     * @throws IOException when it cannot be read, is not the account's own or is larger
     */
    byte[] read(String name, int most) throws IOException;

    /**
     * A file's size.
     *
     * @param name the file's name
     * @return its size
     * @throws IOException when it cannot be read
     */
    long size(String name) throws IOException;

    /**
     * When a file was last written.
     *
     * @param name the file's name
     * @return the time
     * @throws IOException when it cannot be read
     */
    Instant modified(String name) throws IOException;

    /**
     * Writes bytes at a file's end with one write, making it owner-only when it is new.
     *
     * @param name the file's name
     * @param bytes the bytes
     * @throws IOException when the write fails, possibly after part of it
     */
    void append(String name, byte[] bytes) throws IOException;

    /**
     * Forces a file's contents to the disk.
     *
     * @param name the file's name
     * @throws IOException when it fails
     */
    void force(String name) throws IOException;

    /**
     * Cuts a file back to a length.
     *
     * @param name the file's name
     * @param length the length kept
     * @throws IOException when it fails
     */
    void truncate(String name, long length) throws IOException;

    /**
     * Writes a new owner-only file whole and forces it, then puts it in place of {@code name}.
     *
     * @param name the file it replaces
     * @param bytes the new contents
     * @throws IOException when a step fails; the file it replaces is then unchanged
     */
    void replace(String name, byte[] bytes) throws IOException;

    /**
     * Removes a file.
     *
     * @param name the file's name
     * @throws IOException when it fails
     */
    void delete(String name) throws IOException;

    /**
     * Forces the directory's entries to the disk.
     *
     * @throws IOException when it fails
     */
    void forceDirectory() throws IOException;
}
