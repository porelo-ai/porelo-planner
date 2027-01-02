package org.fuin.porelo.planner.core.plan;

/** The kinds of a plan's events. */
public enum EventKind {
    /** A plan started. */
    PLAN_STARTED,
    /** A plan ended. */
    PLAN_ENDED,
    /** A story joined or left the plan's scope. */
    SCOPE_CHANGED,
    /** A bound changed. */
    BOUND_CHANGED,
    /** An input changed. */
    INPUT_CHANGED,
    /** The person renamed the plan. */
    PLAN_RENAMED,
    /** The person switched the plan's deputy on. */
    DEPUTY_SWITCHED_ON,
    /** The person switched the plan's deputy off. */
    DEPUTY_SWITCHED_OFF,
    /** The draft changed. */
    DRAFT_CHANGED,
    /**
     * A story or an issue of no story of a released plan was ordered into the plan, or its order
     * was refused, which names it.
     */
    RUN_ORDERED,
    /** A group was placed, or its placement removed. */
    PLACED,
    /** Every issue of a story or issue of no story first stood in review or closed. */
    REVIEW_REACHED,
    /** A task started. */
    TASK_STARTED,
    /** A task ended. */
    TASK_ENDED,
    /** A task was stopped. */
    TASK_STOPPED,
    /** An issue's work waits at the gate. */
    WORK_AT_GATE,
    /** An offer's work landed. */
    WORK_LANDED,
    /** A save moved items. */
    ISSUE_MOVED,
    /** An issue was created. */
    ISSUE_CREATED,
    /** An issue asks the person. */
    ATTENTION_RAISED,
    /** The person answered an issue's question. */
    ATTENTION_ANSWERED,
    /** An issue no longer asks, without the person's answer. */
    ATTENTION_LEFT,
    /** The plan was held. */
    PLAN_HELD,
    /** The plan was resumed. */
    PLAN_RESUMED,
    /** A usage bound of the plan was reached, which holds the plan as {@link #PLAN_HELD} does. */
    USAGE_REACHED,
    /** The planner was away. */
    PLANNER_AWAY
}
