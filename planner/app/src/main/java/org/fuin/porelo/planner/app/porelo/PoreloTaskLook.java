package org.fuin.porelo.planner.app.porelo;

import java.time.Instant;
import org.fuin.porelo.planner.core.TaskFollow;
import org.fuin.porelo.planner.core.TaskRecords;

/**
 * One look at a project's tasks for the follow: Porelo's records say whether a task ended, how,
 * what its end left to tell and where its work landed. A look that fails is unreadable, never a
 * look at no tasks.
 */
public final class PoreloTaskLook {

    private final TaskRecords records;

    /**
     * Looks through the task records.
     *
     * @param records the task records
     */
    public PoreloTaskLook(final TaskRecords records) {
        this.records = records;
    }

    /**
     * Looks at the tasks of a project that ended since an instant or still work.
     *
     * @param project the project's name
     * @param since the earliest end wanted
     * @return what was seen, or why it could not be read
     */
    public TaskFollow.Look look(final String project, final Instant since) {
        try {
            return new TaskFollow.Seen(records.since(project, since));
        } catch (final TaskRecords.Unanswered | IllegalArgumentException unread) {
            return new TaskFollow.Unreadable(String.valueOf(unread.getMessage()));
        }
    }
}
