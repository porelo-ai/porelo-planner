package org.fuin.porelo.planner.core;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.deputy.DeputyRecord;
import org.fuin.porelo.planner.core.plan.EventKind;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.PlanDeputy;
import org.fuin.porelo.planner.core.work.ReportedTask;
import org.fuin.porelo.planner.core.work.ReportedTask.Stage;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.jspecify.annotations.Nullable;

/** Keeps what the plans' deputies reported of a task in step with what becomes of that task. */
public final class ReportedTasks {

    /** The reason an issue asks the person when the plan's deputy reported its task. */
    public static final String STOPPED_ON_REPORT = "STOPPED_ON_REPORT";

    /** The time the stops of a plan are counted over. */
    static final Duration HOUR = Duration.ofHours(1);

    private ReportedTasks() {}

    /**
     * Why the issues of a task Porelo stopped ask the person. A stop a report asked for is the
     * report's, whoever tells of it first, also after a restart.
     */
    static String stopReason(final Snapshot work, final Run run, final Offer offer) {
        final @Nullable ReportedTask report = work.reported().get(offer.id());
        return !run.stopped() && report != null && report.stage() == Stage.STOPPING
                ? STOPPED_ON_REPORT
                : "STOPPED";
    }

    /**
     * The record a write puts in place, with each stop a report asked for settled by what the write
     * says of the task. One whose task ended by itself, or whose run the person stopped, stops
     * nothing any more and goes.
     *
     * @param before the record before the write
     * @param after the record as written
     * @return the record, the same where no report changes
     */
    static Snapshot settled(final Snapshot before, final Snapshot after) {
        if (after.reported().isEmpty() || after.runs().equals(before.runs())) {
            return after;
        }
        final Map<String, ReportedTask> reported = new LinkedHashMap<>(after.reported());
        after.reported()
                .forEach(
                        (id, report) -> {
                            if (report.stage() != Stage.STOPPING) {
                                return;
                            }
                            final @Nullable Run run = runOf(after, id);
                            final @Nullable Offer offer = run == null ? null : offer(run, id);
                            if (run == null || offer == null || run.stopped()) {
                                reported.remove(id);
                            } else if (offer.status().equals("STOPPED")) {
                                reported.put(id, report.reached(Stage.STOPPED));
                            } else if (!offer.status().equals("STARTED")) {
                                reported.remove(id);
                            }
                        });
        return reported.equals(after.reported()) ? after : after.withReported(reported);
    }

    /**
     * The record with each report the write settles as an act of the plan's deputy, one for each
     * issue of the task, so the two stand in one write.
     *
     * @param before the record before the write
     * @param after the record as written, its reports settled
     * @return the record, the same where no report is settled
     */
    static Snapshot noted(final Snapshot before, final Snapshot after) {
        Snapshot noted = after;
        for (final Map.Entry<String, ReportedTask> each : after.reported().entrySet()) {
            final ReportedTask report = each.getValue();
            final @Nullable ReportedTask was = before.reported().get(each.getKey());
            if (report.stage() == Stage.STOPPING
                    || was != null
                            && was.at().equals(report.at())
                            && was.stage() == report.stage()) {
                continue;
            }
            for (final String issue : report.issues()) {
                noted =
                        DeputyRecord.noted(
                                noted,
                                report.plan(),
                                PlanDeputy.Act.report(
                                        report.at(),
                                        issue,
                                        report.finding().name(),
                                        report.stopped() ? "STOPPED" : "PERSON_ASKED"));
            }
        }
        return noted;
    }

    /**
     * The report a write was made for: one it changes, or one whose stop it tells of.
     *
     * @param before the record before the write
     * @param after the record as written
     * @return the report, or null for a write of anything else
     */
    static @Nullable ReportedTask acted(final Snapshot before, final Snapshot after) {
        return after.reported().entrySet().stream()
                .filter(
                        each -> {
                            final String id = each.getKey();
                            return !each.getValue().equals(before.reported().get(id))
                                    || each.getValue().stage() == Stage.STOPPING
                                            && !java.util.Objects.equals(
                                                    offer(before, id), offer(after, id));
                        })
                .map(Map.Entry::getValue)
                .findFirst()
                .orElse(null);
    }

    /**
     * The record with each report of the write under the revision of the first event it got.
     *
     * @param after the record as written
     * @param plans the plans before the write, by id
     * @param made the write's events by plan, in the order the record numbers them
     * @return the record
     */
    static Snapshot numbered(
            final Snapshot after,
            final Map<String, Plan> plans,
            final Map<String, List<PlanEvent>> made) {
        if (after.reported().values().stream().allMatch(report -> report.revision() > 0)) {
            return after;
        }
        final Map<String, ReportedTask> reported = new LinkedHashMap<>(after.reported());
        reported.replaceAll(
                (offer, report) -> {
                    final List<PlanEvent> events = made.getOrDefault(report.plan(), List.of());
                    final @Nullable Plan plan = plans.get(report.plan());
                    final long base = plan == null ? 0 : plan.revision();
                    for (int at = 0; at < events.size(); at++) {
                        if (tells(events.get(at), offer, report)) {
                            return report.told(base + at + 1);
                        }
                    }
                    return report;
                });
        return reported.equals(after.reported()) ? after : after.withReported(reported);
    }

    private static boolean tells(
            final PlanEvent event, final String offer, final ReportedTask report) {
        return event.kind() == EventKind.TASK_STOPPED && event.subject().equals(offer)
                || event.kind() == EventKind.ATTENTION_RAISED
                        && report.issues().contains(event.subject());
    }

    /**
     * The report an issue asks the person for now.
     *
     * @param work the work record
     * @param run the issue's run
     * @param issue the issue
     * @param progress where the issue stands
     * @return the newest report of a task of the run that works on it, or null when the issue asks
     *     for nothing or for something else
     */
    public static @Nullable ReportedTask asking(
            final Snapshot work,
            final Run run,
            final String issue,
            final NextStep.Progress progress) {
        if (!progress.needsYou() || !progress.reason().equals(STOPPED_ON_REPORT)) {
            return null;
        }
        @Nullable ReportedTask newest = null;
        for (final Offer offer : run.offers()) {
            final @Nullable ReportedTask report = work.reported().get(offer.id());
            if (report != null
                    && offer.binding().issues().contains(issue)
                    && (newest == null || !report.at().isBefore(newest.at()))) {
                newest = report;
            }
        }
        return newest;
    }

    /**
     * What another record holds of the task a report is of.
     *
     * @param work the record
     * @param report the report
     * @return its report of the same task, or null for none
     */
    public static @Nullable ReportedTask of(final Snapshot work, final ReportedTask report) {
        return work.reported().values().stream()
                .filter(
                        other ->
                                other.plan().equals(report.plan())
                                        && other.task().equals(report.task())
                                        && other.at().equals(report.at()))
                .findFirst()
                .orElse(null);
    }

    /**
     * How many tasks of a plan its deputy's reports stopped within the hour or are still stopping,
     * however long ago that was asked, since Porelo may yet do it.
     */
    static long stops(final Snapshot work, final String plan, final Instant now) {
        return work.reported().values().stream()
                .filter(report -> report.plan().equals(plan))
                .filter(
                        report ->
                                report.stage() == Stage.STOPPING
                                        || report.stage() == Stage.STOPPED && recent(report, now))
                .count();
    }

    /** The reports still needed: those of the last hour, those that stop and those that ask. */
    static Map<String, ReportedTask> kept(final Snapshot work, final Instant now) {
        final Map<String, ReportedTask> kept = new LinkedHashMap<>();
        work.reported()
                .forEach(
                        (id, report) -> {
                            if (report.stage() == Stage.STOPPING
                                    || recent(report, now)
                                    || asks(work, id)) {
                                kept.put(id, report);
                            }
                        });
        return kept;
    }

    private static boolean recent(final ReportedTask report, final Instant now) {
        return report.at().plus(HOUR).isAfter(now);
    }

    private static boolean asks(final Snapshot work, final String id) {
        final @Nullable Run run = runOf(work, id);
        final @Nullable Offer offer = run == null ? null : offer(run, id);
        return run != null
                && offer != null
                && offer.binding().issues().stream()
                        .map(run.issues()::get)
                        .anyMatch(
                                progress ->
                                        progress != null
                                                && progress.needsYou()
                                                && progress.reason().equals(STOPPED_ON_REPORT));
    }

    /**
     * Whether an issue's stopped reading is what holds its work. Where the deputy's report of its
     * task asks in its place, a Start may pass over that.
     */
    static boolean readingStopped(final NextStep.Progress progress) {
        return progress.rounds().stopped()
                && !(progress.needsYou() && progress.reason().equals(STOPPED_ON_REPORT));
    }

    /** The run that holds an offer, or null for none. */
    static @Nullable Run runOf(final Snapshot work, final String offer) {
        return work.runs().values().stream()
                .filter(run -> offer(run, offer) != null)
                .findFirst()
                .orElse(null);
    }

    static @Nullable Offer offer(final Run run, final String id) {
        return run.offers().stream()
                .filter(offer -> offer.id().equals(id))
                .findFirst()
                .orElse(null);
    }

    private static @Nullable Offer offer(final Snapshot work, final String id) {
        final @Nullable Run run = runOf(work, id);
        return run == null ? null : offer(run, id);
    }
}
