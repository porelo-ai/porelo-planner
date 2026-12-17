package org.fuin.porelo.planner.core.work;

import org.jspecify.annotations.Nullable;

/**
 * What a Start names of the run standing: the run whose unstarted offers it replaces, the reason of
 * one issue it answers with a new run, and the plan its run belongs to. A Start on a story names no
 * plan, so its run enters none; only the release of a plan's draft names its plan.
 *
 * @param replaces the run whose offers the Start replaces, or null for none
 * @param passOver the reason passed over, or null for none
 * @param into the plan the run belongs to, or null for none
 */
public record Start(@Nullable String replaces, @Nullable PassOver passOver, @Nullable String into) {
    /** A Start naming no run and no plan. */
    public static final Start NONE = new Start(null, null, null);

    /**
     * A Start naming no plan.
     *
     * @param replaces the run whose offers the Start replaces, or null for none
     * @param passOver the reason passed over, or null for none
     */
    public Start(final @Nullable String replaces, final @Nullable PassOver passOver) {
        this(replaces, passOver, null);
    }

    /**
     * A Start of a run that belongs to a plan, as a draft's release starts it.
     *
     * @param plan the plan's id
     * @return the Start
     */
    public static Start into(final String plan) {
        return new Start(null, null, plan);
    }
}
