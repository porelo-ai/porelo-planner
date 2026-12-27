package org.fuin.porelo.planner.store;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Orders the saves of one project by the names they write and read, in the order they came. A save
 * waits or runs: it starts when no save that came earlier and has not ended, and no running save,
 * shares a name with it that one of the two writes; two that only read a name may run together.
 *
 * <p>A save keeps its place from its admission to its end, also while it runs, so one that stops
 * running waits where it stood. A waiting save holds back only those that came after it; therefore
 * the earliest save waits for running ones alone, and every sequence ends.
 *
 * <p>The table has no thread, no clock and no input or output: names and times are given to it, and
 * whoever waits asks it again after another save ended or stopped running. Each call is one step
 * for callers on several threads.
 */
public final class SaveOrder {

    /** How often a save may come out larger and wait again, before it is answered as busy. */
    public static final int MOST_GROWTHS = 3;

    /** What the table answers a save. */
    public enum Answer {
        /** The save waits at its place and holds nothing. */
        WAITING,
        /** The save runs until it ends or stops running. */
        RUNNING,
        /** A bound is passed: the save is not in the table, or no longer. */
        BUSY,
        /** The table is closed: the save is not in the table, or no longer. */
        CLOSED
    }

    /**
     * The names one save touches.
     *
     * @param written what it writes, as {@link Touched} names it
     * @param read what its rules read beside that, such as the issues of a story set to done
     */
    public record Names(Set<String> written, Set<String> read) {

        /** Copies the sets. */
        public Names {
            written = Set.copyOf(written);
            read = Set.copyOf(read);
        }

        /**
         * Whether one of the two writes what the other names.
         *
         * @param other the other save's names
         * @return true when they may not run side by side
         */
        public boolean meets(final Names other) {
            return !Collections.disjoint(written, other.written)
                    || !Collections.disjoint(written, other.read)
                    || !Collections.disjoint(read, other.written);
        }

        /** Whether this names what the other did not, or writes what the other only read. */
        private boolean beyond(final Names other) {
            return !other.written.containsAll(written)
                    || !read.stream()
                            .allMatch(
                                    name ->
                                            other.read.contains(name)
                                                    || other.written.contains(name));
        }
    }

    /** One save from its admission to its end. */
    private static final class Entry {
        private Names names;
        private @Nullable Instant until;
        private @Nullable Instant notBefore;
        private boolean running;
        private final boolean kept;
        private boolean ahead;
        private @Nullable String within;
        private int growths;

        private Entry(
                final Names names,
                final @Nullable Instant until,
                final boolean kept,
                final boolean ahead) {
            this.names = names;
            this.until = until;
            this.kept = kept;
            this.ahead = ahead;
        }
    }

    private final int mostWaiting;

    /** Every save not ended, in the order they came. */
    private final Map<String, Entry> saves = new LinkedHashMap<>();

    private boolean closed;

    /**
     * Makes an empty table.
     *
     * @param mostWaiting how many saves may wait; one more is answered as busy
     */
    public SaveOrder(final int mostWaiting) {
        if (mostWaiting < 1) {
            throw new IllegalArgumentException("At least one save may wait");
        }
        this.mostWaiting = mostWaiting;
    }

    /**
     * Admits a save behind every save admitted before. One that left the table and is sent again
     * enters as new.
     *
     * @param save the save's id, no other save's in the table
     * @param names what it touches
     * @param until when its wait is over, or null for a save nobody waits for
     * @return waiting, busy or closed
     */
    public synchronized Answer admit(
            final String save, final Names names, final @Nullable Instant until) {
        if (closed) {
            return Answer.CLOSED;
        }
        absent(save);
        if (saves.values().stream().filter(each -> !each.running && !each.kept).count()
                >= mostWaiting) {
            return Answer.BUSY;
        }
        saves.put(save, new Entry(names, until, false, false));
        return Answer.WAITING;
    }

    /**
     * Admits a save somebody keeps until it ends, such as one of the outbox, behind every save
     * admitted before. Neither bound is for it: it waits until it runs.
     *
     * @param save the save's id, no other save's in the table
     * @param names what it touches
     * @return waiting or closed
     */
    public synchronized Answer admitKept(final String save, final Names names) {
        return admitted(save, new Entry(names, null, true, false));
    }

    /**
     * Admits a save whose caller holds what the waiting ones need to run, so it waits for none of
     * them: only for the running ones and for those admitted ahead before it.
     *
     * @param save the save's id, no other save's in the table
     * @param names what it touches
     * @return waiting or closed
     */
    public synchronized Answer admitAhead(final String save, final Names names) {
        return admitted(save, new Entry(names, null, true, true));
    }

    /**
     * Admits a save made inside a running one by its own caller, as each step of a move through
     * stages: the running one holds its names already, so this waits only for the other running
     * ones that share a name with it.
     *
     * @param save the save's id, no other save's in the table
     * @param names what it touches
     * @param within the running save it is made in
     * @return waiting or closed
     */
    public synchronized Answer admitWithin(
            final String save, final Names names, final String within) {
        final Entry entry = new Entry(names, null, true, true);
        entry.within = within;
        return admitted(save, entry);
    }

    /**
     * Has a save take the place of one that waits, which leaves the table, as one judged since it
     * arrived does. It waits until it runs, as one of {@link #admitKept}.
     *
     * @param arrived the id the place was given to; a save not in the table has none to give, and
     *     the new one enters behind every other
     * @param save the save's id, no other save's in the table
     * @param names what it touches
     * @return waiting or closed
     */
    public synchronized Answer replaces(
            final String arrived, final String save, final Names names) {
        final Entry entry = new Entry(names, null, true, false);
        if (closed || !saves.containsKey(arrived)) {
            return admitted(save, entry);
        }
        absent(save);
        final Map<String, Entry> all = new LinkedHashMap<>(saves);
        saves.clear();
        all.forEach(
                (id, each) -> {
                    if (id.equals(arrived)) {
                        saves.put(save, entry);
                    } else {
                        saves.put(id, each);
                    }
                });
        return Answer.WAITING;
    }

    private Answer admitted(final String save, final Entry entry) {
        if (closed) {
            return Answer.CLOSED;
        }
        absent(save);
        saves.put(save, entry);
        return Answer.WAITING;
    }

    private void absent(final String save) {
        if (saves.containsKey(save)) {
            throw new IllegalArgumentException("The save " + save + " is in the table already");
        }
    }

    /**
     * Tells whether a save is in the table.
     *
     * @param save the save's id
     * @return true from its admission to its end
     */
    public synchronized boolean holds(final String save) {
        return saves.containsKey(save);
    }

    /**
     * Answers what a save made inside another writes that the outer one did not name as written, so
     * nothing keeps other saves of it apart once the inner one ended.
     *
     * @param within the outer save's id
     * @param inner the names of the one made inside it
     * @return those names; none when the outer one is not in the table
     */
    public synchronized Set<String> unnamed(final String within, final Names inner) {
        final Entry outer = saves.get(within);
        if (outer == null) {
            return Set.of();
        }
        return inner.written.stream()
                .filter(name -> !outer.names.written.contains(name))
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /**
     * Tells whether a save waits in the table.
     *
     * @param save the save's id
     * @return true while it is in the table and does not run
     */
    public synchronized boolean waits(final String save) {
        final Entry entry = saves.get(save);
        return entry != null && !entry.running;
    }

    /**
     * Tells how many saves have not ended.
     *
     * @return those waiting and those running
     */
    public synchronized int size() {
        return saves.size();
    }

    /**
     * Starts a waiting save if nothing holds it back, judged on its names as they are now. Whoever
     * waits for a save with an end of its wait calls this at that time, so it leaves the table.
     *
     * @param save the save's id
     * @param names what it touches now
     * @param now the time
     * @return running, waiting, busy when its wait is over or it grew too often, or closed
     * @throws IllegalStateException if the save runs already or is not in the table
     */
    public synchronized Answer start(final String save, final Names names, final Instant now) {
        final Entry entry = saves.get(save);
        if (entry == null && closed) {
            return Answer.CLOSED;
        }
        if (entry == null || entry.running) {
            throw new IllegalStateException("The save " + save + " does not wait");
        }
        if (entry.until != null && !now.isBefore(entry.until)) {
            saves.remove(save);
            return Answer.BUSY;
        }
        final boolean grew = names.beyond(entry.names);
        entry.names = names;
        if (startable(save, entry, now)) {
            entry.running = true;
            entry.notBefore = null;
            return Answer.RUNNING;
        }
        return grew ? grownOnce(save, entry) : Answer.WAITING;
    }

    /**
     * Stops a running save whose names came out larger once it was judged, before it wrote
     * anything: it waits again at its old place, and holds nothing.
     *
     * @param save the save's id
     * @param names what it touches, the larger set
     * @return waiting, busy when it grew too often, or closed
     * @throws IllegalStateException if the save does not run
     */
    public synchronized Answer grown(final String save, final Names names) {
        final Entry entry = running(save);
        entry.running = false;
        entry.names = names;
        return closed ? left(save, Answer.CLOSED) : grownOnce(save, entry);
    }

    /**
     * Stops a running save that gives up what it needs to run, such as a lock, for a while: it
     * waits at its old place, so no later save of its names passes it.
     *
     * @param save the save's id
     * @return waiting or closed
     * @throws IllegalStateException if the save does not run
     */
    public synchronized Answer paused(final String save) {
        running(save).running = false;
        return closed ? left(save, Answer.CLOSED) : Answer.WAITING;
    }

    /**
     * Whether a save touches what one of the others given touches.
     *
     * @param save the save's id
     * @param others the ids of other saves
     * @return true when it meets one of them that is in the table
     */
    public synchronized boolean meetsAny(final String save, final Set<String> others) {
        final Entry entry = saves.get(save);
        return entry != null
                && others.stream()
                        .filter(other -> !other.equals(save))
                        .map(saves::get)
                        .anyMatch(other -> other != null && other.names.meets(entry.names));
    }

    /**
     * Has a save write one more name from now on, such as one that keeps its place after a failed
     * try, so the saves that read the name wait behind it. A later start gives its names anew.
     *
     * @param save the save's id
     * @param name the name
     */
    public synchronized void writesToo(final String save, final String name) {
        final Entry entry = saves.get(save);
        if (entry == null) {
            return;
        }
        final Set<String> written = new java.util.HashSet<>(entry.names.written);
        written.add(name);
        entry.names = new Names(written, entry.names.read);
    }

    /**
     * Stops a running save the tracker turned away for its rate before it wrote anything: it keeps
     * its place, so no later save of its names passes it, and starts no earlier than told.
     *
     * @param save the save's id
     * @param notBefore when it may start again
     * @param until when its wait is over, or null for a save nobody waits for
     * @return waiting or closed
     * @throws IllegalStateException if the save does not run
     */
    public synchronized Answer limited(
            final String save, final Instant notBefore, final @Nullable Instant until) {
        final Entry entry = running(save);
        entry.running = false;
        entry.notBefore = notBefore;
        entry.until = until;
        entry.ahead = false;
        entry.within = null;
        return closed ? left(save, Answer.CLOSED) : Answer.WAITING;
    }

    /**
     * Ends a save, running or waiting: it is written, refused, held for a person or given up. One
     * whose outcome is still looked up has not ended and keeps its names.
     *
     * @param save the save's id
     * @return whether it was in the table; one answered as busy or closed has left it already
     */
    public synchronized boolean finished(final String save) {
        return saves.remove(save) != null;
    }

    /**
     * Tells whether a save waits and could start now by the names last given. It is asked for one
     * save, so whoever looks for the next one stops at the first that may start.
     *
     * @param save the save's id
     * @param now the time
     * @return false also for one that runs or is not in the table
     */
    public synchronized boolean ready(final String save, final Instant now) {
        final Entry entry = saves.get(save);
        return entry != null && !entry.running && startable(save, entry, now);
    }

    /**
     * Closes the table: no save is admitted or started after it, and each running one stays until
     * it ends.
     *
     * @return every save that waited, in the order they came, each to be answered as closed
     */
    public synchronized List<String> close() {
        closed = true;
        final List<String> waited =
                saves.entrySet().stream()
                        .filter(each -> !each.getValue().running)
                        .map(Map.Entry::getKey)
                        .toList();
        waited.forEach(saves::remove);
        return waited;
    }

    private boolean startable(final String save, final Entry entry, final Instant now) {
        if (entry.notBefore != null && now.isBefore(entry.notBefore)) {
            return false;
        }
        boolean earlier = true;
        for (final Map.Entry<String, Entry> each : saves.entrySet()) {
            if (each.getKey().equals(save)) {
                earlier = false;
            } else if (!each.getKey().equals(entry.within)
                    && (each.getValue().running
                            || earlier
                                    && entry.within == null
                                    && (!entry.ahead || each.getValue().ahead))
                    && each.getValue().names.meets(entry.names)) {
                return false;
            }
        }
        return true;
    }

    private Answer grownOnce(final String save, final Entry entry) {
        entry.growths++;
        return !entry.kept && entry.growths > MOST_GROWTHS
                ? left(save, Answer.BUSY)
                : Answer.WAITING;
    }

    private Answer left(final String save, final Answer answer) {
        saves.remove(save);
        return answer;
    }

    private Entry running(final String save) {
        final Entry entry = saves.get(save);
        if (entry == null || !entry.running) {
            throw new IllegalStateException("The save " + save + " does not run");
        }
        return entry;
    }
}
