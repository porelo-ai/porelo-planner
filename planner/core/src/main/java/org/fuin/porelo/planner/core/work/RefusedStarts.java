package org.fuin.porelo.planner.core.work;

/**
 * How often the starts of an issue were refused in one plan since one of them succeeded.
 *
 * @param plan the plan's id
 * @param count the refused starts, 1 or more, each try counted once
 */
public record RefusedStarts(String plan, int count) {

    /** Refuses a count below 1. */
    public RefusedStarts {
        if (count < 1) {
            throw new IllegalArgumentException("refused starts are counted from one");
        }
    }
}
