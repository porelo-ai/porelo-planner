package org.fuin.porelo.planner.app;

import java.util.Set;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.git.LogText;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A project's queue that names the caller of the request a group is submitted for, so the store
 * names a task on what its save changed. It wraps both queues a call's save reaches: the one the
 * services hand their saves to, and the one the project's work run writes corrections, run saves
 * and handed ideas through. The caller is read on the thread that submits the group; a call's
 * services submit on the thread serving the call. A group submitted on a thread that serves no
 * call, such as a run going on alone, is the window's.
 *
 * <p>The save's log line names the task: the command runner of a GitHub project writes it for every
 * run of the group, so a group resumed or sent again names it too; over any other queue this one
 * writes it, since no group of it is kept to run again.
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
        if (!caller.task()) {
            return queue.queue(group);
        }
        final @Nullable CommandOutcome outcome = queue.queue(group.by(caller.name()));
        if (outcome != null) {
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

    private CommandOutcome submitted(
            final CommandGroup group,
            final java.util.function.Function<CommandGroup, CommandOutcome> submit) {
        final Caller caller = Caller.current();
        if (!caller.task()) {
            return submit.apply(group);
        }
        final CommandOutcome outcome = submit.apply(group.by(caller.name()));
        if (!(queue instanceof ProjectQueue)) {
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
}
