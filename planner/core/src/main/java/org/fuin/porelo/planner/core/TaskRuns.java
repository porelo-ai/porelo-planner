package org.fuin.porelo.planner.core;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import org.fuin.porelo.planner.core.work.Claim;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.jspecify.annotations.Nullable;

/**
 * The records of Porelo's tasks, each by the offer its last run works for. Porelo keeps the key of
 * a task's first start for ever and holds one record per task, so the record of a task that runs
 * again for a rework names the offer that built it. Here it names the rework instead: the one whose
 * task this is, once a run of it goes on or ended after the run before it.
 */
public final class TaskRuns implements TaskRecords {

    private final TaskRecords records;
    private final Function<String, Snapshot> work;

    /**
     * The records of the tasks by their last run.
     *
     * @param records Porelo's records
     * @param work a project's work record as it stands
     */
    public TaskRuns(final TaskRecords records, final Function<String, Snapshot> work) {
        this.records = records;
        this.work = work;
    }

    @Override
    public List<TaskRecord> since(final String project, final Instant since) {
        final List<TaskRecord> read = records.since(project, since);
        return last(work.apply(project), read);
    }

    /**
     * The records, each by the offer its last run works for.
     *
     * @param snapshot the work record, read after the records
     * @param records Porelo's records
     * @return as many records in the same order
     */
    public static List<TaskRecord> last(final Snapshot snapshot, final List<TaskRecord> records) {
        return records.stream().map(record -> last(snapshot, record)).toList();
    }

    /**
     * The records by the offers they were made for, and once more by each other offer their task
     * ran for.
     *
     * @param snapshot the work record, read after the records
     * @param records Porelo's records
     * @return the records given, then each again for every other offer that ran in its task
     */
    public static List<TaskRecord> all(final Snapshot snapshot, final List<TaskRecord> records) {
        final List<TaskRecord> all = new ArrayList<>(records);
        for (final TaskRecord record : records) {
            final String made = record.callerKey();
            if (record.name().isEmpty() || made == null) {
                continue;
            }
            final Set<String> ran = new LinkedHashSet<>();
            for (final Run run : snapshot.runs().values()) {
                for (final Offer offer : run.offers()) {
                    if (record.name().equals(offer.task())) {
                        ran.add(offer.id());
                    }
                }
            }
            ran.add(Objects.requireNonNull(last(snapshot, record).callerKey()));
            ran.remove(made);
            ran.forEach(key -> all.add(record.withCallerKey(key)));
        }
        return all;
    }

    private static TaskRecord last(final Snapshot snapshot, final TaskRecord record) {
        if (record.name().isEmpty() || record.callerKey() == null) {
            return record;
        }
        Offer bound = null;
        Offer sent = null;
        Run of = null;
        for (final Run run : snapshot.runs().values()) {
            for (final Offer offer : run.offers()) {
                if (record.name().equals(offer.task())) {
                    bound = later(bound, offer);
                } else if (record.name().equals(goesOnIn(snapshot, run, offer))) {
                    if (sent == null || rank(offer) > rank(sent)) {
                        sent = offer;
                        of = run;
                    }
                }
            }
        }
        if (sent != null && of != null && ranAfter(record, bound, of)) {
            return record.withCallerKey(sent.id());
        }
        return bound == null ? record : record.withCallerKey(bound.id());
    }

    /**
     * How surely an offer is the one its task runs for, where several wait for it: one whose Start
     * is kept as sent, then one its run gave up after its Start was sent, then the first that waits
     * with nothing to take on the board, since the others start only after it.
     */
    private static int rank(final Offer offer) {
        final boolean waits = offer.status().equals("OFFERED");
        if (offer.claim() == null) {
            return waits ? 1 : 0;
        }
        return waits ? 3 : 2;
    }

    /** The task that stands already in which an offer's Start was sent, or null for any other. */
    private static @Nullable String goesOnIn(
            final Snapshot snapshot, final Run run, final Offer offer) {
        final Claim claim = offer.claim();
        final boolean givenUp = offer.status().equals("VOID") && offer.task() == null;
        if (!offer.status().equals("OFFERED") && !givenUp
                || offer.startRefusal() != null
                || claim != null && !claim.startSent()) {
            return null;
        }
        try {
            return new Offered(offer.id(), offer.arguments())
                    .rerun(run.places(), snapshot.builds());
        } catch (final IllegalStateException unnamed) {
            return null;
        }
    }

    /** Whether the task's last run began after the run of the offer bound to it before. */
    private static boolean ranAfter(
            final TaskRecord record, final @Nullable Offer before, final Run run) {
        final Instant end = record.endedAt();
        if (end == null) {
            if (record.afterRestart() == TaskRecord.AfterRestart.NOT_BACK) {
                // The run before it, which a restart of the machine ended.
                return false;
            }
            return before == null || !before.status().equals("STARTED");
        }
        final Ended ended = before == null ? null : before.ended();
        final Instant known =
                before == null ? instant(run.since()) : ended == null ? null : instant(ended.at());
        return known != null && end.isAfter(known);
    }

    private static Offer later(final @Nullable Offer one, final Offer other) {
        if (one == null) {
            return other;
        }
        final Instant first = instant(one.since());
        final Instant second = instant(other.since());
        return first != null && second != null && first.isAfter(second) ? one : other;
    }

    private static @Nullable Instant instant(final @Nullable String at) {
        if (at == null) {
            return null;
        }
        try {
            return OffsetDateTime.parse(at).toInstant();
        } catch (final DateTimeException unreadable) {
            return null;
        }
    }

    /**
     * The landing of an earlier run's push that its record shows while the task runs again, or once
     * that later run failed: the person approved the push the run before left at the gate.
     *
     * @param snapshot the work record
     * @param record the task's record, named by the offer of its last run
     * @return the offer it belongs to and where it landed, or null for none
     */
    public static @Nullable Landed landedBefore(final Snapshot snapshot, final TaskRecord record) {
        final TaskRecord.Closing closing = record.closing();
        if (closing == null || record.end() == TaskRecord.End.DONE) {
            return null;
        }
        final Set<String> known = IssueBuilds.landed(snapshot, record.name());
        final List<NextStep.Landing> fresh =
                closing.landed().stream().filter(l -> !known.contains(l.commit())).toList();
        return fresh.isEmpty()
                ? null
                : snapshot.runs().values().stream()
                        .flatMap(run -> run.offers().stream())
                        .filter(
                                offer ->
                                        record.name().equals(offer.task())
                                                && !offer.id().equals(record.callerKey())
                                                && offer.status().equals("ENDED")
                                                && IssueBuilds.built(offer)
                                                && Objects.requireNonNull(offer.ended())
                                                        .landed()
                                                        .isEmpty())
                        .reduce(TaskRuns::later)
                        .map(offer -> new Landed(offer.id(), fresh))
                        .orElse(null);
    }

    /**
     * Where the work of an offer landed.
     *
     * @param offer the offer's id
     * @param landings where
     */
    public record Landed(String offer, List<NextStep.Landing> landings) {

        /** Copies the landings. */
        public Landed {
            landings = List.copyOf(landings);
        }
    }
}
