package org.fuin.porelo.planner.core.plan;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
}
