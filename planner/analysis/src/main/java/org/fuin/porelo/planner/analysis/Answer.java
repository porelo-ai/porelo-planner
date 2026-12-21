package org.fuin.porelo.planner.analysis;

/** The person's answer to one point. */
public sealed interface Answer permits Answer.Accept, Answer.Reject, Answer.Discuss {

    /** Accepts the point: a proposal is applied and forms a new revision. */
    record Accept() implements Answer {}

    /**
     * Rejects the point; a blocking finding then no longer holds the acceptance.
     *
     * @param reason why, in the person's words
     */
    record Reject(String reason) implements Answer {}

    /** Puts the point into its agent's inbox; Accept and Reject stay open. */
    record Discuss() implements Answer {}
}
