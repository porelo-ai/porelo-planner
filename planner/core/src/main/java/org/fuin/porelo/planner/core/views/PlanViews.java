package org.fuin.porelo.planner.core.views;

import java.util.ArrayList;
import java.util.List;
import org.fuin.porelo.planner.core.query.Catalog;
import org.fuin.porelo.planner.core.query.View;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;

/**
 * The views of the planner's side: its plans, its runs and what its tasks took. They may join the
 * board read with the running work, which the tracker's own views never do the other way around.
 */
public final class PlanViews {

    private PlanViews() {}

    /**
     * Builds the catalog. Nothing is computed until a query reads a view; a view of running work
     * shows the caller what the caller may see, decided before the text runs.
     *
     * @param board the board
     * @param snapshot the running work read together with the board
     * @param caller who asks
     * @param owners says which person owns a run
     * @param held counts the items held for a task
     * @param records reads Porelo's records of the project's tasks
     * @return the catalog of the seven views, the plan's answered empty
     */
    public static Catalog of(
            final Board board,
            final Snapshot snapshot,
            final Caller caller,
            final Owners owners,
            final Held held,
            final Records records) {
        return of(board, snapshot, caller, owners, held, records, PlanReads.NONE);
    }

    /**
     * Builds the catalog with the project's plan. Nothing is computed until a query reads a view; a
     * view of running work or of the plan shows the caller what the caller may see, decided before
     * the text runs.
     *
     * @param board the board
     * @param snapshot the running work read together with the board
     * @param caller who asks
     * @param owners says which person owns a run
     * @param held counts the items held for a task
     * @param records reads Porelo's records of the project's tasks
     * @param plan reads the project's plan, only when a view of it is read
     * @return the catalog of the seven views
     */
    public static Catalog of(
            final Board board,
            final Snapshot snapshot,
            final Caller caller,
            final Owners owners,
            final Held held,
            final Records records,
            final PlanReads plan) {
        final RunLookup lookup =
                new RunLookup(board, snapshot, new QueryVisibility(caller, owners));
        final List<View> views =
                new ArrayList<>(
                        List.of(
                                RunRows.view(lookup, held),
                                RunIssueRows.view(lookup),
                                DurationRows.view(lookup, records),
                                OfferRows.view(lookup)));
        views.addAll(PlanRows.views(lookup, plan));
        return Catalog.of(views);
    }
}
