package org.fuin.porelo.planner.core.query;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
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
 * @param sortKeys answers the text an id of a {@link Column#reference()} column sorts by, or null
 *     for an id that has none, which then stands after the others in the order of its text
 */
public record View(
        String name,
        String description,
        List<Column> columns,
        Supplier<List<@Nullable Object[]>> rows,
        Function<String, @Nullable String> sortKeys) {

    private static final Pattern NAME = Pattern.compile("[A-Za-z][A-Za-z0-9]{0,63}");

    /**
     * A view whose ids have no sort keys.
     *
     * @param name the name
     * @param description what the view holds, in words
     * @param columns its columns, each name once
     * @param rows builds the rows
     */
    public View(
            final String name,
            final String description,
            final List<Column> columns,
            final Supplier<List<@Nullable Object[]>> rows) {
        this(name, description, columns, rows, id -> null);
    }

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
