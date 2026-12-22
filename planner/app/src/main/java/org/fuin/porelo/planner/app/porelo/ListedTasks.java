package org.fuin.porelo.planner.app.porelo;

import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.contracts.daemon.taskcontrol.ListAnswer;
import org.fuin.porelo.contracts.daemon.taskcontrol.ListRequest;
import org.fuin.porelo.contracts.daemon.taskcontrol.Operation;
import org.fuin.porelo.contracts.daemon.taskcontrol.Task;
import org.fuin.porelo.contracts.daemon.taskcontrol.TaskControlClient;
import org.fuin.porelo.planner.app.PoreloCalls;
import org.fuin.porelo.planner.core.TaskRecords;
import org.jspecify.annotations.Nullable;

/**
 * Porelo's list of tasks as far as the planner finds a task by its key in it: its container and
 * whether the runtime says it is up. Whatever is not in the form Porelo's contract gives is no
 * answer, never a task that is not there.
 */
final class ListedTasks {

    /** How long the list may take, before the factor {@code services}. */
    private static final Duration LIMIT = Duration.ofSeconds(30);

    /**
     * One listed task.
     *
     * @param name its container
     * @param running whether the runtime says it is up
     */
    record Row(String name, boolean running) {}

    private final Map<String, Row> byKey;

    private final Set<String> names;

    private ListedTasks(final Map<String, Row> byKey, final Set<String> names) {
        this.byKey = byKey;
        this.names = names;
    }

    /** The names of the project's tasks, as Start takes them. */
    Set<String> names() {
        return names;
    }

    /**
     * Reads the list.
     *
     * @param calls the calls to porelod
     * @param project the project whose tasks are kept
     * @return the project's tasks that carry a key, by the key
     * @throws TaskRecords.Unanswered when the list cannot be read
     */
    static ListedTasks read(final PoreloCalls calls, final String project) {
        final Map<String, Row> byKey = new HashMap<>();
        final Set<String> names = new HashSet<>();
        for (final Task task : list(calls, LIMIT).tasks()) {
            if (!project.equals(task.project())) {
                continue;
            }
            if (task.task() != null) {
                names.add(task.task());
            }
            if (!task.callerKey().isEmpty()) {
                byKey.put(task.callerKey(), new Row(task.name(), task.running()));
            }
        }
        return new ListedTasks(byKey, names);
    }

    @Nullable Row byKey(final String key) {
        return byKey.get(key);
    }

    /**
     * Asks porelod for every task that stands and for the holds on starts.
     *
     * @param calls the calls to porelod
     * @param limit how long the answer may take
     * @return the answer
     */
    static ListAnswer list(final PoreloCalls calls, final Duration limit) {
        return calls.call(
                Operation.LIST,
                limit,
                (porelod, limits) ->
                        new TaskControlClient(porelod).list(new ListRequest(), limits));
    }
}
