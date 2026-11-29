package org.fuin.porelo.planner.core.views;

import java.util.List;
import org.fuin.porelo.planner.core.TaskRecord;

/** Reads Porelo's records of the project's tasks. */
@FunctionalInterface
public interface Records {

    /**
     * Reads the records back to the first task of every issue.
     *
     * @return the records
     * @throws org.fuin.porelo.planner.core.TaskRecords.Unanswered when Porelo does not answer
     */
    List<TaskRecord> read();
}
