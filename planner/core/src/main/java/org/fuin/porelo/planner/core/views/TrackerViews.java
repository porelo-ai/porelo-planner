package org.fuin.porelo.planner.core.views;

import java.util.List;
import org.fuin.porelo.planner.core.query.Catalog;
import org.fuin.porelo.planner.store.Board;

/** The views of the tracker's side, built from one board alone: no run, plan or task is read. */
public final class TrackerViews {

    private TrackerViews() {}

    /**
     * Builds the catalog. Nothing is computed until a query reads a view.
     *
     * @param board the board
     * @return the catalog of the issues, stories, blockers and breaches
     */
    public static Catalog of(final Board board) {
        final Lookup lookup = new Lookup(board);
        return Catalog.of(
                List.of(
                        IssueRows.view(lookup),
                        StoryRows.view(lookup),
                        BlockerRows.view(lookup),
                        BreachRows.view(lookup)));
    }
}
