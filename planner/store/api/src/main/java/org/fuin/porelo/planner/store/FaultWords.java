package org.fuin.porelo.planner.store;

/** What a caller is told of a fault of the planner's own. */
public final class FaultWords {

    /** The words told for every fault, which name nothing of it. */
    public static final String TEXT = "The planner failed on this call; its log names the cause.";

    private FaultWords() {}
}
