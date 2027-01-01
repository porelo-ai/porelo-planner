package org.fuin.porelo.planner.app.porelo;

import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.app.PoreloCalls;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.porelo.TaskLookup;
import org.jspecify.annotations.Nullable;

/**
 * Finds the task a key names in Porelo's list and, past its removal, in its kept records. Whether
 * it ended is the record's word alone; a task listed with no record yet counts as running.
 */
public final class PoreloTaskLookup implements TaskLookup {

    private final PoreloCalls calls;

    private final TaskRecords records;

    private final boolean byAgent;

    /**
     * Reads over porelod's socket.
     *
     * @param calls the calls to porelod
     * @param records the task records
     */
    public PoreloTaskLookup(final PoreloCalls calls, final TaskRecords records) {
        this(calls, records, false);
    }

    private PoreloTaskLookup(
            final PoreloCalls calls, final TaskRecords records, final boolean byAgent) {
        this.calls = calls;
        this.records = records;
        this.byAgent = byAgent;
    }

    /**
     * A lookup for a talk with the person, which is over once the agent's run ended, though the
     * task's container may stand for as long as nobody removes it. A start Porelo still works on is
     * told as a task being made, named by no container while none is listed.
     *
     * @param calls the calls to porelod
     * @param records the task records
     * @return the lookup
     */
    public static PoreloTaskLookup ofTalks(final PoreloCalls calls, final TaskRecords records) {
        return new PoreloTaskLookup(calls, records, true);
    }

    @Override
    public Map<String, Found> byCallerKeys(
            final String project, final Collection<String> callerKeys, final Instant since) {
        final Map<String, Found> found = new LinkedHashMap<>();
        try {
            final ListedTasks listed = ListedTasks.read(calls, project);
            final List<TaskRecord> kept = records.since(project, since);
            for (final String key : callerKeys) {
                found.put(key, found(listed.byKey(key), key, kept));
            }
        } catch (final TaskRecords.Unanswered | IllegalArgumentException unread) {
            callerKeys.forEach(key -> found.put(key, new Found.NotReadable()));
        }
        return found;
    }

    private static Found found(
            final ListedTasks.@Nullable Row row,
            final String callerKey,
            final List<TaskRecord> kept) {
        final TaskRecord record =
                kept.stream().filter(r -> callerKey.equals(r.callerKey())).findFirst().orElse(null);
        if (record != null) {
            return new Found.Task(
                    record.task(), record.endedAt() == null ? State.RUNNING : State.ENDED);
        }
        // The list keeps the key of a task's first start; a record of it by another key says that
        // the task runs for another offer since, so nothing of this one is left to stop.
        return row == null || kept.stream().anyMatch(r -> row.name().equals(r.task()))
                ? new Found.NotFound()
                : new Found.Task(row.name(), State.RUNNING);
    }

    @Override
    public Found byCallerKey(final String project, final String callerKey) {
        try {
            final ListedTasks listed = ListedTasks.read(calls, project);
            final ListedTasks.@Nullable Row row = listed.byKey(callerKey);
            if (byAgent && listed.starting(callerKey)) {
                return new Found.Task(row == null ? "" : row.name(), State.STARTING);
            }
            final Found found = found(row, callerKey, records.since(project, Instant.EPOCH));
            return byAgent && row != null && row.agentEnded() && found instanceof Found.Task task
                    ? new Found.Task(task.container(), State.ENDED)
                    : found;
        } catch (final TaskRecords.Unanswered | IllegalArgumentException unread) {
            return new Found.NotReadable();
        }
    }
}
