package org.fuin.porelo.planner.app;

import java.time.Instant;
import java.util.List;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.views.Records;
import org.jspecify.annotations.Nullable;

/**
 * Porelo's records of a project's tasks as the durations view reads them; none in the mock mode.
 */
final class QueryRecords {

    private final @Nullable TaskRecords records;

    QueryRecords(final @Nullable TaskRecords records) {
        this.records = records;
    }

    /** Answers no records, as the mock mode reaches no Porelo. */
    static QueryRecords none() {
        return new QueryRecords(null);
    }

    /**
     * The records of a project, back to the first task of every issue.
     *
     * @param project the project's checked name
     * @return what the view reads; empty in the mock mode
     */
    Records of(final String project) {
        final TaskRecords source = records;
        return source == null ? List::of : () -> source.since(project, Instant.EPOCH);
    }
}
