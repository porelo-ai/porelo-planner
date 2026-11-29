package org.fuin.porelo.planner.core.views;

import org.jspecify.annotations.Nullable;

/** The held items counted for a task. */
@FunctionalInterface
public interface Held {

    /**
     * Answers the items held for a task.
     *
     * @param task the task's name
     * @return the count, or null when none is known
     */
    @Nullable Integer of(String task);
}
