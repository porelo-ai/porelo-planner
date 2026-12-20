package org.fuin.porelo.planner.app.porelo;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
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
            final List<Map<?, ?>> listed = listed(project);
            final List<TaskRecord> kept = records.since(project, Instant.EPOCH);
            final TaskRecord ran =
                    kept.stream().filter(r -> key.equals(r.callerKey())).findFirst().orElse(null);
            if (ran != null) {
                return new UsedKey.Ran(ran.task());
            }
            final Map<?, ?> row =
                    listed.stream()
                            .filter(task -> used.task().equals(task.get("name")))
                            .findFirst()
                            .orElse(null);
            if (row != null
                    && key.equals(row.get("callerKey"))
                    && Boolean.TRUE.equals(row.get("running"))) {
                return new UsedKey.Ran(used.task());
            }
            if (!used.ended()) {
                // The Start that holds the key is still under way.
                return new UsedKey.Unsettled();
            }
            if ((row == null || "".equals(row.get("since")))
                    && clock.instant().isBefore(used.startedAt().plus(COMES_UP))) {
                return new UsedKey.Unsettled();
            }
            return row == null ? new UsedKey.Free() : left(key, used, row, kept);
        } catch (final TaskRecords.Unanswered | IllegalArgumentException unread) {
            return new UsedKey.Unsettled();
        }
    }

    private List<Map<?, ?>> listed(final String project) {
        if (!(calls.call("List", Map.of(), LIMIT).get("tasks") instanceof List<?> tasks)) {
            throw new TaskRecords.Unanswered("porelod's List names no tasks");
        }
        final List<Map<?, ?>> listed = new java.util.ArrayList<>();
        for (final Object task : tasks) {
            if (!(task instanceof Map<?, ?> row)) {
                throw new TaskRecords.Unanswered("porelod's List holds no task");
            }
            if (project.equals(row.get("project"))) {
                listed.add(row);
            }
        }
        return listed;
    }

    /** What stands stopped under the name of the task the key's Start made. */
    private UsedKey left(
            final String key,
            final CallerKeyUsed used,
            final Map<?, ?> row,
            final List<TaskRecord> kept) {
        if (!key.equals(row.get("callerKey")) || !neverRan(used, row, kept)) {
            return new UsedKey.Kept(
                    "the stopped task "
                            + used.task()
                            + " was not removed, since Porelo does not show that it never ran");
        }
        return removed(used.task());
    }

    private static boolean neverRan(
            final CallerKeyUsed used, final Map<?, ?> row, final List<TaskRecord> kept) {
        final Instant stopped = instant(row.get("since"));
        return Boolean.FALSE.equals(row.get("running"))
                && used.startedAt().isAfter(Instant.EPOCH)
                && stopped != null
                // The list names whole seconds.
                && !stopped.isBefore(used.startedAt().truncatedTo(ChronoUnit.SECONDS))
                && "".equals(row.get("lastWrote"))
                && row.get("agentEnded") == null
                && row.get("ended") == null
                && row.get("landed") instanceof List<?> landed
                && landed.isEmpty()
                // A task of that name that was removed before this Start keeps its record.
                && kept.stream()
                        .filter(r -> used.task().equals(r.task()))
                        .allMatch(
                                r -> r.endedAt() != null && r.endedAt().isBefore(used.startedAt()));
    }

    private static @Nullable Instant instant(final @Nullable Object value) {
        try {
            return value instanceof String text ? Instant.parse(text) : null;
        } catch (final DateTimeParseException unreadable) {
            return null;
        }
    }

    private UsedKey removed(final String container) {
        Ids.task(container);
        final Map<String, Object> answer = calls.call("Remove", Map.of("task", container), LIMIT);
        if (Boolean.TRUE.equals(answer.get("removed"))) {
            return new UsedKey.Free();
        }
        if ("STILL_RUNNING".equals(answer.get("outcome"))) {
            return new UsedKey.Unsettled();
        }
        final String work = answer.get("work") instanceof String held ? held : "";
        return new UsedKey.Kept(
                "Porelo did not remove the stopped task "
                        + container
                        + ": "
                        + answer.get("outcome")
                        + (work.isEmpty() ? "" : ", it holds " + work));
    }
}
