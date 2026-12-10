package org.fuin.porelo.planner.core.plan;

/**
 * The plan's file: the plan and the revisions it took from its log.
 *
 * @param taken the last revision applied
 * @param oldest the oldest revision the log keeps
 * @param plan the plan
 */
public record PlanFile(long taken, long oldest, Plan plan) {

    /** The file's version. */
    public static final int VERSION = 1;
}
