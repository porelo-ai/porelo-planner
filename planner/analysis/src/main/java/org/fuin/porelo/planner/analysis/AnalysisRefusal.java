package org.fuin.porelo.planner.analysis;

import java.util.List;

/** Why an analysis refused a call; nothing was changed. */
public final class AnalysisRefusal extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** What was refused. */
    public enum Code {
        /** No analysis has this id. */
        UNKNOWN_ANALYSIS,
        /** A story is not on the board. */
        UNKNOWN_STORY,
        /** A story or issue changed since the person saw it. */
        CHANGED,
        /** The analysis has no point or question of this key. */
        UNKNOWN_POINT,
        /** The point or question was answered already. */
        ANSWERED,
        /** A choice the question does not offer. */
        UNKNOWN_CHOICE,
        /** The agents were started already. */
        STARTED,
        /** The agents were not started yet. */
        NOT_STARTED,
        /** A bound stopped the analysis's agents, which nothing reaches until it is extended. */
        STOPPED,
        /** Extend is for an analysis a bound stopped. */
        NOT_STOPPED,
        /** Hours outside 1 to 168 or tokens per issue not above 0. */
        BOUNDS,
        /** The choices do not name each agent the analysis has exactly once. */
        AGENTS,
        /** An agent program the work rules do not offer that agent. */
        NOT_OFFERED,
        /** The analysis cannot be accepted yet; the reasons say why. */
        NOT_ACCEPTABLE,
        /** The analysis was accepted and takes no more answers. */
        ACCEPTED,
        /** The analysis was ended and takes no more answers. */
        ENDED,
        /** The person cannot end the analysis by itself, or not now. */
        NOT_ENDABLE
    }

    private final Code code;
    private final List<String> reasons;

    /**
     * A refusal with its reasons.
     *
     * @param code what was refused
     * @param message the refusal in words
     * @param reasons the reasons, each in words; empty where the message says all
     */
    public AnalysisRefusal(final Code code, final String message, final List<String> reasons) {
        super(message);
        this.code = code;
        this.reasons = List.copyOf(reasons);
    }

    /**
     * A refusal whose message says all.
     *
     * @param code what was refused
     * @param message the refusal in words
     */
    public AnalysisRefusal(final Code code, final String message) {
        this(code, message, List.of());
    }

    /**
     * What was refused.
     *
     * @return the code
     */
    public Code code() {
        return code;
    }

    /**
     * Why, one reason each.
     *
     * @return the reasons
     */
    public List<String> reasons() {
        return reasons;
    }
}
