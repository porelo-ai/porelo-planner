package org.fuin.porelo.planner.app.porelo;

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
        @Nullable Task found = null;
        for (final Task listed : ListedTasks.list(calls, ListedTasks.LIMIT).tasks()) {
            if (project.equals(listed.project()) && task.equals(listed.task())) {
                if (found != null) {
                    throw new TaskRecords.Unanswered("porelod lists two tasks of one name");
                }
                found = listed;
            }
        }
        return found == null || found.callerKey().isEmpty() ? null : found.callerKey();
    }
}
