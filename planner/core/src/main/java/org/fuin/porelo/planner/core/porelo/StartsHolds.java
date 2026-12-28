package org.fuin.porelo.planner.core.porelo;

import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** What Porelo says keeps the account's unattended starts back. */
public interface StartsHolds {

    /**
     * Reads the holds.
     *
     * @return none, those standing, or not readable
     */
    Held read();

    /**
     * The agents' usage limits Porelo's answer to the last {@link #read()} named, so one pass reads
     * them from the same moment as the holds.
     *
     * @return the limits; none for a reader that reads none
     */
    default PlanHolds.Usage usage() {
        return PlanHolds.Usage.NONE;
    }

    /** The kind of the hold Porelo sets for its own restart, which the person lifts. */
    String RESTART = "restart";

    /** The kind of the hold the person's emergency stop sets. */
    String EMERGENCY = "emergency";

    /** The kind the planner names a hold by that Porelo gave in a form it cannot read. */
    String UNREADABLE = "unreadable";

    /** The kind of the hold the host sets, which the person cannot lift. */
    String HOST = "host";

    /**
     * One hold. A kind the planner does not know is kept by its word and still holds.
     *
     * @param kind its kind: restart, emergency, host, or one not known yet
     * @param id names this hold
     * @param since when it began, or null when Porelo gave no readable time
     * @param by who set it as {@code <kind>:<id>}, or null for a restart
     * @param reasons why the host holds, lock and down, for kind host; empty for the others
     */
    record Hold(
            String kind,
            String id,
            @Nullable Instant since,
            @Nullable String by,
            List<String> reasons) {
        /** Keeps the reasons. */
        public Hold {
            reasons = List.copyOf(reasons);
        }

        /** A hold that names no reasons. */
        public Hold(
                final String kind,
                final String id,
                final @Nullable Instant since,
                final @Nullable String by) {
            this(kind, id, since, by, List.of());
        }

        /**
         * @return whether it is Porelo's own restart hold, under which a task made before the
         *     restart is still looked for
         */
        public boolean restart() {
            return RESTART.equals(kind);
        }

        /**
         * @return whether the person can lift it; a host's hold only the host lifts
         */
        public boolean liftable() {
            return !HOST.equals(kind);
        }
    }

    /** What Porelo said of the holds. */
    sealed interface Held {
        /**
         * @return whether the planner starts nothing: any hold stands, or the answer was not
         *     readable
         */
        boolean blocksStarts();

        /**
         * @return whether Porelo's restart hold stands and no other
         */
        default boolean restartAlone() {
            return false;
        }

        /** No hold stands. */
        record None() implements Held {
            @Override
            public boolean blocksStarts() {
                return false;
            }
        }

        /**
         * At least one hold stands.
         *
         * @param holds the holds, not empty
         */
        record Standing(List<Hold> holds) implements Held {
            /** Refuses an empty list, which is none. */
            public Standing {
                holds = List.copyOf(holds);
                if (holds.isEmpty()) {
                    throw new IllegalArgumentException("No hold is none");
                }
            }

            @Override
            public boolean blocksStarts() {
                return true;
            }

            @Override
            public boolean restartAlone() {
                return holds.stream().allMatch(Hold::restart);
            }
        }

        /** Porelo did not say, or did not say it readably; counts as held. */
        record NotReadable() implements Held {
            @Override
            public boolean blocksStarts() {
                return true;
            }
        }
    }
}
