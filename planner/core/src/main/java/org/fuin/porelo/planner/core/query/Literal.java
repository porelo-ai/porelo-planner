package org.fuin.porelo.planner.core.query;

/**
 * A value written in the text.
 *
 * @param kind its kind
 * @param value a {@code String}, {@code Long}, {@code Double} or {@code Boolean}
 * @param text as written
 * @param position where it starts
 */
record Literal(Kind kind, Object value, String text, int position) implements Operand {

    enum Kind {
        STRING,
        INTEGER,
        DECIMAL,
        BOOLEAN
    }
}
