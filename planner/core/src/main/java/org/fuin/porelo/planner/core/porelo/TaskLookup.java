package org.fuin.porelo.planner.core.porelo;

import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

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

    /**
     * Looks several keys up at once. A lookup that can read Porelo's list and records once for all
     * of them overrides this; the default asks each key alone.
     *
     * @param project the project's name
     * @param callerKeys the offers' keys
     * @param since how far back the records are read, the earliest start of any key's task
     * @return what is found, for each key given
     */
    default Map<String, Found> byCallerKeys(
            final String project, final Collection<String> callerKeys, final Instant since) {
        final Map<String, Found> answer = new LinkedHashMap<>();
        callerKeys.forEach(key -> answer.put(key, byCallerKey(project, key)));
        return answer;
    }

    /** The state of a task found. */
    enum State {
        /** It runs. */
        RUNNING,
        /** Porelo is still making it; only the lookup of talks tells this apart. */
        STARTING,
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
