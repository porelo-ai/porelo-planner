package org.fuin.porelo.planner.core;

import java.time.Clock;
import org.fuin.porelo.planner.core.WorkRun.Record;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.PlanningStore;

/**
 * The idea-report flow of the run: a discussion followed under the record's lock, and the reports
 * of followed tasks taken, an idea becoming a story with its issues.
 */
final class IdeaReports {

    private final PlanningStore store;
    private final Record record;
    private final Clock clock;
    private final CommandQueue queue;

    /**
     * Held over one taking, never with the record's lock: an idea the record holds pending is then
     * always one a stop left, never one another taking saves now.
     */
    private final java.util.concurrent.locks.Lock taking =
            new java.util.concurrent.locks.ReentrantLock();

    IdeaReports(
            final PlanningStore store,
            final Record record,
            final Clock clock,
            final CommandQueue queue) {
        this.store = store;
        this.record = record;
        this.clock = clock;
        this.queue = queue;
    }

    /**
     * Follows a discussion's offer, so the reports of the task started with it are read and its
     * idea saved once Porelo records that task.
     *
     * @param offer the discussion's offer, a canonical lowercase UUID
     * @throws WorkRefusal {@code WorkRecordUnavailable} when the record cannot be written
     */
    void discussed(final String offer) {
        record.locked(
                session -> {
                    ReportTaking.follow(session, offer, clock.instant());
                    return Boolean.TRUE;
                });
    }

    /**
     * Reads and takes the reports of every task the planner started that it still follows: a report
     * of kind {@value TaskReport#IDEA} becomes a story with its issues once per task name and
     * number, an idea its check refuses is taken and said, any other report is left to the window.
     *
     * @param project the project's name
     * @param records Porelo's task records
     * @param reports Porelo's reports
     * @param ideas reads an idea from a report's text
     * @return what was taken, in fixed words
     * @throws TaskRecords.Unanswered when Porelo cannot answer its task records
     */
    ReportTaking.Outcome takeReports(
            final String project,
            final TaskRecords records,
            final TaskReports reports,
            final ReportTaking.IdeaText ideas) {
        taking.lock();
        try {
            return new ReportTaking(store, queue, record, clock)
                    .take(project, records, reports, ideas);
        } finally {
            taking.unlock();
        }
    }
}
