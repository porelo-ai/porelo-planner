package org.fuin.porelo.planner.app.sidesplant;

import org.fuin.porelo.planner.core.work.Run;

/** Stands on no side: no line of the assignment names it. */
public final class PlantedUnassigned {

    private PlantedUnassigned() {}

    /** Uses a judged class, so the rule of the uses meets a class without a line. */
    public static String reach() {
        return Run.class.getName();
    }
}
