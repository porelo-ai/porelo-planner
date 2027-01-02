package org.fuin.porelo.planner.analysis;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/** The port through which an analysis runs its agents' tasks, implemented outside the module. */
public interface AgentTasks {

    /**
     * Starts one agent's task in the analysis's chat.
     *
     * @param start what the task is started with
     * @return the task started
     */
    Task start(Start start);

    /**
     * What became of a start whose answer the planner never recorded.
     *
     * @param key the key it went out with
     * @param since when the analysis first started its agents
     * @return what Porelo knows of it now; throws where Porelo cannot be asked
     */
    Became became(String key, Instant since);

    /**
     * Reads a task's newest result while it runs, and after it stopped.
     *
     * @param task the task
     * @return the newest result
     */
    Newest newest(Task task);

    /**
     * Which of the tasks have ended, whoever or whatever ended them, and which rest.
     *
     * @param tasks the tasks
     * @return what is known of them; throws where Porelo cannot be asked, so nothing is concluded
     *     from silence
     */
    Doing doing(Collection<Task> tasks);

    /**
     * What is known of tasks at one read.
     *
     * @param ended those that are gone, run no more, or whose agent ended
     * @param resting those that run while their agent is known to rest at its prompt
     */
    record Doing(Set<Task> ended, Set<Task> resting) {

        /** Keeps its sets as they are. */
        public Doing {
            ended = Set.copyOf(ended);
            resting = Set.copyOf(resting);
        }
    }

    /**
     * Puts words into a running task's inbox.
     *
     * @param task the task
     * @param words the words
     */
    void tell(Task task, String words);

    /**
     * The usage of the tasks, cache reads included.
     *
     * @param tasks the tasks the analysis started
     * @param since when the analysis first started its agents, before which none of them started
     * @return their tokens together, or null where it cannot be read whole now; the third poll in a
     *     row that cannot read it stops the agents as at the usage bound
     */
    @Nullable Long usage(List<Task> tasks, Instant since);

    /**
     * Stops a task by its name.
     *
     * @param task the task
     */
    void stop(Task task);

    /**
     * What one agent's task is started with.
     *
     * @param analysis the analysis's id
     * @param stories the ids of the analysis's stories
     * @param agent the agent
     * @param chat the analysis's chat
     * @param prompt the task's first turn
     * @param given the files given to the task, by their names
     * @param result the name of the result file the agent writes
     * @param key the key the start goes out with, by which its task is found again
     */
    record Start(
            String analysis,
            List<String> stories,
            Agent agent,
            String chat,
            String prompt,
            Map<String, String> given,
            String result,
            String key) {

        /** Keeps its list and its map as they are. */
        public Start {
            stories = List.copyOf(stories);
            given = Map.copyOf(given);
        }
    }

    /** What became of a start. */
    sealed interface Became {

        /** It is still going on. */
        record UnderWay() implements Became {}

        /**
         * It made a task whose agent ran.
         *
         * @param task the task
         */
        record Ran(Task task) implements Became {}

        /** No agent of it ever ran, and none will. */
        record None() implements Became {}
    }

    /**
     * A task's newest result.
     *
     * @param content the newest result file's text, null while none was handed
     * @param takenAt when it was taken; it moves only when the file's bytes change
     * @param found why the latest take found no usable file while an earlier one is answered, or
     *     null
     */
    record Newest(@Nullable String content, @Nullable String takenAt, @Nullable String found) {}
}
