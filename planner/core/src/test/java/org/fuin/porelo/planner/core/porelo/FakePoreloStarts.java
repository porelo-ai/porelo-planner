package org.fuin.porelo.planner.core.porelo;

/**
 * An in-memory {@link PoreloStarts}: records each call, answers as scripted, else no answer; a
 * start Porelo refuses for every task that stands is refused whatever is scripted.
 */
public final class FakePoreloStarts implements PoreloStarts {

    private final Script<PoreloStarts.Offer, PoreloStarts.Outcome> script =
            new Script<>(new PoreloStarts.Outcome.NoAnswer());

    /**
     * @return the calls taken and the answers to script
     */
    public Script<PoreloStarts.Offer, PoreloStarts.Outcome> script() {
        return script;
    }

    @Override
    public PoreloStarts.Outcome start(final Offer offer) {
        return StandingTaskRule.answer(offer, script.answer(offer));
    }
}
