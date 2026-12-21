package org.fuin.porelo.planner.core.plan;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.fuin.porelo.planner.core.StoryState;
import org.fuin.porelo.planner.store.Board;

/**
 * The states a board shows the items of a plan's scope in: what a plan compares to tell which of
 * them moved.
 */
public final class BoardStates {

    private BoardStates() {}

    /**
     * The state of each item of the scope, each story before its issues and an issue of no story by
     * itself.
     *
     * @param plan the plan
     * @param board the board
     * @return the states by the item's id; an item the board does not hold is left out, as nothing
     *     moved it
     */
    public static Map<String, String> of(final Plan plan, final Board board) {
        final Map<String, String> states = new LinkedHashMap<>();
        for (final Map.Entry<String, List<String>> run : plan.scope().byRun().entrySet()) {
            // An issue of no story is its own owner: no story of that id stands on the board.
            board.story(run.getKey()).ifPresent(story -> states.put(run.getKey(), story.state()));
            for (final String issue : run.getValue()) {
                board.issue(issue).ifPresent(each -> states.put(issue, each.state()));
            }
        }
        return states;
    }

    /**
     * Whether every issue of a plan's scope is done as the board shows it: it stands in review or
     * later, or in any closed state, since nobody brings a rejected issue to review any more.
     *
     * @param plan the plan
     * @param board the board, whose workflow marks the review state and the closed ones
     * @param states the states the plan's items stand in, as {@link #of} reads them
     * @return whether the plan's work is done; false for an issue without a state, since a read
     *     that lacks it does not say that it is done, and for a plan of no issue
     */
    public static boolean reviewed(
            final Plan plan, final Board board, final Map<String, String> states) {
        return reviewed(plan.scope().ids(), board, states);
    }

    /**
     * Whether one run's issues have all reached the same review rule as a whole plan.
     *
     * @param issues the story's issues, or the issue of no story
     * @param board the board with its review workflow
     * @param states the observed states, with pending saves held back
     * @return whether every issue is reviewed or closed, false for no issue
     */
    public static boolean reviewed(
            final List<String> issues, final Board board, final Map<String, String> states) {
        final Optional<StoryState> rule = StoryState.of(board.workflow(), List.of());
        return !issues.isEmpty()
                && issues.stream()
                        .allMatch(
                                issue -> {
                                    final String state = states.get(issue);
                                    return state != null
                                            && (board.workflow().closed().contains(state)
                                                    || state.equals(board.workflow().review())
                                                    || rule.filter(r -> r.reviewOrLater(state))
                                                            .isPresent());
                                });
    }
}
