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

    /** The work of a project that has none. */
    private static final WorkBeside.State NO_WORK = () -> 0;

    private final PlanningStore store;

    private final @Nullable WorkBeside work;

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
        this(store, whenIdle, null);
    }

    /** Publishes work generations together with the board they decorate. */
    public Changes(
            final PlanningStore store, final Runnable whenIdle, final @Nullable WorkBeside work) {
        this(store, whenIdle, work, board -> List.of());
    }

    /**
     * Makes the changes of one project, each board told with the saves the project keeps for the
     * person.
     *
     * @param store the project's store; a project given anew gets changes of its own
     * @param whenIdle runs once each time the last subscription is closed
     * @param work the project's work, or null for none
     * @param held reads the saves the project keeps for the person, told against the board given,
     *     compared by equality
     */
    public Changes(
            final PlanningStore store,
            final Runnable whenIdle,
            final @Nullable WorkBeside work,
            final Function<Board, List<?>> held) {
        this.store = store;
        this.whenIdle = whenIdle;
        this.work = work;
        this.held = held;
    }

    /**
     * One board and the work generation last written, read without waiting for a save in flight:
     * the two may come from either side of a save, which is display only, and the save's own tell
     * follows.
     *
     * @param board the board
     * @param work the local work generation, or null when the work record could not be read
     * @param unread why the work record could not be read, or null when it was
     * @param reasons whether the board's store keeps a move's reason
     * @param held the saves the project keeps for the person, as the window is told them beside the
     *     board
     * @param files what is read of the project's files beside the board, compared by equality
     */
    public record Frame(
            Board board,
            WorkBeside.@Nullable State work,
            @Nullable String unread,
            boolean reasons,
            List<?> held,
            Object files) {

        /** Copies the held saves. */
        public Frame {
            held = List.copyOf(held);
        }
    }

    private Frame frame() {
        final WorkBeside run = work;
        if (run == null) {
            return frame(store.board(), NO_WORK, null);
        }
        final WorkBeside.State snapshot;
        try {
            snapshot = run.snapshot();
        } catch (final WorkRefusal unread) {
            if (!unread.name().equals("WorkRecordUnavailable")) {
                throw unread;
            }
            // The board does not rest on the work record, so it is told all the same.
            return frame(store.board(), null, String.valueOf(unread.getMessage()));
        }
        return frame(store.board(), snapshot, null);
    }

    /** The frame of a board, its held saves told against that same board. */
    private Frame frame(
            final Board board,
            final WorkBeside.@Nullable State snapshot,
            final @Nullable String unread) {
        final WorkBeside run = work;
        return new Frame(
                board,
                snapshot,
                unread,
                store.keepsReasons(),
                held.apply(board),
                run == null ? List.of() : run.filesRead());
    }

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

        /** Answers the initial board with its work generation. */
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

        /** Waits for a store revision or work generation, preserving their shared snapshot. */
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
            final Frame board = closed ? null : pending;
            pending = null;
            return Optional.ofNullable(board);
        }

        private synchronized void offer(final Frame board) {
            // A work-only change or a fault alone must reach followers even when no store head
            // changed.
            final String revision = identity(board);
            if (!closed && !revision.equals(last)) {
                last = revision;
                pending = board;
                notifyAll();
            }
        }

        /**
         * What makes a frame new: its revision, its work generation or why none was read, its
         * faults, its repositories' warnings, its held saves and the files read beside the board,
         * since a fault such as GitHub's spent rate limit, a warning a correction of a repository's
         * labels lifts, or a held save dropped, comes and goes and a file beside the board is
         * edited while the revision stays.
         */
        private static String identity(final Frame frame) {
            final WorkBeside.State work = frame.work();
            return frame.board().revision().value()
                    + "/"
                    + (work == null ? "unread " + frame.unread() : work.generation())
                    + "/"
                    + String.join("\n", frame.board().faults())
                    + "/"
                    + frame.board().repositoryWarnings()
                    + "/"
                    + frame.held()
                    + "/"
                    + frame.files();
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
