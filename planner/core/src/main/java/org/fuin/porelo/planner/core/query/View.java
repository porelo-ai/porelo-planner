package org.fuin.porelo.planner.core.query;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * A view a query can read.
 *
 * @param name the name, a letter and up to 63 letters or digits
 * @param description what the view holds, in words
 * @param columns its columns, each name once
 * @param rows builds the rows, in the order of the columns; called at most once per query, only for
 *     the view the query reads and only after the text parsed and type-checked
 */
public record View(
        String name,
        String description,
        List<Column> columns,
        Supplier<List<@Nullable Object[]>> rows) {

    private static final Pattern NAME = Pattern.compile("[A-Za-z][A-Za-z0-9]{0,63}");

    /** Checks the names and copies the columns. */
    public View {
        if (!NAME.matcher(name).matches()) {
            throw new IllegalArgumentException(
                    "A view name is a letter and up to 63 letters or digits.");
        }
        columns = List.copyOf(columns);
        if (columns.isEmpty()) {
            throw new IllegalArgumentException("A view has at least one column.");
        }
        final Set<String> seen = new HashSet<>();
        for (final Column column : columns) {
            if (!seen.add(column.name())) {
                throw new IllegalArgumentException("A column name stands once in a view.");
            }
        }
    }
}
