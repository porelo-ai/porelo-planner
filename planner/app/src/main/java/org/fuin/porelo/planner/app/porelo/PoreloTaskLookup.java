package org.fuin.porelo.planner.app.porelo;

import java.time.Instant;
import org.fuin.porelo.planner.app.PoreloCalls;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.porelo.TaskLookup;

/**
 * Finds the task a key names in Porelo's list and, past its removal, in its kept records. Whether
 * it ended is the record's word alone; a task listed with no record yet counts as running.
 */
public final class PoreloTaskLookup implements TaskLookup {

    private final PoreloCalls calls;

    private final TaskRecords records;

    /**
     * Reads over porelod's socket.
     *
     * @param calls the calls to porelod
     * @param records the task records
     */
    public PoreloTaskLookup(final PoreloCalls calls, final TaskRecords records) {
        this.calls = calls;
        this.records = records;
    }

    @Override
    public Found byCallerKey(final String project, final String callerKey) {
        try {
            final ListedTasks.Row row = ListedTasks.read(calls, project).byKey(callerKey);
            final TaskRecord record =
                    records.since(project, Instant.EPOCH).stream()
                            .filter(r -> callerKey.equals(r.callerKey()))
                            .findFirst()
                            .orElse(null);
            if (record != null) {
                return new Found.Task(
                        record.task(), record.endedAt() == null ? State.RUNNING : State.ENDED);
            }
            return row == null ? new Found.NotFound() : new Found.Task(row.name(), State.RUNNING);
        } catch (final TaskRecords.Unanswered | IllegalArgumentException unread) {
            return new Found.NotReadable();
        }
    }
}
