package org.fuin.porelo.planner.app;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Rebasing;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.StatesBefore;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.Written;
import org.fuin.porelo.planner.store.WrittenTogether;
import org.fuin.porelo.planner.store.git.LogText;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs command groups from the outbox one command at a time per item and several items at once:
 * consecutive window writes of a group on items of their own are begun on disk together, written to
 * the store together, and ended on disk together; any other command is begun, written alone and
 * ended. The outbox is right after a crash at any point: every command begun may stand, and the
 * next open settles each against the board. A group is judged once before its first write; each
 * command is checked on its own target right before its write, and one whose item moved is merged
 * or refused for the owner account. The reads after are made once per group.
 */
final class CommandRunner implements CommandQueue {

    /** How often a command the store was too busy for is tried before it waits for a later run. */
    static final int BUSY_TRIES = 3;

    private static final Logger LOG = LoggerFactory.getLogger(CommandRunner.class);

    /** A command's recheck rule is running, so a failure now is its refusal. */
    private static final int RULE_RUNNING = 1;

    /** A command's recheck rule passed, so a failure now may follow a write. */
    private static final int RULE_PASSED = 2;

    private final CommandOutbox outbox;
    private final PlanningStore store;
    private final Map<String, Claim> claims = new HashMap<>();
    private final Object gate = new Object();
    private final Set<String> running = new HashSet<>();
    private boolean draining;
    private int active;

    /** The thread of a resume while it waits for a group's lock, which a drain wakes; else null. */
    private @Nullable Thread waitingResume;

    /** One item's claim: its lock, fair so commands take it in the order they asked. */
    private static final class Claim {
        final ReentrantLock lock = new ReentrantLock(true);
        int users;
    }

    /**
     * Runs one project's commands.
     *
     * @param outbox the project's outbox, open
     * @param store the project's store
     */
    CommandRunner(final CommandOutbox outbox, final PlanningStore store) {
        this.outbox = outbox;
        this.store = store;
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
                outbox.enqueue(group);
                return run(group.id(), true, read);
            } finally {
                hand(group.id());
            }
        } finally {
            leave();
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
         * @param items the targets of the group's commands
         * @param write the group's run
         * @throws RuntimeException when the lock is not had, such as {@code StoreException.Busy}
         *     after the wait; the group then stays as it was
         */
        void run(Set<String> items, Runnable write);
    }

    /**
     * Runs the groups left waiting at open, one after another, until the runner drains. A group
     * queued since, by a submit or a resend whose thread handed it back, is its submitter's alone
     * and is never run here. First it names the task on each command of a task's group whose record
     * was due at the open, which a stop cut off before its run named it, and marks each named so no
     * later start names it again.
     *
     * <p>Each group is taken first, so a resend of it meanwhile answers that it runs already, and
     * then run inside {@code around} with its commands' targets: it waits there for the lock a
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
            for (final String group : outbox.waiting()) {
                if (closing()) {
                    return false;
                }
                if (!atOpen.contains(group)) {
                    continue;
                }
                if (!take(group)) {
                    // Resent or submitted meanwhile: the thread that took it runs it alone.
                    continue;
                }
                try {
                    if (!resumed(group, around)) {
                        return false;
                    }
                } catch (final RuntimeException failed) {
                    if (closing()) {
                        // The drain ended its wait: it stays waiting for the next open.
                        return false;
                    }
                    // One group's failure never keeps the next from its run.
                    LOG.warn(
                            "Recovered group {} could not be run: {}",
                            LogText.of(group),
                            cause(failed));
                } finally {
                    awoken();
                    hand(group);
                }
            }
            return true;
        } finally {
            leave();
        }
    }

    /**
     * Runs one group taken for the resume inside {@code around}; false when the runner began to
     * drain while it waited, so nothing of it was run.
     */
    private boolean resumed(final String group, final Around around) {
        final Set<String> items = new LinkedHashSet<>();
        outbox.told(group).forEach(command -> items.add(command.target()));
        final java.util.concurrent.atomic.AtomicBoolean ran =
                new java.util.concurrent.atomic.AtomicBoolean();
        synchronized (gate) {
            if (draining) {
                return false;
            }
            waitingResume = Thread.currentThread();
        }
        around.run(
                Set.copyOf(items),
                () -> {
                    // The wait is over: no drain interrupts the write that follows.
                    synchronized (gate) {
                        waitingResume = null;
                        if (draining) {
                            return;
                        }
                    }
                    run(group, false);
                    ran.set(true);
                });
        return ran.get();
    }

    /**
     * Ends the resume's wait for a group, clearing an interrupt a drain gave it, so nothing after
     * it, such as a file the outbox writes, is cut short by it.
     */
    private void awoken() {
        final boolean drained;
        synchronized (gate) {
            waitingResume = null;
            drained = draining;
        }
        if (drained) {
            Thread.interrupted();
        }
    }

    /**
     * Stops the runner: refuses new groups, waits for every group under way, each claim and each
     * write already at the store, and the groups resumed at open, then closes the outbox, all
     * within the time given. A resumed group still waiting for its lock is woken and stays waiting
     * in the outbox for the next open. A command still at the store then stays begun in the file,
     * and the next open settles it.
     *
     * @param within the most time to wait
     * @return true when every group under way ended in time
     */
    boolean drain(final Duration within) {
        final long end = System.nanoTime() + within.toNanos();
        boolean drained;
        synchronized (gate) {
            draining = true;
            final Thread resume = waitingResume;
            if (resume != null) {
                // A resumed group waiting for its lock is never run now; its wait ends at once.
                resume.interrupt();
            }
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
            return draining;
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
                outbox.resend(group);
                return run(group, false);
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

    /**
     * Tells whether a command waits for an item's claim another holds.
     *
     * @param id the item's id
     * @return true when one waits
     */
    boolean waiting(final String id) {
        synchronized (claims) {
            final Claim claim = claims.get(id);
            return claim != null && claim.lock.hasQueuedThreads();
        }
    }

    /** How many items are claimed or asked for now. */
    int claimed() {
        synchronized (claims) {
            return claims.size();
        }
    }

    /**
     * Runs a group of this source.
     *
     * @param group the group's id
     * @param answered whether its caller waits for this very answer, as for a group just queued;
     *     only then is a group refused at its judgment dropped instead of kept for the owner
     *     account
     */
    private CommandOutcome run(final String group, final boolean answered) {
        return run(group, answered, true);
    }

    /** As {@link #run(String, boolean)}, with the read after a group written whole or without. */
    private CommandOutcome run(final String group, final boolean answered, final boolean read) {
        final String caller = outbox.caller(group);
        if (caller.isEmpty()) {
            return run(group, answered, read, null);
        }
        final CommandOutcome outcome = run(group, answered, read, new Naming(caller));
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
     * Names a task's group on its items as each of its writes stands, never at the run's end, so a
     * run cut short by a crash or an Error still names what it wrote; what was in flight at a crash
     * and found standing at the next open is named when the runner resumes.
     */
    private final class Naming {

        private final String caller;

        private final StatesBefore states = new StatesBefore();

        /**
         * The states the items of the batch about to be written stand in, read under its claims.
         */
        private Map<String, String> from = Map.of();

        Naming(final String caller) {
            this.caller = caller;
        }

        /** Reads the states the batch's items stand in, while the batch holds their claims. */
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
     * Runs a group as {@link #run(String, boolean)} does.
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
                            held.done(), held.unsent(), held.why(), held.mayHaveWritten(), created);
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
        final List<Command> done = new ArrayList<>();
        final List<CommandOutbox.Told> told = outbox.told(group);
        final List<Command> left = new ArrayList<>();
        final Map<String, String> targets = new LinkedHashMap<>();
        for (final CommandOutbox.Told each : told) {
            final Command command = outbox.command(each.id());
            targets.put(command.id(), each.target());
            if (each.state() == CommandOutbox.State.DONE) {
                done.add(command);
            } else {
                left.add(command);
            }
        }
        try {
            store.judge(new CommandGroup(group, left, outbox.story(group)));
        } catch (final RuntimeException refused) {
            final Command first = left.getFirst();
            final List<Command> rest = left.subList(1, left.size());
            try {
                if (answered && outbox.fresh(group) && outbox.story(group).isEmpty()) {
                    // A window's save refused before anything began, and the caller is answered:
                    // nothing stays. A run's stays refused, since the run keeps its event under
                    // Needs you under this group, which the owner account saves again.
                    outbox.unqueue(group);
                } else {
                    // A group recovered or sent again: kept for the owner account, never dropped.
                    outbox.begin(first.id());
                    outbox.refused(first.id(), refused, false, null);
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
        final Set<String> written = new LinkedHashSet<>();
        // The versions the writes of this run answered, by item: a command of the group is judged
        // on one only when an earlier write of the same run answered it. A group resumed after a
        // restart has none, so a later command keeps its own versions and fails closed.
        final Map<String, Version> versionsLeft = new HashMap<>();
        int index = 0;
        while (index < left.size()) {
            final List<Command> batch = left.subList(index, together(left, index, targets));
            final List<Command> unsent = left.subList(index, left.size());
            final List<String> claimed =
                    batch.stream()
                            .map(
                                    command ->
                                            java.util.Objects.requireNonNull(
                                                    targets.get(command.id())))
                            .distinct()
                            .sorted()
                            .toList();
            // Claimed in one order by every group, so two groups never wait on each other.
            claimed.forEach(this::claim);
            try {
                if (naming != null) {
                    naming.before(batch);
                }
                try {
                    outbox.begin(ids(batch));
                } catch (final RuntimeException unbegun) {
                    // Nothing was called: the group is held for the owner account if the outbox
                    // takes it, and waits for the next open otherwise.
                    LOG.warn(
                            "Command {} of group {} could not be marked begun: {}",
                            LogText.of(batch.getFirst().id()),
                            LogText.of(group),
                            cause(unbegun));
                    return held(
                            group,
                            unbegun,
                            done,
                            unsent,
                            written,
                            "The outbox could not be written; the save waits for the owner"
                                    + " account.");
                }
                final Ran ran =
                        ran(
                                group,
                                left,
                                index,
                                batch,
                                targets,
                                done,
                                written,
                                versionsLeft,
                                created,
                                naming);
                if (ran.outcome() != null) {
                    return ran.outcome();
                }
                index = ran.next();
            } finally {
                claimed.forEach(this::release);
            }
        }
        return new CommandOutcome.Done(read ? readAfter(written) : null, created);
    }

    /**
     * Where a run goes on after commands written together: at the next command, or with the group's
     * answer.
     *
     * @param next the index in the commands left of the next command to run
     * @param outcome the group's answer, or null to go on
     */
    private record Ran(int next, @Nullable CommandOutcome outcome) {}

    /**
     * Writes commands begun together and ends each on disk as a command written alone ends: those
     * written marked done at once, a conflict refused for the owner account, a busy store tried
     * again, a failure ending the command it concerns; a command never sent is put back to wait.
     */
    private Ran ran(
            final String group,
            final List<Command> left,
            final int index,
            final List<Command> batch,
            final Map<String, String> targets,
            final List<Command> done,
            final Set<String> written,
            final Map<String, Version> versionsLeft,
            final Map<String, CommandOutcome.Created> created,
            final @Nullable Naming naming) {
        int from = 0;
        int busy = 0;
        while (true) {
            final List<Command> pending = batch.subList(from, batch.size());
            final WrittenTogether result;
            try {
                result = writtenTogether(pending, versionsLeft);
            } catch (final Error error) {
                // Left begun on disk: the next open settles each against what GitHub holds.
                return new Ran(
                        0,
                        new CommandOutcome.Refused(
                                pending.getFirst(),
                                error,
                                true,
                                done,
                                left.subList(index + from + 1, left.size())));
            }
            final List<String> ended = new ArrayList<>();
            final List<Command> stand = new ArrayList<>();
            Written.@Nullable Conflict conflict = null;
            for (final Written each : result.written()) {
                if (each instanceof Written.Conflict found) {
                    conflict = found;
                    break;
                }
                final Command command = batch.get(from);
                final Written.Done ok = (Written.Done) each;
                done.add(command);
                written.add(java.util.Objects.requireNonNull(targets.get(command.id())));
                // The outbox's target is the key the command is claimed and named by (a create's
                // repository); the item it changes is Rebasing's target.
                final String changed = Rebasing.target(command);
                final @Nullable Version version = Rebasing.left(ok.board(), changed);
                // A version that may carry another writer's change is no ground for a later write.
                if (version == null || !store.showsWriteAlone(changed, version)) {
                    versionsLeft.remove(changed);
                } else {
                    versionsLeft.put(changed, version);
                }
                if (ok.created() != null) {
                    created.put(command.id(), ok.created());
                }
                ended.add(command.id());
                stand.add(command);
                from++;
            }
            if (!ended.isEmpty()) {
                busy = 0;
                try {
                    outbox.done(ended, created);
                } catch (final RuntimeException unkept) {
                    // They stand: the next open finds them begun, settles them as done as the
                    // board shows them, and hands a task's on with its record due. A record
                    // written now could not be marked written, so it would be written again
                    // then: the next start alone names them, at least once and never twice.
                    if (index + from == left.size()) {
                        LOG.warn(
                                "Commands {} of group {} stand, but could not be marked done: {}",
                                LogText.of(String.join(", ", ended)),
                                LogText.of(group),
                                cause(unkept));
                        return new Ran(0, new CommandOutcome.Done(readAfter(written), created));
                    }
                    return new Ran(
                            0,
                            unkept(
                                    group,
                                    unkept,
                                    done,
                                    left.subList(index + from, left.size()),
                                    written));
                }
                if (naming != null) {
                    naming.wrote(stand, created);
                }
            }
            if (conflict != null) {
                final Command command = batch.get(from);
                final String target = java.util.Objects.requireNonNull(targets.get(command.id()));
                try {
                    // Nothing after a conflict was sent.
                    outbox.requeue(ids(batch.subList(from + 1, batch.size())));
                    outbox.conflict(command.id(), conflict.places());
                } catch (final RuntimeException unkept) {
                    return new Ran(
                            0,
                            unkept(
                                    group,
                                    unkept,
                                    done,
                                    left.subList(index + from, left.size()),
                                    written));
                }
                readAfter(written);
                return new Ran(
                        0,
                        new CommandOutcome.Refused(
                                command,
                                new StoreException.Changed(List.of(target)),
                                false,
                                done,
                                left.subList(index + from + 1, left.size())));
            }
            final @Nullable RuntimeException failed = result.failed();
            if (failed == null) {
                return new Ran(index + batch.size(), null);
            }
            if (failed instanceof StoreException.Busy) {
                if (++busy < BUSY_TRIES) {
                    // Nothing of the rest was written: each is still begun, and sent again.
                    continue;
                }
                try {
                    outbox.requeue(ids(batch.subList(from, batch.size())));
                } catch (final RuntimeException unqueued) {
                    LOG.warn(
                            "Command {} of group {} could not wait again: {}",
                            LogText.of(batch.get(from).id()),
                            LogText.of(group),
                            cause(unqueued));
                }
                return new Ran(
                        0,
                        held(
                                group,
                                failed,
                                done,
                                left.subList(index + from, left.size()),
                                written,
                                "The project stayed busy; the save waits for the owner"
                                        + " account."));
            }
            return failedTogether(
                    group,
                    left,
                    index,
                    batch,
                    from,
                    result.sent(),
                    failed,
                    targets,
                    done,
                    written,
                    naming);
        }
    }

    /**
     * Ends the commands a failed call concerns, in order, as a failed write alone ends: refused
     * before writing, the first is refused; one that may have written is done when the board shows
     * it, and the first the board does not show is held with the rest of its group. Those the call
     * never sent wait again; when every command it concerns stands, the run goes on after them.
     */
    private Ran failedTogether(
            final String group,
            final List<Command> left,
            final int index,
            final List<Command> batch,
            final int from,
            final int sent,
            final RuntimeException failed,
            final Map<String, String> targets,
            final List<Command> done,
            final Set<String> written,
            final @Nullable Naming naming) {
        // Sent none: the store says the next command was refused before it wrote.
        final boolean may = sent > 0 && !StoreException.refusedBeforeWriting(failed);
        // Refused before writing, only the first was refused; the call never sent the rest.
        final int reached = Math.min(batch.size(), may ? from + sent : from + 1);
        final List<Command> concerned = batch.subList(from, reached);
        final Set<String> read = new LinkedHashSet<>();
        boolean resumed = false;
        for (final Command command : concerned) {
            read.add(java.util.Objects.requireNonNull(targets.get(command.id())));
            resumed |= outbox.resumed(command.id());
        }
        try {
            outbox.requeue(ids(batch.subList(reached, batch.size())));
        } catch (final RuntimeException unkept) {
            return new Ran(
                    0,
                    unkept(group, unkept, done, left.subList(index + from, left.size()), written));
        }
        // A command begun before this run may stand already: the board tells.
        final Board board = may || resumed ? readAfter(read) : null;
        for (int at = from; at < reached; at++) {
            final Command command = batch.get(at);
            final CommandOutbox.State ended;
            try {
                ended = outbox.refused(command.id(), failed, may, board);
            } catch (final RuntimeException unkept) {
                return new Ran(
                        0,
                        unkept(
                                group,
                                unkept,
                                done,
                                left.subList(index + at, left.size()),
                                written));
            }
            if (ended != CommandOutbox.State.DONE) {
                readAfter(written);
                return new Ran(
                        0,
                        new CommandOutcome.Refused(
                                command,
                                failed,
                                may,
                                done,
                                left.subList(index + at + 1, left.size())));
            }
            done.add(command);
            written.add(java.util.Objects.requireNonNull(targets.get(command.id())));
            if (naming != null) {
                // Found standing on the board after its call failed: named as one written.
                naming.wrote(List.of(command), Map.of());
            }
        }
        return new Ran(index + reached, null);
    }

    /**
     * The end of the commands written together from the index given: one command, or consecutive
     * window writes, or settings of blockers, each on an item of its own, which a store writes in
     * fewer calls than one each.
     */
    private static int together(
            final List<Command> left, final int index, final Map<String, String> targets) {
        int end = index + 1;
        final Class<? extends Command> kind = left.get(index).getClass();
        if (kind != Command.Write.class && kind != Command.SetBlockers.class) {
            return end;
        }
        final Set<String> items = new HashSet<>();
        items.add(java.util.Objects.requireNonNull(targets.get(left.get(index).id())));
        while (end < left.size()
                && left.get(end).getClass() == kind
                && items.add(java.util.Objects.requireNonNull(targets.get(left.get(end).id())))) {
            end++;
        }
        return end;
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
     * Writes commands begun together, each on the version an earlier write of this run answered for
     * its target if any: a window's writes and settings of blockers with the store's own call for
     * several, any other command alone, its failure answered as the failure of that one command.
     */
    private WrittenTogether writtenTogether(
            final List<Command> pending, final Map<String, Version> versionsLeft) {
        final List<Command> sent =
                pending.stream().map(command -> Rebasing.of(command, versionsLeft)).toList();
        if (sent.getFirst() instanceof Command.SetBlockers) {
            return store.blockTogether(sent.stream().map(Command.SetBlockers.class::cast).toList());
        }
        if (sent.size() == 1 && !(sent.getFirst() instanceof Command.Write)) {
            final int[] ruled = new int[1];
            try {
                return WrittenTogether.answered(
                        List.of(store.writeAlone(ruled(sent.getFirst(), ruled))));
            } catch (final RuntimeException failed) {
                // A failure that is no store's, thrown while the rule ran, is the rule's own
                // refusal: given before anything was written.
                final boolean refusedByRule =
                        ruled[0] == RULE_RUNNING && !(failed instanceof StoreException);
                return new WrittenTogether(List.of(), failed, refusedByRule ? 0 : 1);
            }
        }
        return store.writeTogether(sent.stream().map(Command.Write.class::cast).toList());
    }

    /**
     * The command with its recheck's rule noting when it runs and when it passed, so a failure
     * while it ran is known as the rule's refusal; a command of another kind as it is.
     */
    private static Command ruled(final Command command, final int[] ruled) {
        final Recheck rules = command.recheck();
        final Recheck told =
                new Recheck(
                        rules.needs(),
                        rules.from(),
                        found -> {
                            ruled[0] = RULE_RUNNING;
                            rules.rule().accept(found);
                            ruled[0] = RULE_PASSED;
                        });
        return switch (command) {
            case Command.SetFields set ->
                    new Command.SetFields(set.id(), set.issue(), set.fields(), set.basis(), told);
            case Command.SetText set ->
                    new Command.SetText(set.id(), set.item(), set.edit(), set.basis(), told);
            case Command.SetStoryIssues set ->
                    new Command.SetStoryIssues(
                            set.id(), set.story(), set.issues(), set.basis(), told);
            case Command.CreateIssue create ->
                    new Command.CreateIssue(create.id(), create.issue(), create.basis(), told);
            case Command.CreateIdea create ->
                    new Command.CreateIdea(create.id(), create.idea(), create.basis(), told);
            case Command.CreateStory create ->
                    new Command.CreateStory(create.id(), create.story(), create.basis(), told);
            case Command.AddUnlisted add ->
                    new Command.AddUnlisted(add.id(), add.issue(), add.basis(), told);
            default -> command;
        };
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

    private void claim(final String id) {
        final Claim claim;
        synchronized (claims) {
            claim = claims.computeIfAbsent(id, key -> new Claim());
            claim.users++;
        }
        claim.lock.lock();
    }

    private void release(final String id) {
        synchronized (claims) {
            final Claim claim = claims.get(id);
            if (claim == null) {
                return;
            }
            claim.lock.unlock();
            if (--claim.users == 0) {
                claims.remove(id);
            }
        }
    }
}
