package org.fuin.porelo.planner.app;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import org.fuin.porelo.planner.app.answers.IssueWork;
import org.fuin.porelo.planner.app.answers.StoryWork;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.plan.Placement;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.RunKeys;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;

/**
 * Every recorded run and every issue's work of a project, read against one board.
 *
 * @param stories each recorded run's work and the saves it takes again, by the story it works, in
 *     the ids' order
 * @param issues the work of each issue that has any, by its id, in the ids' order
 */
record WorkFacts(SortedMap<String, StoryWork> stories, SortedMap<String, IssueWork> issues) {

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
        final SortedMap<String, StoryWork> stories = new TreeMap<>();
        // A story with two runs is answered by the run a person sees of it.
        final Map<String, Run> shown = new TreeMap<>();
        snapshot.runs()
                .forEach(
                        (key, run) -> {
                            if (key.equals(RunKeys.shown(snapshot, run.story(), null))) {
                                shown.put(run.story(), run);
                            }
                        });
        shown.forEach(
                (story, run) ->
                        stories.put(
                                story,
                                new StoryWork(
                                        story,
                                        Objects.requireNonNull(
                                                WorkAnswers.grouped(
                                                        WorkAnswers.work(worked, run, beside),
                                                        run,
                                                        placed),
                                                "a recorded run has its work"),
                                        WorkRun.resavable(run))));
        return new WorkFacts(stories, IssueWorks.of(board, snapshot, working));
    }
}
