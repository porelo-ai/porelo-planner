package org.fuin.porelo.planner.app.relationsplant;

import org.fuin.porelo.wire.AdapterWords;
import org.fuin.porelo.wire.LimitFactors;
import org.fuin.porelo.wire.varlink.TasksContract;
import org.fuin.porelo.wire.varlink.VarlinkClient;

/**
 * Breaks the app's package rule on purpose where porelo-wire's packages are split: it uses the
 * daemon's contract, which shares its package with the varlink transport, and an adapter word,
 * which shares its package with porelo-wire's own records.
 */
public final class PlantedWireUse {

    private PlantedWireUse() {}

    /** Names all four classes, so the bytecode depends on them. */
    public static String reach() {
        return TasksContract.class.getName()
                + VarlinkClient.class.getName()
                + AdapterWords.class.getName()
                + LimitFactors.class.getName();
    }
}
