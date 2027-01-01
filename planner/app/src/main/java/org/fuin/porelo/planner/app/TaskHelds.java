package org.fuin.porelo.planner.app;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.fuin.porelo.planner.core.TaskProtection;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.work.Started;
import org.jspecify.annotations.Nullable;

/**
 * The count of held items Porelo's newest record of each task gave and what it says of each start's
 * protection, as far as the planner has read one since it started: what an answer shows beside a
 * task, never waited for and never judged. A task is named by its project and its name, since
 * Porelo's names are unique only within a project. The application holds one, which the place watch
 * fills and the answers read.
 */
final class TaskHelds {

    /** The most tasks kept of one project; the oldest read is forgotten first. */
    static final int MOST = 1000;

    /** What was read of one project's tasks, as an answer reads it. */
    @FunctionalInterface
    interface Counts {

        /** Counts that know no task, for an answer that names no project. */
        Counts NONE = task -> null;

        /**
         * The held items of a task's newest record read.
         *
         * @param task the task's name
         * @return the count, or null when none was read
         */
        @Nullable Integer of(String task);

        /**
         * What Porelo's record says of the protection of one start of a task.
         *
         * @param offer the offer the task was started for
         * @return Porelo's words, unknown when no record of that start was read
         */
        default TaskProtection protection(final String offer) {
            return TaskProtection.UNKNOWN;
        }
    }

    /**
     * What was read of a task: the count its newest record gave, null where it gave none, and
     * whether the task was still at work when it was read.
     */
    private record Read(@Nullable Integer held, boolean atWork) {}

    /** Each project's tasks read, the oldest read first. */
    private final Map<String, LinkedHashMap<String, Read>> projects = new HashMap<>();

    /** The protection of each project's starts by their offer, the oldest read first. */
    private final Map<String, LinkedHashMap<String, TaskProtection>> protections = new HashMap<>();

    /**
     * Keeps what a project's records say of the tasks asked for, the last record of a task
     * standing, found by the task's container, which Porelo's records name, or by its name where no
     * container is known; a record of a task not asked for is left. A record without a count, whose
     * hold journal Porelo could not read or that predates the count, stands as unknown, never as
     * none. A task asked for that no record names is kept as read without a count, so it is not
     * asked for again while it stands. Each project keeps its own most tasks, the oldest read
     * forgotten first. A start's protection is the one of the record that names its offer: a task
     * that runs again has one record, which speaks of its last start alone, so what was read of the
     * start before stays as it was, and a start no record names is not known.
     *
     * @param project the project
     * @param records Porelo's records, oldest first, each naming the offer of its last start
     * @param asked the tasks the records were read for
     * @return whether a task's count or a start's protection changed
     */
    synchronized boolean read(
            final String project, final List<TaskRecord> records, final List<Started> asked) {
        final Map<String, @Nullable Integer> newest = new HashMap<>();
        for (final TaskRecord record : records) {
            newest.put(record.task(), record.held());
        }
        final LinkedHashMap<String, Read> tasks = projects.computeIfAbsent(project, p -> bounded());
        boolean changed = protections(project, records, asked);
        for (final Started task : asked) {
            final Read before = tasks.remove(task.task());
            // Porelo names a record by the task's container; the name stands where none is known.
            final String named =
                    task.container() != null && newest.containsKey(task.container())
                            ? task.container()
                            : task.task();
            // An ended task's record missing from the read lies outside it; its old count is stale.
            final Integer held =
                    newest.containsKey(named)
                            ? newest.get(named)
                            : before == null || !task.atWork() ? null : before.held();
            tasks.put(task.task(), new Read(held, task.atWork()));
            changed |= !Objects.equals(before == null ? null : before.held(), held);
        }
        return changed;
    }

    private boolean protections(
            final String project, final List<TaskRecord> records, final List<Started> asked) {
        final Map<String, TaskProtection> said = new HashMap<>();
        for (final TaskRecord record : records) {
            if (record.callerKey() != null) {
                said.put(record.callerKey(), record.protection());
            }
        }
        final LinkedHashMap<String, TaskProtection> starts =
                protections.computeIfAbsent(project, p -> bounded());
        boolean changed = false;
        for (final Started task : asked) {
            final TaskProtection now = task.offer() == null ? null : said.get(task.offer());
            if (now != null) {
                final TaskProtection before = starts.remove(task.offer());
                starts.put(task.offer(), now);
                changed |= !now.equals(before == null ? TaskProtection.UNKNOWN : before);
            }
        }
        return changed;
    }

    private static <T> LinkedHashMap<String, T> bounded() {
        return new LinkedHashMap<>() {
            @Override
            protected boolean removeEldestEntry(final Map.Entry<String, T> eldest) {
                return size() > MOST;
            }
        };
    }

    /**
     * Whether a task's records are to be read: while it is at work, when it was never read, and
     * once more after it ended when it was last read at work, so its last count is seen.
     *
     * @param project the project
     * @param task the task
     * @return true when it is to be read
     */
    synchronized boolean due(final String project, final Started task) {
        if (task.atWork()) {
            return true;
        }
        final Map<String, Read> tasks = projects.get(project);
        final Read read = tasks == null ? null : tasks.get(task.task());
        return read == null || read.atWork();
    }

    /**
     * Whether a task's record was read.
     *
     * @param project the project
     * @param task the task's name
     * @return true once a read named it or was asked for it
     */
    synchronized boolean known(final String project, final String task) {
        final Map<String, Read> tasks = projects.get(project);
        return tasks != null && tasks.containsKey(task);
    }

    /**
     * The held items of a task's newest record read.
     *
     * @param project the project
     * @param task the task's name
     * @return the count, or null when none was read
     */
    synchronized @Nullable Integer of(final String project, final String task) {
        final Map<String, Read> tasks = projects.get(project);
        final Read read = tasks == null ? null : tasks.get(task);
        return read == null ? null : read.held();
    }

    private synchronized TaskProtection protection(final String project, final String offer) {
        final Map<String, TaskProtection> starts = protections.get(project);
        return starts == null
                ? TaskProtection.UNKNOWN
                : starts.getOrDefault(offer, TaskProtection.UNKNOWN);
    }

    /**
     * What was read of one project's tasks.
     *
     * @param project the project
     * @return its counts and protections, read when asked
     */
    Counts in(final String project) {
        return new Counts() {
            @Override
            public @Nullable Integer of(final String task) {
                return TaskHelds.this.of(project, task);
            }

            @Override
            public TaskProtection protection(final String offer) {
                return TaskHelds.this.protection(project, offer);
            }
        };
    }
}
