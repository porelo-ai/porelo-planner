package org.fuin.porelo.planner.core.query;

/** The three truth values of a condition over a row that may hold a missing value. */
enum Truth {
    TRUE,
    FALSE,
    UNKNOWN;

    static Truth of(final boolean value) {
        return value ? TRUE : FALSE;
    }

    Truth and(final Truth other) {
        if (this == FALSE || other == FALSE) {
            return FALSE;
        }
        return this == TRUE && other == TRUE ? TRUE : UNKNOWN;
    }

    Truth or(final Truth other) {
        if (this == TRUE || other == TRUE) {
            return TRUE;
        }
        return this == FALSE && other == FALSE ? FALSE : UNKNOWN;
    }

    Truth not() {
        return switch (this) {
            case TRUE -> FALSE;
            case FALSE -> TRUE;
            case UNKNOWN -> UNKNOWN;
        };
    }
}
