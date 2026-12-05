package org.fuin.porelo.planner.core;

import org.fuin.porelo.planner.store.CommandQueue;

/** Reads the queue a run writes through, which only its package sees. */
public final class WorkRunQueue {

    private WorkRunQueue() {}

    /**
     * The queue a run's commands are written through.
     *
     * @param run the run
     * @return its queue
     */
    public static CommandQueue of(final WorkRun run) {
        return run.queue();
    }
}
