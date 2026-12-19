package org.fuin.porelo.planner.core;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.PlanningStore;
import org.jspecify.annotations.Nullable;

/**
 * One project's changes for the windows subscribed to them: a board with a new revision, found by a
 * poll or made by the planner's own save, reaches each subscription once, and a slow one keeps only
 * the newest.
 */
public final class Changes {

    private final PlanningStore store;

    private final Object fetching = new Object();

    private final Runnable whenIdle;

    private final Function<Board, List<?>> held;

    private final Set<Subscription> subscriptions = new CopyOnWriteArraySet<>();

    /**
     * Makes the changes of one project.
     *
     * @param store the project's store; a project given anew gets changes of its own
     * @param whenIdle runs once each time the last subscription is closed
     */
    public Changes(final PlanningStore store, final Runnable whenIdle) {
        this(store, whenIdle, board -> List.of());
    }

    /**
     * Makes the changes of one project, each board told with the saves the project keeps for the
     * person.
     *
     * @param store the project's store; a project given anew gets changes of its own
     * @param whenIdle runs once each time the last subscription is closed
     * @param held reads the saves the project keeps for the person, told against the board given,
     *     compared by equality
     */
    public Changes(
            final PlanningStore store,
            final Runnable whenIdle,
            final Function<Board, List<?>> held) {
        this.store = store;
        this.whenIdle = whenIdle;
        this.held = held;
    }

    /**
     * One board with what its project keeps beside it, read without waiting for a save in flight,
     * whose own tell follows.
     *
     * @param board the board
     * @param reasons whether the board's store keeps a move's reason
     * @param held the saves the project keeps for the person, as the window is told them beside the
     *     board
     */
    public record Frame(Board board, boolean reasons, List<?> held) {

        /** Copies the held saves. */
        public Frame {
            held = List.copyOf(held);
        }
    }

    /** The store's board with its held saves, told against that same board. */
    private Frame frame() {
        final Board board = store.board();
        return new Frame(board, store.keepsReasons(), held.apply(board));
    }

    /**
     * What a wait for a tell ended with.
     *
     * @param frame the newest frame not answered yet, or null when the board tells nothing new
     * @param told whether the project was told since the last wait, also when its board is the same
     */
    public record Told(@Nullable Frame frame, boolean told) {}

    /**
     * Subscribes to the project's changes.
     *
     * @return a subscription holding the current board
     */
    public Subscription subscribe() {
        synchronized (this) {
            // Under the lock that telling takes, so no board is told between the read and the add.
            final Subscription subscription = new Subscription(frame());
            subscriptions.add(subscription);
            return subscription;
        }
    }

    /**
     * Fetches the project's repositories and tells a new revision to every subscription.
     *
     * @return the board after the fetch
     * @throws RuntimeException what the store's refresh threw; no subscription is told anything
     */
    public Board poll() {
        // Told as a whole read while it waits behind a fetch under way, a look among them.
        store.reloadAsked();
        try {
            return fetched(store::refresh);
        } finally {
            store.reloadEnded();
        }
    }

    /**
     * Polls on the planner's own schedule as {@link #poll()} does, through the store's {@link
     * PlanningStore#poll()}, which may answer the board it holds while its source asks it to wait.
     *
     * @return the board after the poll
     * @throws RuntimeException what the store's poll threw; no subscription is told anything
     */
    public Board pollOnSchedule() {
        return fetched(store::poll);
    }

    /**
     * Answers how long to wait before the next scheduled poll.
     *
     * @param fetched the interval of a store that fetches its whole source
     * @param probed the interval of a store that asks cheaply whether its source changed
     * @return the store's wait
     */
    public Duration pollDelay(final Duration fetched, final Duration probed) {
        return store.pollDelay(fetched, probed);
    }

    private Board fetched(final java.util.function.Supplier<Board> read) {
        // One fetch at a time.
        synchronized (fetching) {
            final Board board = read.get();
            tellCurrent();
            return board;
        }
    }

    /**
     * Tells the store's board after the planner's own save to every subscription; read from the
     * store, never handed in, so a save told late never tells a board a poll has replaced. It never
     * waits for a fetch under way, which on a large tracked project reads for minutes.
     */
    public void saved() {
        tellCurrent();
    }

    /**
     * Tells the board the store holds now; read and told under one lock, so the tell made last
     * always carries the newest board, whichever of a save and a fetch ends first.
     */
    private void tellCurrent() {
        synchronized (this) {
            tell(frame());
        }
    }

    /** Closes every subscription, as when the project is given anew or the planner stops. */
    public void closeAll() {
        for (final Subscription subscription : subscriptions) {
            subscription.close();
        }
    }

    /**
     * Answers how many subscriptions are open.
     *
     * @return their number
     */
    public int subscribers() {
        return subscriptions.size();
    }

    private synchronized void tell(final Frame board) {
        for (final Subscription subscription : subscriptions) {
            subscription.offer(board);
        }
    }

    private void closed(final Subscription subscription) {
        final boolean last;
        synchronized (this) {
            last = subscriptions.remove(subscription) && subscriptions.isEmpty();
        }
        if (last) {
            whenIdle.run();
        }
    }

    /** One window's subscription: the board it started with, then only ever the newest. */
    public final class Subscription implements AutoCloseable {

        private final Frame first;

        private @Nullable Frame pending;

        private String last;

        private boolean told;

        private boolean closed;

        private Subscription(final Frame first) {
            this.first = first;
            this.last = identity(first);
        }

        /**
         * Answers the board the subscription started with.
         *
         * @return the board
         */
        public Board first() {
            return first.board();
        }

        /** Answers the initial board with its held saves. */
        public Frame firstFrame() {
            return first;
        }

        /**
         * Waits for a board newer than the last one answered.
         *
         * @param wait how long to wait at most
         * @return the newest board, or empty when none came within the wait or the subscription is
         *     closed
         * @throws InterruptedException if the waiting thread is interrupted
         */
        public synchronized Optional<Board> next(final Duration wait) throws InterruptedException {
            return nextFrame(wait).map(Frame::board);
        }

        /** Waits for a frame newer than the last one answered, as {@link #next} does. */
        public synchronized Optional<Frame> nextFrame(final Duration wait)
                throws InterruptedException {
            final long end = System.nanoTime() + wait.toNanos();
            while (pending == null && !closed) {
                final long left = end - System.nanoTime();
                if (left <= 0) {
                    return Optional.empty();
                }
                TimeUnit.NANOSECONDS.timedWait(this, left);
            }
            return Optional.ofNullable(taken());
        }

        /**
         * Waits until the project is told, also when that tell brings no new frame: whoever tells
         * something of its own beside the board looks at it then.
         *
         * @param wait how long to wait at most
         * @return the newest frame, if any, and whether the project was told
         * @throws InterruptedException if the waiting thread is interrupted
         */
        public synchronized Told nextTold(final Duration wait) throws InterruptedException {
            final long end = System.nanoTime() + wait.toNanos();
            while (!told && !closed) {
                final long left = end - System.nanoTime();
                if (left <= 0) {
                    return new Told(null, false);
                }
                TimeUnit.NANOSECONDS.timedWait(this, left);
            }
            final boolean any = told && !closed;
            return new Told(taken(), any);
        }

        private @Nullable Frame taken() {
            final Frame board = closed ? null : pending;
            pending = null;
            told = false;
            return board;
        }

        private synchronized void offer(final Frame board) {
            if (closed) {
                return;
            }
            // A fault or a held save alone must reach followers even when no store head changed.
            final String revision = identity(board);
            if (!revision.equals(last)) {
                last = revision;
                pending = board;
            }
            told = true;
            notifyAll();
        }

        /**
         * What makes a frame new: its revision, its faults, its repositories' warnings and its held
         * saves, since a fault such as GitHub's spent rate limit, a warning a correction of a
         * repository's labels lifts, or a held save dropped, comes and goes while the revision
         * stays.
         */
        private static String identity(final Frame frame) {
            return frame.board().revision().value()
                    + "/"
                    + String.join("\n", frame.board().faults())
                    + "/"
                    + frame.board().repositoryWarnings()
                    + "/"
                    + frame.held();
        }

        /**
         * Answers whether the subscription is still open.
         *
         * @return false once it is closed
         */
        public synchronized boolean open() {
            return !closed;
        }

        /** Ends the subscription; it is told nothing more. */
        @Override
        public void close() {
            synchronized (this) {
                if (closed) {
                    return;
                }
                closed = true;
                pending = null;
                notifyAll();
            }
            closed(this);
        }
    }
}
