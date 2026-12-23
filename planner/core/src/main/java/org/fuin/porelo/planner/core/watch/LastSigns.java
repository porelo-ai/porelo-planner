package org.fuin.porelo.planner.core.watch;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.TaskReport;
import org.fuin.porelo.planner.core.TaskReports;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.jspecify.annotations.Nullable;

/**
 * The last sign of work of an offer's task: the newest of its start, its last report, the last
 * change of its held or landed items, the end of its last wait, and the time since when the planner
 * sees the tasks without a gap.
 */
public final class LastSigns {

    /**
     * The last sign of a task.
     *
     * @param at when it was
     * @param told whether its silence tells anything: false while it waits for the person or for
     *     Porelo, and where its reports or the task itself cannot be read
     * @param reports the number of its last report
     */
    public record Sign(Instant at, boolean told, long reports) {}

    /** The last report read of a container: its number, and its time or null where unread. */
    private record Read(long number, @Nullable Instant at) {}

    private final TaskSigns signs;

    private final ObservedTime observed;

    private final TaskReports reports;

    private final Consumer<String> unread;

    private final Map<String, Read> last = new ConcurrentHashMap<>();

    /**
     * Reads the signs.
     *
     * @param signs what porelod's list last said of the tasks
     * @param observed since when the list is seen without a gap
     * @param reports Porelo's reports
     * @param unread told once why a task's last report could not be read
     */
    public LastSigns(
            final TaskSigns signs,
            final ObservedTime observed,
            final TaskReports reports,
            final Consumer<String> unread) {
        this.signs = signs;
        this.observed = observed;
        this.reports = reports;
        this.unread = unread;
    }

    /**
     * Reads the last sign of an offer's task; asks Porelo for a report only once per new one.
     *
     * @param work the work record
     * @param offer a started offer of it
     * @return the sign
     */
    public Sign of(final Snapshot work, final Offer offer) {
        last.keySet().removeIf(container -> !signs.stands(container));
        final String since = offer.since();
        final Instant start = observed.since();
        final Instant began = since == null ? start : newer(start, Instant.parse(since));
        final TaskSigns.Standing task = signs.of(work, offer);
        if (task == null) {
            return new Sign(began, false, 0);
        }
        final TaskSigns.Row row = task.row();
        final Instant changed = newer(began, task.changed());
        if (row.reports() == 0) {
            return new Sign(changed, !row.waits(), 0);
        }
        final Instant reported = reported(row);
        return reported == null
                ? new Sign(changed, false, row.reports())
                : new Sign(newer(changed, reported), !row.waits(), row.reports());
    }

    /** When a task's last report was made, or null where Porelo does not say. */
    private @Nullable Instant reported(final TaskSigns.Row row) {
        final Read before = last.get(row.container());
        if (before != null && before.number() == row.reports() && before.at() != null) {
            return before.at();
        }
        @Nullable Instant at = null;
        String why = "Porelo holds no report under its last number";
        try {
            final List<TaskReport> read =
                    reports.after(row.container(), row.reports() - 1).reports();
            if (!read.isEmpty()) {
                at = Instant.parse(read.getLast().at());
            }
        } catch (final TaskRecords.Unanswered | DateTimeParseException e) {
            why = String.valueOf(e.getMessage());
        }
        last.put(row.container(), new Read(row.reports(), at));
        if (at == null && (before == null || before.at() != null)) {
            unread.accept(why);
        }
        return at;
    }

    private static Instant newer(final Instant one, final Instant other) {
        return one.isAfter(other) ? one : other;
    }
}
