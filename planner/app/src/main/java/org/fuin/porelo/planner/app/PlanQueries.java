package org.fuin.porelo.planner.app;

import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.query.Answer;
import org.fuin.porelo.planner.core.query.Query;
import org.fuin.porelo.planner.core.views.Caller;
import org.fuin.porelo.planner.core.views.PlanReads;
import org.fuin.porelo.planner.core.views.PlanViews;

/** Answers questions over a project's plans and runs, with its tasks' context, without HTTP. */
public final class PlanQueries {

    private static final Caller CALLER = new Caller("planner-person", true);

    private final Works works;
    private final TaskHelds helds;
    private final QueryRecords records;

    /**
     * Makes the reads.
     *
     * @param works finds a project's running work
     * @param helds the held items of the tasks, as the place watch read them
     * @param records Porelo's records of the project's tasks
     */
    PlanQueries(final Works works, final TaskHelds helds, final QueryRecords records) {
        this.works = works;
        this.helds = helds;
        this.records = records;
    }

    /** Finds a project's running work. */
    @FunctionalInterface
    interface Works {

        /**
         * The running work of a project.
         *
         * @param project the project's checked name
         * @return its running work
         */
        WorkRun of(String project);
    }

    /**
     * The answer and what binds its continuation.
     *
     * @param revision the board's revision
     * @param generation the work record's generation
     * @param answer the answer
     */
    public record QueryRead(String revision, long generation, Answer answer) {}

    /**
     * Answers a question from one board and the running work read with it.
     *
     * @param project the project's checked name
     * @param text the question
     * @return the answer
     */
    public QueryRead query(final String project, final String text) {
        final WorkRun work = works.of(project);
        final PlanReads plan = PlanReads.of(work::plans);
        return work.view(
                (board, snapshot) ->
                        new QueryRead(
                                board.revision().value(),
                                snapshot.generation(),
                                Query.answer(
                                        text,
                                        PlanViews.of(
                                                board,
                                                snapshot,
                                                CALLER,
                                                run -> CALLER.person(),
                                                helds.in(project)::of,
                                                records.of(project),
                                                plan))));
    }
}
