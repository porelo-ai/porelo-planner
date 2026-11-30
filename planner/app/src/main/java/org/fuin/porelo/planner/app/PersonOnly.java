package org.fuin.porelo.planner.app;

import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;

/**
 * Keeps every closed state of the workflow the person's to set: a task's move, new issue or board
 * change item into one is refused before it is judged, while the window's own goes on as ever.
 */
final class PersonOnly {

    /** The refusal's name. */
    static final String NAME = "PersonOnly";

    private PersonOnly() {}

    /**
     * The refusal of an item a task would put into a closed state.
     *
     * @param caller Who asks; the window, which names no task, is never refused.
     * @param workflow The project's workflow.
     * @param item The item's id; empty for a new issue, which has none yet.
     * @param to The state asked for, or {@code null} when none is.
     * @param through The states a move passes on its way, each judged as its destination is.
     * @return The refusal, or {@code null} when the item may go on.
     */
    static @Nullable Refusal of(
            final Caller caller,
            final Workflow workflow,
            final String item,
            final @Nullable String to,
            final List<String> through) {
        if (caller.principal() == null || to == null) {
            return null;
        }
        final String closed =
                workflow.closed().contains(to)
                        ? to
                        : through.stream()
                                .filter(workflow.closed()::contains)
                                .findFirst()
                                .orElse(null);
        if (closed == null) {
            return null;
        }
        return new Refusal(
                NAME,
                HttpStatus.FORBIDDEN,
                "Only the person puts an item into " + closed + ", never a task.",
                Map.of("item", item, "to", closed));
    }
}
