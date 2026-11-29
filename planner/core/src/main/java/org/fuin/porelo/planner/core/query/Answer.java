package org.fuin.porelo.planner.core.query;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * What a query answers.
 *
 * @param view the view read
 * @param columns the columns asked, in the order asked
 * @param rows the rows, each cell in the order of the columns
 * @param total the number of rows, which is the size of {@code rows}: paging is not the language's
 */
public record Answer(
        String view, List<Column> columns, List<List<@Nullable Object>> rows, int total) {}
