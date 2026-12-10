package org.fuin.porelo.planner.core.plan;

/** The states of a plan. */
public enum PlanState {
    /** Being prepared, not yet released. */
    DRAFT,
    /** Released: its work is permitted. */
    RUNNING,
    /** Ended by its work, its person or its end time. */
    ENDED
}
