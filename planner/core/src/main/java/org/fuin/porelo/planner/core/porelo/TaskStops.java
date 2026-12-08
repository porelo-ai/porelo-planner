package org.fuin.porelo.planner.core.porelo;

/** Porelo's Stop of one task by its container. */
public interface TaskStops {

    /**
     * Stops a task.
     *
     * @param project the project's name
     * @param container the task's container
     * @return what became of it
     */
    Outcome stop(String project, String container);

    /** What became of a stop. */
    sealed interface Outcome {
        /** The task stopped. */
        record Stopped() implements Outcome {}

        /**
         * The task holds work Porelo will not drop by a stop.
         *
         * @param detail Porelo's words
         */
        record HoldsWork(String detail) implements Outcome {}

        /** The container is no task. */
        record NotATask() implements Outcome {}

        /** The task is not running. */
        record NothingToStop() implements Outcome {}

        /** Porelo did not answer: whether it stopped is unknown. */
        record NoAnswer() implements Outcome {}
    }
}
