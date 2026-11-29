package org.fuin.porelo.planner.core.query;

/**
 * The type of a column; a cell of it is a {@code String}, {@code Long}, {@code Double}, {@code
 * Boolean}, {@code Instant} or {@code List<String>}.
 */
public enum Type {
    /** A text; the cell is a {@code String}. */
    STRING,
    /** A whole number; the cell is a {@code Long}. */
    INTEGER,
    /** A decimal number; the cell is a {@code Double}. */
    DECIMAL,
    /** A truth value; the cell is a {@code Boolean}. */
    BOOLEAN,
    /** A point in time; the cell is a {@code java.time.Instant}. */
    TIME,
    /** A list of texts; the cell is a {@code List<String>}. */
    LIST
}
