package org.fuin.porelo.planner.core.deputy;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** What Porelo's list of standing tasks says of a deputy's task, by the key of its Start. */
@FunctionalInterface
public interface DeputyTasks {

    /**
     * What is listed of a task.
     *
     * @param certifiedUntil when its certificate ends, or null where that cannot be told
     * @param afterRestart how it stands after a restart of the host
     * @param agent the agent it runs, or empty where Porelo names none
     * @param read when the list was read
     */
    record Listed(
            @Nullable Instant certifiedUntil,
            AfterRestart afterRestart,
            String agent,
            Instant read) {

        /**
         * How it stands after a restart of the host, by the newer of the list and its last call.
         *
         * @param called when the task last called the planner, or null while it never did
         * @return how it stands; one that called since the list was read runs
         */
        public AfterRestart afterRestart(final @Nullable Instant called) {
            return called != null && called.isAfter(read) ? AfterRestart.RUNS : afterRestart;
        }
    }

    /** How a task stands after a restart of the host. */
    enum AfterRestart {
        /** No restart interrupted it, or it runs on. */
        RUNS,
        /** It waits: for something Porelo names, or for the person's own start. */
        WAITS,
        /** It cannot come back. */
        NOT_BACK
    }

    /**
     * Finds a task in the last list.
     *
     * @param project the project's name
     * @param key the key of its Start
     * @return what is listed, or null where the list has no such task or was not read
     */
    @Nullable Listed of(String project, String key);
}
