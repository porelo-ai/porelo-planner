package org.fuin.porelo.planner.core.features;

/**
 * The locks on this computer's features, as Porelo defines them: a feature somebody holds is not
 * taken out. Nothing here ever waits.
 */
@FunctionalInterface
public interface FeatureLocks {

    /** No feature can be held, as in the mock mode: every one counts as not installed. */
    FeatureLocks NONE = (feature, why) -> new NotInstalled();

    /**
     * Holds a feature, trying once.
     *
     * @param feature the feature
     * @param why what needs it, in counts alone, since every account of the computer reads it
     * @return the hold, or why there is none
     */
    Outcome hold(Feature feature, String why);

    /** A feature the planner's plans may need. */
    enum Feature {
        /** The Matrix homeserver. */
        MATRIX("matrix"),
        /** This computer's forge. */
        FORGE("forge");

        private final String id;

        Feature(final String id) {
            this.id = id;
        }

        /**
         * @return the feature's name in Porelo's definition
         */
        public String id() {
            return id;
        }
    }

    /** What became of one try. */
    sealed interface Outcome {}

    /**
     * The feature is held until the hold is closed.
     *
     * @param hold the hold
     */
    record Held(Hold hold) implements Outcome {}

    /** The feature has no lock file, so nothing can take it out either. */
    record NotInstalled() implements Outcome {}

    /** The feature is being taken out. */
    record BeingTakenOut() implements Outcome {}

    /**
     * It cannot be said whether the feature is there; nothing is held.
     *
     * @param reason why, for a person
     */
    record CannotCheck(String reason) implements Outcome {}

    /** A feature held. */
    interface Hold {

        /**
         * Says anew what needs the feature; the feature stays held whatever becomes of the words.
         *
         * @param why what needs it, in counts alone
         */
        void why(String why);

        /** Lets the feature go. */
        void close();
    }
}
