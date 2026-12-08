package org.fuin.porelo.planner.core.porelo;

/** Finds the task a caller key names. */
public interface TaskLookup {

    /**
     * Looks a key up among the project's tasks and kept records.
     *
     * @param project the project's name
     * @param callerKey the offer's key
     * @return what is found
     */
    Found byCallerKey(String project, String callerKey);

    /** The state of a task found. */
    enum State {
        /** It runs. */
        RUNNING,
        /** It ended or was removed. */
        ENDED
    }

    /** What the lookup found. */
    sealed interface Found {
        /**
         * A task holds the key.
         *
         * @param container its container
         * @param state its state
         */
        record Task(String container, State state) implements Found {}

        /** No task holds the key. */
        record NotFound() implements Found {}

        /** Porelo did not answer readably; the key is neither found nor free. */
        record NotReadable() implements Found {}
    }
}
