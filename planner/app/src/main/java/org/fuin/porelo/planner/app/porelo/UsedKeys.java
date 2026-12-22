package org.fuin.porelo.planner.app.porelo;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.fuin.porelo.contracts.daemon.taskcontrol.Operation;
import org.fuin.porelo.contracts.daemon.taskcontrol.RemoveAnswer;
import org.fuin.porelo.contracts.daemon.taskcontrol.RemoveRequest;
import org.fuin.porelo.contracts.daemon.taskcontrol.Task;
import org.fuin.porelo.contracts.daemon.taskcontrol.TaskControlClient;
import org.fuin.porelo.planner.app.PoreloCalls;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.porelo.PoreloStarts.Refusal.CallerKeyUsed;
import org.fuin.porelo.planner.core.porelo.PoreloStarts.UsedKey;
import org.fuin.porelo.planner.store.Ids;
import org.jspecify.annotations.Nullable;

/**
 * What a key Porelo calls used stands for, read from porelod's List and the task records. A Start
 * that fails after it made its container leaves that container stopped: it holds its branch, so no
 * new task goes on in the same pull request. Such a container is removed, without force and only
 * where everything Porelo says of it shows that no agent ever ran in it. After a restart of the
 * host Porelo no longer knows what a task wrote; its record by the key and Porelo's own refusal to
 * remove a task nobody knows the work of keep such a task.
 */
final class UsedKeys {

    /** How long a call may take, before the factor {@code services}. */
    private static final Duration LIMIT = Duration.ofSeconds(60);

    /**
     * How long after it began a Start may still be making its container and bringing it up: Porelo
     * calls the key's task ended until then, too.
     */
    private static final Duration COMES_UP = Duration.ofMinutes(30);

    private final PoreloCalls calls;

    private final TaskRecords records;

    private final Clock clock;

    UsedKeys(final PoreloCalls calls, final TaskRecords records, final Clock clock) {
        this.calls = calls;
        this.records = records;
        this.clock = clock;
    }

    UsedKey settled(final String project, final String key, final CallerKeyUsed used) {
        try {
            final List<Task> listed = listed(project);
            final List<TaskRecord> kept = records.since(project, Instant.EPOCH);
            final TaskRecord ran =
                    kept.stream().filter(r -> key.equals(r.callerKey())).findFirst().orElse(null);
            if (ran != null) {
                return new UsedKey.Ran(ran.task());
            }
            final Task row =
                    listed.stream()
                            .filter(task -> used.task().equals(task.name()))
                            .findFirst()
                            .orElse(null);
            if (row != null && key.equals(row.callerKey()) && row.running()) {
                return new UsedKey.Ran(used.task());
            }
            if (!used.ended()) {
                // The Start that holds the key is still under way.
                return new UsedKey.Unsettled();
            }
            if ((row == null || "".equals(row.since()))
                    && clock.instant().isBefore(used.startedAt().plus(COMES_UP))) {
                return new UsedKey.Unsettled();
            }
            return row == null ? new UsedKey.Free() : left(key, used, row, kept);
        } catch (final TaskRecords.Unanswered | IllegalArgumentException unread) {
            return new UsedKey.Unsettled();
        }
    }

    private List<Task> listed(final String project) {
        return ListedTasks.list(calls, LIMIT).tasks().stream()
                .filter(task -> project.equals(task.project()))
                .toList();
    }

    /** What stands stopped under the name of the task the key's Start made. */
    private UsedKey left(
            final String key,
            final CallerKeyUsed used,
            final Task row,
            final List<TaskRecord> kept) {
        if (!key.equals(row.callerKey()) || !neverRan(used, row, kept)) {
            return new UsedKey.Kept(
                    "the stopped task "
                            + used.task()
                            + " was not removed, since Porelo does not show that it never ran");
        }
        return removed(used.task());
    }

    private static boolean neverRan(
            final CallerKeyUsed used, final Task row, final List<TaskRecord> kept) {
        final Instant stopped = instant(row.since());
        return !row.running()
                && used.startedAt().isAfter(Instant.EPOCH)
                && stopped != null
                // The list names whole seconds.
                && !stopped.isBefore(used.startedAt().truncatedTo(ChronoUnit.SECONDS))
                && "".equals(row.lastWrote())
                && row.agentEnded() == null
                && row.ended() == null
                && row.landed().isEmpty()
                // A task of that name that was removed before this Start keeps its record.
                && kept.stream()
                        .filter(r -> used.task().equals(r.task()))
                        .allMatch(
                                r -> r.endedAt() != null && r.endedAt().isBefore(used.startedAt()));
    }

    private static @Nullable Instant instant(final @Nullable String value) {
        try {
            return value == null ? null : Instant.parse(value);
        } catch (final DateTimeParseException unreadable) {
            return null;
        }
    }

    private UsedKey removed(final String container) {
        Ids.task(container);
        final RemoveAnswer answer =
                calls.call(
                        Operation.REMOVE,
                        LIMIT,
                        (porelod, limits) ->
                                new TaskControlClient(porelod)
                                        .remove(
                                                RemoveRequest.builder().task(container).build(),
                                                limits));
        if (answer.removed()) {
            return new UsedKey.Free();
        }
        if ("STILL_RUNNING".equals(answer.outcome())) {
            return new UsedKey.Unsettled();
        }
        final String work = answer.work() == null ? "" : answer.work();
        return new UsedKey.Kept(
                "Porelo did not remove the stopped task "
                        + container
                        + ": "
                        + answer.outcome()
                        + (work.isEmpty() ? "" : ", it holds " + work));
    }
}
