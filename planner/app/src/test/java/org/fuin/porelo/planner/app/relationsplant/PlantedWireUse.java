package org.fuin.porelo.planner.app.relationsplant;

import org.fuin.porelo.wire.AdapterWords;
import org.fuin.porelo.wire.LimitFactors;

/**
 * Breaks the app's package rule on purpose where porelo-wire's packages are split: it uses an
 * adapter word, which shares its package with porelo-wire's own records.
 */
public final class PlantedWireUse {

    private PlantedWireUse() {}

    /** Names both classes, so the bytecode depends on them. */
    public static String reach() {
        return AdapterWords.class.getName() + LimitFactors.class.getName();
    }
}
