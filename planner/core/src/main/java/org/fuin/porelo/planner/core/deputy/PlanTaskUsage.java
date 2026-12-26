package org.fuin.porelo.planner.core.deputy;

/** Tells how the tokens a plan's tasks used stand against the plan's own bounds. */
@FunctionalInterface
public interface PlanTaskUsage {

    /** How they stand. */
    enum Standing {
        /** Under them. */
        UNDER,
        /** At one that keeps a task of the model asked for. */
        REACHED,
        /** Not measured since the planner started. */
        UNMEASURED
    }

    /**
     * How a plan's usage stands.
     *
     * @param plan the plan's id
     * @param model the model a task would start with, or empty for its agent's own
     * @return the usage
     */
    Standing usage(String plan, String model);
}
