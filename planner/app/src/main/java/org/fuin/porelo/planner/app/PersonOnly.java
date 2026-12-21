package org.fuin.porelo.planner.app;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;

/**
 * Keeps every closed state of the workflow the person's to set, and each reading's state the
 * reading's or the person's to leave: a task's move, new issue or board change item into a closed
 * state is refused before it is judged, as is a task's move of an issue out of a reading state to a
 * later one, and any task's move of an issue while the project's reading states are not known; the
 * window's own goes on as ever.
 */
final class PersonOnly {

    /** The refusal's name. */
    static final String NAME = "PersonOnly";

    private PersonOnly() {}

    /**
     * The refusal of an item a task would put into a closed state, or move out of a reading state
     * to a later one.
     *
     * @param caller Who asks; the window, which names no task, is never refused.
     * @param board The project's board as read, its workflow and the item's state.
     * @param readings The project's reading states, or null while they are not known.
     * @param item The item's id; empty for a new issue, which has none yet and leaves no state.
     * @param to The state asked for, or {@code null} when none is.
     * @param through The states a move passes on its way, each judged as its destination is.
     * @return The refusal, or {@code null} when the item may go on.
     */
    static @Nullable Refusal of(
            final Caller caller,
            final Board board,
            final @Nullable Set<String> readings,
            final String item,
            final @Nullable String to,
            final List<String> through) {
        if (caller.principal() == null || to == null) {
            return null;
        }
        final Workflow workflow = board.workflow();
        final String closed =
                workflow.closed().contains(to)
                        ? to
                        : through.stream()
                                .filter(workflow.closed()::contains)
                                .findFirst()
                                .orElse(null);
        if (closed != null) {
            return new Refusal(
                    NAME,
                    HttpStatus.FORBIDDEN,
                    "Only the person puts an item into " + closed + ", never a task.",
                    Map.of("item", item, "to", closed));
        }
        if (item.isEmpty()) {
            return null;
        }
        if (readings == null) {
            // Fail closed: a reading the planner does not know of yet is never passed.
            return new Refusal(
                    NAME,
                    HttpStatus.FORBIDDEN,
                    "Only the person moves "
                            + item
                            + " while the project's work rules are not read, never a task.",
                    Map.of("item", item, "to", to));
        }
        final @Nullable String state = board.issue(item).map(Issue::state).orElse(null);
        if (state == null || !readings.contains(state)) {
            return null;
        }
        final List<String> order = workflow.states();
        final int at = order.indexOf(state);
        // A reading state the workflow does not order is never passed: no move out of it is known
        // to be earlier.
        final boolean later =
                at < 0
                        || Stream.concat(Stream.of(to), through.stream())
                                .anyMatch(next -> order.indexOf(next) > at);
        if (!later) {
            return null;
        }
        return new Refusal(
                NAME,
                HttpStatus.FORBIDDEN,
                "Only the reading's answer or the person moves "
                        + item
                        + " out of "
                        + state
                        + ", never a task.",
                Map.of("item", item, "to", to, "from", state));
    }
}
