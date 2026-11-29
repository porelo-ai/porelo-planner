package org.fuin.porelo.planner.core.views;

import java.util.List;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.query.Catalog;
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
     * @return the catalog of nine views
     */
    public static Catalog of(
            final Board board,
            final WorkRun.Snapshot snapshot,
            final Caller caller,
            final Owners owners,
            final Held held,
            final Records records) {
        final Lookup lookup = new Lookup(board, snapshot, new QueryVisibility(caller, owners));
        return Catalog.of(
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
    }
}
