package org.fuin.porelo.planner.app;

import java.util.List;
import org.fuin.porelo.planner.analysis.Open;
import org.jspecify.annotations.Nullable;

/** Gives each project the analyses neither accepted nor ended, from memory alone. */
@FunctionalInterface
interface OpenAnalysesOf {

    /**
     * The open analyses of a project, read without its board.
     *
     * @param project the project's checked name
     * @return them, the oldest first, or null while they were not read yet
     */
    @Nullable List<Open> openAnalyses(String project);
}
