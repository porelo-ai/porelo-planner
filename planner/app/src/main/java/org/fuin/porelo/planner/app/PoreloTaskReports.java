package org.fuin.porelo.planner.app;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.fuin.porelo.contracts.daemon.taskreports.Operation;
import org.fuin.porelo.contracts.daemon.taskreports.ReportsAnswer;
import org.fuin.porelo.contracts.daemon.taskreports.ReportsRequest;
import org.fuin.porelo.contracts.daemon.taskreports.TaskReportsClient;
import org.fuin.porelo.planner.core.TaskRecords.Unanswered;
import org.fuin.porelo.planner.core.TaskReport;
import org.fuin.porelo.planner.core.TaskReports;
import org.fuin.porelo.planner.store.Ids;

/**
 * The reports Porelo keeps of a task's name, asked of porelod and each value checked before any of
 * it is used; a refusal names the field, never a value.
 */
public final class PoreloTaskReports implements TaskReports {

    /** How long one answer of porelod may take, before the factor {@code services}. */
    private static final Duration LIMIT = Duration.ofSeconds(60);

    private final PoreloCalls calls;

    /**
     * Reads over porelod's socket.
     *
     * @param calls the calls to porelod
     */
    public PoreloTaskReports(final PoreloCalls calls) {
        this.calls = calls;
    }

    @Override
    public Page after(final String container, final long after) {
        // Checked before porelod is asked: no number below 0 is sent.
        Ids.task(container);
        if (after < 0) {
            throw new IllegalArgumentException("The last number taken is 0 or more");
        }
        final Page page =
                parse(
                        calls.call(
                                Operation.REPORTS,
                                LIMIT,
                                (porelod, limits) ->
                                        new TaskReportsClient(porelod)
                                                .reports(
                                                        new ReportsRequest(container, after),
                                                        limits)));
        if (!page.reports().isEmpty() && page.reports().getFirst().seq() <= after) {
            throw new Unanswered("Porelo's reports field reports[0].seq is not after " + after);
        }
        if (page.reports().isEmpty() && page.last() != after) {
            // No report after the number asked, yet Porelo holds others: some were left out.
            throw new Unanswered("Porelo's reports field last is not " + after + " for no report");
        }
        return page;
    }

    private static Page parse(final ReportsAnswer answer) {
        final long last = count(answer.last(), "last");
        final List<TaskReport> reports = new ArrayList<>(answer.reports().size());
        for (int i = 0; i < answer.reports().size(); i++) {
            reports.add(report(answer.reports().get(i), "reports[" + i + "]"));
        }
        try {
            return new Page(reports, last, answer.more());
        } catch (final IllegalArgumentException ex) {
            throw new Unanswered("Porelo's reports contradict themselves: " + ex.getMessage());
        }
    }

    private static TaskReport report(
            final org.fuin.porelo.contracts.daemon.taskreports.TaskReport item, final String path) {
        final long seq = count(item.seq(), path + ".seq");
        try {
            return new TaskReport(seq, item.kind(), item.text(), item.at());
        } catch (final IllegalArgumentException ex) {
            // The report's own check names its field, never its value.
            throw refused(path, "fails its check: " + ex.getMessage());
        }
    }

    private static long count(final long value, final String path) {
        if (value < 0) {
            throw refused(path, "is no whole number of at least zero");
        }
        return value;
    }

    private static Unanswered refused(final String path, final String what) {
        return new Unanswered("Porelo's reports field " + path + " " + what);
    }
}
