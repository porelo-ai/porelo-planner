package org.fuin.porelo.planner.app;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.contracts.planner.Target;
import org.fuin.porelo.planner.core.Moves;
import org.fuin.porelo.planner.core.WrittenVersions;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.LogText;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** What the saves of the board's services share: handing a save to the queue, and logging it. */
final class BoardSaves {

    private static final Logger LOG = LoggerFactory.getLogger(BoardSaves.class);

    private BoardSaves() {}

    /** Logs that an item was saved. */
    static void logged(
            final String what, final String item, final String project, final String revision) {
        LOG.info(
                "Saved {} {} of project {} as revision {}",
                what,
                LogText.of(item),
                LogText.of(project),
                LogText.of(revision));
    }

    /**
     * Hands a save to the project's queue as one command per item, each judged on the version seen
     * of it, and answers the board after it.
     */
    static Board submitted(
            final CommandQueues queues,
            final String name,
            final PlanningStore store,
            final Writes writes,
            final Basis seen,
            final Recheck recheck,
            final Board board) {
        return CommandGroups.saved(
                queues.queue(name, store).submit(CommandGroups.of(writes, seen, recheck, board)),
                store);
    }

    /**
     * Keeps a failed read-back distinct from the store's older held board. The versions answered
     * are those of the targets and, of a story that holds a written issue, only one the caller's
     * own versions seen name.
     */
    static BoardService.Saved submitted(
            final CommandQueues queues,
            final String name,
            final PlanningStore store,
            final Writes writes,
            final Basis seen,
            final Recheck recheck,
            final Board before,
            final Set<String> targets,
            final Basis named) {
        return submitted(
                queues,
                name,
                store,
                writes,
                seen,
                recheck,
                before,
                targets,
                named,
                Again.NOT,
                stood -> {});
    }

    /**
     * Hands a save to the queue as {@link #submitted(CommandQueues, String, PlanningStore, Writes,
     * Basis, Recheck, Board, Set, Basis)} does; one whose caller judges it again refused for an
     * item changed since gives its group up and is answered changed, so the caller writes again
     * only what does not stand, and no command of it never sent is kept beside the one sent again.
     *
     * @param again how the caller judges a refused group again
     * @param stood takes the items a refused group wrote before its refusal is thrown, which names
     *     none of them
     */
    static BoardService.Saved submitted(
            final CommandQueues queues,
            final String name,
            final PlanningStore store,
            final Writes writes,
            final Basis seen,
            final Recheck recheck,
            final Board before,
            final Set<String> targets,
            final Basis named,
            final Again again,
            final java.util.function.Consumer<Set<String>> stood) {
        final CommandQueue queue = queues.queue(name, store);
        final CommandGroup group = CommandGroups.of(writes, seen, recheck, before);
        final CommandOutcome outcome = queue.submit(group);
        if (outcome instanceof CommandOutcome.Refused refused) {
            stood.accept(CommandGroups.written(refused.done()));
        }
        if (again != Again.NOT) {
            givenUpWhenChanged(queue, group.id(), outcome, again == Again.WHAT_DOES_NOT_STAND);
        }
        final var done = CommandGroups.done(outcome, store);
        final @Nullable Board after = done.board();
        return new BoardService.Saved(
                after == null ? store.board() : after,
                after == null ? Map.of() : WrittenVersions.of(before, after, targets, named));
    }

    /** How a caller judges a refused group again. */
    enum Again {
        /** Not at all: a refused group stays held. */
        NOT,
        /** It sends the whole group anew, so only a group of which nothing stands is given up. */
        WHOLE,
        /**
         * It judges what stands a no-op and sends the rest anew, as a stage of staged moves does,
         * so a group part of which stands is given up too.
         */
        WHAT_DOES_NOT_STAND
    }

    /**
     * Gives up a group its caller judges again and sends anew: one whose refused command wrote
     * nothing, because an item changed since it was read, by the store or by the queue's own check
     * of the rules, is forgotten and its refusal thrown, so the same call's next try is the only
     * copy kept and no held save is left of a try the call overcame. A queue busy draining keeps
     * the group, and its refusal reaches the caller as busy.
     *
     * @param queue the queue the group was submitted to
     * @param group the group's id
     * @param outcome what the queue answered
     * @param partly whether a group whose earlier commands stand is given up too, since its caller
     *     judges what stands a no-op; otherwise such a group is kept and answered saved in part
     */
    static void givenUpWhenChanged(
            final CommandQueue queue,
            final String group,
            final CommandOutcome outcome,
            final boolean partly) {
        if (outcome instanceof CommandOutcome.Refused refused
                && !refused.mayHaveWritten()
                && (partly || refused.done().isEmpty())
                && (refused.cause() instanceof StoreException.Changed
                        || refused.cause() instanceof Moves.Refused)) {
            // What stands is judged a no-op on the board read again; the rest is sent anew.
            queue.forget(group);
            answerTells();
            judgesAgain(group);
            throw CommandGroups.rethrown(refused.cause());
        }
    }

    /**
     * Tells the key of the call under way that a group of it is given up and what does not stand is
     * judged again.
     */
    static void judgesAgain(final String group) {
        final KeptKeys.@Nullable Call call = KeyedSaves.current();
        if (call != null) {
            call.judgesAgain(group);
        }
    }

    /** Tells the key of the call under way that its answer tells how a part of it ended. */
    static void answerTells() {
        final KeptKeys.@Nullable Call call = KeyedSaves.current();
        if (call != null) {
            call.answerTells();
        }
    }

    /** The targets a preview found, each with its version, in their order. */
    static List<Target> targets(final Map<String, String> targets) {
        return targets.entrySet().stream()
                .map(target -> new Target(target.getKey(), target.getValue()))
                .toList();
    }
}
