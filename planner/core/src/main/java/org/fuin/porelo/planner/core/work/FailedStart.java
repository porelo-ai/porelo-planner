package org.fuin.porelo.planner.core.work;

import org.jspecify.annotations.Nullable;

/**
 * That a run's Start failed while what it moved is not all back yet: the run stays only until then
 * and gives its place back to the run it replaced.
 *
 * @param replaced the run the Start replaced, or null for none
 */
public record FailedStart(@Nullable Run replaced) {}
