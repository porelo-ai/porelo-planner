package org.fuin.porelo.planner.app;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.VelocitySamples;
import org.fuin.porelo.planner.core.views.Records;
import org.fuin.porelo.planner.store.Traces;
import org.fuin.porelo.planner.store.git.LogText;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Porelo's records of a project's tasks as the durations view reads them; none in the mock mode.
 */
final class QueryRecords {

    private static final Logger LOG = LoggerFactory.getLogger(QueryRecords.class);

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

    /**
     * The velocity samples of each project's plan, read from the same records on a thread of their
     * own, so the plan never waits for porelod inside the work record's lock.
     *
     * @param every how old a project's samples may grow before they are read anew
     * @return makes a project's samples as it is opened
     */
    PlanVelocities velocities(final Duration every) {
        return (project, store) ->
                new VelocitySamples(
                        of(project)::read,
                        store::board,
                        Clock.systemUTC(),
                        command ->
                                Thread.ofVirtual()
                                        .name("velocity-read")
                                        .start(Traces.passing("planner.velocity", command)),
                        every,
                        why ->
                                LOG.warn(
                                        "The velocity of project {} could not be read, its last"
                                                + " samples are kept: {}",
                                        LogText.of(project),
                                        LogText.of(why)));
    }
}
