package org.fuin.porelo.planner.core.work;

import org.jspecify.annotations.Nullable;

/**
 * A task Porelo started for an offer of a run.
 *
 * @param task Porelo's name of the task
 * @param since when it started, or its run's start where the task's is not known; null where
 *     neither is known
 * @param atWork whether it is still at work
 */
public record Started(String task, @Nullable String since, boolean atWork) {}
