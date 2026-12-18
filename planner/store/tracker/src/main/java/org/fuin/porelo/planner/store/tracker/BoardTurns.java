package org.fuin.porelo.planner.store.tracker;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.fuin.porelo.issues.api.Failure;
import org.fuin.porelo.issues.api.TrackerException;
import org.fuin.porelo.planner.store.CallTimes;
import org.jspecify.annotations.Nullable;

/**
 * Gives one board's calls to its tracker their turns, since the adapter answers one call of a board
 * at a time: a turn holds everything a save asks, its reads, its writes and the reading of what it
 * made, so no other save's call comes between them. The saves go first, then what a person waits
 * for, then the poll. A read that began {@link #READ_WITHIN} ago, the poll's included, goes next
 * after each save, so a save waits at most for the turn under way and one such read's.
 *
 * <p>A thread that has the turn never waits for another thread that needs one: it gives the turn up
 * for that time by {@link #aside} and is the next to have it again.
 */
final class BoardTurns {

    /** Whose turn it is to be, the first served first. */
    enum Rank {
        /** One that had the turn and gave it up for a while. */
        BACK,
        /** A save. */
        SAVE,
        /** A read somebody waits for. */
        CALLER,
        /** The planner's own look for changes. */
        POLL
    }

    /** How long the saves put a read off at most, from when it began, whatever calls it makes. */
    static final Duration READ_WITHIN = Duration.ofMinutes(1);

    /** How many saves that are ready have one turn together. */
    static final int SAVES_PER_TURN = 1;

    private final int savesPerTurn;

    private final LongSupplier nanos;

    /** Who waits for a turn, in the order they came; guarded by this. */
    private final List<Waiter> waiting = new ArrayList<>();

    /** How many threads have the turn under way; guarded by this. */
    private int having;

    /**
     * How many saves the turn under way was given to, or 0 when it is no save's; guarded by this.
     */
    private int saves;

    /** The rank of the turn this thread has, or null. */
    private final ThreadLocal<@Nullable Rank> mine = new ThreadLocal<>();

    /** When the reading of several calls under way on this thread began, or null. */
    private final ThreadLocal<@Nullable Long> began = new ThreadLocal<>();

    /**
     * Whether the last turn went to a read put off too long, so a save goes next; guarded by this.
     */
    private boolean readLast;

    private record Waiter(Rank rank, long since) {}

    /** Gives the turns of one board, one save in each. */
    BoardTurns() {
        this(SAVES_PER_TURN, System::nanoTime);
    }

    /**
     * Gives the turns of one board.
     *
     * @param savesPerTurn how many saves that are ready have one turn together
     * @param nanos a monotonic clock in nanoseconds, as {@link System#nanoTime()}
     */
    BoardTurns(final int savesPerTurn, final LongSupplier nanos) {
        if (savesPerTurn < 1) {
            throw new IllegalArgumentException("A turn is at least one save's: " + savesPerTurn);
        }
        this.savesPerTurn = savesPerTurn;
        this.nanos = nanos;
    }

    /**
     * Runs work in a turn of its own, or in the one this thread has.
     *
     * @param rank whose turn it is
     * @param work what is asked of the tracker
     * @param <T> what it answers
     * @return its answer
     * @throws TrackerException when the thread is interrupted while it waits; nothing was asked
     */
    <T extends @Nullable Object> T turn(final Rank rank, final Supplier<T> work) {
        if (mine.get() != null) {
            return work.get();
        }
        final long since = nanos.getAsLong();
        final Long first = began.get();
        try {
            await(new Waiter(rank, first == null ? since : first), true);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TrackerException(
                    new Failure.Unreachable(
                            "Interrupted while waiting for the board's turn; nothing was sent"),
                    e);
        }
        CallTimes.waited("the board's turn", nanos.getAsLong() - since);
        mine.set(rank);
        try {
            return work.get();
        } finally {
            mine.remove();
            ended();
        }
    }

    /**
     * Runs work that may wait for another thread's call without the turn this thread has, and has
     * it again before anybody else once the work ended.
     *
     * @param work what may wait for another thread
     * @param <T> what it answers
     * @return its answer
     */
    <T extends @Nullable Object> T aside(final Supplier<T> work) {
        final Rank had = mine.get();
        if (had == null) {
            return work.get();
        }
        mine.remove();
        ended();
        try {
            return work.get();
        } finally {
            back();
            mine.set(had);
        }
    }

    /**
     * Runs a reading of several calls, each in a turn of its own, which counts as put off since it
     * began: without it every page of a whole board's read would be put off anew.
     *
     * @param work the reading
     * @param <T> what it answers
     * @return its answer
     */
    <T extends @Nullable Object> T reading(final Supplier<T> work) {
        if (began.get() != null) {
            return work.get();
        }
        began.set(nanos.getAsLong());
        try {
            return work.get();
        } finally {
            began.remove();
        }
    }

    /** Waits for the turn given up, whatever interrupts it: the work around counts on having it. */
    private void back() {
        try {
            await(new Waiter(Rank.BACK, nanos.getAsLong()), false);
        } catch (final InterruptedException never) {
            throw new IllegalStateException(never);
        }
    }

    private synchronized void await(final Waiter waiter, final boolean interruptibly)
            throws InterruptedException {
        boolean interrupted = false;
        waiting.add(waiter);
        try {
            while (!given(waiter)) {
                try {
                    wait();
                } catch (final InterruptedException e) {
                    if (interruptibly) {
                        throw e;
                    }
                    interrupted = true;
                }
            }
            having++;
            readLast = putOff(waiter, nanos.getAsLong());
            saves = waiter.rank() == Rank.SAVE ? saves + 1 : 0;
        } finally {
            removed(waiter);
            // The next may share this turn, or stood behind one that left.
            notifyAll();
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Removes the waiter itself, never another that is equal to it. */
    private void removed(final Waiter waiter) {
        for (int at = 0; at < waiting.size(); at++) {
            if (waiting.get(at) == waiter) {
                waiting.remove(at);
                return;
            }
        }
    }

    private boolean given(final Waiter waiter) {
        if (next() != waiter) {
            return false;
        }
        return having == 0 || waiter.rank() == Rank.SAVE && saves > 0 && saves < savesPerTurn;
    }

    /**
     * Who has the next turn: the first of the lowest rank, a read put off too long before a save.
     */
    private @Nullable Waiter next() {
        final long now = nanos.getAsLong();
        @Nullable Waiter first = null;
        for (final Waiter each : waiting) {
            final Rank rank = due(each, now);
            if (first == null || rank.compareTo(due(first, now)) < 0) {
                first = each;
            }
        }
        return first;
    }

    private Rank due(final Waiter waiter, final long now) {
        return putOff(waiter, now) && !readLast ? Rank.BACK : waiter.rank();
    }

    private static boolean putOff(final Waiter waiter, final long now) {
        return (waiter.rank() == Rank.CALLER || waiter.rank() == Rank.POLL)
                && now - waiter.since() >= READ_WITHIN.toNanos();
    }

    private synchronized void ended() {
        having--;
        if (having == 0) {
            saves = 0;
        }
        notifyAll();
    }
}
