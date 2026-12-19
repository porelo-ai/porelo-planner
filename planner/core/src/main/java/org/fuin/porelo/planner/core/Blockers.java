package org.fuin.porelo.planner.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Wait;
import org.jspecify.annotations.Nullable;

/** Judges on the board alone what an issue waits on and which of it is done. */
public final class Blockers {

    private Blockers() {}

    /**
     * What holds an issue back from work, in a person's words: each blocker on the board that
     * stands neither in the review state, where its builder calls it finished, nor in a closed
     * state, or that the board lacks, and each wait outside the board not known to be done; empty
     * when nothing does. A blocker sent back from review to rework holds again.
     *
     * @param board the board
     * @param issue the issue
     * @return what it waits on, the board's blockers first
     */
    public static List<String> openBlockers(final Board board, final Issue issue) {
        final Set<String> done = doneStates(board);
        return openBlockers(issue, id -> board.issue(id).orElse(null), done);
    }

    /**
     * The open blockers of an issue as {@link #openBlockers(Board, Issue)} lists them, for a caller
     * that has indexed the board's issues and the done states once.
     *
     * @param issue the issue
     * @param find finds an issue of the board by id, or null
     * @param done the states of a blocker that is done, as {@link #doneStates(Board)} answers
     * @return the blockers not done, as the board's ids and the waits' words
     */
    public static List<String> openBlockers(
            final Issue issue,
            final java.util.function.Function<String, @Nullable Issue> find,
            final Set<String> done) {
        final List<String> held = new ArrayList<>();
        for (final String blocker : issue.blockedBy()) {
            final Issue found = find.apply(blocker);
            if (found == null || !done.contains(found.state())) {
                held.add(blocker);
            }
        }
        for (final Wait wait : issue.waitsOn()) {
            if (wait.holds()) {
                held.add(wait.spoken());
            }
        }
        return held;
    }

    /**
     * The states a blocker stands in once it is done: the closed ones and the review state.
     *
     * @param board the board
     * @return the states
     */
    public static Set<String> doneStates(final Board board) {
        final Set<String> done = new java.util.HashSet<>(board.workflow().closed());
        StoryState.of(board.workflow(), List.of()).ifPresent(rule -> done.add(rule.review()));
        return done;
    }
}
