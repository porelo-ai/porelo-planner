package org.fuin.porelo.planner.app;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.fuin.porelo.planner.analysis.Analyses;
import org.fuin.porelo.planner.analysis.Task;
import org.fuin.porelo.planner.core.TaskProtection;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.work.PlanDeputy;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.jspecify.annotations.Nullable;

/**
 * What Porelo's records say of the protection of the tasks that stand in no run: the agents of the
 * analyses and the deputies of the plans. It is kept apart from the tasks of the runs, so neither
 * takes the other's room, and an answer never waits for it. The application holds one, which the
 * place watch fills.
 */
final class RunlessTasks {

    /**
     * One task to find among Porelo's records.
     *
     * @param id what it is kept under
     * @param after a time it started after
     * @param atWork whether it is still at work
     * @param is whether a record is of its kind
     */
    record Asked(String id, Instant after, boolean atWork, Predicate<TaskRecord> is) {

        /**
         * What the record of its last start says, the newest where several fit.
         *
         * @return its protection, or null where no record fits
         */
        private @Nullable TaskProtection in(final List<TaskRecord> records) {
            return records.stream()
                    .filter(is)
                    .filter(record -> record.startedAt().isAfter(after))
                    .max(Comparator.comparing(TaskRecord::startedAt))
                    .map(TaskRecord::protection)
                    .orElse(null);
        }
    }

    /** What was read of a task and whether it was at work then. */
    private record Read(TaskProtection protection, boolean atWork) {}

    private final List<Function<String, List<Asked>>> sources = new CopyOnWriteArrayList<>();

    private final Map<String, Map<String, Read>> projects = new HashMap<>();

    /**
     * Gives one more source of the tasks of a project.
     *
     * @param tasks the tasks to read, by the project's name
     */
    void from(final Function<String, List<Asked>> tasks) {
        sources.add(tasks);
    }

    /**
     * The tasks of a project whose record is to be read: those at work, since one that goes on
     * after a restart of the machine can have another protection, and each once after its end. What
     * no source names any more is forgotten.
     *
     * @param project the project
     * @return the tasks
     */
    List<Asked> due(final String project) {
        final List<Asked> all = new ArrayList<>();
        sources.forEach(source -> all.addAll(source.apply(project)));
        synchronized (this) {
            final Map<String, Read> kept = projects.computeIfAbsent(project, p -> new HashMap<>());
            kept.keySet().retainAll(all.stream().map(Asked::id).collect(Collectors.toSet()));
            return all.stream()
                    .filter(
                            task -> {
                                final Read read = kept.get(task.id());
                                return read == null || task.atWork() || read.atWork();
                            })
                    .toList();
        }
    }

    /**
     * Keeps what the records say of the tasks asked for. One no record names keeps what was read of
     * it before.
     *
     * @param project the project
     * @param records Porelo's records
     * @param asked the tasks the records were read for
     * @return whether a task's protection changed
     */
    synchronized boolean read(
            final String project, final List<TaskRecord> records, final List<Asked> asked) {
        final Map<String, Read> kept = projects.computeIfAbsent(project, p -> new HashMap<>());
        boolean changed = false;
        for (final Asked task : asked) {
            final TaskProtection before = of(project, task.id());
            final @Nullable TaskProtection found = task.in(records);
            final TaskProtection now = found == null ? before : found;
            kept.put(task.id(), new Read(now, task.atWork()));
            changed |= !now.equals(before);
        }
        return changed;
    }

    /**
     * What is known of an analysis agent's task.
     *
     * @param project the project
     * @param task the task
     * @return its protection, unknown where no record was read
     */
    TaskProtection of(final String project, final Task task) {
        return of(project, agent(task));
    }

    /**
     * What is known of one time a plan's deputy ran.
     *
     * @param project the project
     * @param plan the plan's id
     * @param since since when it ran, as the work record keeps it
     * @return its protection, unknown where no record was read
     */
    TaskProtection deputy(final String project, final String plan, final Instant since) {
        return of(project, deputy(plan, since));
    }

    private synchronized TaskProtection of(final String project, final String id) {
        final Map<String, Read> kept = projects.get(project);
        final Read read = kept == null ? null : kept.get(id);
        return read == null ? TaskProtection.UNKNOWN : read.protection();
    }

    private static String agent(final Task task) {
        return "agent " + task.name();
    }

    private static String deputy(final String plan, final Instant since) {
        return "deputy " + plan + " " + since;
    }

    /**
     * The agents' tasks of a project's analyses.
     *
     * @param ran each task, as its analysis keeps it
     * @return them, to be found by their container's name
     */
    static List<Asked> agents(final List<Analyses.Ran> ran) {
        return ran.stream()
                .map(
                        each ->
                                new Asked(
                                        agent(each.task()),
                                        each.since().minus(PlaceWatch.SKEW),
                                        !each.over(),
                                        record -> record.task().equals(each.task().name())))
                .toList();
    }

    /**
     * Each time a deputy of a project's plans ran, found by the key of its Start alone: a plan's
     * deputies follow each other, and none is taken for the one before it. A time an older work
     * record kept without its key is not known.
     *
     * @param work the project's work record
     * @return them, to be found by their key
     */
    static List<Asked> deputies(final Snapshot work) {
        final List<Asked> asked = new ArrayList<>();
        work.deputies()
                .forEach(
                        (plan, deputy) -> {
                            for (final PlanDeputy.Ran ran : deputy.ran()) {
                                final String key = ran.key();
                                if (key != null) {
                                    asked.add(
                                            new Asked(
                                                    deputy(plan, ran.since()),
                                                    ran.since().minus(PlaceWatch.UNKNOWN_START),
                                                    ran.until() == null,
                                                    record -> key.equals(record.callerKey())));
                                }
                            }
                        });
        return asked;
    }
}
