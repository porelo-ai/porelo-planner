package org.fuin.porelo.planner.core.query;

import java.util.regex.Pattern;

/**
 * A column of a view.
 *
 * @param name the name, a letter and up to 63 letters or digits
 * @param type the type of its cells
 * @param nullable whether a cell may be null
 * @param description what the column holds, in words
 * @param reference whether its texts are ids, which sort by the keys the view knows for them
 */
public record Column(
        String name, Type type, boolean nullable, String description, boolean reference) {

    /** Keeps column names usable as unquoted query names. */
    private static final Pattern NAME = Pattern.compile("[A-Za-z][A-Za-z0-9]{0,63}");

    /**
     * A column that holds no ids.
     *
     * @param name the name, a letter and up to 63 letters or digits
     * @param type the type of its cells
     * @param nullable whether a cell may be null
     * @param description what the column holds, in words
     */
    public Column(
            final String name, final Type type, final boolean nullable, final String description) {
        this(name, type, nullable, description, false);
    }

    /** Checks the name. */
    public Column {
        if (!NAME.matcher(name).matches()) {
            throw new IllegalArgumentException(
                    "A column name is a letter and up to 63 letters or digits.");
        }
    }
}
