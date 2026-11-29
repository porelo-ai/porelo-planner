package org.fuin.porelo.planner.core.views;

import org.fuin.porelo.planner.core.WorkRun;

/** Says which person owns a run. */
@FunctionalInterface
public interface Owners {

    /**
     * Answers the person who owns the run.
     *
     * @param run the run
     * @return the person
     */
    String of(WorkRun.Run run);
}
