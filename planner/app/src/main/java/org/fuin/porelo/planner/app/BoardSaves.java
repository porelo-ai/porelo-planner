package org.fuin.porelo.planner.app;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.app.answers.Target;
import org.fuin.porelo.planner.core.WrittenVersions;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.git.LogText;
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
        return submitted(queues, name, store, writes, seen, recheck, before, targets, named, false);
    }

    /**
     * Hands a save to the queue as {@link #submitted(CommandQueues, String, PlanningStore, Writes,
     * Basis, Recheck, Board, Set, Basis)} does; one whose caller judges it again refused for an
     * item changed since gives its group up and is answered changed, so the caller writes again
     * only what does not stand, and no command of it never sent is kept beside the one sent again.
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
            final boolean judgedAgain) {
        final CommandQueue queue = queues.queue(name, store);
        final CommandGroup group = CommandGroups.of(writes, seen, recheck, before);
        final CommandOutcome outcome = queue.submit(group);
        if (judgedAgain
                && outcome instanceof CommandOutcome.Refused refused
                && !refused.mayHaveWritten()
                && refused.cause() instanceof StoreException.Changed changed) {
            // What stands is judged a no-op on the board read again; the rest is sent anew.
            queue.forget(group.id());
            throw changed;
        }
        final var done = CommandGroups.done(outcome, store);
        final @Nullable Board after = done.board();
        return new BoardService.Saved(
                after == null ? store.board() : after,
                after == null ? Map.of() : WrittenVersions.of(before, after, targets, named));
    }

    /** The targets a preview found, each with its version, in their order. */
    static List<Target> targets(final Map<String, String> targets) {
        return targets.entrySet().stream()
                .map(target -> new Target(target.getKey(), target.getValue()))
                .toList();
    }
}
