package org.fuin.porelo.planner.core.views;

import static org.fuin.porelo.planner.core.views.Rows.column;
import static org.fuin.porelo.planner.core.views.Rows.reference;

import java.util.List;
import org.fuin.porelo.planner.core.query.Column;
import org.fuin.porelo.planner.core.query.Type;
import org.fuin.porelo.planner.core.query.View;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Wait;
import org.jspecify.annotations.Nullable;

/** One row per wait of an issue: its blockers in order, then what it waits on outside the board. */
final class BlockerRows {

    private static final List<Column> COLUMNS =
            List.of(
                    reference("issue", false, "The issue that waits."),
                    reference(
                            "blocker", false, "The blocker's id, or the words of an outside wait."),
                    column(
                            "blockerState",
                            Type.STRING,
                            true,
                            "The blocker's state; null when the board lacks it."),
                    column(
                            "outside",
                            Type.BOOLEAN,
                            false,
                            "Whether the wait is outside the board."),
                    column("open", Type.BOOLEAN, false, "Whether the wait holds the issue back."));

    private BlockerRows() {}

    static View view(final Lookup lookup) {
        return new View(
                "blockers",
                "Every wait of every issue.",
                COLUMNS,
                () -> rows(lookup),
                Lookup.sorted(lookup.board));
    }

    private static List<@Nullable Object[]> rows(final Lookup lookup) {
        final List<@Nullable Object[]> rows = Rows.list();
        for (final Issue issue : lookup.board.issues()) {
            for (final String blocker : issue.blockedBy()) {
                final Issue found = lookup.issues().get(blocker);
                rows.add(
                        Rows.row(
                                issue.id(),
                                blocker,
                                found == null ? null : found.state(),
                                false,
                                found == null || !lookup.blockerDone(found)));
            }
            for (final Wait wait : issue.waitsOn()) {
                rows.add(Rows.row(issue.id(), wait.spoken(), null, true, wait.holds()));
            }
        }
        return rows;
    }
}
