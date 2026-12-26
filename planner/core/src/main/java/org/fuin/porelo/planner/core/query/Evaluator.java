package org.fuin.porelo.planner.core.query;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/** Runs a plan over a view's rows: filter, order, project. The rows given are never changed. */
final class Evaluator {

    private Evaluator() {}

    static Answer run(final Plan plan, final List<@Nullable Object[]> rows) {
        final int width = plan.view().columns().size();
        final List<@Nullable Object[]> kept = new ArrayList<>();
        final RowCondition where = plan.where();
        for (final @Nullable Object[] row : rows) {
            if (row.length != width) {
                throw new IllegalStateException(
                        "A row of the view does not have one cell per column.");
            }
            if (where == null || where.test(row) == Truth.TRUE) {
                kept.add(row);
            }
        }
        if (!plan.order().isEmpty()) {
            kept.sort(comparator(plan.order(), plan.view().sortKeys()));
        }
        final List<List<@Nullable Object>> out = new ArrayList<>(kept.size());
        for (final @Nullable Object[] row : kept) {
            final @Nullable Object[] cells = new Object[plan.selected().length];
            for (int i = 0; i < cells.length; i++) {
                final Object cell = row[plan.selected()[i]];
                cells[i] = cell instanceof List<?> list ? List.copyOf(list) : cell;
            }
            out.add(Collections.unmodifiableList(Arrays.asList(cells)));
        }
        return new Answer(
                plan.view().name(), plan.columns(), Collections.unmodifiableList(out), out.size());
    }

    /** Orders by the keys in turn; NULL is the largest value, so it ends an ascending order. */
    private static Comparator<@Nullable Object[]> comparator(
            final List<Plan.SortKey> keys, final Function<String, @Nullable String> sortKeys) {
        return (a, b) -> {
            for (final Plan.SortKey key : keys) {
                final Object x = a[key.index()];
                final Object y = b[key.index()];
                final int compared;
                if (x == null || y == null) {
                    compared = x == null ? (y == null ? 0 : 1) : -1;
                } else {
                    compared =
                            key.identity()
                                    ? Values.compareIds((String) x, (String) y, sortKeys)
                                    : Values.compare(x, y);
                }
                if (compared != 0) {
                    return key.descending() ? -compared : compared;
                }
            }
            return 0;
        };
    }
}
