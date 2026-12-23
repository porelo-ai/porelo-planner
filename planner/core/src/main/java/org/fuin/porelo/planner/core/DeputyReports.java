package org.fuin.porelo.planner.core;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import org.fuin.porelo.planner.core.deputy.LiveDeputy;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.plan.PlanState;
import org.fuin.porelo.planner.core.plan.Reason;
import org.fuin.porelo.planner.core.watch.PlanWatch;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.PendingSave;
import org.fuin.porelo.planner.core.work.PlanIds;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.ReportedTask;
import org.fuin.porelo.planner.core.work.ReportedTask.Finding;
import org.fuin.porelo.planner.core.work.ReportedTask.Stage;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.RunKeys;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.StartRefusal;
import org.fuin.porelo.planner.store.StoreException;
import org.jspecify.annotations.Nullable;

/**
 * Takes a deputy's report of a task of its plan. Who calls, how the task stands, what the watch
 * confirms and how many stops the hour still has are judged in one hold of the work record, which
 * notes the stop before Porelo is asked for it, so two reports at once never pass the bound
 * together and a stop cut off by a restart is taken up again.
 */
public final class DeputyReports {

    /** Judges a call against the work record in the hold that writes. */
    @FunctionalInterface
    public interface Caller {

        /**
         * Judges the call.
         *
         * @param work the work record
         * @return the deputy's task
         * @throws WorkRefusal when the task may not report in the plan
         */
        TaskRole judge(Snapshot work);
    }

    /**
     * A report as the deputy gives it.
     *
     * @param plan the plan's id
     * @param task the task's name
     * @param finding what was found
     * @param rule the broken rule's name, or null for any other finding
     * @param reason why, one line
     * @param seen the task's mark the deputy saw
     */
    public record Asked(
            String plan,
            String task,
            Finding finding,
            @Nullable String rule,
            String reason,
            String seen) {}

    /**
     * What a report led to.
     *
     * @param stopped whether the task was stopped; else the person is asked
     * @param revision the plan's revision that first told of it
     */
    public record Given(boolean stopped, long revision) {}

    /** How often a report waits for a save in flight before it asks the deputy to come again. */
    private static final int FLIGHTS = 3;

    private final ProjectRules rules;
    private final WorkRun.Record record;
    private final RunSaves saves;
    private final Clock clock;
    private final @Nullable PlanRecording recording;
    private final BiConsumer<String, Report> events;

    /** Held while Porelo is asked to stop a task, so no two callers ask for one stop. */
    private final ReentrantLock stopping = new ReentrantLock();

    DeputyReports(
            final ProjectRules rules,
            final WorkRun.Record record,
            final RunSaves saves,
            final Clock clock,
            final @Nullable PlanRecording recording,
            final BiConsumer<String, Report> events) {
        this.rules = rules;
        this.record = record;
        this.saves = saves;
        this.clock = clock;
        this.recording = recording;
        this.events = events;
    }

    /**
     * Takes a report once; the same report of the same deputy answers what the first one did and
     * stops nothing again.
     *
     * @param project the project's name
     * @param asked the report
     * @param caller judges who reports
     * @param live tells whether the plan's deputy lives
     * @param watch what the plan's watch saw right before
     * @param held whether the plan starts nothing now
     * @param stops stops a task through Porelo; asked outside every hold of the record
     * @return what it led to
     * @throws WorkRefusal when the report is refused, no task then being stopped
     * @throws StoreException.Busy while it is not known whether the plan is held
     */
    public Given report(
            final String project,
            final Asked asked,
            final Caller caller,
            final LiveDeputy live,
            final PlanWatch watch,
            final DeputyAnswers.Hold held,
            final RunStops stops) {
        try {
            new Reason(asked.finding().name(), asked.reason());
        } catch (final IllegalArgumentException notALine) {
            throw WorkRefusal.invalidSettings("The reason is one line of 1 to 400 characters.");
        }
        final Noted noted = landed(project, () -> noted(project, asked, caller, live, watch, held));
        final String offer = noted.offer();
        final @Nullable WorkRefusal nothing =
                settle(project, offer, asked.task(), stops, noted.written());
        if (nothing != null) {
            throw nothing;
        }
        return landed(project, () -> given(asked, offer));
    }

    /**
     * Goes on with the stops a report asked for and Porelo has not settled, those cut off by a
     * restart too.
     *
     * @param project the project's name
     * @param stops stops a task through Porelo
     * @return whether one is still owed, so that it is asked for again
     */
    public boolean resume(final String project, final RunStops stops) {
        boolean owed = false;
        for (final Map.Entry<String, ReportedTask> each : record.latest().reported().entrySet()) {
            if (each.getValue().stage() != Stage.STOPPING) {
                continue;
            }
            try {
                settle(project, each.getKey(), each.getValue().task(), stops, false);
            } catch (final WorkRefusal later) {
                // The other tasks of the project are followed all the same; it is asked for again.
            }
            owed |= stopping(each.getKey());
        }
        return owed;
    }

    private boolean stopping(final String offer) {
        final @Nullable ReportedTask report = record.standing().reported().get(offer);
        return report != null && report.stage() == Stage.STOPPING;
    }

    /** One step under the record's lock. */
    private interface Step<T> {
        /** Runs the step. */
        T run() throws InFlight;
    }

    /** A step found a save in flight, which it must not write over. */
    private static final class InFlight extends Exception {
        private static final long serialVersionUID = 1L;

        private final String save;

        InFlight(final String save) {
            super(save, null, false, false);
            this.save = save;
        }
    }

    /** Runs a step once the run's save in flight has landed. */
    private <T> T landed(final String project, final Step<T> step) {
        for (int flight = 0; flight < FLIGHTS; flight++) {
            try {
                return step.run();
            } catch (final InFlight flying) {
                record.awaitEnded(flying.save);
            }
        }
        throw WorkRefusal.recordUnavailable(
                project, "A save of the task's run is still in flight; try again.");
    }

    /** What one hold leaves behind: a value, or the save it has to wait for. */
    private record Held<T>(@Nullable T value, @Nullable String flying) {

        T whole() throws InFlight {
            if (flying != null) {
                throw new InFlight(flying);
            }
            return Objects.requireNonNull(value);
        }
    }

    /**
     * The report a call stands for.
     *
     * @param offer the offer of the task reported
     * @param written whether this call wrote it; else its stop may have been asked for before
     */
    private record Noted(String offer, boolean written) {}

    /** Judges the report and notes what follows from it. */
    private Noted noted(
            final String project,
            final Asked asked,
            final Caller caller,
            final LiveDeputy live,
            final PlanWatch watch,
            final DeputyAnswers.Hold held)
            throws InFlight {
        final Held<Noted> done =
                saves.locked(
                        session -> {
                            final Snapshot work = saves.read(session);
                            final TaskRole deputy = caller.judge(work);
                            if (!live.lives(work, asked.plan(), rules.current().deputy())) {
                                throw WorkRefusal.notThisPlan(asked.plan());
                            }
                            final Plans plans = plans(project, asked.plan());
                            final @Nullable Plan plan = plans.current(work);
                            if (plan == null || plan.state() == PlanState.DRAFT) {
                                throw WorkRefusal.noPlan(project, "The project has no such plan.");
                            }
                            final @Nullable String before = repeated(work, asked, deputy);
                            if (before != null) {
                                return new Held<>(new Noted(before, false), null);
                            }
                            final Instant now = clock.instant();
                            if (!plan.running() || !now.isBefore(plan.bounds().end())) {
                                throw WorkRefusal.planNotRunning(asked.plan(), "ENDED");
                            }
                            if (held == DeputyAnswers.Hold.HELD) {
                                throw WorkRefusal.planNotRunning(asked.plan(), "HELD");
                            }
                            if (held == DeputyAnswers.Hold.UNKNOWN) {
                                throw new StoreException.Busy(project);
                            }
                            final Run run = atWork(work, asked);
                            final Offer offer = working(run, asked.task());
                            final @Nullable ReportedTask standing = work.reported().get(offer.id());
                            if (standing != null && standing.stage() == Stage.STOPPING) {
                                // Its stop is asked for already, whatever this report adds.
                                return new Held<>(new Noted(offer.id(), false), null);
                            }
                            final PlanWatch.@Nullable Task seen = seen(watch, offer, asked.task());
                            if (run.stopped()
                                    || run.halted()
                                    || seen == null
                                    || !seen.mark().equals(asked.seen())) {
                                throw WorkRefusal.taskMoved(
                                        asked.task(),
                                        offer.status(),
                                        maker(plans, offer),
                                        plan.revision());
                            }
                            final PlanWatch.@Nullable Finding found = confirmed(watch, asked);
                            final @Nullable PendingSave pending = run.pending();
                            if (pending != null) {
                                return new Held<>(null, pending.id());
                            }
                            final boolean stop =
                                    ReportedTasks.stops(work, asked.plan(), now)
                                            < rules.current().watch().stopsPerHour();
                            final Map<String, ReportedTask> reported =
                                    new LinkedHashMap<>(ReportedTasks.kept(work, now));
                            reported.put(
                                    offer.id(),
                                    new ReportedTask(
                                            asked.plan(),
                                            asked.task(),
                                            offer.binding().issues(),
                                            deputy.role().name(),
                                            deputy.offer(),
                                            asked.seen(),
                                            asked.finding(),
                                            found == null ? null : found.measured(),
                                            found == null ? null : found.bound(),
                                            asked.rule(),
                                            asked.reason(),
                                            now,
                                            stop ? Stage.STOPPING : Stage.PERSON_ASKED,
                                            0));
                            final Snapshot written =
                                    stop
                                            ? work.withGeneration(work.generation() + 1)
                                            : RunSaves.replace(work, asking(run, offer));
                            session.write(written.withReported(reported));
                            return new Held<>(new Noted(offer.id(), true), null);
                        });
        return done.whole();
    }

    private Plans plans(final String project, final String plan) {
        if (recording == null || !PlanIds.valid(plan)) {
            throw WorkRefusal.noPlan(project, "The project has no such plan.");
        }
        return recording.plans(plan);
    }

    /** The offer whose standing report this one repeats, or null for a new report. */
    private static @Nullable String repeated(
            final Snapshot work, final Asked asked, final TaskRole deputy) {
        return work.reported().entrySet().stream()
                .filter(
                        each -> {
                            final ReportedTask report = each.getValue();
                            return report.plan().equals(asked.plan())
                                    && report.task().equals(asked.task())
                                    && report.by().equals(deputy.offer())
                                    && report.mark().equals(asked.seen())
                                    && report.finding() == asked.finding()
                                    && Objects.equals(report.rule(), asked.rule());
                        })
                .map(Map.Entry::getKey)
                .findFirst()
                .orElse(null);
    }

    /** The plan's run whose task of that name is at work; a deputy is none of its tasks. */
    private static Run atWork(final Snapshot work, final Asked asked) {
        return work.runs().values().stream()
                .filter(run -> asked.plan().equals(run.plan()))
                .filter(run -> run.offers().stream().anyMatch(o -> works(o, asked.task())))
                .findFirst()
                .orElseThrow(() -> WorkRefusal.noSuchTask(asked.task()));
    }

    private static Offer working(final Run run, final String task) {
        return run.offers().stream().filter(o -> works(o, task)).findFirst().orElseThrow();
    }

    private static boolean works(final Offer offer, final String task) {
        return offer.status().equals("STARTED")
                && task.equals(offer.task())
                && !offer.binding().role().holds(Role.Right.DECIDE);
    }

    /**
     * The task as the watch saw it, or null when it saw it work for another offer or not at all.
     */
    private static PlanWatch.@Nullable Task seen(
            final PlanWatch watch, final Offer offer, final String task) {
        return watch.tasks().stream()
                .filter(each -> each.task().equals(task))
                .filter(each -> each.mark().startsWith(offer.id() + "."))
                .findFirst()
                .orElse(null);
    }

    /**
     * What the watch measured for the finding reported.
     *
     * @return the finding, or null for a broken rule, which no watch measures
     */
    private PlanWatch.@Nullable Finding confirmed(final PlanWatch watch, final Asked asked) {
        if (asked.finding() == Finding.RULE_BROKEN) {
            if (asked.rule() == null || !rules.current().rules().containsKey(asked.rule())) {
                throw WorkRefusal.invalidSettings("The project has no work rule of this name.");
            }
            return null;
        }
        return watch.findings().stream()
                .filter(found -> asked.task().equals(found.task()))
                .filter(found -> found.finding().name().equals(asked.finding().name()))
                .findFirst()
                .orElseThrow(
                        () -> WorkRefusal.reportNotConfirmed(asked.task(), asked.finding().name()));
    }

    /**
     * The run with the issues of an offer asking the person for a report. An issue that asks what
     * no Start may pass over goes on asking that.
     */
    private static Run asking(final Run run, final Offer offer) {
        final Draft draft = new Draft(run);
        offer.binding()
                .issues()
                .forEach(
                        id ->
                                draft.progress.computeIfPresent(
                                        id,
                                        (issue, progress) ->
                                                progress.needsYou()
                                                                && !WorkRun.PASSABLE.contains(
                                                                        progress.reason())
                                                        ? progress
                                                        : progress.attention(
                                                                ReportedTasks.STOPPED_ON_REPORT)));
        return draft.freeze();
    }

    /** Who made the last change of an offer the plan's log keeps. */
    private static String maker(final Plans plans, final Offer offer) {
        final List<PlanEvent> kept = new ArrayList<>(plans.kept());
        java.util.Collections.reverse(kept);
        return kept.stream()
                .filter(
                        event ->
                                event.subject().equals(offer.id())
                                        || offer.binding().issues().contains(event.subject()))
                .map(event -> event.maker().kind())
                .findFirst()
                .orElse(Maker.Kind.PLANNER)
                .name();
    }

    /**
     * Asks Porelo for the stop a report noted and records what became of it; a report whose stop is
     * settled is left as it is.
     *
     * @param first whether this call wrote the report, so a task found ended was not stopped by it
     * @return why nothing was stopped, or null
     */
    private @Nullable WorkRefusal settle(
            final String project,
            final String id,
            final String task,
            final RunStops stops,
            final boolean first) {
        if (!stopping(id)) {
            // Settled, so nobody waits for another task's stop.
            return null;
        }
        stopping.lock();
        try {
            final Snapshot work = record.standing();
            final @Nullable ReportedTask report = work.reported().get(id);
            final @Nullable Run run = ReportedTasks.runOf(work, id);
            final @Nullable Offer offer = run == null ? null : ReportedTasks.offer(run, id);
            if (report == null
                    || report.stage() != Stage.STOPPING
                    || run == null
                    || offer == null
                    || !offer.status().equals("STARTED")) {
                return null;
            }
            // A stop that was asked for before is Porelo's to tell of, by the task's record.
            final @Nullable StartRefusal pending = offer.startRefusal();
            final boolean asked =
                    !first || pending != null && pending.name().equals(WorkRun.STOP_PENDING);
            final RunStops.Outcome outcome = stops.stop(project, id, offer.containerId());
            switch (outcome.kind()) {
                case STOPPED -> ended(task, offer);
                case HAD_ENDED -> {
                    if (!asked) {
                        dropped(project, id);
                        return WorkRefusal.noSuchTask(task);
                    }
                }
                case NO_TASK -> {
                    if (!asked) {
                        dropped(project, id);
                        return WorkRefusal.noSuchTask(task);
                    }
                    ended(task, offer);
                }
                case OTHER_TASK -> {
                    dropped(project, id);
                    return WorkRefusal.noSuchTask(task);
                }
                case HOLDS_WORK -> {
                    unstopped(project, run, id, WorkRun.HOLDS_WORK, outcome.detail());
                    changed(project, id, each -> each.reached(Stage.HELD));
                }
                case UNREAD, LOOK_AGAIN ->
                        unstopped(
                                project,
                                run,
                                id,
                                WorkRun.STOP_PENDING,
                                "Porelo has not answered the stop of this task yet; the planner"
                                        + " asks again.");
            }
            return null;
        } finally {
            stopping.unlock();
        }
    }

    /** Tells of the stop as the task's record will, so the follower's own word finds it told. */
    private void ended(final String task, final Offer offer) {
        events.accept(
                task,
                new Report(
                        offer.id(),
                        Event.STOPPED,
                        Objects.requireNonNull(offer.containerId()),
                        Objects.requireNonNull(offer.machine()),
                        null));
    }

    private void unstopped(
            final String project,
            final Run run,
            final String offer,
            final String name,
            final String detail) {
        final String key = RunKeys.of(run);
        landed(
                project,
                () -> {
                    final @Nullable Run now = record.standing().runs().get(key);
                    final @Nullable PendingSave pending = now == null ? null : now.pending();
                    if (pending != null) {
                        throw new InFlight(pending.id());
                    }
                    saves.stopHeld(key, offer, name, detail);
                    return Boolean.TRUE;
                });
    }

    /** Takes a report back that stopped nothing, so it counts for no bound. */
    private void dropped(final String project, final String offer) {
        changed(project, offer, report -> null);
    }

    /** One change of a standing report. */
    private interface Change {
        /** Gives the report as it stands from now on, or null for none. */
        @Nullable ReportedTask of(ReportedTask report);
    }

    private void changed(final String project, final String offer, final Change change) {
        landed(
                project,
                () ->
                        saves.locked(
                                session -> {
                                    changed(session, saves.read(session), offer, change);
                                    return Boolean.TRUE;
                                }));
    }

    private static void changed(
            final WorkRun.Session session,
            final Snapshot work,
            final String offer,
            final Change change) {
        final @Nullable ReportedTask report = work.reported().get(offer);
        final @Nullable ReportedTask now = report == null ? null : change.of(report);
        if (Objects.equals(report, now)) {
            return;
        }
        final Map<String, ReportedTask> reported = new LinkedHashMap<>(work.reported());
        if (now == null) {
            reported.remove(offer);
        } else {
            reported.put(offer, now);
        }
        session.write(work.withGeneration(work.generation() + 1).withReported(reported));
    }

    /**
     * What became of a report, under the revision that first told of it: where the issue asked for
     * the same before, no event told of it, and the plan's own revision stands for it.
     */
    private Given given(final Asked asked, final String offer) {
        return saves.locked(
                session -> {
                    final Snapshot work = saves.read(session);
                    final @Nullable ReportedTask report = work.reported().get(offer);
                    if (report == null) {
                        // The task ended by itself, or the person stopped it, before Porelo did.
                        throw WorkRefusal.noSuchTask(asked.task());
                    }
                    if (report.revision() > 0) {
                        return new Given(report.stopped(), report.revision());
                    }
                    final @Nullable Plan plan =
                            Objects.requireNonNull(recording).plans(asked.plan()).current(work);
                    final long now = plan == null ? 1 : Math.max(1, plan.revision());
                    changed(session, work, offer, each -> each.told(now));
                    return new Given(report.stopped(), now);
                });
    }
}
