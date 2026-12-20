package org.fuin.porelo.planner.core.porelo;

import java.util.Set;

/** The tasks that stand now, never those a record still names after their removal. */
@FunctionalInterface
public interface LiveTasks {

    /**
     * The names of a project's tasks, as Start takes them.
     *
     * @param project the project's name
     * @return the names
     * @throws org.fuin.porelo.planner.core.TaskRecords.Unanswered when they cannot be read
     */
    Set<String> names(String project);
}
