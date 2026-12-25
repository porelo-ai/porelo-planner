package org.fuin.porelo.planner.core.deputy;

import org.fuin.porelo.planner.core.porelo.KeyStocks;
import org.jspecify.annotations.Nullable;

/** What keeps a plan's standing task from starting beside what keeps every kind of one. */
@FunctionalInterface
interface StartGate {

    /** Keeps none. */
    StartGate OPEN = (plan, stock) -> null;

    /**
     * Asks before a Start, with a key left that fits it.
     *
     * @param plan the plan's id
     * @param stock what is left in the plan's stock
     * @return why it does not start now: words for the person, or empty for what passes by itself;
     *     null where nothing keeps it
     */
    @Nullable String keeps(String plan, KeyStocks.StockLeft.Count stock);
}
