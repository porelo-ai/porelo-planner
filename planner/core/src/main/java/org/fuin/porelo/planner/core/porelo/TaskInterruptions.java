package org.fuin.porelo.planner.core.porelo;

import java.time.Instant;

/** What a restart of the host made of a task. */
public interface TaskInterruptions {

    /**
     * Reads a task's interruption.
     *
     * @param project the project's name
     * @param container the task's container
     * @return what Porelo says
     */
    Read of(String project, String container);

    /** What Porelo said. */
    sealed interface Read {
        /** No restart took the task. */
        record NotInterrupted() implements Read {}

        /**
         * A restart took it.
         *
         * @param state how it fares
         */
        record Interrupted(AfterRestart state) implements Read {}

        /** Porelo did not answer. */
        record NoAnswer() implements Read {}
    }

    /** How a task fares after a restart, by Porelo's afterRestart. */
    sealed interface AfterRestart {
        /** Interrupted, waiting for the person's Go on. */
        record Held() implements AfterRestart {}

        /**
         * Go on was given and it waits.
         *
         * @param why what it waits for, in words
         */
        record Waiting(String why) implements AfterRestart {}

        /** A task a person drove, which waits for the person to open it. */
        record Person() implements AfterRestart {}

        /**
         * Brought back, its session continued.
         *
         * @param resumedAt when it came back
         */
        record Back(Instant resumedAt) implements AfterRestart {}

        /**
         * It cannot come back by itself.
         *
         * @param reason why, in words
         */
        record NotBack(String reason) implements AfterRestart {}

        /**
         * A value this planner does not know.
         *
         * @param value what Porelo said
         */
        record NotKnown(String value) implements AfterRestart {}
    }
}
