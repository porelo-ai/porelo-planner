package org.fuin.porelo.planner.app;

import java.util.Set;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.LogText;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A project's queue that names the caller of the request a group is submitted for, so the store
 * names a task on what its save changed. It wraps both queues a call's save reaches: the one the
 * services hand their saves to, and the one the project's work run writes corrections and run saves
 * through. The caller is read on the thread that submits the group; a call's services submit on the
 * thread serving the call. A group submitted on a thread that serves no call, such as a run going
 * on alone, is the window's.
 *
 * <p>The save's log line names the task: the command runner of a tracker's project writes it for
 * every run of the group, so a group resumed or sent again names it too; over any other queue this
 * one writes it, since no group of it is kept to run again.
 */
final class CallerQueue implements CommandQueue {

    private static final Logger LOG = LoggerFactory.getLogger(CallerQueue.class);

    private final String project;

    private final CommandQueue queue;

    /**
     * Wraps a project's queue.
     *
     * @param project the project's checked name
     * @param queue the queue that writes the groups
     */
    CallerQueue(final String project, final CommandQueue queue) {
        this.project = project;
        this.queue = queue;
    }

    @Override
    public Placed place(final CommandGroup group) {
        return queue.place(group);
    }

    @Override
    public Placed arrives(final org.fuin.porelo.planner.store.SaveOrder.Names names) {
        return queue.arrives(names);
    }

    @Override
    public CommandOutcome submit(final CommandGroup group) {
        return submitted(group, queue::submit);
    }

    @Override
    public CommandOutcome submitUnread(final CommandGroup group) {
        return submitted(group, queue::submitUnread);
    }

    /**
     * Takes a group to be written later, a task's named as its caller is now; one written on the
     * call has its line logged here.
     */
    @Override
    public @Nullable CommandOutcome queue(final CommandGroup group) {
        final Caller caller = Caller.current();
        final @Nullable CommandOutcome outcome =
                keyed(group, () -> queue.queue(caller.task() ? group.by(caller.name()) : group));
        if (caller.task() && outcome != null) {
            // Written on the call by a queue that keeps no group to run again.
            LOG.info(
                    "Saved group {} of project {} for {}: {}",
                    LogText.of(group.id()),
                    LogText.of(project),
                    caller.name(),
                    told(outcome));
        }
        return outcome;
    }

    @Override
    public org.fuin.porelo.planner.store.Basis seenBy(
            final String window,
            final org.fuin.porelo.planner.store.Basis seen,
            final Board board) {
        return queue.seenBy(window, seen, board);
    }

    @Override
    public @Nullable Board readAfter(final Set<String> written) {
        return queue.readAfter(written);
    }

    @Override
    public org.fuin.porelo.planner.store.EndedSaves ended() {
        return queue.ended();
    }

    @Override
    public Known known(final String group) {
        return queue.known(group);
    }

    @Override
    public java.util.Map<String, org.fuin.porelo.planner.store.CommandFate> fates(
            final String group, final java.util.List<String> commands) {
        return queue.fates(group, commands);
    }

    @Override
    public boolean settling(final java.util.Set<String> issues) {
        return queue.settling(issues);
    }

    @Override
    public org.fuin.porelo.planner.store.SaveTurns turns() {
        return queue.turns();
    }

    private CommandOutcome submitted(
            final CommandGroup group,
            final java.util.function.Function<CommandGroup, CommandOutcome> submit) {
        final Caller caller = Caller.current();
        final CommandOutcome outcome =
                java.util.Objects.requireNonNull(
                        keyed(
                                group,
                                () ->
                                        submit.apply(
                                                caller.task() ? group.by(caller.name()) : group)));
        if (caller.task() && !(queue instanceof ProjectQueue)) {
            LOG.info(
                    "Saved group {} of project {} for {}: {}",
                    LogText.of(group.id()),
                    LogText.of(project),
                    caller.name(),
                    told(outcome));
        }
        return outcome;
    }

    /**
     * Hands a group on, named first on the key its call was given, so a planner that stops now
     * still knows that the key's call sent something.
     */
    private static @Nullable CommandOutcome keyed(
            final CommandGroup group,
            final java.util.function.Supplier<@Nullable CommandOutcome> handed) {
        final KeptKeys.@Nullable Call call = KeyedSaves.current();
        if (call != null) {
            call.hands(group.id());
        }
        final @Nullable CommandOutcome outcome;
        try {
            outcome = handed.get();
        } catch (final Error died) {
            // Thrown in the middle of a write, whose outcome nobody knows.
            wrote(call);
            throw died;
        }
        if (!(outcome instanceof CommandOutcome.Refused refused)
                || refused.mayHaveWritten()
                || !refused.done().isEmpty()) {
            wrote(call);
        }
        return outcome;
    }

    /** Notes on the call that something it handed on is written, or may be. */
    private static void wrote(final KeptKeys.@Nullable Call call) {
        RefusalAnswers.wrote();
        if (call != null) {
            call.wrote();
        }
    }

    /**
     * Tells how a group went, in the words of the save's log line.
     *
     * @param outcome the group's outcome
     * @return the words
     */
    static String told(final CommandOutcome outcome) {
        return switch (outcome) {
            case CommandOutcome.Done _ -> "written";
            case CommandOutcome.Refused refused -> refused.done().size() + " written, then refused";
            case CommandOutcome.Held held -> held.done().size() + " written, then held";
        };
    }

    @Override
    public void forget(final String group) {
        queue.forget(group);
    }

    @Override
    public boolean letGo(final String group) {
        return queue.letGo(group);
    }

    @Override
    public boolean ends(final String group) {
        return queue.ends(group);
    }
}
