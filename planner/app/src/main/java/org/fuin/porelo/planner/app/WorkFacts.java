package org.fuin.porelo.planner.app;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import org.fuin.porelo.planner.app.answers.IssueWork;
import org.fuin.porelo.planner.app.answers.PlanWork;
import org.fuin.porelo.planner.app.answers.StoryWork;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.plan.Placement;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;

/**
 * Every recorded run and every issue's work of a project, read against one board.
 *
 * @param stories each recorded run's work, by the story it works, in the ids' order
 * @param issues the work of each issue that has any, by its id, in the ids' order
 */
record WorkFacts(SortedMap<String, PlanWork> stories, SortedMap<String, IssueWork> issues) {

    /** No run and no issue with work, which a reader is told only where that was read. */
    static final WorkFacts NONE = new WorkFacts(new TreeMap<>(), new TreeMap<>());

    WorkFacts {
        stories = Collections.unmodifiableSortedMap(stories);
        issues = Collections.unmodifiableSortedMap(issues);
    }

    /**
     * Reads the facts of the runs.
     *
     * @param board the board as the store holds it
     * @param snapshot the runs
     * @param working the board's working issues, as {@link WorkingIssues} finds them
     * @param beside the held items Porelo's records gave and the project's work rules
     * @param placed the placements of the running plans the runs name
     * @return the facts
     */
    static WorkFacts of(
            final Board board,
            final Snapshot snapshot,
            final Set<String> working,
            final WorkViews.Beside beside,
            final List<Placement> placed) {
        // A run of an issue of no story is judged on the story of that one issue it is worked as.
        final Board worked = WorkRun.withNoStoryRuns(board, snapshot);
        final SortedMap<String, PlanWork> stories = new TreeMap<>();
        snapshot.runs()
                .forEach(
                        (story, run) ->
                                stories.put(
                                        story,
                                        Objects.requireNonNull(
                                                WorkAnswers.grouped(
                                                        WorkAnswers.work(worked, run, beside),
                                                        run,
                                                        placed),
                                                "a recorded run has its work")));
        return new WorkFacts(stories, IssueWorks.of(board, snapshot, working));
    }

    /** The stories' work as a list of the contract. */
    static List<StoryWork> stories(final Map<String, PlanWork> works) {
        return works.entrySet().stream()
                .map(work -> new StoryWork(work.getKey(), work.getValue()))
                .toList();
    }
}
