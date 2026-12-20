package org.fuin.porelo.planner.core.porelo;

import org.jspecify.annotations.Nullable;

/**
 * Decides right before an offer's Start whether its issue's work goes on in the task that built it
 * last or starts from main. It is asked anew at each try, since the pull request holding that work
 * may be merged at any time.
 */
public interface StartPlaces {

    /** Decides nothing: every offer starts as it stands. */
    StartPlaces NONE =
            new StartPlaces() {
                @Override
                public At at(final OfferStarts.Candidate candidate) {
                    return new At.Here(candidate);
                }

                @Override
                public void notStarted(final String offer) {
                    // Nothing is kept of where an offer was let go.
                }

                @Override
                public void gone(final String offer) {
                    // No offer goes on at a pull request, so none of it ends under a Start.
                }

                @Override
                public void anothers(final String offer) {
                    // No offer goes on in an earlier task, so none meets another's commit there.
                }

                @Override
                public Again refused(
                        final String offer,
                        final String name,
                        final @Nullable String reason,
                        final String words) {
                    return Again.NEVER;
                }
            };

    /**
     * Decides where an offer starts and keeps the decision on it, so the started task binds to it.
     *
     * @param candidate the offer about to start
     * @return where it starts, or why it does not now
     */
    At at(OfferStarts.Candidate candidate);

    /**
     * Keeps that Porelo refused to start an offer again at its task's own pull request, since none
     * is open any more: the offer is decided anew.
     *
     * @param offer the offer's id
     */
    void gone(String offer);

    /**
     * Keeps that Porelo refused to start an offer again in its issue's task, since the commit at
     * its pull request is not that task's: the offer waits and is decided anew.
     *
     * @param offer the offer's id
     */
    void anothers(String offer);

    /**
     * Forgets that an offer was let go to its Start, as that Start made no task, so it holds no
     * other offer of the same task back.
     *
     * @param offer the offer's id
     */
    void notStarted(String offer);

    /**
     * Judges Porelo's refusal to start an offer as a new task in its issue's open pull request, and
     * keeps why the offer waits where it does.
     *
     * @param offer the offer's id
     * @param name the refusal's name
     * @param reason the reason it names, or null for none
     * @param words Porelo's words
     * @return whether and when the offer is decided again
     */
    Again refused(String offer, String name, @Nullable String reason, String words);

    /** When an offer is decided again after a refused start. */
    enum Again {
        /** At once, in the same pass. */
        NOW,
        /** At a later pass. */
        LATER,
        /** Never: the refusal stands and the person is asked. */
        NEVER
    }

    /** Where an offer starts. */
    sealed interface At {

        /**
         * It starts now.
         *
         * @param candidate the offer as decided
         */
        record Here(OfferStarts.Candidate candidate) implements At {}

        /** Nothing starts now; the offer waits and is decided again at a later pass. */
        record Later() implements At {}

        /**
         * Nothing is decided until the offer's take is given back, so what its last Start answered
         * stands.
         */
        record Owed() implements At {}

        /**
         * The offer is never started; the person is asked.
         *
         * @param why one line why
         */
        record Never(String why) implements At {}
    }
}
