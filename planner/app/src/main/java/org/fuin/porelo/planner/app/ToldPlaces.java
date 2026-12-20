package org.fuin.porelo.planner.app;

import java.util.function.LongSupplier;
import org.fuin.porelo.planner.core.porelo.OfferStarts;
import org.fuin.porelo.planner.core.porelo.StartPlaces;
import org.jspecify.annotations.Nullable;

/**
 * Tells the windows what a decision where an offer starts wrote into the work record: that it waits
 * or is refused, and that such a wait ended. Nothing else is saved then, so no save tells them.
 *
 * @param places decides where an offer starts
 * @param generation the generation the work record stands at
 * @param told tells the project's windows of a change
 */
record ToldPlaces(StartPlaces places, LongSupplier generation, Runnable told)
        implements StartPlaces {

    @Override
    public At at(final OfferStarts.Candidate candidate) {
        final long before = generation.getAsLong();
        final At at = places.at(candidate);
        tell(before);
        return at;
    }

    @Override
    public void gone(final String offer) {
        places.gone(offer);
    }

    @Override
    public void anothers(final String offer) {
        final long before = generation.getAsLong();
        places.anothers(offer);
        tell(before);
    }

    @Override
    public void notStarted(final String offer) {
        places.notStarted(offer);
    }

    @Override
    public Again refused(
            final String offer,
            final String name,
            final @Nullable String reason,
            final String words) {
        final long before = generation.getAsLong();
        final Again again = places.refused(offer, name, reason, words);
        tell(before);
        return again;
    }

    private void tell(final long before) {
        if (generation.getAsLong() != before) {
            told.run();
        }
    }
}
