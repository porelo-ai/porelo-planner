package org.fuin.porelo.planner.core.views;

import java.util.List;
import org.fuin.porelo.planner.core.query.Catalog;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;

/** The views of the planner's model, all built from one board and the running work read with it. */
public final class ModelViews {

    private ModelViews() {}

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
     * @return the catalog of twelve views, the plan's answered empty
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
     * @return the catalog of twelve views
     */
    public static Catalog of(
            final Board board,
            final Snapshot snapshot,
            final Caller caller,
            final Owners owners,
            final Held held,
            final Records records,
            final PlanReads plan) {
        final Lookup lookup = new Lookup(board, snapshot, new QueryVisibility(caller, owners));
        final List<org.fuin.porelo.planner.core.query.View> views =
                new java.util.ArrayList<>(
                        List.of(
                                IssueRows.view(lookup),
                                StoryRows.view(lookup),
                                BlockerRows.view(lookup),
                                BreachRows.view(lookup),
                                RunRows.view(lookup, held),
                                RunIssueRows.view(lookup),
                                DurationRows.view(lookup, records),
                                OpenWorkRows.view(lookup),
                                OfferRows.view(lookup)));
        views.addAll(PlanRows.views(lookup, plan));
        return Catalog.of(views);
    }
}
