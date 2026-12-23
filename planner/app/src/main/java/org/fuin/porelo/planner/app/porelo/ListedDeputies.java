package org.fuin.porelo.planner.app.porelo;

import java.time.DateTimeException;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.fuin.porelo.contracts.daemon.taskcontrol.Task;
import org.fuin.porelo.contracts.daemon.taskcontrol.WatchAnswer;
import org.fuin.porelo.planner.core.deputy.DeputyTasks;
import org.jspecify.annotations.Nullable;

/** What porelod's list last said of the tasks, for the plans' deputies, each by its key. */
public final class ListedDeputies implements DeputyTasks {

    private record Named(String project, String key) {}

    private volatile Map<Named, Listed> last = Map.of();

    /**
     * Takes a list.
     *
     * @param answer the list
     */
    public void listed(final WatchAnswer answer) {
        final Map<Named, Listed> now = new HashMap<>();
        for (final Task task : answer.tasks()) {
            if (!task.callerKey().isEmpty()) {
                now.put(
                        new Named(task.project(), task.callerKey()),
                        new Listed(
                                instant(task.certifiedUntil()),
                                afterRestart(task.afterRestart()),
                                task.agent()));
            }
        }
        last = Map.copyOf(now);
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
