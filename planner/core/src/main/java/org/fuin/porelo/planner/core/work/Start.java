package org.fuin.porelo.planner.core.work;

import org.jspecify.annotations.Nullable;

/**
 * What a Start names of the run standing: the run whose unstarted offers it replaces, and the
 * reason of one issue it answers with a new run.
 *
 * @param replaces the run whose offers the Start replaces, or null for none
 * @param passOver the reason passed over, or null for none
 */
public record Start(@Nullable String replaces, @Nullable PassOver passOver) {
    /** A Start naming no run. */
    public static final Start NONE = new Start(null, null);
}
