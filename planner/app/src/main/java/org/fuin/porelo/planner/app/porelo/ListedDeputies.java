package org.fuin.porelo.planner.app.porelo;

import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.fuin.porelo.contracts.daemon.taskcontrol.Task;
import org.fuin.porelo.contracts.daemon.taskcontrol.WatchAnswer;
import org.fuin.porelo.planner.core.deputy.DeputyTasks;
import org.jspecify.annotations.Nullable;

/** What porelod's list last said of the tasks, for the plans' deputies and assistants. */
public final class ListedDeputies implements DeputyTasks {

    private record Named(String project, String name) {}

    /** The key of each task that has a name and a key, by its project and its name. */
    private volatile Map<Named, String> keys = Map.of();

    private volatile Map<Named, Listed> last = Map.of();

    private final Clock clock;

    /**
     * Empty before the first list.
     *
     * @param clock tells when a list was read
     */
    public ListedDeputies(final Clock clock) {
        this.clock = clock;
    }

    /**
     * Takes a list.
     *
     * @param answer the list
     */
    public void listed(final WatchAnswer answer) {
        final Instant read = clock.instant();
        final Map<Named, Listed> now = new HashMap<>();
        final Map<Named, String> named = new HashMap<>();
        for (final Task task : answer.tasks()) {
            if (!task.callerKey().isEmpty()) {
                now.put(
                        new Named(task.project(), task.callerKey()),
                        new Listed(
                                instant(task.certifiedUntil()),
                                afterRestart(task.afterRestart()),
                                task.agent(),
                                read));
                final @Nullable String name = task.task();
                if (name != null) {
                    named.put(new Named(task.project(), name), task.callerKey());
                }
            }
        }
        last = Map.copyOf(now);
        keys = Map.copyOf(named);
    }

    /**
     * The key of a task as the last list named it.
     *
     * @param project the project's name
     * @param task the task's name in it
     * @return the key, or null where the list named no such task or none with a key
     */
    public @Nullable String key(final String project, final String task) {
        return keys.get(new Named(project, task));
    }

    @Override
    public @Nullable Listed of(final String project, final String key) {
        return last.get(new Named(project, key));
    }

    /** What a restart of the host made of it; a word not known waits, as nothing says it runs. */
    private static AfterRestart afterRestart(final @Nullable String word) {
        if (word == null || word.equals("BACK")) {
            return AfterRestart.RUNS;
        }
        return word.equals("NOT_BACK") ? AfterRestart.NOT_BACK : AfterRestart.WAITS;
    }

    private static @Nullable Instant instant(final String at) {
        try {
            return at.isEmpty() ? null : Instant.parse(at);
        } catch (final DateTimeException unreadable) {
            return null;
        }
    }
}
