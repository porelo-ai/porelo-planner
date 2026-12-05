package org.fuin.porelo.planner.core.query;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * A statement bound to a view: the cells to answer, the condition and the order.
 *
 * @param view the view read
 * @param selected the indexes of the asked columns in the view's rows
 * @param columns the asked columns
 * @param where the condition, or null for every row
 * @param order the keys, empty for the view's own order
 */
record Plan(
        View view,
        int[] selected,
        List<Column> columns,
        @Nullable RowCondition where,
        List<SortKey> order) {

    /**
     * One ORDER BY key.
     *
     * @param index the column's index in the view's rows
     * @param descending whether the key runs from the largest value
     * @param identity whether references sort by repository, number and spelling before other text
     */
    record SortKey(int index, boolean descending, boolean identity) {}
}
