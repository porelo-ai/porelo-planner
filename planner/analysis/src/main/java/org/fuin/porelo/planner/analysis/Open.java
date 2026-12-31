package org.fuin.porelo.planner.analysis;

import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * An analysis neither accepted nor ended.
 *
 * @param id its id
 * @param stories the ids of its stories
 * @param standing how it stands for the person
 * @param since when it came to that standing
 * @param ofRun whether a story's run has it
 * @param tasks the task of each of its agents that has one
 * @param extension the key of what it was extended by, such as a plan's draft, or null for none
 */
public record Open(
        String id,
        List<String> stories,
        AnalysisStanding standing,
        Instant since,
        boolean ofRun,
        List<Task> tasks,
        @Nullable String extension) {

    /** Keeps its lists as they are. */
    public Open {
        stories = List.copyOf(stories);
        tasks = List.copyOf(tasks);
    }
}
