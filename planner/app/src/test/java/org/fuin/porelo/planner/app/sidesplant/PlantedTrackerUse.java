package org.fuin.porelo.planner.app.sidesplant;

import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Run;

/** Uses a run's type; its test calls it a tracker class, which may not. */
public final class PlantedTrackerUse {

    private PlantedTrackerUse() {}

    /** Names the run, so the bytecode depends on it. */
    public static String reach() {
        return Run.class.getName() + Nested.reach();
    }

    /** A nested class goes with its outer class and needs no line of its own. */
    static final class Nested {

        private Nested() {}

        static String reach() {
            return Offer.class.getName();
        }
    }
}
