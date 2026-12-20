package org.fuin.porelo.planner.core.work;

/** The lifecycle reports of a task the planner started. */
public enum Event {
    /** The planner started the offered task. */
    STARTED,
    /** Porelo supplied the agent's end record. */
    ENDED,
    /** The bound task was stopped. */
    STOPPED,
    /** A build's work left the gate after its end, where Porelo reports it landed. */
    LANDED,
    /** Porelo refused the planner's Start of the offered task, so no task was started. */
    REFUSED
}
