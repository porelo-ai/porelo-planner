package org.fuin.porelo.planner.app.porelo;

import java.util.Optional;
import org.fuin.porelo.contracts.daemon.taskcontrol.Task;
import org.fuin.porelo.planner.app.PoreloCalls;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.TaskRole;
import org.jspecify.annotations.Nullable;

/** The key of a standing task, read from porelod's list at each call. */
public final class ListedKeys implements TaskRole.Keys {

    private final PoreloCalls calls;

    /**
     * Asks over porelod's socket.
     *
     * @param calls the calls to porelod
     */
    public ListedKeys(final PoreloCalls calls) {
        this.calls = calls;
    }

    @Override
    public @Nullable String of(final String project, final String task) {
        return key(project, task).filter(key -> !key.isEmpty()).orElse(null);
    }

    /**
     * Reads the key a standing task was started under, a task without one told from no task.
     *
     * @param project the project's name
     * @param task the task's name in it
     * @return the key, blank for a task started without one; empty where the list names no such
     *     task
     * @throws TaskRecords.Unanswered when the list cannot be read
     */
    public Optional<String> key(final String project, final String task) {
        @Nullable Task found = null;
        for (final Task listed : ListedTasks.list(calls, ListedTasks.LIMIT).tasks()) {
            if (project.equals(listed.project()) && task.equals(listed.task())) {
                if (found != null) {
                    throw new TaskRecords.Unanswered("porelod lists two tasks of one name");
                }
                found = listed;
            }
        }
        return Optional.ofNullable(found).map(Task::callerKey);
    }
}
