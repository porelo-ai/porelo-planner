package org.fuin.porelo.planner.analysis;

/**
 * How an analysis neither accepted nor ended stands for the person, worked out by {@link Analyses}
 * alone, so every page says the same.
 */
public enum AnalysisStanding {
    /** Its agents are being started or work, or it is being accepted; it asks nobody. */
    RUNNING,
    /** It is made and no start of its agents is under way. */
    NOT_STARTED,
    /** Nothing holds its acceptance, also after a bound stopped it. */
    READY,
    /** A bound stopped its agents. */
    STOPPED,
    /**
     * A question to the person is open, or no agent works any more and a blocking finding waits for
     * the person.
     */
    QUESTION
}
