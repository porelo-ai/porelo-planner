package org.fuin.porelo.planner.core.work;

import java.util.List;

/**
 * A run a confirmed save of moves stopped.
 *
 * @param story the run's story
 * @param run the run's id
 * @param tasks each task at work the window must end
 */
public record StoppedRun(String story, String run, List<StoppedTask> tasks) {

    /** Copies the list. */
    public StoppedRun {
        tasks = List.copyOf(tasks);
    }
}
