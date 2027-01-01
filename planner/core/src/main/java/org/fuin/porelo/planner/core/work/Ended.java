package org.fuin.porelo.planner.core.work;

import java.util.List;
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.WorkEnds;
import org.jspecify.annotations.Nullable;

/**
 * Porelo's end record, kept unmapped at the boundary; {@code landed} is where the task's work
 * landed as Porelo reports it, empty while that work still waits at the gate, and {@code outcome}
 * the outcome the task declared, null when it declared none. {@code neverLands} says why the work
 * never will land, once the planner settled that, and is null while it still may. {@code
 * nothingPushed} says the planner found at the end that the gate knew of no push of the task, which
 * {@code unpushed} and {@code landed} alone do not tell from a push that waits.
 */
public record Ended(
        String at,
        boolean finished,
        String why,
        String answer,
        int unpushed,
        List<NextStep.Landing> landed,
        WorkEnds.@Nullable Declared outcome,
        @Nullable String neverLands,
        boolean nothingPushed) {

    /**
     * Keeps the landings as they were reported.
     *
     * @param at when the task ended
     * @param finished whether the agent's run finished
     * @param why why it ended
     * @param answer the agent's last message
     * @param unpushed how many commits it left unpushed
     * @param landed where its work landed
     * @param outcome the outcome it declared, or null for none
     * @param neverLands why its work never lands, or null while it may
     * @param nothingPushed whether the gate knew of no push of the task at its end
     */
    // Declared in full, since a compact constructor's parameters carry no nullness that the
    // app's NullAway reads from the compiled class.
    public Ended(
            final String at,
            final boolean finished,
            final String why,
            final String answer,
            final int unpushed,
            final List<NextStep.Landing> landed,
            final WorkEnds.@Nullable Declared outcome,
            final @Nullable String neverLands,
            final boolean nothingPushed) {
        this.at = at;
        this.finished = finished;
        this.why = why;
        this.answer = answer;
        this.unpushed = unpushed;
        this.landed = List.copyOf(landed);
        this.outcome = outcome;
        this.neverLands = neverLands;
        this.nothingPushed = nothingPushed;
    }

    /** An end that declared an outcome and is not settled as never landing. */
    public Ended(
            final String at,
            final boolean finished,
            final String why,
            final String answer,
            final int unpushed,
            final List<NextStep.Landing> landed,
            final WorkEnds.@Nullable Declared outcome) {
        this(at, finished, why, answer, unpushed, landed, outcome, null, false);
    }

    /**
     * This end settled as never landing.
     *
     * @param reason why, one line of at most {@value #MOST_REASON} characters
     * @return the end
     */
    public Ended neverLanding(final String reason) {
        return new Ended(
                at, finished, why, answer, unpushed, landed, outcome, reason, nothingPushed);
    }

    /**
     * This end with the planner's finding that the gate knew of no push of the task.
     *
     * @return the end
     */
    public Ended pushedNothing() {
        return new Ended(at, finished, why, answer, unpushed, landed, outcome, neverLands, true);
    }

    /** The longest reason an end settled as never landing keeps. */
    public static final int MOST_REASON = 400;

    /** An end that declared no outcome. */
    public Ended(
            final String at,
            final boolean finished,
            final String why,
            final String answer,
            final int unpushed,
            final List<NextStep.Landing> landed) {
        this(at, finished, why, answer, unpushed, landed, null);
    }

    /** An end whose work has not landed yet. */
    public Ended(
            final String at,
            final boolean finished,
            final String why,
            final String answer,
            final int unpushed) {
        this(at, finished, why, answer, unpushed, List.of());
    }
}
