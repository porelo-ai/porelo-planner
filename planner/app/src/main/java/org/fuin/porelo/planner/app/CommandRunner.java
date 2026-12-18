package org.fuin.porelo.planner.app;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CallTimes;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.CommandWritten;
import org.fuin.porelo.planner.store.GroupWritten;
import org.fuin.porelo.planner.store.Judgment;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Rebasing;
import org.fuin.porelo.planner.store.SaveOrder;
import org.fuin.porelo.planner.store.SaveTurns;
import org.fuin.porelo.planner.store.StatesBefore;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Touched;
import org.fuin.porelo.planner.store.git.LogText;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs command groups from the outbox one group at a time per item and several items at once: a
 * group is judged once, on the store's one read for its rules, then every command left is begun on
 * disk together, written with the store's one call, and ended on disk by its own outcome, so a
 * conflict or failure on one item leaves the commands on other items written. The outbox is right
 * after a crash at any point: every command begun may stand, and the next open settles each against
 * the board. The read after is made once per group.
 */
final class CommandRunner implements CommandQueue {

    /** How often a command the store was too busy for is tried before it waits for a later run. */
    static final int BUSY_TRIES = 3;

    /**
     * How many of the shortest waits a save waits that the store stayed too busy for, before it is
     * sent again.
     */
    static final int BUSY_WAITS = 30;

    /** The shortest wait before a save the tracker limited is sent again, at the factor 1. */
    static final Duration SHORTEST_WAIT = Duration.ofSeconds(1);

    /**
     * How long a save on the call waits for its turn at the services factor 1: its caller, an
     * agent's tool among them, hears the answer before it gives up after 90 seconds.
     */
    static final Duration CALL_WAIT = Duration.ofSeconds(60);

    /** How often the pause before a group's next try doubles: to about a minute. */
    private static final int MOST_DOUBLINGS = 6;

    private static final Logger LOG = LoggerFactory.getLogger(CommandRunner.class);

    private final CommandOutbox outbox;
    private final PlanningStore store;
    private final Duration shortestWait;
    private final Runnable waited;
    private final PlanSaves plans;
    private final Object gate = new Object();

    /**
     * Which save may run beside which. A turn is taken only by a thread that holds the lock its
     * group's write needs, never waited for one with: so no save waits for the lock on a turn that
     * the lock's holder waits for.
     */
    private final SaveOrder order = new SaveOrder(Integer.MAX_VALUE);

    /** When the worker tries a group again whose lock it did not get; guarded by the gate. */
    private final Map<String, Retry> retries = new HashMap<>();

    /**
     * One group's next try.
     *
     * @param at when, by {@link System#nanoTime}
     * @param tries how many failed before
     */
    private record Retry(long at, int tries) {}

    private final Set<String> running = new HashSet<>();

    /** Whether no other group is begun; set before {@code draining} or with it. */
    private boolean stopping;

    /** Whether no group is taken at all, those of a running save included. */
    private boolean draining;

    private int active;

    /** The groups queued for the project's worker, in the order taken; guarded by the gate. */
    private final java.util.ArrayDeque<String> queued = new java.util.ArrayDeque<>();

    /** The queued group the worker runs now, or null; guarded by {@code gate}. */
    private @Nullable String working;

    /**
     * The items of the group the worker runs now; set once it is taken, guarded by {@code gate}.
     */
    private List<String> workingItems = List.of();

    /** Told when the worker's group is marked begun, so its windows see it saving. */
    private volatile Runnable begun = () -> {};

    /** Told each group the worker or a resume tried, once no thread runs it any more. */
    private volatile java.util.function.Consumer<String> tried = group -> {};

    /** The save on the call whose place this thread has, or null. */
    private final ThreadLocal<@Nullable String> own = new ThreadLocal<>();

    /**
     * What the save on the call whose place this thread has need not name: the items it made, and
     * what was told of it already.
     */
    private final ThreadLocal<Set<String>> excused = ThreadLocal.withInitial(HashSet::new);

    private volatile Duration callWait = CALL_WAIT;

    /** The threads that wait for a group's lock, which a drain wakes; guarded by the gate. */
    private final Set<Thread> waiting = new HashSet<>();

    /**
     * Runs one project's commands.
     *
     * @param outbox the project's outbox, open
     * @param store the project's store
     */
    CommandRunner(final CommandOutbox outbox, final PlanningStore store) {
        this(outbox, store, SHORTEST_WAIT, () -> {}, PlanSaves.NONE);
    }

    /**
     * Runs one project's commands, a save the tracker limited sent again once its wait passed, with
     * no plan told of its moves.
     *
     * @param outbox the project's outbox, open
     * @param store the project's store
     * @param shortestWait the shortest wait before a save the tracker limited is sent again
     * @param waited told each time a group is put back to wait for the tracker
     */
    CommandRunner(
            final CommandOutbox outbox,
            final PlanningStore store,
            final Duration shortestWait,
            final Runnable waited) {
        this(outbox, store, shortestWait, waited, PlanSaves.NONE);
    }

    /**
     * Runs one project's commands, a save the tracker limited sent again once its wait passed.
     *
     * @param outbox the project's outbox, open
     * @param store the project's store
     * @param shortestWait the shortest wait before a save the tracker limited is sent again
     * @param waited told each time a group is put back to wait for the tracker, so its next run is
     *     set
     * @param plans the project's plan, told of the moves of a window's and a task's save
     */
    CommandRunner(
            final CommandOutbox outbox,
            final PlanningStore store,
            final Duration shortestWait,
            final Runnable waited,
            final PlanSaves plans) {
        this.outbox = outbox;
        this.store = store;
        this.shortestWait = shortestWait;
        this.waited = waited;
        this.plans = plans;
    }

    /**
     * The project's plan as the runner tells it the moves of a window's and a task's save: read
     * before the save's write and kept in the outbox with its command, then written to the plan's
     * log by the command's id once the write stands, at once or at the next start. A run's save is
     * told by its run and never here.
     */
    interface PlanSaves {

        /** No plan: no move is kept or told. */
        PlanSaves NONE =
                new PlanSaves() {
                    @Override
                    public Map<String, CommandOutbox.PlanDue> moving(final List<Command> commands) {
                        return Map.of();
                    }

                    @Override
                    public @Nullable String record(
                            final String command, final CommandOutbox.PlanDue due) {
                        return "no plan is kept";
                    }
                };

        /**
         * The plan's events the commands about to be written make, read before their write.
         *
         * @param commands the commands, in their group's order
         * @return each command's events by its id; a command the plan tells nothing of is left out
         */
        Map<String, CommandOutbox.PlanDue> moving(List<Command> commands);

        /**
         * Writes a written command's events to the plan's log by its id, each once.
         *
         * @param command the command's id
         * @param due its events, as read before its write
         * @return null when they are in the log, else why they never can be, such as no plan
         *     running any more
         * @throws RuntimeException when the log cannot be written now; the events stay due
         */
        @Nullable String record(String command, CommandOutbox.PlanDue due);
    }

    @Override
    public CommandOutcome submit(final CommandGroup group) {
        return submitted(group, true);
    }

    @Override
    public CommandOutcome submitUnread(final CommandGroup group) {
        return submitted(group, false);
    }

    private CommandOutcome submitted(final CommandGroup group, final boolean read) {
        enter();
        try {
            if (!take(group.id())) {
                throw new IllegalStateException("The group " + group.id() + " runs already.");
            }
            try {
                return ahead(
                        group.id(),
                        () -> names(group.commands(), List.of(), group.window()),
                        () -> outbox.enqueue(group),
                        true,
                        read);
            } finally {
                hand(group.id());
            }
        } finally {
            leave();
        }
    }

    /**
     * Takes a group into the outbox, every command waiting, and hands it to the project's worker,
     * which runs it after every group queued before it; nothing of it is sent here.
     *
     * @param group the group
     * @throws StoreException.Busy while the runner drains; nothing is queued
     * @throws IllegalArgumentException for a group or command id the outbox holds already
     * @throws org.fuin.porelo.planner.core.WorkRefusal when the outbox cannot keep it
     */
    @Override
    public @Nullable CommandOutcome queue(final CommandGroup group) {
        enter();
        try {
            final SaveOrder.Names names = names(group.commands(), List.of(), group.window());
            synchronized (gate) {
                // Taken in the order of the outbox: no other group is queued between the two.
                outbox.enqueue(group);
                order.admitKept(group.id(), names);
                queued.addLast(group.id());
                gate.notifyAll();
            }
            return null;
        } finally {
            leave();
        }
    }

    @Override
    public org.fuin.porelo.planner.store.Basis seenBy(
            final String window,
            final org.fuin.porelo.planner.store.Basis seen,
            final Board board) {
        final Map<String, String> left = outbox.left(window);
        if (left.isEmpty()) {
            return seen;
        }
        final org.fuin.porelo.planner.store.Basis all =
                org.fuin.porelo.planner.store.Basis.of(board);
        org.fuin.porelo.planner.store.Basis judged = seen;
        for (final Map.Entry<String, org.fuin.porelo.planner.store.Version> item :
                seen.items().entrySet()) {
            final org.fuin.porelo.planner.store.@Nullable Version held = all.of(item.getKey());
            final @Nullable String own = left.get(item.getKey());
            if (held != null
                    && !held.equals(item.getValue())
                    && own != null
                    && own.equals(held.value())) {
                judged = judged.with(item.getKey(), held);
            }
        }
        return judged;
    }

    /**
     * Hands groups waiting in the outbox to the project's worker, after those it holds, as a
     * restart's resume does with the groups left waiting at open.
     *
     * @param groups the groups' ids, in the order taken
     */
    void feed(final java.util.Collection<String> groups) {
        groups.forEach(this::admitted);
        synchronized (gate) {
            groups.stream().filter(group -> !queued.contains(group)).forEach(queued::addLast);
            gate.notifyAll();
        }
    }

    /**
     * Tells the groups handed to the worker and not yet run by it, in the order taken.
     *
     * @return their ids
     */
    List<String> queued() {
        synchronized (gate) {
            return List.copyOf(queued);
        }
    }

    /**
     * The project's worker: runs the groups handed to it one after another, each the first whose
     * turn it is, as a resumed group runs, under {@code around} and taken first, until the runner
     * drains. A group whose end is refused or held is kept for the owner account as any run's is; a
     * group another thread runs, as a resend, is passed over; a group whose wait for its lock fails
     * keeps its place and is tried again, and only groups that touch nothing of it run before.
     *
     * @param around runs each group's write under the lock its items need
     */
    void work(final Around around) {
        while (true) {
            final String next;
            synchronized (gate) {
                @Nullable String found = null;
                while (!stopping && (found = startable()) == null) {
                    try {
                        TimeUnit.NANOSECONDS.timedWait(gate, untilRetry());
                    } catch (final InterruptedException stopped) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                if (stopping || found == null) {
                    return;
                }
                next = found;
                working = next;
                workingItems = List.of();
            }
            final List<String> items = new ArrayList<>();
            try {
                outbox.told(next).forEach(told -> items.add(told.target()));
            } catch (final RuntimeException gone) {
                // Dropped or ended meanwhile: its run below finds it so.
            }
            synchronized (gate) {
                if (next.equals(working)) {
                    workingItems = items.stream().distinct().toList();
                }
            }
            try {
                enter();
            } catch (final StoreException.Busy drained) {
                return;
            }
            final java.util.concurrent.locks.@Nullable Lock alone = turn;
            if (alone != null) {
                alone.lock();
            }
            // The worker's write is no call's, so it has a line of its own, timed as a call's is.
            final org.fuin.porelo.planner.store.CallPhases phases =
                    org.fuin.porelo.planner.store.CallPhases.open(nanos);
            boolean stopped = false;
            try {
                if (!aside(List.of(next), around, true)) {
                    stopped = true;
                    return;
                }
            } finally {
                final String spent = phases.end();
                final boolean waits;
                synchronized (gate) {
                    waits = stopped || retries.containsKey(next);
                    if (!waits) {
                        queued.remove(next);
                    }
                    working = null;
                    workingItems = List.of();
                }
                if (!waits) {
                    LOG.info(
                            "Wrote queued group {} of project {}: {}",
                            LogText.of(next),
                            LogText.of(outbox.project()),
                            spent);
                }
                if (alone != null) {
                    alone.unlock();
                }
                leave();
            }
        }
    }

    /**
     * The items of a group while the worker writes it, kept written or not yet.
     *
     * @param group the group's id
     * @return its items, or empty when the worker does not run it now
     */
    java.util.Optional<List<String>> working(final String group) {
        synchronized (gate) {
            return group.equals(working)
                    ? java.util.Optional.of(workingItems)
                    : java.util.Optional.empty();
        }
    }

    /**
     * A turn the worker takes for each group it runs, from before its line is opened until the
     * group left the queue; none in the planner. Whoever shares the clock the lines are timed by
     * and must not run beside a group's write takes it too.
     */
    private volatile java.util.concurrent.locks.@Nullable Lock turn;

    /**
     * Has the worker take the turn given for each group it runs.
     *
     * @param taken the turn
     */
    void takesTurns(final java.util.concurrent.locks.Lock taken) {
        turn = taken;
    }

    /** The clock each line of a group the worker wrote is timed by. */
    private volatile java.util.function.LongSupplier nanos = System::nanoTime;

    /**
     * Times each line of a group the worker wrote by the clock given.
     *
     * @param clock a monotonic clock in nanoseconds, as {@link System#nanoTime()}
     */
    void timedBy(final java.util.function.LongSupplier clock) {
        nanos = clock;
    }

    /**
     * Has the given tell run each time the worker marks the group it runs begun.
     *
     * @param told what tells the windows
     */
    void onBegun(final Runnable told) {
        begun = told;
    }

    /**
     * Tells each group the worker or a resume tried once no thread runs it any more, whether it
     * ended or still waits.
     *
     * @param told takes the group's id; it throws nothing
     */
    void onTried(final java.util.function.Consumer<String> told) {
        tried = told;
    }

    /** Tells the windows that the worker's group began to be written; a failed tell is logged. */
    private void tellBegun(final String group) {
        final boolean worked;
        synchronized (gate) {
            worked = group.equals(working);
        }
        if (!worked) {
            return;
        }
        try {
            begun.run();
        } catch (final RuntimeException untold) {
            LOG.warn("Group {} began, but it was not told: {}", LogText.of(group), cause(untold));
        }
    }

    /**
     * Runs the write of one group resumed at open under the lock its items need, such as the work
     * record's lock after any save in flight on them, so it never lands between the stages of a
     * move that holds that lock.
     */
    @FunctionalInterface
    interface Around {

        /**
         * Runs the write once the items are free to write.
         *
         * @param left the group's commands not written yet, which name what the write touches
         * @param write the group's run
         * @throws RuntimeException when the lock is not had, such as {@code StoreException.Busy}
         *     after the wait; the group then stays as it was
         */
        void run(List<Command> left, Runnable write);
    }

    /**
     * Runs the groups left waiting at open, one after another, until the runner drains. A group
     * queued since, by a submit or a resend whose thread handed it back, is its submitter's alone
     * and is never run here. First it names the task on each command of a task's group whose record
     * was due at the open, which a stop cut off before its run named it, and marks each named so no
     * later start names it again.
     *
     * <p>Each group is taken first, so a resend of it meanwhile answers that it runs already, and
     * then run inside {@code around} with its commands left to write: it waits there for the lock a
     * staged move holds across its stages and for a save in flight on the same items. A group whose
     * wait fails is logged and stays waiting for the next open; one the runner began to drain for
     * while it waited is not run.
     *
     * @param atOpen the groups waiting when the outbox opened, taken before the project was given
     * @param around runs each group's write under the lock its items need
     * @return false when the runner began to drain before every group was run
     */
    boolean resume(final java.util.Collection<String> atOpen, final Around around) {
        enter();
        try {
            // Writes whose plan's events were due at the open were cut off before they were told.
            for (final CommandOutbox.Unrecorded found : outbox.unrecorded()) {
                told(found.id(), found.due());
            }
            // Writes whose record was due at the open were cut off before their run named them.
            for (final CommandOutbox.Unnamed found : outbox.unnamed()) {
                final CommandOutcome.Created made = found.created();
                recorded(
                        found.caller(),
                        Map.of(),
                        List.of(found.command()),
                        made == null ? Map.of() : Map.of(found.command().id(), made));
                marked(List.of(found.command()));
            }
            return aside(
                    outbox.waiting().stream().filter(atOpen::contains).toList(), around, false);
        } finally {
            leave();
        }
    }

    /**
     * Sends again each group the tracker's wait held back whose wait has passed, as {@link #resume}
     * runs a group: taken first, then run inside {@code around} on the board as it then stands.
     *
     * @param around runs each group's write under the lock its items need
     * @return false when the runner began to drain before every group was run
     * @throws StoreException.Busy while the runner drains; every group stays waiting
     */
    boolean resumeDue(final Around around) {
        enter();
        try {
            return aside(outbox.due(), around, false);
        } finally {
            leave();
        }
    }

    /** Runs the groups given one after another, each taken first, as {@link #resume} says. */
    private boolean aside(
            final List<String> groups, final Around around, final boolean queuedWork) {
        for (final String group : groups) {
            if (closing()) {
                return false;
            }
            if (!take(group)) {
                // Resent or submitted meanwhile: the thread that took it runs it alone.
                continue;
            }
            try {
                switch (resumed(group, around, queuedWork)) {
                    case DRAINED -> {
                        return false;
                    }
                    case WAITS -> again(group, false);
                    case RAN -> {}
                }
            } catch (final RuntimeException failed) {
                if (closing()) {
                    // The drain ended its wait: it stays waiting for the next open.
                    return false;
                }
                // One group's failure never keeps the next from its run.
                LOG.warn("Group {} could not be run now: {}", LogText.of(group), cause(failed));
                again(group, true);
            } finally {
                awoken();
                hand(group);
                tried.accept(group);
            }
        }
        return true;
    }

    /**
     * Runs one group taken for the resume inside {@code around}, once its turn came. For a group
     * queued for the worker, an {@link Error} the store's call threw goes on once the group is left
     * begun on disk, as it went on to the caller when the caller wrote it: the worker dies as a
     * planner that dies, and the next open settles the group against what the tracker holds.
     */
    private Resumed resumed(final String group, final Around around, final boolean queuedWork) {
        admitted(group);
        final List<Command> left = OutboxStates.unwritten(outbox.told(group));
        final java.util.concurrent.atomic.AtomicReference<Resumed> ran =
                new java.util.concurrent.atomic.AtomicReference<>(Resumed.DRAINED);
        synchronized (gate) {
            if (stopping) {
                return Resumed.DRAINED;
            }
            waiting.add(Thread.currentThread());
        }
        around.run(
                left,
                () -> {
                    // The wait is over: no drain interrupts the write that follows.
                    synchronized (gate) {
                        waiting.remove(Thread.currentThread());
                        if (stopping) {
                            return;
                        }
                    }
                    if (!turn(group)) {
                        ran.set(Resumed.WAITS);
                        return;
                    }
                    ran.set(Resumed.RAN);
                    final CommandOutcome outcome = inTurn(group, false, true, true);
                    if (queuedWork
                            && outcome instanceof CommandOutcome.Refused refused
                            && refused.cause() instanceof Error error) {
                        throw error;
                    }
                });
        return Objects.requireNonNull(ran.get());
    }

    /**
     * Ends the resume's wait for a group, clearing an interrupt a drain gave it, so nothing after
     * it, such as a file the outbox writes, is cut short by it.
     */
    private void awoken() {
        final boolean drained;
        synchronized (gate) {
            waiting.remove(Thread.currentThread());
            drained = stopping;
        }
        if (drained) {
            Thread.interrupted();
        }
    }

    /**
     * Stops the runner: refuses new groups, waits for every group under way, each waiting for its
     * turn and each write already at the store, and the groups resumed at open, then closes the
     * outbox, all within the time given. A resumed group still waiting for its lock is woken and
     * stays waiting in the outbox for the next open. A command still at the store then stays begun
     * in the file, and the next open settles it.
     *
     * @param within the most time to wait
     * @return true when every group under way ended in time
     */
    boolean drain(final Duration within) {
        final long end = System.nanoTime() + within.toNanos();
        boolean drained;
        synchronized (gate) {
            draining = true;
            takeNoMore();
            try {
                while (active > 0) {
                    final long left = end - System.nanoTime();
                    if (left <= 0) {
                        break;
                    }
                    TimeUnit.NANOSECONDS.timedWait(gate, left);
                }
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            drained = active == 0;
        }
        outbox.close();
        return drained;
    }

    /**
     * Begins no other group, and waits for nothing: the worker ends after the group it runs, each
     * group that waits for its lock stays waiting in the outbox for the next open, and a save on
     * the call that waits for its turn is told it was not sent. A running save still sends its
     * groups. A second call changes nothing, so no thread is woken twice.
     */
    void takeNoMore() {
        synchronized (gate) {
            if (stopping) {
                return;
            }
            stopping = true;
            // The worker waiting for a group and the saves waiting for their turn end.
            gate.notifyAll();
            // A group waiting for its lock is never run now; each such wait ends at once.
            waiting.forEach(Thread::interrupt);
        }
    }

    private void enter() {
        synchronized (gate) {
            if (draining) {
                // A wait, not a refusal: the call is answered busy and the group stays as it was.
                throw new StoreException.Busy(outbox.source().repository());
            }
            active++;
        }
    }

    private void leave() {
        synchronized (gate) {
            active--;
            gate.notifyAll();
        }
    }

    private boolean closing() {
        synchronized (gate) {
            return stopping;
        }
    }

    /**
     * Sends a held group again, each command with the versions it was judged on.
     *
     * @param group the group's id
     * @return what became of it
     * @throws StoreException.Busy while the runner drains; the group stays as it was
     * @throws IllegalStateException when another thread runs the group, or the outbox holds it no
     *     longer or not held
     */
    CommandOutcome resend(final String group) {
        enter();
        try {
            if (!take(group)) {
                throw new IllegalStateException("The group " + group + " runs already.");
            }
            try {
                final boolean held =
                        outbox.pending().stream()
                                .filter(each -> !each.earlier() && each.id().equals(group))
                                .flatMap(each -> each.commands().stream())
                                .map(CommandOutbox.Told::state)
                                .anyMatch(
                                        state ->
                                                state == CommandOutbox.State.HELD
                                                        || state == CommandOutbox.State.REFUSED);
                if (!held) {
                    // The outbox says why it cannot be sent again, before anything waits for it.
                    outbox.resend(group);
                    throw new IllegalStateException("The group " + group + " is not held.");
                }
                return ahead(group, () -> names(group), () -> outbox.resend(group), false, true);
            } finally {
                hand(group);
            }
        } finally {
            leave();
        }
    }

    /**
     * How long after a try whose outcome the tracker did not tell it is judged.
     *
     * @return the wait
     */
    Duration untoldWait() {
        return untoldWait;
    }

    /** Sets how long after a try whose outcome the tracker did not tell it is judged. */
    void untoldWaits(final Duration wait) {
        untoldWait = wait;
    }

    /** What a look for a held group's commands showed, and for which of its tries, and when. */
    private record Looks(
            java.time.Instant tried,
            java.time.Instant at,
            Map<String, org.fuin.porelo.planner.store.Sought> shown) {}

    /**
     * Has the store look for what stands of a held group's commands, once for a try and again only
     * after the wait, so a save that stays held does not ask the tracker at every board read.
     *
     * @param group the group
     * @param tried its untold try
     * @return the looks by command id, or empty when the tracker could not be read
     */
    java.util.Optional<Map<String, org.fuin.porelo.planner.store.Sought>> looks(
            final CommandOutbox.Group group, final CommandOutbox.Try tried) {
        final java.time.Instant now = outbox.clock().instant();
        final @Nullable Looks before = looks.get(group.id());
        if (before != null
                && before.tried().equals(tried.at())
                && now.isBefore(before.at().plus(untoldWait))) {
            return java.util.Optional.of(before.shown());
        }
        final Map<String, org.fuin.porelo.planner.store.Sought> shown = new HashMap<>();
        for (final Command command : OutboxStates.unwritten(group.commands())) {
            final org.fuin.porelo.planner.store.@Nullable Sought sought;
            try {
                sought = store.sought(command);
            } catch (final RuntimeException unread) {
                LOG.warn(
                        "Looking for what stands of group {} failed: {}",
                        LogText.of(group.id()),
                        cause(unread));
                return java.util.Optional.empty();
            }
            if (sought != null) {
                shown.put(command.id(), sought);
            }
        }
        looks.put(group.id(), new Looks(tried.at(), now, Map.copyOf(shown)));
        return java.util.Optional.of(shown);
    }

    /**
     * Sends a held window's group again on the planner's own judgment, each command with the
     * versions it was judged on, only while it stands as judged: its one untold try, its newest,
     * ended at the time given, and the wait after it passed by the outbox's own clock. A group
     * tried again since, by a resend of the person's or an earlier one of the planner's, is left as
     * it is, so the planner sends a group again on its own at most once.
     *
     * @param group the group's id
     * @param tried when its untold try ended, as judged
     * @param judged the judgment, which names the commands that stand and are not sent
     * @return what became of it
     * @throws StoreException.Busy while the runner drains; the group stays as it was
     * @throws IllegalStateException when another thread runs the group, or it no longer stands as
     *     judged
     */
    CommandOutcome resendUntold(
            final String group,
            final java.time.Instant tried,
            final UnknownOutcomes.Judgment judged) {
        enter();
        try {
            if (!take(group)) {
                throw new IllegalStateException("The group " + group + " runs already.");
            }
            try {
                final boolean asJudged =
                        outbox.pending().stream()
                                .filter(each -> !each.earlier() && each.id().equals(group))
                                .findFirst()
                                .flatMap(UnknownOutcomes::resendable)
                                .map(CommandOutbox.Try::at)
                                .filter(tried::equals)
                                .isPresent();
                if (!asJudged) {
                    throw new IllegalStateException(
                            "The group " + group + " was tried again since it was judged.");
                }
                // The wait is measured by the clock the try was timed by, whatever the caller's.
                if (outbox.clock().instant().isBefore(tried.plus(untoldWait))) {
                    throw new IllegalStateException(
                            "The group " + group + " was tried too recently to be sent again.");
                }
                try {
                    return ahead(
                            group,
                            () -> names(group),
                            () -> outbox.resendUntold(group, judged.found(), judged.versions()),
                            false,
                            true);
                } finally {
                    looks.remove(group);
                    outbox.resentUntold(group);
                }
            } finally {
                hand(group);
            }
        } finally {
            leave();
        }
    }

    /**
     * Keeps a held group the board shows written as written, never while it runs or the runner
     * drains, and only while it stands as judged: held, with exactly the tries it was judged by.
     * The check and the write happen under one take of the group, so a resend begun between the
     * judgment and here leaves the group to its own outcome.
     *
     * @param group the group's id
     * @param revision the revision of the board that showed it written
     * @param items the items it wrote or made
     * @param tries the group's tries as it was judged by
     * @param note how the planner ended it: found written, or needless
     * @throws StoreException.Busy while the runner drains; the group stays as it was
     * @throws IllegalStateException when the group runs, was tried again since it was judged, or
     *     the outbox holds it no longer or not held
     */
    void landed(
            final String group,
            final String revision,
            final List<String> items,
            final List<CommandOutbox.Try> tries,
            final CommandOutbox.Note note) {
        enter();
        try {
            if (!take(group)) {
                throw new IllegalStateException("The group " + group + " runs already.");
            }
            try {
                final boolean asJudged =
                        outbox.pending().stream()
                                .filter(each -> !each.earlier() && each.id().equals(group))
                                .findFirst()
                                .filter(HeldSaveLines::stopped)
                                .filter(each -> each.tries().equals(tries))
                                .isPresent();
                if (!asJudged) {
                    throw new IllegalStateException(
                            "The group " + group + " was tried again since it was judged.");
                }
                outbox.landed(group, revision, items, note);
            } finally {
                hand(group);
            }
        } finally {
            leave();
        }
    }

    /**
     * Removes a held group from the outbox, never while it runs or the runner drains.
     *
     * @param group the group's id
     * @throws StoreException.Busy while the runner drains; the group stays as it was
     * @throws IllegalStateException when the group runs, or the outbox holds it no longer or not
     *     held
     */
    void drop(final String group) {
        enter();
        try {
            if (!take(group)) {
                throw new IllegalStateException("The group " + group + " runs already.");
            }
            try {
                outbox.drop(group);
            } finally {
                hand(group);
            }
        } finally {
            leave();
        }
    }

    /**
     * Drops a group its caller sends again in part, when the outbox keeps it refused or held and
     * none of it waits or is begun; a group the outbox keeps nothing of, or one still to run, is
     * left as it is.
     *
     * @param group the group's id
     * @throws StoreException.Busy while the runner drains; the group stays as it was
     */
    @Override
    public void forget(final String group) {
        enter();
        try {
            if (!take(group)) {
                return;
            }
            try {
                if (outbox.droppable(group)) {
                    outbox.drop(group);
                }
            } finally {
                hand(group);
            }
        } finally {
            leave();
        }
    }

    @Override
    public boolean letGo(final String group) {
        enter();
        try {
            if (!take(group)) {
                return false;
            }
            try {
                return outbox.letGo(group);
            } finally {
                hand(group);
            }
        } finally {
            leave();
        }
    }

    /**
     * Tells what the runner and its outbox hold of a group.
     *
     * @param group the group's id
     * @return what they hold, or null when nothing of it is here
     */
    @Nullable Known held(final String group) {
        synchronized (gate) {
            if (running.contains(group)) {
                return new Known.Untold();
            }
        }
        return outbox.known(group);
    }

    /** Takes a group for this thread alone; false when another thread runs it. */
    private boolean take(final String group) {
        synchronized (gate) {
            return running.add(group);
        }
    }

    private void hand(final String group) {
        synchronized (gate) {
            running.remove(group);
        }
    }

    /** What became of one try of the worker or a resume to run a group. */
    private enum Resumed {
        /** It ran. */
        RAN,
        /** It is not its turn: nothing of it was run. */
        WAITS,
        /** The runner began to drain: nothing of it was run. */
        DRAINED
    }

    /**
     * Admits what the outbox still has to send, in the file's order, before the project is given
     * and any new save enters. A group held for a person is none of them, or every later save of
     * its items would wait for that person.
     */
    void opened() {
        outbox.toSend().forEach(this::admitted);
    }

    /**
     * Takes a group out of the order that ended without a run, such as one held or let go.
     *
     * @param group the group's id
     */
    void left(final String group) {
        synchronized (gate) {
            order.finished(group);
            retries.remove(group);
            gate.notifyAll();
        }
    }

    /**
     * Tells whether a group waits for its turn.
     *
     * @param group the group's id
     * @return true while another holds it back or nobody has started it
     */
    boolean waits(final String group) {
        return order.waits(group);
    }

    /** How many groups are waiting for their turn or have it now. */
    int ordered() {
        return order.size();
    }

    /** Admits a group of the outbox that is not in the order yet. */
    private void admitted(final String group) {
        if (!order.holds(group)) {
            final SaveOrder.Names names = toSend(group);
            synchronized (gate) {
                if (!order.holds(group)) {
                    order.admitKept(group, names);
                }
            }
        }
    }

    /** What a group touches on the board as it stands; what it still has to write alone. */
    private SaveOrder.Names names(final String group) {
        return names(outbox.left(group, true), outbox.left(group, false), outbox.window(group));
    }

    /**
     * What a group touches on the board as it stands that the planner itself still sends: a command
     * of it refused or held is the person's, and a later save of its item never waits for one.
     */
    private SaveOrder.Names toSend(final String group) {
        return names(
                outbox.leftToSend(group, true),
                outbox.leftToSend(group, false),
                outbox.window(group));
    }

    /**
     * What commands touch, and the window that sent them: its saves stay in the order it sent them,
     * since each may rest on the one before.
     */
    private SaveOrder.Names names(
            final List<Command> queued, final List<Command> restored, final String window) {
        @Nullable Board board;
        try {
            board = store.board();
        } catch (final RuntimeException unread) {
            // Named without its links: the group is named anew when it starts, and is judged only
            // once the board is read.
            LOG.debug("A save is named without a board: {}", cause(unread));
            board = null;
        }
        final Set<String> written = new HashSet<>();
        final Set<String> read = new HashSet<>();
        if (board == null) {
            queued.forEach(command -> written.add(Rebasing.target(command)));
            restored.forEach(command -> written.add(Rebasing.target(command)));
        } else {
            for (final SaveOrder.Names names :
                    List.of(Touched.names(queued, board), Touched.restored(restored, board))) {
                written.addAll(names.written());
                read.addAll(names.read());
            }
        }
        if (!window.isEmpty()) {
            written.add("window:" + window);
        }
        return new SaveOrder.Names(written, read);
    }

    /** Starts a group named anew if its turn came; it keeps its place and holds nothing if not. */
    private boolean turn(final String group) {
        final SaveOrder.Names names = toSend(group);
        synchronized (gate) {
            return begins(group, names, false);
        }
    }

    /**
     * Begins a group if its turn came: the one place where one begins, so none begins once the stop
     * has. Called under the gate, where the stop is set.
     *
     * @param step whether the group is a step of a save on the call that has begun already, which
     *     goes on to its end
     * @throws StoreException.Busy when the planner stops; nothing of the group is sent
     */
    private boolean begins(final String group, final SaveOrder.Names names, final boolean step) {
        if (stopping && !step) {
            throw new StoreException.Busy(outbox.source().repository());
        }
        return order.start(group, names, outbox.clock().instant()) == SaveOrder.Answer.RUNNING;
    }

    /**
     * Runs a group whose caller waits for it and may hold the lock the waiting groups need: it goes
     * ahead of those and waits only for the groups running now.
     *
     * @param named names the group anew
     * @param sends puts the group among those to send, once it begins and not before: one refused
     *     as not sent must not wait in the outbox for the next start
     */
    private CommandOutcome ahead(
            final String group,
            final java.util.function.Supplier<SaveOrder.Names> named,
            final Runnable sends,
            final boolean answered,
            final boolean read) {
        SaveOrder.Names names = named.get();
        final @Nullable String within = own.get();
        if (within != null) {
            tellUnnamed(within, names);
        }
        synchronized (gate) {
            if (within == null) {
                // It waits for no earlier save the tracker limited either: that one needs the lock
                // this caller holds, so it would wait for itself, and the check of the versions
                // refuses what would overwrite.
                order.admitAhead(group, names);
            } else {
                order.admitWithin(group, names, within);
            }
        }
        boolean interrupted = false;
        try {
            boolean runs = false;
            boolean sent = false;
            try {
                while (!runs) {
                    synchronized (gate) {
                        runs = begins(group, names, within != null);
                        if (!runs) {
                            try {
                                gate.wait();
                            } catch (final InterruptedException later) {
                                // It is run and answered all the same, as one under way is.
                                interrupted = true;
                            }
                        }
                    }
                    if (!runs) {
                        // The save it waited for may have changed what it touches.
                        names = named.get();
                    }
                }
                sends.run();
                sent = true;
            } finally {
                if (!sent) {
                    // Nobody tries it again here: left in the order it would hold others for ever.
                    left(group);
                }
            }
            final CommandOutcome outcome = inTurn(group, answered, read, false);
            if (within != null) {
                created(outcome)
                        .values()
                        .forEach(
                                made -> {
                                    excused.get().add(made.item());
                                    excused.get().addAll(made.issues());
                                });
            }
            return outcome;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Warns of what a save on the call writes and did not name when it took its place, each once:
     * nothing keeps another save of it apart. The save goes on, as its versions are still checked.
     */
    private void tellUnnamed(final String within, final SaveOrder.Names names) {
        final List<String> missing =
                order.unnamed(within, names).stream()
                        // The window orders its own saves and is nothing they write.
                        .filter(name -> !name.startsWith("window:"))
                        .filter(excused.get()::add)
                        .sorted()
                        .toList();
        if (!missing.isEmpty()) {
            LOG.warn(
                    "A save of project {} on the call writes {} names it did not name: {}",
                    LogText.of(outbox.project()),
                    missing.size(),
                    LogText.of(
                            missing.stream()
                                    // A repository's name stays out of the log.
                                    .map(name -> name.replaceFirst(":.*", " of a repository"))
                                    .collect(java.util.stream.Collectors.joining(", "))));
        }
    }

    private static Map<String, CommandOutcome.Created> created(final CommandOutcome outcome) {
        return switch (outcome) {
            case CommandOutcome.Done done -> done.created();
            case CommandOutcome.Refused refused -> refused.created();
            case CommandOutcome.Held held -> held.created();
        };
    }

    /** How long after a try whose outcome the tracker did not tell it is judged. */
    private volatile Duration untoldWait = UnknownOutcomes.WAIT;

    /** The last look for each held group whose outcome the tracker did not tell. */
    private final Map<String, Looks> looks = new java.util.concurrent.ConcurrentHashMap<>();

    /** Sets how long a save on the call waits for its turn. */
    void callsWait(final Duration most) {
        callWait = most;
    }

    @Override
    public SaveTurns turns() {
        return this::admitted;
    }

    private SaveTurns.Turn admitted(final SaveOrder.Names names) {
        if (own.get() != null) {
            // A save inside one of this thread's own: it has that one's place.
            return SaveTurns.NONE.admit(names);
        }
        final CallTurn turn = new CallTurn("call:" + java.util.UUID.randomUUID());
        synchronized (gate) {
            if (stopping) {
                throw new StoreException.Busy(outbox.source().repository());
            }
            order.admitKept(turn.id, names);
        }
        own.set(turn.id);
        return turn;
    }

    /** The place of a save that its caller waits for. */
    private final class CallTurn implements SaveTurns.Turn {

        private final String id;
        private final long until = System.nanoTime() + callWait.toNanos();

        /** Until when it waits: no longer than its call has time left, however many saves it is. */
        private final long patience =
                System.nanoTime()
                        + Math.min(
                                callWait.toNanos(),
                                CallBudget.CALL.isBound()
                                        ? CallBudget.CALL.get().left()
                                        : Long.MAX_VALUE);

        private CallTurn(final String id) {
            this.id = id;
        }

        @Override
        public void await() {
            awaitTurn(id, patience);
        }

        @Override
        public boolean start(final SaveOrder.Names names) {
            synchronized (gate) {
                if (System.nanoTime() - until >= 0) {
                    throw new StoreException.Busy(outbox.source().repository());
                }
                return begins(id, names, false);
            }
        }

        @Override
        public void pause() {
            synchronized (gate) {
                order.paused(id);
                gate.notifyAll();
            }
        }

        @Override
        public void close() {
            own.remove();
            excused.remove();
            CallTimes.forgetWaits();
            left(id);
        }
    }

    /** Waits until nothing holds a save on the call back, at most until its wait is over. */
    private void awaitTurn(final String id, final long until) {
        final long started = nanos.getAsLong();
        boolean waited = false;
        try {
            synchronized (gate) {
                while (!order.ready(id, outbox.clock().instant())) {
                    final long left = until - System.nanoTime();
                    if (stopping || left <= 0) {
                        LOG.info(
                                "A save of project {} gave up its wait for its turn after {} ms",
                                LogText.of(outbox.project()),
                                TimeUnit.NANOSECONDS.toMillis(nanos.getAsLong() - started));
                        throw new StoreException.Busy(outbox.source().repository());
                    }
                    waited = true;
                    TimeUnit.NANOSECONDS.timedWait(gate, left);
                }
            }
        } catch (final InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new StoreException.Busy(outbox.source().repository());
        } finally {
            if (waited) {
                CallTimes.waitedBefore("its turn", nanos.getAsLong() - started);
            }
        }
    }

    /**
     * Runs a group whose turn it is and ends the turn: the one way to a run. A group the tracker
     * limited keeps its place until it is sent again, and so does one whose run failed before it
     * wrote where the worker tries it again; every other one has ended.
     *
     * @param triedAgain whether {@link #again} follows a run that throws; a caller's save is tried
     *     again by nobody, so it must not keep its place
     */
    private CommandOutcome inTurn(
            final String group,
            final boolean answered,
            final boolean read,
            final boolean triedAgain) {
        java.time.@Nullable Instant until = null;
        boolean keeps = false;
        try {
            final CommandOutcome outcome = run(group, answered, read);
            // Asked of the outbox, not of the answer: a save refused in one command may have the
            // others waiting, which keep its place as well as a whole save that waits.
            until = outbox.waitsUntil(group).orElse(null);
            return outcome;
        } catch (final RuntimeException failed) {
            keeps = triedAgain && outbox.toSend().contains(group);
            throw failed;
        } finally {
            synchronized (gate) {
                if (keeps) {
                    order.paused(group);
                } else {
                    if (until != null) {
                        order.limited(group, until, null);
                    } else {
                        order.finished(group);
                    }
                    retries.remove(group);
                }
                gate.notifyAll();
            }
        }
    }

    /**
     * Has the worker try a group again that did not run, unless the outbox has nothing of it to
     * send any more; it keeps its place meanwhile. One whose lock was not had is tried after a
     * pause that grows.
     */
    private void again(final String group, final boolean failed) {
        final boolean gone = !outbox.toSend().contains(group);
        synchronized (gate) {
            if (gone) {
                order.finished(group);
                retries.remove(group);
                gate.notifyAll();
                return;
            }
            final @Nullable Retry before = retries.get(group);
            final int tries = !failed ? 0 : before == null ? 1 : before.tries() + 1;
            final long pause =
                    failed ? shortestWait.toNanos() << Math.min(tries - 1, MOST_DOUBLINGS) : 0;
            retries.put(group, new Retry(System.nanoTime() + pause, tries));
            if (!queued.contains(group)) {
                queued.addLast(group);
            }
            gate.notifyAll();
        }
    }

    /** The first group handed to the worker whose turn it is and whose pause passed, or null. */
    private @Nullable String startable() {
        if (queued.isEmpty()) {
            return null;
        }
        final java.time.Instant instant = outbox.clock().instant();
        final long now = System.nanoTime();
        for (final String group : queued) {
            final @Nullable Retry retry = retries.get(group);
            if ((retry == null || retry.at() - now <= 0)
                    && (order.ready(group, instant) || !order.holds(group))) {
                return group;
            }
        }
        return null;
    }

    /** How long the worker waits at most for the next pause to pass; until it is told else. */
    private long untilRetry() {
        final long now = System.nanoTime();
        return retries.values().stream()
                .mapToLong(retry -> retry.at() - now)
                .filter(left -> left > 0)
                .min()
                .orElse(TimeUnit.DAYS.toNanos(1));
    }

    /**
     * Runs a group of this source whose turn it is.
     *
     * @param group the group's id
     * @param answered whether its caller waits for this very answer, as for a group just queued;
     *     only then is a group refused at its judgment dropped instead of kept for the owner
     *     account
     * @param read whether what a group written whole wrote is read after it
     */
    private CommandOutcome run(final String group, final boolean answered, final boolean read) {
        final String caller = outbox.caller(group);
        final String window = outbox.window(group);
        final boolean ofRun = !outbox.story(group).isEmpty();
        final List<String> items = new ArrayList<>();
        outbox.told(group).forEach(told -> items.add(told.target()));
        if (caller.isEmpty()) {
            return kept(group, window, caller, ofRun, items, run(group, answered, read, null));
        }
        final CommandOutcome outcome =
                kept(
                        group,
                        window,
                        caller,
                        ofRun,
                        items,
                        run(group, answered, read, new Naming(caller)));
        // Every run of a task's group names it, whether submitted, resumed or sent again.
        LOG.info(
                "Saved group {} of project {} for {}: {}",
                LogText.of(group),
                LogText.of(outbox.project()),
                caller,
                CallerQueue.told(outcome));
        return outcome;
    }

    /**
     * Keeps a window's or a task's group written whole in the outbox, with the board's revision
     * after it and the version it left of each item it wrote, read from the board the store holds,
     * on which the store laid the write's answer: a later group of the same window is judged on
     * those versions. A version that may carry another writer's change is not kept, so that group
     * is judged on what its caller saw. An agent's group of no window and no caller is kept too,
     * without versions, so its caller still reads how it ended. A run's is kept by the outbox as it
     * ends, with no revision. A group that does not end written is not kept; a keep that fails is
     * logged and leaves the outcome as it is.
     */
    private CommandOutcome kept(
            final String group,
            final String window,
            final String caller,
            final boolean ofRun,
            final List<String> items,
            final CommandOutcome outcome) {
        if (!(outcome instanceof CommandOutcome.Done done)) {
            return outcome;
        }
        final boolean versions = !window.isEmpty() || !caller.isEmpty();
        if (!versions && ofRun
                || outbox.stopped(group)
                || outbox.saved(group).filter(CommandOutbox.Saved::stopped).isPresent()) {
            // A run's is told by its run; one of which a command was refused did not end written.
            return outcome;
        }
        try {
            final String kept = outbox.saved(group).map(CommandOutbox.Saved::revision).orElse("");
            String revision = kept;
            if (kept.isEmpty()) {
                // The write that ended it answered no board: the one the store holds now tells.
                final @Nullable Board after = done.board() != null ? done.board() : store.board();
                revision = after == null ? "" : after.revision().value();
                outbox.keep(
                        group, window, revision, items, versions ? left(after, items) : Map.of());
            }
            LOG.info(
                    "Saved group {} of project {} as revision {}",
                    LogText.of(group),
                    LogText.of(outbox.project()),
                    LogText.of(revision));
        } catch (final RuntimeException unkept) {
            LOG.warn(
                    "Group {} is written, but the outbox could not keep it written: {}",
                    LogText.of(group),
                    cause(unkept));
        }
        return outcome;
    }

    /**
     * The version a board shows of each item given, of those alone whose version can carry no other
     * writer's change.
     */
    private Map<String, String> left(
            final @Nullable Board after, final java.util.Collection<String> items) {
        final Map<String, String> left = new LinkedHashMap<>();
        if (after == null) {
            return left;
        }
        for (final String item : items) {
            final org.fuin.porelo.planner.store.@Nullable Version version =
                    org.fuin.porelo.planner.store.Rebasing.left(after, item);
            if (version != null && store.showsWriteAlone(item, version)) {
                left.put(item, version.value());
            }
        }
        return left;
    }

    /**
     * Names a task's group on its items as each of its writes stands, never at the run's end, so a
     * run cut short by a crash or an Error still names what it wrote; what was in flight at a crash
     * and found standing at the next open is named when the runner resumes.
     */
    private final class Naming {

        private final String caller;

        private final StatesBefore states = new StatesBefore();

        /** The states the items of the batch about to be written stand in, read in its turn. */
        private Map<String, String> from = Map.of();

        Naming(final String caller) {
            this.caller = caller;
        }

        /** Reads the states the batch's items stand in, while it is the batch's turn. */
        void before(final List<Command> batch) {
            @Nullable Board board;
            try {
                board = store.board();
            } catch (final RuntimeException unread) {
                LOG.warn("The board before a task's write could not be read: {}", cause(unread));
                board = null;
            }
            from = states.of(board, batch);
        }

        /** Names the commands that stand now, and marks them named in the outbox. */
        void wrote(final List<Command> written, final Map<String, CommandOutcome.Created> created) {
            if (written.isEmpty()) {
                return;
            }
            recorded(caller, from, written, created);
            marked(written);
            states.wrote(written);
        }
    }

    /**
     * The plan's events of the commands of a window's or a task's group about to be written; none
     * for a run's group, whose run tells its own moves, and none when the plan cannot be read, as
     * the save goes on without them.
     */
    private Map<String, CommandOutbox.PlanDue> moving(
            final String group, final List<Command> left) {
        if (!outbox.story(group).isEmpty()) {
            return Map.of();
        }
        try {
            // Read on the worker's thread, which serves no call: the group names who queued it.
            final @Nullable Caller by = queuedBy(group);
            return by == null
                    ? plans.moving(left)
                    : CallerMakers.queuedBy(by, () -> plans.moving(left));
        } catch (final RuntimeException unread) {
            LOG.warn(
                    "The plan's moves of group {} were not read, so the plan does not tell them: {}",
                    LogText.of(group),
                    cause(unread));
            return Map.of();
        }
    }

    /**
     * The caller a group was queued for: the task its call named, the person for a window's save,
     * or null for a group that names neither, whose moves are named by the thread that runs it.
     */
    private @Nullable Caller queuedBy(final String group) {
        final String caller = outbox.caller(group);
        if (!caller.isEmpty()) {
            return new Caller(caller);
        }
        return outbox.window(group).isEmpty() ? null : Caller.WINDOW;
    }

    /** Tells the plan the moves of the commands of a run that stand now. */
    private void told(final Run run, final List<Command> stand) {
        for (final Command command : stand) {
            final CommandOutbox.@Nullable PlanDue due = run.moving().get(command.id());
            if (due != null && !due.none()) {
                told(command.id(), due);
            }
        }
    }

    /**
     * Writes a written command's moves to the plan's log by its id and clears them due in the
     * outbox; a write that fails leaves them due for the next start, which writes each once. Moves
     * the plan can never take are cleared with a line that says why.
     */
    private void told(final String id, final CommandOutbox.PlanDue due) {
        final @Nullable String never;
        try {
            never = plans.record(id, due);
        } catch (final RuntimeException unwritten) {
            LOG.warn(
                    "The plan's events of command {} were not written, the next start writes them:"
                            + " {}",
                    LogText.of(id),
                    cause(unwritten));
            return;
        }
        if (never != null) {
            LOG.info(
                    "The plan's events of command {} are dropped: {}",
                    LogText.of(id),
                    LogText.of(never));
        }
        try {
            outbox.planned(List.of(id));
        } catch (final RuntimeException unmarked) {
            LOG.warn(
                    "The outbox could not clear the plan's events of command {}, so the next start"
                            + " looks for them in the plan's log again: {}",
                    LogText.of(id),
                    cause(unmarked));
        }
    }

    /**
     * Marks commands named in the outbox, once their record was written; one the outbox cannot mark
     * keeps its record due, and the next start names it again.
     */
    private void marked(final List<Command> written) {
        try {
            outbox.recorded(ids(written));
        } catch (final RuntimeException unmarked) {
            LOG.warn(
                    "The outbox could not mark command {} named, so the next start may name it"
                            + " again: {}",
                    LogText.of(written.getFirst().id()),
                    cause(unmarked));
        }
    }

    /**
     * Has the store name the task on what a write of its group wrote; the group stands whatever
     * this does, so a store that breaks its word and throws is logged, never answered as a failed
     * save.
     */
    private void recorded(
            final String caller,
            final Map<String, String> from,
            final List<Command> written,
            final Map<String, CommandOutcome.Created> created) {
        final Map<String, CommandOutcome.Created> made = new LinkedHashMap<>();
        for (final Command command : written) {
            final CommandOutcome.Created one = created.get(command.id());
            if (one != null) {
                made.put(command.id(), one);
            }
        }
        try {
            store.recordCaller(caller, Map.copyOf(from), List.copyOf(written), made);
        } catch (final RuntimeException unrecorded) {
            LOG.warn("The task's save was not named on its items: {}", cause(unrecorded));
        }
    }

    /**
     * Runs a group as {@link #run(String, boolean, boolean)} does.
     *
     * @param group the group's id
     * @param answered whether its caller waits for this very answer
     * @param read whether what a group written whole wrote is read after it
     * @param naming what names a task's group on its items, null for the window's and a run's
     */
    private CommandOutcome run(
            final String group,
            final boolean answered,
            final boolean read,
            final @Nullable Naming naming) {
        final Map<String, CommandOutcome.Created> created = new LinkedHashMap<>();
        return switch (run(group, answered, read, naming, created)) {
            case CommandOutcome.Done done -> done;
            case CommandOutcome.Refused refused ->
                    new CommandOutcome.Refused(
                            refused.refused(),
                            refused.cause(),
                            refused.mayHaveWritten(),
                            refused.done(),
                            refused.unsent(),
                            created);
            case CommandOutcome.Held held ->
                    new CommandOutcome.Held(
                            held.done(),
                            held.unsent(),
                            held.why(),
                            held.mayHaveWritten(),
                            created,
                            held.until());
        };
    }

    /**
     * As {@link #run(String, boolean, boolean, Naming)}, with what it creates told as it stands.
     */
    private CommandOutcome run(
            final String group,
            final boolean answered,
            final boolean read,
            final @Nullable Naming naming,
            final Map<String, CommandOutcome.Created> created) {
        try {
            outbox.rebase(group);
        } catch (final RuntimeException unkept) {
            // Judged on what its caller saw: a write of its window's before it refuses it changed.
            LOG.warn(
                    "Group {} could not be put on the versions its window's saves before it left: {}",
                    LogText.of(group),
                    cause(unkept));
        }
        final List<Command> done = new ArrayList<>();
        final List<CommandOutbox.Told> told = outbox.told(group);
        final List<Command> left = new ArrayList<>();
        final Map<String, String> targets = new LinkedHashMap<>();
        for (final CommandOutbox.Told each : told) {
            final Command command = outbox.command(each.id());
            targets.put(command.id(), each.target());
            if (each.state() == CommandOutbox.State.DONE) {
                done.add(command);
            } else if (each.state() == CommandOutbox.State.QUEUED) {
                // One refused before, beside others the tracker's limit kept waiting, stays so.
                left.add(command);
            }
        }
        final Judgment judged;
        try {
            judged = judged(group, left);
        } catch (final RuntimeException refused) {
            return unjudged(group, answered, refused, done, left);
        }
        if (naming != null) {
            naming.before(left);
        }
        final Map<String, CommandOutbox.PlanDue> moving = moving(group, left);
        try {
            outbox.begin(ids(left), moving);
            tellBegun(group);
        } catch (final RuntimeException unbegun) {
            // Nothing was called: the group is held for the owner account if the outbox
            // takes it, and waits for the next open otherwise.
            LOG.warn(
                    "Command {} of group {} could not be marked begun: {}",
                    LogText.of(left.getFirst().id()),
                    LogText.of(group),
                    cause(unbegun));
            return held(
                    group,
                    unbegun,
                    done,
                    left,
                    Set.of(),
                    "The outbox could not be written; the save waits for the owner account.");
        }
        return written(
                new Run(
                        group,
                        judged,
                        left,
                        targets,
                        done,
                        created,
                        naming,
                        moving,
                        !outbox.story(group).isEmpty(),
                        answered,
                        new ArrayList<>()),
                read);
    }

    /**
     * The store's judgment of the commands left; a limit of the tracker met by its reading that
     * asks for no more than the shortest wait is waited for here, once, and told to nobody.
     */
    private Judgment judged(final String group, final List<Command> left) {
        final CommandGroup of = new CommandGroup(group, left, outbox.story(group));
        try {
            return store.judgment(of);
        } catch (final StoreException.RateLimited limited) {
            if (!paused(limited.retryAfter())) {
                throw limited;
            }
            return store.judgment(of);
        }
    }

    /**
     * Ends a group whose rules could not be judged or refused it, before anything of it was begun:
     * one the tracker limited waits and is sent again, one whose caller waits for this answer
     * leaves as refused, and any other is kept for the owner account.
     */
    private CommandOutcome unjudged(
            final String group,
            final boolean answered,
            final RuntimeException refused,
            final List<Command> done,
            final List<Command> left) {
        final Command first = left.getFirst();
        final List<Command> rest = left.subList(1, left.size());
        final boolean ofRun = !outbox.story(group).isEmpty();
        final StoreException.@Nullable RateLimited limited =
                !ofRun && refused instanceof StoreException.RateLimited limit ? limit : null;
        unforeseen(group, refused);
        try {
            if (limited != null) {
                outbox.begin(ids(left), Map.of());
                return waiting(
                        group,
                        done,
                        left,
                        Map.of(),
                        outbox.waitFor(ids(left), pause(limited.retryAfter())),
                        limited);
            }
            if (ofRun) {
                // A run's stays refused, since the run keeps its event under Needs you under this
                // group, which the owner account saves again.
                outbox.begin(first.id());
                outbox.refused(first.id(), refused, false, null);
            } else if (answered && outbox.fresh(group)) {
                outbox.refuse(group, refused);
            } else {
                // A group recovered or sent again: kept for the owner account, never dropped.
                outbox.begin(ids(left), Map.of());
                outbox.end(
                        left.stream()
                                .map(c -> new CommandOutbox.Failed(c.id(), refused, false, false))
                                .toList(),
                        List.of(),
                        null);
            }
        } catch (final RuntimeException unkept) {
            LOG.warn(
                    "Group {} was refused at its judgment, but the outbox could not be"
                            + " written, so it may still be sent: {}",
                    LogText.of(group),
                    cause(unkept));
            return new CommandOutcome.Held(
                    done,
                    left,
                    "The save was refused, but the outbox kept it; it may still be sent.",
                    true);
        }
        return new CommandOutcome.Refused(first, refused, false, done, rest);
    }

    /** A command of a run that does not stand, with what refused it and whether it may stand. */
    private record Stopped(Command command, Throwable why, boolean may) {}

    /**
     * One run of a group's commands begun on disk, with what of it stands so far.
     *
     * @param group the group's id
     * @param judged the store's judgment of the commands left
     * @param left the commands not written before this run, in their order
     * @param targets each command's outbox target, by its id
     * @param done the commands written, before this run and in it
     * @param created what each create written made, by its command's id
     * @param naming what names a task's group on its items, or null
     * @param moving the plan's events of each command's moves, by its id
     * @param ofRun whether a story's run saves the group: it repairs its own, so nothing of it is
     *     sent again behind it
     * @param answered whether its caller waits for this very answer
     * @param stopped the commands refused or held in this run, in their order
     */
    private record Run(
            String group,
            Judgment judged,
            List<Command> left,
            Map<String, String> targets,
            List<Command> done,
            Map<String, CommandOutcome.Created> created,
            @Nullable Naming naming,
            Map<String, CommandOutbox.PlanDue> moving,
            boolean ofRun,
            boolean answered,
            List<Stopped> stopped) {

        String target(final Command command) {
            return Objects.requireNonNull(targets.get(command.id()));
        }

        /** The commands left that do not stand, but the one given, in their order. */
        List<Command> others(final @Nullable Command except) {
            return left.stream()
                    .filter(
                            c ->
                                    !done.contains(c)
                                            && (except == null || !c.id().equals(except.id())))
                    .toList();
        }
    }

    /**
     * The item a command refused as changed names: for a new issue under a story the story, whose
     * version it was judged by, never the repository it is made in; else the command's target.
     */
    private static String changed(final Run run, final Command command) {
        if (command instanceof Command.CreateIssue create) {
            final @Nullable String story = create.issue().story();
            if (story != null) {
                return story;
            }
        }
        return run.target(command);
    }

    /**
     * Writes a group's commands begun on disk with the store's one call for them, and ends each on
     * disk by its own outcome: those that stand done at once, a conflict refused, a failure refused
     * or held as the board shows it. One never sent that stands without those refused is sent at
     * once; what the tracker's limit or a busy store turned away waits and is sent again by itself.
     */
    private CommandOutcome written(final Run run, final boolean read) {
        final Set<String> written = new LinkedHashSet<>();
        List<Command> pending = run.left();
        int busy = 0;
        boolean paused = false;
        while (true) {
            final GroupWritten answer;
            try {
                answer = call(run, pending);
            } catch (final Error error) {
                // Left begun on disk: the next open settles each against what the tracker holds.
                return new CommandOutcome.Refused(
                        pending.getFirst(),
                        error,
                        true,
                        run.done(),
                        run.others(pending.getFirst()));
            }
            final Map<String, CommandWritten> by = new HashMap<>();
            answer.commands().forEach(each -> by.put(each.command(), each));
            final List<Command> stand = new ArrayList<>();
            final List<Command> rest = new ArrayList<>();
            for (final Command command : pending) {
                final CommandWritten each = by.get(command.id());
                if (each != null && each.stands()) {
                    stand.add(command);
                    if (each instanceof CommandWritten.Done ok && ok.created() != null) {
                        run.created().put(command.id(), ok.created());
                    }
                } else {
                    rest.add(command);
                    if (each instanceof CommandWritten.Partly made && made.created() != null) {
                        // The item stands though not all of it does: its caller is told of it.
                        run.created().put(command.id(), made.created());
                    }
                    if (each == null) {
                        // A store that answers nothing for a command it was sent leaves it unknown.
                        by.put(
                                command.id(),
                                new CommandWritten.Unknown(
                                        command.id(),
                                        new IllegalStateException(
                                                "The store answered nothing for the command.")));
                    }
                }
            }
            if (!stand.isEmpty()) {
                busy = 0;
                run.done().addAll(stand);
                stand.forEach(command -> written.add(run.target(command)));
                try {
                    final @Nullable Board board = answer.board();
                    outbox.done(
                            ids(stand),
                            run.created(),
                            board == null
                                    ? null
                                    : new CommandOutbox.Left(
                                            run.group(),
                                            board.revision().value(),
                                            left(board, run.targets().values())));
                } catch (final RuntimeException unkept) {
                    // They stand: the next open finds them begun, settles them as done as the
                    // board shows them, and hands a task's on with its record due. A record
                    // written now could not be marked written, so it would be written again
                    // then: the next start alone names them, at least once and never twice.
                    if (rest.isEmpty()) {
                        LOG.warn(
                                "Commands {} of group {} stand, but could not be marked done: {}",
                                LogText.of(String.join(", ", ids(stand))),
                                LogText.of(run.group()),
                                cause(unkept));
                        return new CommandOutcome.Done(after(answer, written), run.created());
                    }
                    return unkept(run.group(), unkept, run.done(), run.others(null), written);
                }
                told(run, stand);
                final Naming naming = run.naming();
                if (naming != null) {
                    naming.wrote(stand, run.created());
                }
            }
            if (rest.isEmpty()) {
                return stopped(run, answer, written, read);
            }
            final List<Command> unsent =
                    rest.stream().filter(command -> unsent(by.get(command.id()))).toList();
            if (busy(rest, by) != null && unsent.size() == rest.size() && ++busy < BUSY_TRIES) {
                // Nothing of these was written: each is still begun, and sent again.
                pending = unsent;
                continue;
            }
            if (!paused && !run.ofRun() && limitedAlone(rest, by)) {
                paused = true;
                if (paused(Objects.requireNonNull(longest(rest, by)).retryAfter())) {
                    pending = rest;
                    continue;
                }
            }
            final Ending ending = ended(run, rest, by, answer, written);
            if (ending.outcome() != null) {
                return ending.outcome();
            }
            if (ending.left().isEmpty()) {
                return stopped(run, answer, written, read);
            }
            // What was not sent and stands without those that ended goes now.
            pending = ending.left();
            busy = 0;
        }
    }

    /**
     * What ending a write's commands came to.
     *
     * @param outcome the group's answer, or null while some of it is still to be sent now
     * @param left the commands still begun, to be sent now
     */
    private record Ending(@Nullable CommandOutcome outcome, List<Command> left) {}

    /**
     * The answer of a group nothing of which waits: written whole, or refused for its first command
     * that does not stand. A refused one whose caller waits for this answer leaves the held saves,
     * as its caller is told why; what may stand unseen stays for the person.
     */
    private CommandOutcome stopped(
            final Run run,
            final GroupWritten answer,
            final Set<String> written,
            final boolean read) {
        if (run.stopped().isEmpty()) {
            return new CommandOutcome.Done(read ? after(answer, written) : null, run.created());
        }
        final @Nullable Board board = after(answer, written);
        if (run.answered() && !run.ofRun()) {
            told(run, board);
        } else if (!run.ofRun() && answer.board() == null) {
            try {
                outbox.leftInPart(run.group(), left(board, run.targets().values()));
            } catch (final RuntimeException unkept) {
                LOG.warn(
                        "What the written part of group {} left could not be kept: {}",
                        LogText.of(run.group()),
                        cause(unkept));
            }
        }
        return refused(run, false);
    }

    /** Has the outbox end a refused group, now or once its rest ended, as its caller is told. */
    private void told(final Run run, final @Nullable Board board) {
        try {
            outbox.refusedFor(
                    run.group(),
                    board == null ? "" : board.revision().value(),
                    left(board, run.targets().values()));
        } catch (final RuntimeException unkept) {
            LOG.warn(
                    "Group {} was refused and its caller told, but it stays held: {}",
                    LogText.of(run.group()),
                    cause(unkept));
        }
    }

    /** The refusal of a group for its first command that does not stand. */
    private static CommandOutcome refused(final Run run, final boolean waits) {
        final Stopped first = run.stopped().getFirst();
        return new CommandOutcome.Refused(
                first.command(),
                first.why(),
                waits || run.stopped().stream().anyMatch(Stopped::may),
                run.done(),
                run.others(first.command()),
                run.created());
    }

    /**
     * Ends on disk each command of a write that does not stand, by its own outcome: found standing,
     * refused or held; waiting, when the tracker's limit or a busy store turned it away; or to be
     * sent now, when it was not sent and stands without those that ended.
     */
    private Ending ended(
            final Run run,
            final List<Command> rest,
            final Map<String, CommandWritten> by,
            final GroupWritten answer,
            final Set<String> written) {
        final List<Command> waits = new ArrayList<>();
        final Set<String> partly = new HashSet<>();
        final List<Command> unsent = new ArrayList<>();
        final List<CommandOutbox.Failed> failed = new ArrayList<>();
        final Set<String> unsure = new LinkedHashSet<>();
        for (final Command command : rest) {
            final CommandWritten each = Objects.requireNonNull(by.get(command.id()));
            final boolean limited = !run.ofRun() && limit(command, each) != null;
            if (limited || busyWhy(each) != null || !run.ofRun() && unreached(each) != null) {
                waits.add(command);
                if (each instanceof CommandWritten.Partly) {
                    partly.add(command.id());
                }
                continue;
            }
            final CommandOutbox.@Nullable Failed how = failed(run, command, each);
            if (how == null) {
                unsent.add(command);
                continue;
            }
            final boolean may = how.may() || outbox.resumed(command.id());
            final @Nullable Boolean stands =
                    may && each instanceof CommandWritten.Unknown unknown
                            ? found(run, command, unknown)
                            : null;
            failed.add(stands == null ? how : how.shown(stands));
            if (may && stands == null) {
                unsure.add(run.target(command));
            }
        }
        // A command that may have written, or one begun before this run, may stand: the board
        // tells.
        final @Nullable Board board = unsure.isEmpty() ? null : lookedUp(unsure);
        final List<Command> open = new ArrayList<>(unsent);
        open.addAll(waits);
        final Map<String, CommandOutbox.State> states;
        try {
            for (final Command command : rest) {
                if (by.get(command.id()) instanceof CommandWritten.Unknown unknown
                        && unknown.left() != null) {
                    // The tracker answered its own write at this version: sent again, the missing
                    // part is judged on it.
                    outbox.rejudge(
                            List.of(command.id()), Map.of(run.target(command), unknown.left()));
                }
            }
            states = outbox.end(failed, ids(open), board);
        } catch (final RuntimeException unkept) {
            return new Ending(
                    unkept(run.group(), unkept, run.done(), run.others(null), written), List.of());
        }
        final List<Command> found = new ArrayList<>();
        for (final CommandOutbox.Failed each : failed) {
            final Command command = command(rest, each.id());
            if (states.get(each.id()) == CommandOutbox.State.DONE) {
                found.add(command);
            } else {
                run.stopped().add(new Stopped(command, each.cause(), each.may()));
                unforeseen(run.group(), each.cause());
            }
        }
        if (!found.isEmpty()) {
            run.done().addAll(found);
            found.forEach(command -> written.add(run.target(command)));
            told(run, found);
            final Naming naming = run.naming();
            if (naming != null) {
                // Found standing on the board after its call failed: named as one written.
                naming.wrote(found, Map.of());
            }
        }
        unsent.removeIf(command -> states.containsKey(command.id()));
        waits.removeIf(command -> states.containsKey(command.id()));
        if (waits.isEmpty() && (unsent.isEmpty() || unsent.size() < rest.size() && !run.ofRun())) {
            return new Ending(null, unsent);
        }
        if (run.ofRun() || waits.isEmpty()) {
            return new Ending(unsent(run, by, waits, unsent, answer, written), List.of());
        }
        waits.addAll(unsent);
        return new Ending(waits(run, rest, by, waits, partly, answer, written), List.of());
    }

    /**
     * Looks at once for a command whose answer was lost: a value set, or a comment, that shows
     * already stands. One that does not show is judged only after the wait, and so is every item
     * made, which a board read tells.
     *
     * @return whether it shows; null when the store cannot tell or the tracker cannot be read
     */
    private @Nullable Boolean found(
            final Run run, final Command command, final CommandWritten.Unknown unknown) {
        if (command instanceof Command.Create) {
            return null;
        }
        final org.fuin.porelo.planner.store.@Nullable Sought sought;
        try {
            sought = store.sought(command);
        } catch (final RuntimeException unread) {
            LOG.warn(
                    "Looking for what stands of group {} failed: {}",
                    LogText.of(run.group()),
                    cause(unread));
            return null;
        }
        if (sought == null) {
            return null;
        }
        if (!(command instanceof Command.Comment)) {
            return sought.stands();
        }
        final java.time.Instant begun = outbox.begun(command.id());
        final @Nullable List<java.time.Instant> comments = sought.comments();
        return comments != null
                && unknown.matches().isEmpty()
                && !begun.equals(CommandOutbox.NOW)
                && comments.stream()
                                .filter(
                                        at ->
                                                !at.isBefore(
                                                        begun.truncatedTo(
                                                                java.time.temporal.ChronoUnit
                                                                        .SECONDS)))
                                .count()
                        == 1;
    }

    /** How a command of a write that does not stand failed, or null for one not sent. */
    private static CommandOutbox.@Nullable Failed failed(
            final Run run, final Command command, final CommandWritten each) {
        return switch (each) {
            case CommandWritten.Conflict conflict -> {
                // A new story's target is its repository, no item: it is named by the items that
                // moved, as the story an issue it takes left. Every other command keeps its
                // target, which its caller tells its refusals by.
                final List<String> moved =
                        command instanceof Command.CreateStory && !conflict.items().isEmpty()
                                ? conflict.items()
                                : List.of(changed(run, command));
                yield new CommandOutbox.Failed(
                        command.id(),
                        new StoreException.Changed(moved),
                        false,
                        false,
                        conflict.places(),
                        moved.getFirst(),
                        CommandOutbox.Looked.NOT);
            }
            case CommandWritten.Failed failed ->
                    new CommandOutbox.Failed(command.id(), failed.why(), false, false);
            case CommandWritten.Unknown unknown ->
                    new CommandOutbox.Failed(
                            command.id(),
                            unknown.why(),
                            true,
                            true,
                            List.of(),
                            "",
                            new CommandOutbox.Looked(unknown.lookedUp(), unknown.matches(), null));
            case CommandWritten.Partly partly ->
                    new CommandOutbox.Failed(command.id(), partly.why(), true, false);
            case CommandWritten.NotSent left ->
                    left.why() == null
                            ? null
                            : new CommandOutbox.Failed(command.id(), left.why(), false, false);
            default -> throw new IllegalStateException("A command that stands is ended elsewhere.");
        };
    }

    /**
     * Holds what a story's run or a store that breaks its word left unsent: a run repairs its own
     * group, and a store that sends nothing and tells no reason is asked no more.
     */
    private CommandOutcome unsent(
            final Run run,
            final Map<String, CommandWritten> by,
            final List<Command> waits,
            final List<Command> unsent,
            final GroupWritten answer,
            final Set<String> written) {
        final List<Command> open = new ArrayList<>(unsent);
        open.addAll(waits);
        try {
            outbox.requeue(ids(open));
            if (!run.stopped().isEmpty()) {
                // Not sent beside a command that did not stand: the run decides both.
                outbox.hold(run.group(), run.stopped().getFirst().why());
                after(answer, written);
                return refused(run, false);
            }
        } catch (final RuntimeException unkept) {
            return unkept(run.group(), unkept, run.done(), run.others(null), written);
        }
        final @Nullable RuntimeException busyWhy = busy(waits, by);
        return held(
                run.group(),
                busyWhy != null
                        ? busyWhy
                        : new IllegalStateException(
                                "The store left a command of the group unsent."),
                run.done(),
                run.others(null),
                written,
                busyWhy != null
                        ? "The project stayed busy; the save waits for the owner account."
                        : "The store did not send the whole save; it waits for the owner account.");
    }

    private static Command command(final List<Command> of, final String id) {
        return of.stream().filter(each -> each.id().equals(id)).findFirst().orElseThrow();
    }

    /**
     * The tracker's limit that turned a command away or cut it off part way, or null for any other
     * outcome. A create of which a part stands is no such: sent again it would make the item twice.
     */
    private static StoreException.@Nullable RateLimited limit(
            final Command command, final CommandWritten each) {
        final @Nullable Throwable why =
                switch (each) {
                    case CommandWritten.Failed failed -> failed.why();
                    case CommandWritten.NotSent unsent -> unsent.why();
                    case CommandWritten.Partly partly when !makes(command) ->
                            partly.why() instanceof StoreException.PartlySaved
                                            && partly.why().getCause() != null
                                    ? partly.why().getCause()
                                    : partly.why();
                    default -> null;
                };
        return why instanceof StoreException.RateLimited limited ? limited : null;
    }

    private static boolean makes(final Command command) {
        return command instanceof Command.CreateIssue
                || command instanceof Command.CreateIdea
                || command instanceof Command.CreateStory;
    }

    /** The limit with the longest wait among the commands given, or null for none. */
    private static StoreException.@Nullable RateLimited longest(
            final List<Command> rest, final Map<String, CommandWritten> by) {
        StoreException.@Nullable RateLimited longest = null;
        for (final Command command : rest) {
            final StoreException.@Nullable RateLimited limited =
                    limit(command, Objects.requireNonNull(by.get(command.id())));
            if (limited != null
                    && (longest == null
                            || limited.retryAfter().compareTo(longest.retryAfter()) > 0)) {
                longest = limited;
            }
        }
        return longest;
    }

    /** Whether the tracker's limit alone turned all of these away, with nothing of them written. */
    private static boolean limitedAlone(
            final List<Command> rest, final Map<String, CommandWritten> by) {
        return longest(rest, by) != null
                && rest.stream()
                        .allMatch(
                                command ->
                                        switch (Objects.requireNonNull(by.get(command.id()))) {
                                            case CommandWritten.Failed failed ->
                                                    failed.why()
                                                            instanceof StoreException.RateLimited;
                                            case CommandWritten.NotSent unsent -> true;
                                            default -> false;
                                        });
    }

    /**
     * Waits here for a limit of the tracker that asks for no more than the shortest wait, which is
     * told to nobody; a stop ends the wait, and the save then stays waiting for the next open.
     *
     * @return whether it was waited out; false for a longer one and once the runner stops
     */
    private boolean paused(final Duration wait) {
        if (wait.compareTo(shortestWait) > 0) {
            return false;
        }
        final long end = System.nanoTime() + shortestWait.toNanos();
        synchronized (gate) {
            while (!stopping) {
                final long left = end - System.nanoTime();
                if (left <= 0) {
                    return true;
                }
                try {
                    TimeUnit.NANOSECONDS.timedWait(gate, left);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
        return false;
    }

    private Duration pause(final Duration asked) {
        return asked.compareTo(shortestWait) < 0 ? shortestWait : asked;
    }

    /**
     * Puts the commands the tracker's limit or a busy store turned away, and those not sent behind
     * them, back to wait, on the versions the part of the group that stands left, and answers the
     * group held until then: only what is missing is sent again, by the planner itself.
     */
    private CommandOutcome waits(
            final Run run,
            final List<Command> rest,
            final Map<String, CommandWritten> by,
            final List<Command> open,
            final Set<String> partly,
            final GroupWritten answer,
            final Set<String> written) {
        final List<Command> waits = rest.stream().filter(open::contains).toList();
        final Set<String> touched = new LinkedHashSet<>(written);
        waits.stream()
                .filter(command -> partly.contains(command.id()))
                .forEach(command -> touched.add(run.target(command)));
        final @Nullable Board board = partly.isEmpty() ? after(answer, written) : lookedUp(touched);
        final StoreException.@Nullable RateLimited limit = longest(waits, by);
        final java.time.Instant until;
        try {
            final Map<String, org.fuin.porelo.planner.store.Version> left = new HashMap<>();
            left(board, touched)
                    .forEach(
                            (item, version) ->
                                    left.put(
                                            item,
                                            new org.fuin.porelo.planner.store.Version(version)));
            outbox.rejudge(ids(waits), left);
            until =
                    outbox.waitFor(
                            ids(waits),
                            limit == null
                                    ? shortestWait.multipliedBy(BUSY_WAITS)
                                    : pause(limit.retryAfter()),
                            partly);
        } catch (final RuntimeException unkept) {
            return unkept(run.group(), unkept, run.done(), run.others(null), written);
        }
        final CommandOutcome waiting =
                waiting(
                        run.group(),
                        run.done(),
                        run.others(null),
                        run.created(),
                        until,
                        limit == null ? turnedAway(waits, by) : limit);
        if (run.stopped().isEmpty()) {
            return waiting;
        }
        if (run.answered()) {
            told(run, board);
        }
        return refused(run, true);
    }

    /** Has a group put back to wait run again once its wait passed, and answers it held so long. */
    private CommandOutcome waiting(
            final String group,
            final List<Command> done,
            final List<Command> unsent,
            final Map<String, CommandOutcome.Created> created,
            final java.time.Instant until,
            final RuntimeException why) {
        LOG.info(
                "Group {} of project {} waits until {}: {}",
                LogText.of(group),
                LogText.of(outbox.project()),
                until,
                cause(why));
        waited.run();
        return new CommandOutcome.Held(
                done,
                unsent,
                (why instanceof StoreException.RateLimited
                                ? "The tracker limited its calls; "
                                : why instanceof StoreException.Unreachable
                                        ? "The tracker was not reached in time; "
                                        : "The project stayed busy; ")
                        + (done.isEmpty() ? "the save" : "the rest of the save")
                        + " waits and is sent again after "
                        + until.truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
                        + ".",
                true,
                created,
                until);
    }

    /** Logs a failure nobody foresaw once, with the save's id, its class, words and frames. */
    private void unforeseen(final String group, final Throwable why) {
        final @Nullable Throwable unforeseen = CommandOutbox.Why.unforeseen(why);
        if (unforeseen != null) {
            UnforeseenLog.save(LOG, LogText.of(outbox.project()), LogText.of(group), unforeseen);
        }
    }

    /**
     * The store's write of the commands given; a failure it throws instead of answering is the
     * whole call's: every command is refused for it when it came before writing, and unknown
     * otherwise. A run's group is refused at its first command, the others waiting behind it.
     */
    private GroupWritten call(final Run run, final List<Command> pending) {
        try {
            return store.write(run.judged(), pending);
        } catch (final RuntimeException failed) {
            final List<CommandWritten> each = new ArrayList<>();
            final boolean before = StoreException.refusedBeforeWriting(failed);
            for (final Command command : pending) {
                if (!before) {
                    each.add(new CommandWritten.Unknown(command.id(), failed));
                } else if (each.isEmpty() || !run.ofRun()) {
                    each.add(new CommandWritten.Failed(command.id(), failed));
                } else {
                    each.add(new CommandWritten.NotSent(command.id()));
                }
            }
            return new GroupWritten(each, null);
        }
    }

    /** Whether a command was not sent: told so, or turned away by a busy store. */
    private static boolean unsent(final @Nullable CommandWritten each) {
        return each instanceof CommandWritten.NotSent || busyWhy(each) != null;
    }

    /** The busy store's refusal a command was answered with, or null for any other outcome. */
    private static @Nullable RuntimeException busyWhy(final @Nullable CommandWritten each) {
        final @Nullable RuntimeException why =
                switch (each) {
                    case CommandWritten.Failed failed -> failed.why();
                    case CommandWritten.Unknown unknown -> unknown.why();
                    case null, default -> null;
                };
        return why instanceof StoreException.Busy ? why : null;
    }

    /**
     * Why a command was not sent when its call could not reach the tracker in time, as behind
     * another call of the same board; null for any other outcome. Nothing of it was written, so it
     * waits and is sent again by itself.
     */
    private static @Nullable RuntimeException unreached(final CommandWritten each) {
        return each instanceof CommandWritten.NotSent unsent
                        && unsent.why() instanceof StoreException.Unreachable why
                ? why
                : null;
    }

    /** What turned away the first of the commands that wait without a limit's wait. */
    private static RuntimeException turnedAway(
            final List<Command> waits, final Map<String, CommandWritten> by) {
        final @Nullable RuntimeException busy = busy(waits, by);
        return busy != null
                ? busy
                : waits.stream()
                        .map(command -> unreached(Objects.requireNonNull(by.get(command.id()))))
                        .filter(Objects::nonNull)
                        .findFirst()
                        .orElseThrow();
    }

    /** The first busy refusal among the commands given, or null when none was answered busy. */
    private static @Nullable RuntimeException busy(
            final List<Command> rest, final Map<String, CommandWritten> by) {
        for (final Command command : rest) {
            final @Nullable RuntimeException why = busyWhy(by.get(command.id()));
            if (why != null) {
                return why;
            }
        }
        return null;
    }

    /** The board after a write: the one its answer carries, or the items written read again. */
    private @Nullable Board after(final GroupWritten answer, final Set<String> written) {
        final @Nullable Board board = answer.board();
        return board != null ? board : readAfter(written);
    }

    private static List<String> ids(final List<Command> commands) {
        return commands.stream().map(Command::id).toList();
    }

    /**
     * Holds the group for the owner account, as far as the outbox takes it, and answers it held.
     */
    private CommandOutcome held(
            final String group,
            final Throwable why,
            final List<Command> done,
            final List<Command> unsent,
            final Set<String> written,
            final String words) {
        boolean waits = false;
        try {
            outbox.hold(group, why);
        } catch (final RuntimeException unheld) {
            // The file keeps the group waiting: the next open runs it, or keeps it if refused.
            LOG.warn(
                    "Group {} could not be held for the owner account: {}",
                    LogText.of(group),
                    cause(unheld));
            waits = true;
        }
        readAfter(written);
        return new CommandOutcome.Held(done, unsent, words, waits || !done.isEmpty());
    }

    /** The outbox could not keep how a command ended: the group may still stand or be sent. */
    private CommandOutcome unkept(
            final String group,
            final RuntimeException unkept,
            final List<Command> done,
            final List<Command> unsent,
            final Set<String> written) {
        // Not kept: the command may stand, or the next open sends what the file still holds.
        LOG.warn(
                "The outbox could not keep how group {} went, so it may still stand or be sent: {}",
                LogText.of(group),
                cause(unkept));
        readAfter(written);
        return new CommandOutcome.Held(
                done,
                unsent,
                "The outbox could not be written; the save may still stand or be sent.",
                true);
    }

    private static String cause(final Throwable cause) {
        return LogText.of(cause.getClass().getSimpleName() + ": " + cause.getMessage());
    }

    /**
     * Reads what was written again, once; a read that fails answers no board, so the caller reads
     * again, and never turns a written group into a failure.
     */
    @Override
    public @Nullable Board readAfter(final Set<String> written) {
        if (written.isEmpty()) {
            return null;
        }
        try {
            return store.readAfter(Set.copyOf(written));
        } catch (final RuntimeException unread) {
            LOG.warn("Reading the items written again failed: {}", cause(unread));
            return null;
        }
    }

    /** Reads afresh the items of commands that may stand; null when the read fails. */
    private @Nullable Board lookedUp(final Set<String> items) {
        try {
            return store.lookUp(Set.copyOf(items));
        } catch (final RuntimeException unread) {
            LOG.warn("Looking up the items of a save in doubt failed: {}", cause(unread));
            return null;
        }
    }
}
