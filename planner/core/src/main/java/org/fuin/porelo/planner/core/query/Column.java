package org.fuin.porelo.planner.core.query;

import java.util.regex.Pattern;

/**
 * A column of a view.
 *
 * @param name the name, a letter and up to 63 letters or digits
 * @param type the type of its cells
 * @param nullable whether a cell may be null
 * @param description what the column holds, in words
 */
public record Column(String name, Type type, boolean nullable, String description) {

    private static final Pattern NAME = Pattern.compile("[A-Za-z][A-Za-z0-9]{0,63}");

    /** Checks the name. */
    public Column {
        if (!NAME.matcher(name).matches()) {
            throw new IllegalArgumentException(
                    "A column name is a letter and up to 63 letters or digits.");
        }
    }
}
