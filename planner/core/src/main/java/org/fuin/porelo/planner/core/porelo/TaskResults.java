package org.fuin.porelo.planner.core.porelo;

/** The result a stage's task handed back, as Porelo keeps it. */
public interface TaskResults {

    /**
     * Reads a task's result.
     *
     * @param project the project's name
     * @param container the task's container
     * @return what Porelo answered
     */
    Result of(String project, String container);

    /** What Porelo answered. */
    sealed interface Result {
        /**
         * The result's bytes.
         *
         * @param bytes the content; copied on the way in and out
         */
        record Handed(byte[] bytes) implements Result {
            /** Copies the bytes. */
            public Handed {
                bytes = bytes.clone();
            }

            @Override
            public byte[] bytes() {
                return bytes.clone();
            }
        }

        /** The task handed none. */
        record Missing() implements Result {}

        /** The result is larger than Porelo hands. */
        record TooLarge() implements Result {}

        /** The result cannot be read. */
        record Unreadable() implements Result {}

        /** The task was started with no result named. */
        record NoResultNamed() implements Result {}

        /** Porelo did not answer; asked again, never a missing result. */
        record NoAnswer() implements Result {}
    }
}
