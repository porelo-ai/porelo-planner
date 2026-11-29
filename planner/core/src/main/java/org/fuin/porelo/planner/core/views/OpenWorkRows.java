package org.fuin.porelo.planner.core.views;

import static org.fuin.porelo.planner.core.views.Rows.column;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.core.OpenWork;
import org.fuin.porelo.planner.core.query.Column;
import org.fuin.porelo.planner.core.query.Type;
import org.fuin.porelo.planner.core.query.View;
import org.fuin.porelo.planner.store.Issue;
import org.jspecify.annotations.Nullable;

/** The issues left to build, counted by repository and state. */
final class OpenWorkRows {

    private static final List<Column> COLUMNS =
            List.of(
                    column("repository", Type.STRING, false, "The repository."),
                    column("state", Type.STRING, false, "The workflow state."),
                    column(
                            "issues",
                            Type.INTEGER,
                            false,
                            "How many issues are left to build there."),
                    column(
                            "minutes",
                            Type.DECIMAL,
                            false,
                            "The minutes left over those that have minutes."),
                    column(
                            "unestimated",
                            Type.INTEGER,
                            false,
                            "How many of them have no minutes."));

    private OpenWorkRows() {}

    static View view(final Lookup lookup) {
        return new View(
                "openWork",
                "The issues left to build, counted by repository and state.",
                COLUMNS,
                () -> rows(lookup));
    }

    private static List<@Nullable Object[]> rows(final Lookup lookup) {
        final Set<String> review = OpenWork.reviewStates(lookup.board);
        final Map<String, Map<String, double[]>> counted = new HashMap<>();
        for (final Issue issue : lookup.board.issues()) {
            if (!OpenWork.leftToBuild(lookup.board, review, issue)) {
                continue;
            }
            // issues, minutes, unestimated
            final double[] count =
                    counted.computeIfAbsent(issue.repository(), key -> new HashMap<>())
                            .computeIfAbsent(issue.state(), key -> new double[3]);
            count[0]++;
            final Double left = lookup.minutesLeft().get(issue.id());
            if (left == null) {
                count[2]++;
            } else {
                count[1] += left;
            }
        }
        final List<@Nullable Object[]> rows = Rows.list();
        for (final String repository : lookup.board.names()) {
            final Map<String, double[]> states = counted.get(repository);
            if (states == null) {
                continue;
            }
            for (final String state : lookup.board.workflow().states()) {
                final double[] count = states.get(state);
                if (count != null) {
                    rows.add(
                            Rows.row(
                                    repository, state, (long) count[0], count[1], (long) count[2]));
                }
            }
        }
        return rows;
    }
}
