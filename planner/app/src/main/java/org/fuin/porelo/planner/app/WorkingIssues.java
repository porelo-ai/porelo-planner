package org.fuin.porelo.planner.app;

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.BoardIndex;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Worker;

/**
 * The issues of a board an agent works that stand in a working state. The board alone says so, and
 * such an issue with no run beside it is work started elsewhere.
 */
final class WorkingIssues {

    private WorkingIssues() {}

    /** Whether an issue is an agent's and stands in a working state of its board. */
    static boolean working(final Board board, final Issue issue) {
        return issue.worker() != Worker.MANUAL
                && board.workflow().working().contains(issue.state());
    }

    /**
     * The working issues of a board, by one walk over it.
     *
     * @param board the board
     * @return their ids
     */
    static Set<String> of(final Board board) {
        final Set<String> working = new HashSet<>();
        for (final Issue issue : board.issues()) {
            if (working(board, issue)) {
                working.add(issue.id());
            }
        }
        return Set.copyOf(working);
    }

    /**
     * The working issues of a board laid on one of the same workflow, judging only what changed.
     *
     * @param before the working issues of the board before
     * @param board the board now
     * @param index its index
     * @param changed the ids of the issues that differ between the two boards
     * @return the working issues now, the set given when none changed
     */
    static Set<String> laid(
            final Set<String> before,
            final Board board,
            final BoardIndex index,
            final Collection<String> changed) {
        Set<String> now = before;
        for (final String id : changed) {
            final boolean works =
                    index.issues(id).stream().anyMatch(issue -> working(board, issue));
            if (works == now.contains(id)) {
                continue;
            }
            if (now == before) {
                now = new HashSet<>(before);
            }
            if (works) {
                now.add(id);
            } else {
                now.remove(id);
            }
        }
        return now == before ? before : Set.copyOf(now);
    }
}
