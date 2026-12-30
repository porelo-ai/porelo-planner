package org.fuin.porelo.planner.app;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;

/**
 * Keeps the closed states and every state behind the first reading the person's to set: a task's
 * move, new issue or board change item that names one, as its destination or on its way, is refused
 * before it is judged, wherever the item stands now. While the project's reading states are not
 * known, every state a task names is refused. The person's assistant alone may name a state behind
 * the reading, and a closed one but the first, which completes the work; the window is never
 * refused.
 */
final class PersonOnly {

    /** The refusal's name. */
    static final String NAME = "PersonOnly";

    private PersonOnly() {}

    /**
     * The refusal of an item for which a task names a state only the person sets.
     *
     * @param caller Who asks; the window, which names no task, is never refused.
     * @param board The project's board as read, for its workflow.
     * @param readings The project's reading states, or null while they are not known.
     * @param item The item's id; empty for a new issue, which has none yet.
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
        final List<String> named = Stream.concat(Stream.of(to), through.stream()).toList();
        final Workflow workflow = board.workflow();
        final List<String> closed = workflow.closed();
        for (final String state : named) {
            if (closed.contains(state)
                    && (item.isEmpty() || state.equals(closed.getFirst()) || !assistant(caller))) {
                return refused(
                        item,
                        state,
                        "Only the person puts an item into " + state + ", never a task.");
            }
        }
        final List<String> order = workflow.states();
        // Fail closed: behind a reading not known yet, or one the workflow does not order, lies any
        // state.
        if (readings == null || !order.containsAll(readings)) {
            return refused(
                    item,
                    to,
                    "Only the person puts an item into "
                            + to
                            + " while the planner does not know which states of the project are"
                            + " readings, never a task.");
        }
        final int first = readings.stream().mapToInt(order::indexOf).min().orElse(order.size());
        for (final String state : named) {
            if (!closed.contains(state) && order.indexOf(state) > first && !assistant(caller)) {
                return refused(
                        item,
                        state,
                        "Only the reading's answer or the person puts an item into "
                                + state
                                + ", which lies behind "
                                + order.get(first)
                                + ", never a task.");
            }
        }
        return null;
    }

    private static Refusal refused(final String item, final String to, final String why) {
        return new Refusal(NAME, HttpStatus.FORBIDDEN, why, Map.of("item", item, "to", to));
    }

    private static boolean assistant(final Caller caller) {
        if (caller.assistant() == Caller.Assistant.UNREAD) {
            throw Refusal.work(org.fuin.porelo.planner.core.WorkRefusal.tasksUnreadable());
        }
        return caller.assistant() == Caller.Assistant.YES;
    }
}
