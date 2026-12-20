package org.fuin.porelo.planner.app.porelo;

import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
        final Map<String, Object> answer = calls.call("List", Map.of(), LIMIT);
        if (!(answer.get("tasks") instanceof List<?> tasks)) {
            throw new TaskRecords.Unanswered("porelod's List names no tasks");
        }
        final Map<String, Row> byKey = new HashMap<>();
        final Set<String> names = new HashSet<>();
        for (final Object task : tasks) {
            if (!(task instanceof Map<?, ?> row) || !(row.get("name") instanceof String name)) {
                throw new TaskRecords.Unanswered("porelod's List holds a task without its name");
            }
            if (project.equals(row.get("project")) && row.get("task") instanceof String named) {
                names.add(named);
            }
            if (!project.equals(row.get("project"))
                    || !(row.get("callerKey") instanceof String key)
                    || key.isEmpty()) {
                continue;
            }
            byKey.put(key, new Row(name, Boolean.TRUE.equals(row.get("running"))));
        }
        return new ListedTasks(byKey, names);
    }

    @Nullable Row byKey(final String key) {
        return byKey.get(key);
    }
}
