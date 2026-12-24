package org.fuin.porelo.planner.core.porelo;

/**
 * Whether Porelo would still refuse a start because too little of the person's memory is free,
 * asked without starting anything, so a start that waits for memory takes nothing on the board.
 */
@FunctionalInterface
public interface MemoryLooks {

    /** Asks nobody, so each start that waits is tried again. */
    MemoryLooks NONE = offer -> new Look.Goes();

    /**
     * Asks for one start.
     *
     * @param offer the start as it would be sent
     * @return what Porelo says; never throws for an answer Porelo did not give
     */
    Look look(PoreloStarts.Offer offer);

    /** What Porelo says of the memory a start needs. */
    sealed interface Look {
        /**
         * Too little is free.
         *
         * @param words Porelo's words
         */
        record Short(String words) implements Look {}

        /** Porelo did not answer. */
        record Unanswered() implements Look {}

        /** The memory does not stand against the start; whether anything else does, Start says. */
        record Goes() implements Look {}
    }
}
