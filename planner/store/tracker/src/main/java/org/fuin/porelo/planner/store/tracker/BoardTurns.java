package org.fuin.porelo.planner.store.tracker;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.fuin.porelo.issues.api.Failure;
import org.fuin.porelo.issues.api.TrackerException;
import org.fuin.porelo.planner.store.CallTimes;
import org.fuin.porelo.planner.store.SaveOrder;
import org.jspecify.annotations.Nullable;

/**
 * Gives one board's calls to its tracker their turns, since the adapter answers one call of a board
 * at a time: a turn holds everything a save asks, its reads, its writes and the reading of what it
 * made, so no other save's call comes between them. The saves go first, then what a person waits
 * for, then the poll. A read that began {@link #READ_WITHIN} ago, the poll's included, goes next
 * after each turn of saves, so a save waits at most for the turn under way and one such read's.
 *
 * <p>The saves that are ready when a turn ends have the next one together, as many as one setting
 * allows and their work fits the tracker's time for one call; what they ask goes out in shared
 * calls. Two of which one writes what the other touches never have one turn, nor does one overtake
 * the other.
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
    static final int SAVES_PER_TURN = 4;

    /**
     * How many commands the saves of one turn bring at most, unless a single one brings more: as
     * many batches as were measured in one call, of which the slowest kind takes a seventh of the
     * tracker's time for a write.
     */
    static final int COMMANDS_PER_TURN = 8;

    private final int savesPerTurn;

    private final LongSupplier nanos;

    /** Who waits for a turn, in the order they came; guarded by this. */
    private final List<Waiter> waiting = new ArrayList<>();

    /** How many threads have the turn under way; guarded by this. */
    private int having;

    /** The rank of the turn this thread has, or null. */
    private final ThreadLocal<@Nullable Rank> mine = new ThreadLocal<>();

    /** The saves this thread's save shares its turn with, or null when it has the turn alone. */
    private final ThreadLocal<@Nullable JoinedSaves> with = new ThreadLocal<>();

    /** When the reading of several calls under way on this thread began, or null. */
    private final ThreadLocal<@Nullable Long> began = new ThreadLocal<>();

    /**
     * Whether the last turn went to a read put off too long, so a save goes next; guarded by this.
     */
    private boolean readLast;

    /**
     * What decides which saves a save may have a turn with.
     *
     * @param alone whether it has its turn alone, whoever else is ready
     * @param commands how many commands it brings, which are at least as many as its batches
     * @param names what it writes and what its rules read
     */
    record Share(boolean alone, int commands, SaveOrder.Names names) {}

    /** One that waits for a turn; what it was given is guarded by the turns. */
    private static final class Waiter {
        private final Rank rank;
        private final long since;
        private final @Nullable Share share;
        private boolean given;
        private @Nullable JoinedSaves with;

        Waiter(final Rank rank, final long since, final @Nullable Share share) {
            this.rank = rank;
            this.since = since;
            this.share = share;
        }
    }

    /** Gives the turns of one board. */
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
        return turn(rank, null, work);
    }

    /**
     * Runs a save in a turn, together with others that are ready, or in the one this thread has.
     *
     * @param share what decides which others
     * @param work what is asked of the tracker
     * @param <T> what it answers
     * @return its answer
     * @throws TrackerException when the thread is interrupted while it waits; nothing was asked
     */
    <T extends @Nullable Object> T save(final Share share, final Supplier<T> work) {
        return turn(Rank.SAVE, share, work);
    }

    /** The saves this thread's save shares its turn with, or null when it has the turn alone. */
    @Nullable JoinedSaves joined() {
        return with.get();
    }

    private <T extends @Nullable Object> T turn(
            final Rank rank, final @Nullable Share share, final Supplier<T> work) {
        if (mine.get() != null) {
            return work.get();
        }
        final long since = nanos.getAsLong();
        final Long first = began.get();
        final Waiter waiter = new Waiter(rank, first == null ? since : first, share);
        try {
            await(waiter, true);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TrackerException(
                    new Failure.Unreachable(
                            "Interrupted while waiting for the board's turn; nothing was sent"),
                    e);
        }
        CallTimes.waitedForTurn(nanos.getAsLong() - since);
        mine.set(rank);
        with.set(waiter.with);
        try {
            return work.get();
        } finally {
            mine.remove();
            left();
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
        // The others of the turn go on without it, and it goes on alone once it is back.
        left();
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

    /** Ends this thread's part in the shared calls of its turn, where it has one. */
    private void left() {
        final JoinedSaves shared = with.get();
        if (shared != null) {
            with.remove();
            shared.left();
        }
    }

    /** Waits for the turn given up, whatever interrupts it: the work around counts on having it. */
    private void back() {
        try {
            await(new Waiter(Rank.BACK, nanos.getAsLong(), null), false);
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
                    if (interruptibly && !waiter.given) {
                        throw e;
                    }
                    interrupted = true;
                }
            }
        } finally {
            waiting.remove(waiter);
            // Another may have been given this turn too, or stood behind one that left.
            notifyAll();
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Whether the waiter has a turn: one given to it with another, or the next, begun here. */
    private boolean given(final Waiter waiter) {
        if (!waiter.given && having == 0 && next() == waiter) {
            readLast = putOff(waiter, nanos.getAsLong());
            final List<Waiter> together = together(waiter);
            having = together.size();
            final JoinedSaves shared = having == 1 ? null : new JoinedSaves(together.size(), nanos);
            for (final Waiter each : together) {
                each.given = true;
                each.with = shared;
            }
            waiting.removeAll(together);
        }
        return waiter.given;
    }

    /** The waiter whose turn it is and, for a save, those ready that may have it together. */
    private List<Waiter> together(final Waiter first) {
        final List<Waiter> together = new ArrayList<>(List.of(first));
        if (first.share == null || first.share.alone()) {
            return together;
        }
        int commands = first.share.commands();
        final List<Share> before = new ArrayList<>(List.of(first.share));
        for (final Waiter each : waiting) {
            final Share share = each.share;
            if (together.size() == savesPerTurn) {
                break;
            }
            if (each == first || each.rank != Rank.SAVE) {
                continue;
            }
            if (share == null) {
                // What it writes is not known: no later one goes before it.
                break;
            }
            if (!share.alone()
                    && commands + share.commands() <= COMMANDS_PER_TURN
                    && before.stream().noneMatch(one -> one.names().meets(share.names()))) {
                together.add(each);
                commands += share.commands();
            }
            before.add(share);
        }
        return together;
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
        return putOff(waiter, now) && !readLast ? Rank.BACK : waiter.rank;
    }

    private static boolean putOff(final Waiter waiter, final long now) {
        return (waiter.rank == Rank.CALLER || waiter.rank == Rank.POLL)
                && now - waiter.since >= READ_WITHIN.toNanos();
    }

    private synchronized void ended() {
        having--;
        notifyAll();
    }
}
