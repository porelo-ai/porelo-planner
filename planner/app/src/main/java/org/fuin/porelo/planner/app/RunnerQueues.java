package org.fuin.porelo.planner.app;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.fuin.porelo.planner.core.RefusedEventResave;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Touched;
import org.fuin.porelo.planner.store.git.LogText;
import org.fuin.porelo.wire.LimitFactors;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The queues of the projects whose saves are kept in an outbox: each the command runner over the
 * project's outbox, the file beside its work record. A save the tracker limited is sent again by
 * the project's runner once the tracker's wait has passed, no sooner than a pause after the last
 * such run.
 */
final class RunnerQueues implements ProjectQueues {

    private static final Logger LOG = LoggerFactory.getLogger(RunnerQueues.class);

    /** The shortest pause between two runs of the saves the tracker held back, at the factor 1. */
    static final Duration PAUSE = Duration.ofSeconds(5);

    /** Runs a task once a time has passed. */
    @FunctionalInterface
    interface Later {

        /**
         * Runs the task after the delay given, on a thread of its own.
         *
         * @param delay how long to wait, never negative
         * @param task the task
         * @return cancels the task when it has not begun
         */
        Runnable after(Duration delay, Runnable task);
    }

    private final Clock clock;

    private final LimitFactors limits;

    private final Later later;

    /** The monotonic clock in nanoseconds each worker's line of a group it wrote is timed by. */
    private volatile java.util.function.LongSupplier nanos = System::nanoTime;

    /** Makes the queues on the system's clock at the default factors. */
    RunnerQueues() {
        this(Clock.systemUTC());
    }

    /** Makes the queues on the clock their saves are timed by, at the default factors. */
    RunnerQueues(final Clock clock) {
        this(clock, LimitFactors.DEFAULT);
    }

    /** Makes the queues on the clock their saves are timed by, their waits under the factors. */
    RunnerQueues(final Clock clock, final LimitFactors limits) {
        this(clock, limits, RunnerQueues::later);
    }

    /** Makes the queues, a save the tracker held back run again by the later given. */
    RunnerQueues(final Clock clock, final LimitFactors limits, final Later later) {
        this.clock = clock;
        this.limits = limits;
        this.later = later;
    }

    /**
     * Times each worker's line of a group it wrote by the clock given, as a call's line is timed.
     *
     * @param clock a monotonic clock in nanoseconds, as {@link System#nanoTime()}
     * @return these queues
     */
    RunnerQueues timedBy(final java.util.function.LongSupplier clock) {
        this.nanos = clock;
        return this;
    }

    /** The turn each worker takes for each group it runs; none in the planner. */
    private volatile java.util.concurrent.locks.@Nullable Lock turn;

    /**
     * Has each worker take the turn given for each group it runs, from before its line's clock
     * starts until the group left the queue, so whoever shares that clock runs nothing beside it.
     *
     * @param taken the turn
     * @return these queues
     */
    RunnerQueues takingTurns(final java.util.concurrent.locks.Lock taken) {
        this.turn = taken;
        return this;
    }

    /** Runs a task after a delay on a daemon thread of its own, which sleeps until then. */
    static Runnable later(final Duration delay, final Runnable task) {
        // Claimed once: by the sleeper when it wakes or by the cancel, so a cancel never
        // interrupts a task that has begun, its tracker call or outbox write among them.
        final java.util.concurrent.atomic.AtomicBoolean claimed =
                new java.util.concurrent.atomic.AtomicBoolean();
        final Thread thread =
                Thread.ofPlatform()
                        .name("planner-command-wait")
                        .daemon(true)
                        .unstarted(
                                () -> {
                                    try {
                                        Thread.sleep(delay);
                                    } catch (final InterruptedException cancelled) {
                                        return;
                                    }
                                    if (claimed.compareAndSet(false, true)) {
                                        task.run();
                                    }
                                });
        thread.start();
        return () -> {
            if (claimed.compareAndSet(false, true)) {
                thread.interrupt();
            }
        };
    }

    @Override
    public ProjectQueue queue(final Place place, final PlanningStore store, final Runnable saved) {
        final CommandOutbox outbox =
                new CommandOutbox(
                        place.environment(),
                        place.directory(),
                        place.project(),
                        place.repository(),
                        place.branch(),
                        new DurableFile(place.files()),
                        clock);
        return new Runner(outbox, store, saved, place);
    }

    /** One project's runner and its outbox, as the registry opens, resumes and drains them. */
    private final class Runner implements ProjectQueue {

        private final CommandOutbox outbox;

        private final CommandRunner runner;

        private final Runnable saved;

        private final Place place;

        /** The keys callers gave the project's saves, once the outbox opened. */
        private volatile @Nullable KeptKeys keys;

        /** The groups waiting when the outbox opened: the only ones the resume runs. */
        private volatile List<String> atOpen = List.of();

        /** The saves of runs and results among them whose marks in the record still stand. */
        private final Set<String> marked = java.util.concurrent.ConcurrentHashMap.newKeySet();

        /** The project's work, once its resume began; the saves held back run under its lock. */
        private volatile @Nullable WorkRun work;

        /** When the next run of the saves held back is set for, or null for none. */
        private @Nullable Instant setFor;

        /** Cancels that run. */
        private Runnable cancel = () -> {};

        /** When the last run of the saves held back began, or null before the first. */
        private @Nullable Instant lastRun;

        private boolean drained;

        Runner(
                final CommandOutbox outbox,
                final PlanningStore store,
                final Runnable saved,
                final Place place) {
            this.outbox = outbox;
            this.place = place;
            this.runner =
                    new CommandRunner(
                            outbox,
                            store,
                            limits.retryPause(CommandRunner.SHORTEST_WAIT),
                            this::set,
                            // Before the resume began no plan is had: those saves are noted after.
                            new OutboxPlanSaves(
                                    () -> {
                                        final @Nullable WorkRun now = work;
                                        return now == null ? List.of() : now.allPlans();
                                    }));
            this.saved = saved;
            // Its windows see a queued save start, as they see it end.
            runner.onBegun(saved);
            runner.onTried(this::settled);
            runner.timedBy(nanos);
            runner.callsWait(limits.services(CommandRunner.CALL_WAIT));
            runner.untoldWaits(
                    UnknownOutcomes.wait(
                            limits.services(
                                    org.fuin.porelo.planner.store.tracker.TrackerStore
                                            .WRITE_WITHIN)));
            final java.util.concurrent.locks.@Nullable Lock taken = turn;
            if (taken != null) {
                runner.takesTurns(taken);
            }
        }

        /**
         * Sets the next run of the saves held back for the tracker at the earliest wait, never
         * sooner than a pause after the last such run; a run set earlier stays.
         */
        private void set() {
            final WorkRun now = work;
            if (now == null) {
                // Before the resume began: it sets the run once the project's work is had.
                return;
            }
            final java.util.Optional<Instant> next = outbox.nextWait();
            if (next.isEmpty()) {
                return;
            }
            synchronized (this) {
                Instant at = next.get();
                final Instant last = lastRun;
                if (last != null && at.isBefore(last.plus(limits.retryPause(PAUSE)))) {
                    at = last.plus(limits.retryPause(PAUSE));
                }
                final Instant set = setFor;
                if (drained || set != null && !set.isAfter(at)) {
                    return;
                }
                cancel.run();
                setFor = at;
                final Duration delay = Duration.between(clock.instant(), at);
                cancel = later.after(delay.isNegative() ? Duration.ZERO : delay, () -> due(now));
            }
        }

        /** Sends again the saves whose wait passed, tells the windows, and sets the next run. */
        private void due(final WorkRun now) {
            synchronized (this) {
                if (drained) {
                    return;
                }
                setFor = null;
                lastRun = clock.instant();
            }
            boolean ended = false;
            try {
                ended = runner.resumeDue(around(now));
            } catch (final RuntimeException failed) {
                // Drained meanwhile, or the outbox closed: what waits runs at the next open.
                LOG.warn(
                        "The saves the tracker held back were not run: {}",
                        LogText.of(String.valueOf(failed.getMessage())));
            }
            if (ended) {
                saved.run();
            }
            set();
        }

        @Override
        public CommandOutcome submit(final CommandGroup group) {
            return runner.submit(group);
        }

        @Override
        public CommandOutcome submitUnread(final CommandGroup group) {
            return runner.submitUnread(group);
        }

        @Override
        public @Nullable Board readAfter(final Set<String> written) {
            return runner.readAfter(written);
        }

        @Override
        public void forget(final String group) {
            runner.forget(group);
        }

        @Override
        public boolean letGo(final String group) {
            return runner.letGo(group);
        }

        @Override
        public Known known(final String group) {
            final @Nullable Known held = runner.held(group);
            if (held != null) {
                return held;
            }
            final @Nullable KeptKeys kept = keys;
            return kept != null && kept.absent(group) == KeptKeys.Absent.NEVER
                    ? new Known.NeverTaken()
                    : new Known.Untold();
        }

        @Override
        public Map<String, CommandOutbox.State> open(final Function<Set<String>, Board> board) {
            final boolean before =
                    java.nio.file.Files.exists(
                            place.directory().resolve(CommandOutbox.FILE),
                            java.nio.file.LinkOption.NOFOLLOW_LINKS);
            final KeptKeys opened =
                    KeptKeys.opened(
                            place.project(),
                            place.directory(),
                            new DurableFile(place.files()),
                            clock,
                            before);
            outbox.onLeft(opened::left);
            keys = opened;
            final Map<String, CommandOutbox.State> states = outbox.open(board);
            // Taken before the project is given: a group queued later is its submitter's alone.
            atOpen = outbox.waiting();
            runner.opened();
            return states;
        }

        @Override
        public List<CommandOutbox.Group> pending() {
            return outbox.pending();
        }

        @Override
        public void hold(final String group, final Throwable why) {
            outbox.hold(group, why);
            runner.left(group);
        }

        /**
         * Runs what waited at open on a thread of its own, each group under the work record's lock
         * after any save in flight on its targets, then starts the project's worker on another and
         * ends: the worker runs each group queued, in the order taken, until the queue drains.
         * After each group either ran, the windows are told.
         */
        @Override
        public Thread resumeAside(final WorkRun work) {
            return Thread.ofPlatform()
                    .name("planner-command-resume")
                    .daemon(true)
                    .start(
                            () -> {
                                this.work = work;
                                try {
                                    resumed(work);
                                } finally {
                                    // Saves the tracker held back, those kept across a restart
                                    // among them, run once its wait has passed.
                                    set();
                                }
                                Thread.ofPlatform()
                                        .name("planner-command-worker")
                                        .daemon(true)
                                        .start(() -> worked(work));
                            });
        }

        @Override
        public void resumesMarked(final Set<String> groups) {
            marked.addAll(groups);
        }

        /**
         * Settles the run or the result whose save waited at open, once the queue ended it. One
         * that cannot be settled now keeps its mark for the next open.
         */
        private void settled(final String group) {
            final @Nullable WorkRun now = work;
            if (now == null || !marked.contains(group)) {
                return;
            }
            try {
                if (outbox.pending().stream()
                        .filter(each -> each.id().equals(group))
                        .flatMap(each -> each.commands().stream())
                        .anyMatch(
                                told ->
                                        told.state() == CommandOutbox.State.QUEUED
                                                || told.state() == CommandOutbox.State.IN_FLIGHT)) {
                    return;
                }
                marked.remove(group);
                now.saveEnded(group);
                saved.run();
            } catch (final RuntimeException unsettled) {
                LOG.warn(
                        "Group {} left by a stop ended, but its run or result was not settled; the"
                                + " next open settles it: {}",
                        LogText.of(group),
                        LogText.of(String.valueOf(unsettled.getMessage())));
            }
        }

        /** The project's worker: runs each group queued, then tells the windows what it wrote. */
        private void worked(final WorkRun work) {
            runner.work(
                    (left, write) ->
                            around(work)
                                    .run(
                                            left,
                                            () -> {
                                                write.run();
                                                saved.run();
                                            }));
        }

        @Override
        public @Nullable CommandOutcome queue(final CommandGroup group) {
            return runner.queue(group);
        }

        @Override
        public org.fuin.porelo.planner.store.Basis seenBy(
                final String window,
                final org.fuin.porelo.planner.store.Basis seen,
                final Board board) {
            return runner.seenBy(window, seen, board);
        }

        @Override
        public org.fuin.porelo.planner.store.SaveTurns turns() {
            return runner.turns();
        }

        /** Runs the groups waiting at open, then tells the windows what it wrote. */
        private void resumed(final WorkRun work) {
            final boolean ended;
            try {
                ended = runner.resume(atOpen, around(work));
            } catch (final RuntimeException closed) {
                // Drained before it began, or the outbox closed: the next open runs what waits.
                LOG.warn(
                        "The groups waiting at open were not run: {}",
                        LogText.of(String.valueOf(closed.getMessage())));
                return;
            }
            // After the groups that waited: a mark among them is written before it is cleared.
            work.settleMarks();
            if (ended) {
                saved.run();
            }
        }

        /** Runs a group's write under the work record's lock after any save on what it touches. */
        private CommandRunner.Around around(final WorkRun work) {
            return (left, write) ->
                    work.gate()
                            .aloneAfter(
                                    board -> Touched.by(left, board),
                                    marked,
                                    () -> {
                                        write.run();
                                        return true;
                                    });
        }

        @Override
        public void takeNoMore() {
            setNoMore();
            runner.takeNoMore();
        }

        /** Sets no further run of the saves held back for the tracker. */
        private synchronized void setNoMore() {
            drained = true;
            cancel.run();
        }

        @Override
        public boolean drain(final Duration within) {
            setNoMore();
            final boolean ended = runner.drain(within);
            final @Nullable KeptKeys opened = keys;
            if (opened != null) {
                opened.close();
            }
            return ended;
        }

        @Override
        public HeldSaves held(final RefusedEventResave runs) {
            return new OutboxHeldSaves(outbox, runner, new OutboxResave(runs, outbox), keys);
        }
    }
}
