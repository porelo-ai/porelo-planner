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
     * One hold.
     *
     * @param kind its kind; today restart
     * @param id names this hold
     * @param since when it began, or null when Porelo gave no readable time
     * @param by who set it, or null for a restart
     */
    record Hold(String kind, String id, @Nullable Instant since, @Nullable String by) {}

    /** What Porelo said of the holds. */
    sealed interface Held {
        /**
         * @return whether the planner starts nothing: any hold stands, or the answer was not
         *     readable
         */
        boolean blocksStarts();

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
