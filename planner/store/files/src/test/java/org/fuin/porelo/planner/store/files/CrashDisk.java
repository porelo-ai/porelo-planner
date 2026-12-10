package org.fuin.porelo.planner.store.files;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A directory in memory that keeps through a crash only what was forced: a file's contents once the
 * file was forced, a name once the directory was forced. A crash may also keep half of what was
 * written and not forced, as a torn write does. It stops at a given step, and may leave out the
 * forces of one kind to show that each is needed.
 */
final class CrashDisk implements PlanDisk {

    /** Thrown where the disk was told to stop, as a crash of the process or machine. */
    static final class Crash extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Crash(final int step) {
            super("crash before step " + step);
        }
    }

    /** One file's contents, as written and as forced. */
    private static final class Inode {
        byte[] data = new byte[0];
        byte[] synced = new byte[0];
        Instant modified;

        Inode(final Instant modified) {
            this.modified = modified;
        }
    }

    private Map<String, Inode> live = new HashMap<>();
    private Map<String, Inode> durable = new HashMap<>();
    private final Set<String> skipped = new HashSet<>();
    private final List<String> forces = new ArrayList<>();
    private Instant now = Instant.parse("2026-01-01T00:00:00Z");
    private int step;
    private int crashAt = Integer.MAX_VALUE;
    private boolean full;
    private String lastWritten = "";

    /** Stops before the given step, counted from 1 over every step that changes something. */
    void crashAt(final int at) {
        crashAt = at;
        step = 0;
    }

    /** Leaves out every force of a kind, as {@link #forces} names it. */
    void skip(final String kind) {
        skipped.add(kind);
    }

    /** Answers every append with a full disk, after writing half of it. */
    void full(final boolean isFull) {
        full = isFull;
    }

    /** Moves the clock on. */
    void advance(final java.time.Duration by) {
        now = now.plus(by);
    }

    /** The steps taken since the last {@link #crashAt}. */
    int steps() {
        return step;
    }

    /** The kinds of force asked for so far. */
    Set<String> forceKinds() {
        return new HashSet<>(forces);
    }

    /**
     * What survives a crash: the forced names with their forced contents, and, when torn, half of
     * what each file holds beyond its forced contents.
     */
    void crash(final boolean torn) {
        crash(torn, false);
    }

    /**
     * A crash of the process alone: everything written stays readable, and only what was forced
     * survives a later crash of the machine.
     */
    void processCrash() {
        crashAt = Integer.MAX_VALUE;
        step = 0;
        full = false;
    }

    /**
     * What survives a crash, where the names removed since the last force of the directory may be
     * gone while those added or replaced are not, as a file system may order them.
     */
    void crash(final boolean torn, final boolean deletesFirst) {
        if (deletesFirst) {
            durable.keySet().removeIf(name -> !live.containsKey(name));
        }
        final Map<String, Inode> after = new HashMap<>();
        final Set<Inode> seen = new HashSet<>();
        durable.forEach(
                (name, inode) -> {
                    if (seen.add(inode)) {
                        final byte[] kept;
                        if (torn
                                && inode.data.length > inode.synced.length
                                && startsWith(inode.data, inode.synced)) {
                            final int half =
                                    inode.synced.length
                                            + (inode.data.length - inode.synced.length) / 2;
                            kept = Arrays.copyOf(inode.data, half);
                        } else {
                            kept = inode.synced;
                        }
                        inode.data = kept.clone();
                        inode.synced = kept.clone();
                    }
                    after.put(name, inode);
                });
        live = new HashMap<>(after);
        durable = new HashMap<>(after);
        crashAt = Integer.MAX_VALUE;
        step = 0;
        full = false;
    }

    /** A file's contents as they stand, or null. */
    byte[] contents(final String name) {
        final Inode inode = live.get(name);
        return inode == null ? null : inode.data.clone();
    }

    /** Puts a file in place as if it had always been there, forced. */
    void plant(final String name, final byte[] bytes) {
        final Inode inode = new Inode(now);
        inode.data = bytes.clone();
        inode.synced = bytes.clone();
        live.put(name, inode);
        durable.put(name, inode);
    }

    private void next() {
        step++;
        if (step >= crashAt) {
            throw new Crash(step);
        }
    }

    @Override
    public List<String> list() {
        return new ArrayList<>(live.keySet());
    }

    @Override
    public boolean exists(final String name) {
        return live.containsKey(name);
    }

    @Override
    public byte[] read(final String name, final int most) throws IOException {
        final Inode inode = found(name);
        if (inode.data.length > most) {
            throw new IOException(name + " is larger than " + most);
        }
        return inode.data.clone();
    }

    @Override
    public long size(final String name) throws IOException {
        return found(name).data.length;
    }

    @Override
    public Instant modified(final String name) throws IOException {
        return found(name).modified;
    }

    @Override
    public void append(final String name, final byte[] bytes) throws IOException {
        next();
        Inode inode = live.get(name);
        if (inode == null) {
            inode = new Inode(now);
            live.put(name, inode);
        }
        final int written = full ? bytes.length / 2 : bytes.length;
        final byte[] grown = Arrays.copyOf(inode.data, inode.data.length + written);
        System.arraycopy(bytes, 0, grown, inode.data.length, written);
        inode.data = grown;
        inode.modified = now;
        lastWritten = "append " + kind(name);
        if (full) {
            throw new IOException("No space left on device");
        }
    }

    @Override
    public void force(final String name) throws IOException {
        next();
        final String kind = "force " + kind(name);
        forces.add(kind);
        if (!skipped.contains(kind)) {
            final Inode inode = found(name);
            inode.synced = inode.data.clone();
        }
    }

    @Override
    public void truncate(final String name, final long length) throws IOException {
        next();
        final Inode inode = found(name);
        inode.data = Arrays.copyOf(inode.data, (int) length);
        inode.synced = inode.data.clone();
        inode.modified = now;
    }

    @Override
    public void replace(final String name, final byte[] bytes) throws IOException {
        next();

        final Inode inode = new Inode(now);
        inode.data = bytes.clone();
        final String kind = "force new " + kind(name);
        forces.add(kind);
        if (!skipped.contains(kind)) {
            inode.synced = bytes.clone();
        }
        next();
        live.put(name, inode);
        lastWritten = "replace " + kind(name);
    }

    @Override
    public void delete(final String name) throws IOException {
        next();
        found(name);
        live.remove(name);
        lastWritten = "delete " + kind(name);
    }

    @Override
    public void forceDirectory() throws IOException {
        next();
        final String kind = "directory after " + lastWritten;
        forces.add(kind);
        if (!skipped.contains(kind)) {
            durable = new HashMap<>(live);
        }
    }

    private Inode found(final String name) throws IOException {
        final Inode inode = live.get(name);
        if (inode == null) {
            throw new IOException("No such file " + name);
        }
        return inode;
    }

    private static String kind(final String name) {
        return name.startsWith("events-") ? "events" : name;
    }

    private static boolean startsWith(final byte[] data, final byte[] prefix) {
        return Arrays.equals(data, 0, prefix.length, prefix, 0, prefix.length);
    }
}
