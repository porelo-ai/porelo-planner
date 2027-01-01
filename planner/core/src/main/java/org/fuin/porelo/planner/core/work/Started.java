package org.fuin.porelo.planner.core.work;

import org.jspecify.annotations.Nullable;

/**
 * A task Porelo started for an offer of a run.
 *
 * @param task Porelo's name of the task
 * @param since when it started, or its run's start where the task's is not known; null where
 *     neither is known
 * @param atWork whether it is still at work
 * @param container the task's container as the window reported it, which Porelo's records name the
 *     task by; null where none was reported
 * @param offer the offer it was started for, whose id is the key of its start; null where that is
 *     not known
 */
public record Started(
        String task,
        @Nullable String since,
        boolean atWork,
        @Nullable String container,
        @Nullable String offer) {

    /**
     * A task whose offer is not known.
     *
     * @param task Porelo's name of the task
     * @param since when it started, or its run's start; null where neither is known
     * @param atWork whether it is still at work
     * @param container the task's container; null where none was reported
     */
    public Started(
            final String task,
            final @Nullable String since,
            final boolean atWork,
            final @Nullable String container) {
        this(task, since, atWork, container, null);
    }

    /**
     * A task whose container is not known.
     *
     * @param task Porelo's name of the task
     * @param since when it started, or its run's start; null where neither is known
     * @param atWork whether it is still at work
     */
    public Started(final String task, final @Nullable String since, final boolean atWork) {
        this(task, since, atWork, null);
    }
}
