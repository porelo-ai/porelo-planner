package org.fuin.porelo.planner.app;

import java.util.List;
import java.util.Set;
import org.fuin.porelo.contracts.planner.StartedTask;
import org.fuin.porelo.planner.store.Warning;
import org.jspecify.annotations.Nullable;

/**
 * What became of the start of a story's pre-analysis, as a frame carries it beside its board.
 *
 * @param story the story's id
 * @param task what became of the start, or null where this planner started none for the story
 */
record PreAnalysisStart(String story, @Nullable StartedTask task) {

    private static final Warning ELSEWHERE =
            new Warning(
                    "PreAnalysisElsewhere",
                    "This planner started no assistant for its pre-analysis; one may work on another"
                            + " computer. If none does, move the story back.",
                    // It has none yet; this holds no move back, which the text asks for.
                    Set.of(Warning.Concern.ISSUES),
                    null);

    /** The warnings the story carries for it: one where no start of this planner is known. */
    List<Warning> warnings() {
        return task == null ? List.of(ELSEWHERE) : List.of();
    }
}
