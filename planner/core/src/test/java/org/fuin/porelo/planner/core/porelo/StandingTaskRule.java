package org.fuin.porelo.planner.core.porelo;

import java.util.List;

/**
 * What Porelo refuses of every start that names a task, whatever that task is, so a fake of {@link
 * PoreloStarts} that keeps no tasks answers such a start as Porelo does.
 */
public final class StandingTaskRule {

    private StandingTaskRule() {}

    /**
     * Answers a start: Porelo's refusal where it names both a task and a certified key, which names
     * a new one, else the answer given.
     *
     * @param offer the start's arguments
     * @param answer the answer to a start Porelo takes
     * @return the refusal or the answer
     */
    public static PoreloStarts.Outcome answer(
            final PoreloStarts.Offer offer, final PoreloStarts.Outcome answer) {
        if (offer.rerun() == null || offer.certifiedAhead() == null) {
            return answer;
        }
        return new PoreloStarts.Outcome.Refused(
                new PoreloStarts.Refusal.Other(
                        "StartFailed",
                        List.of(
                                new PoreloStarts.Parameter("exitCode", "64"),
                                new PoreloStarts.Parameter("reason", "wrong_use")),
                        "a key certified ahead takes no task name"));
    }
}
