package org.fuin.porelo.planner.core.work;

/** The window's lifecycle reports. */
public enum Event {
    /** The window successfully started the offered task. */
    STARTED,
    /** Porelo supplied the agent's end record. */
    ENDED,
    /** The window stopped the bound task. */
    STOPPED,
    /** A build's work left the gate after its end, where Porelo reports it landed. */
    LANDED,
    /** Porelo refused the window's Start of the offered task, so no task was started. */
    REFUSED
}
