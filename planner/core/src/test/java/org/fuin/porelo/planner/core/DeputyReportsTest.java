package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.fuin.porelo.planner.core.DeputyReports.Asked;
import org.fuin.porelo.planner.core.DeputyReports.Given;
import org.fuin.porelo.planner.core.plan.EventKind;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.plan.PlanMakers;
import org.fuin.porelo.planner.core.plan.PlanRules;
import org.fuin.porelo.planner.core.plan.PlanSchedule;
import org.fuin.porelo.planner.core.plan.PlanSetup;
import org.fuin.porelo.planner.core.porelo.TaskLookup;
import org.fuin.porelo.planner.core.porelo.TaskLookup.Found;
import org.fuin.porelo.planner.core.porelo.TaskLookup.State;
import org.fuin.porelo.planner.core.porelo.TaskStops;
import org.fuin.porelo.planner.core.watch.LastSigns;
import org.fuin.porelo.planner.core.watch.ObservedTime;
import org.fuin.porelo.planner.core.watch.PlanWatch;
import org.fuin.porelo.planner.core.watch.TaskSigns;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.PassOver;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.ReportedTask;
import org.fuin.porelo.planner.core.work.ReportedTask.Finding;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.RunKeys;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.Start;
import org.fuin.porelo.planner.core.work.StartRefusal;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.PlanStore;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** A deputy's report stops what the plan's watch confirms, and never more than that. */
class DeputyReportsTest extends WorkRunSupport {

    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

    private static final Role DEPUTY =
            new Role(
                    "deputy",
                    Role.End.HANDS_BACK_RESULT,
                    Role.Workspace.NONE,
                    false,
                    true,
                    List.of(Role.Right.REPORT, Role.Right.DECIDE));

    private static final String DEPUTY_A = "00000000-0000-4000-8000-0000000000da";

    private static final String DEPUTY_B = "00000000-0000-4000-8000-0000000000db";

    private Instant now = T0;

    private final Clock clock =
            new Clock() {
                @Override
                public ZoneId getZone() {
                    return ZoneOffset.UTC;
                }

                @Override
                public Clock withZone(final ZoneId zone) {
                    return this;
                }

                @Override
                public Instant instant() {
                    return now;
                }
            };

    private final Fixture f = new Fixture();

    private final TaskSigns signs = new TaskSigns(clock);

    private final ObservedTime observed = new ObservedTime(clock);

    private final LastSigns last =
            new LastSigns(
                    signs,
                    observed,
                    (container, after) -> new TaskReports.Page(List.of(), 0, false),
                    why -> {});

    private final FakePlanCodec codec = new FakePlanCodec();

    private final PlannedRecord record =
            new PlannedRecord(f.record, codec, clock, PlanStore.Retention.DEFAULT);

    private WorkRun work = started();

    /** The tasks Porelo was asked to stop, by container. */
    private final List<String> stopped = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** What Porelo answers a stop with. */
    private TaskStops.Outcome answer = new TaskStops.Outcome.Stopped();

    /** What Porelo's list and records say of a task before it is asked to stop. */
    private @Nullable Found found;

    /** What they say of it once it was asked to stop. */
    private @Nullable Found foundAfter;

    /** Runs as Porelo is asked to stop a task. */
    private Runnable onStop = () -> {};

    private final RunStops stops =
            new RunStops(
                    new TaskLookup() {
                        @Override
                        public Found byCallerKey(final String project, final String key) {
                            final Found other = stopped.isEmpty() ? found : foundAfter;
                            return other != null
                                    ? other
                                    : new Found.Task(
                                            Objects.requireNonNull(offer(key).containerId()),
                                            State.RUNNING);
                        }

                        @Override
                        public Map<String, Found> byCallerKeys(
                                final String project,
                                final java.util.Collection<String> keys,
                                final Instant since) {
                            throw new AssertionError("A report stops one task");
                        }
                    },
                    (project, container) -> {
                        stopped.add(container);
                        onStop.run();
                        return answer;
                    });

    @Test
    void aStalledTaskTheWatchConfirmsIsStoppedAndItsIssueAsksThePerson() {
        // Harm: a task that hangs goes on for hours though the deputy found it, or the person is
        // not told why it was stopped.
        planned(1);
        silent(61);

        final Given given = report(stalled(1));

        assertThat(given.stopped()).as("the task was stopped").isTrue();
        assertThat(stopped).as("the one task stopped").containsExactly("box-1");
        assertThat(offer(id(1)).status()).isEqualTo("STOPPED");
        assertThat(reason(1)).isEqualTo("STOPPED_ON_REPORT");
        final ReportedTask kept = kept(1);
        assertThat(kept.measured()).as("measured").isEqualTo(61);
        assertThat(kept.bound()).as("allowed").isEqualTo(60);
        final PlanEvent told = event(given.revision());
        assertThat(told.kind()).isEqualTo(EventKind.TASK_STOPPED);
        assertThat(told.maker()).isEqualTo(Maker.task("deputy", DEPUTY_A));
        assertThat(told.reason().text()).isEqualTo("No sign of work.");
        assertThat(told.change())
                .containsEntry("finding", "STALLED")
                .containsEntry("measured", "61")
                .containsEntry("bound", "60");
        assertThat(run().stopped()).as("the plan's run goes on").isFalse();
    }

    @Test
    void aReportOfAnotherPlansDeputyOrOfADeputyItselfStopsNothing() {
        // Harm: one plan's deputy stops the work of another plan, or takes its own watch away.
        planned(1);
        silent(61);

        assertThat(refused(stalled(1), DEPUTY_B)).isEqualTo("NotThisPlan");
        assertThat(
                        refused(
                                new Asked(
                                        "plan-1",
                                        "deputy-a",
                                        Finding.STALLED,
                                        null,
                                        "No sign of work.",
                                        DEPUTY_A + ".0.0"),
                                DEPUTY_A))
                .isEqualTo("NoSuchTask");
        assertThat(stopped).isEmpty();
        assertThat(f.record.value.reported()).isEmpty();
    }

    @Test
    void aReportTheWatchDoesNotConfirmStopsNothing() {
        // Harm: a deputy that is wrong stops a task that works, or one that waits for the person.
        planned(1);
        silent(59);
        assertThat(refused(stalled(1), DEPUTY_A)).as("in time").isEqualTo("ReportNotConfirmed");

        silent(60);
        signs.listed(List.of(row(1, true)));
        assertThat(refused(stalled(1), DEPUTY_A))
                .as("past its estimate, waiting at the gate")
                .isEqualTo("ReportNotConfirmed");

        assertThat(
                        refused(
                                new Asked(
                                        "plan-1",
                                        "alpha-1",
                                        Finding.ROUNDS_EXCEEDED,
                                        null,
                                        "x",
                                        mark(1)),
                                DEPUTY_A))
                .as("rounds left")
                .isEqualTo("ReportNotConfirmed");
        assertThat(stopped).isEmpty();
        assertThat(offer(id(1)).status()).isEqualTo("STARTED");
        assertThat(reason(1)).isEqualTo("NONE");
    }

    @Test
    void aReportOfATaskThatMovedOnSinceItWasSeenStopsNothing() {
        // Harm: a task is stopped for what an earlier start of it did.
        planned(1);
        silent(61);

        assertThat(
                        refused(
                                new Asked(
                                        "plan-1",
                                        "alpha-1",
                                        Finding.STALLED,
                                        null,
                                        "No sign of work.",
                                        id(1) + ".7.0"),
                                DEPUTY_A))
                .isEqualTo("ItemMoved");
        work.stop("ST1");
        assertThat(refused(stalled(1), DEPUTY_A)).as("the person stops it").isEqualTo("ItemMoved");
        assertThat(stopped).isEmpty();
    }

    @Test
    void theFourthReportWithinAnHourAsksThePersonAndLeavesTheTaskAtWork() {
        // Harm: a deputy gone wrong stops a whole plan, or the person takes a running task for a
        // stopped one.
        planned(4);
        silent(61);
        for (int task = 1; task <= 3; task++) {
            assertThat(report(stalled(task)).stopped()).as("stop " + task).isTrue();
        }

        final Given fourth = report(stalled(4));

        assertThat(fourth.stopped()).isFalse();
        assertThat(stopped).hasSize(3);
        assertThat(offer(id(4)).status()).isEqualTo("STARTED");
        assertThat(reason(4)).isEqualTo("STOPPED_ON_REPORT");
        assertThat(event(fourth.revision()).kind()).isEqualTo(EventKind.ATTENTION_RAISED);
        assertThat(event(fourth.revision()).subject()).isEqualTo("AA4");

        now = now.plus(Duration.ofHours(1));
        observed.seen();
        assertThat(report(broken(4, "Building")).stopped()).as("an hour later").isTrue();
    }

    @Test
    void theSameReportSentAgainStopsOnceAndAnswersTheSameRevision() {
        // Harm: a lost answer makes the deputy use up the hour's stops for one task.
        planned(4);
        silent(61);
        final Given first = report(stalled(1));
        assertThat(report(stalled(1))).as("of a stopped task").isEqualTo(first);
        report(stalled(2));
        report(stalled(3));
        final Given asked = report(stalled(4));
        assertThat(report(stalled(4))).as("of a task past the bound").isEqualTo(asked);
        assertThat(stopped).containsExactly("box-1", "box-2", "box-3");
    }

    @Test
    void twoReportsAtOnceAtTheLastStopOfTheHourStopOneTask() throws Exception {
        // Harm: two reports each see one stop left and stop two tasks.
        planned(4);
        silent(61);
        report(stalled(1));
        report(stalled(2));
        final CountDownLatch asked = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);
        onStop =
                () -> {
                    asked.countDown();
                    try {
                        assertThat(go.await(20, TimeUnit.SECONDS)).isTrue();
                    } catch (final InterruptedException e) {
                        throw new AssertionError(e);
                    }
                };
        final CompletableFuture<Given> third =
                CompletableFuture.supplyAsync(() -> report(stalled(3)));
        assertThat(asked.await(20, TimeUnit.SECONDS)).isTrue();
        final CompletableFuture<Given> fourth =
                CompletableFuture.supplyAsync(() -> report(stalled(4)));
        final Given answered;
        try {
            // It is answered while the third's stop still waits for Porelo.
            answered = fourth.get(20, TimeUnit.SECONDS);
        } finally {
            go.countDown();
        }
        assertThat(answered.stopped()).as("the fourth").isFalse();
        assertThat(third.get(20, TimeUnit.SECONDS).stopped()).as("the third").isTrue();
        assertThat(stopped).hasSize(3);
    }

    @Test
    void theFollowersStoppedNeverOverwritesTheReportAlsoAfterARestart() {
        // Harm: the person reads "stopped" and never learns that the deputy had found something.
        planned(1);
        silent(61);
        report(stalled(1));
        followed(1);
        assertThat(reason(1)).as("told again").isEqualTo("STOPPED_ON_REPORT");

        work = started();
        followed(1);
        assertThat(reason(1)).as("told again after a restart").isEqualTo("STOPPED_ON_REPORT");
        assertThat(kept(1).measured()).isEqualTo(61);
    }

    @Test
    void aStopCutOffBeforePoreloWasAskedIsAskedForAfterTheRestart() {
        // Harm: a report the planner took is forgotten, and the task hangs on.
        planned(1);
        silent(61);
        onStop =
                () -> {
                    throw new Cut();
                };
        catchThrowableOfType(Cut.class, () -> report(stalled(1)));
        assertThat(offer(id(1)).status()).isEqualTo("STARTED");
        stopped.clear();
        onStop = () -> {};

        work = started();
        work.deputyReports().resume("example", stops);

        assertThat(stopped).containsExactly("box-1");
        assertThat(reason(1)).isEqualTo("STOPPED_ON_REPORT");
        assertThat(kept(1).stopped()).isTrue();
        assertThat(ReportedTasks.stops(f.record.value, "plan-1", now)).as("counted").isOne();
    }

    @Test
    void aStopPoreloDidBeforeTheRestartIsTheReportsOnceItsEndIsTold() {
        // Harm: the planner stops between Porelo's stop and its note, and the person is told of a
        // stop nobody asked for.
        planned(1);
        silent(61);
        onStop =
                () -> {
                    throw new Cut();
                };
        catchThrowableOfType(Cut.class, () -> report(stalled(1)));
        onStop = () -> {};
        answer = new TaskStops.Outcome.NothingToStop();
        foundAfter = new Found.Task("box-1", State.ENDED);

        work = started();
        work.deputyReports().resume("example", stops);
        followed(1);

        assertThat(reason(1)).isEqualTo("STOPPED_ON_REPORT");
        assertThat(kept(1).stopped()).isTrue();
    }

    @Test
    void aTaskThatHoldsWorkIsNotStoppedAndAsksAsATaskHeldFromAStopDoes() {
        // Harm: work that never reached the gate is lost, or told as stopped while it goes on.
        planned(1);
        silent(61);
        answer = new TaskStops.Outcome.HoldsWork("2 commits never reached the gate");

        final Given given = report(stalled(1));

        assertThat(given.stopped()).isFalse();
        assertThat(reason(1)).isEqualTo(WorkRun.STOP_HELD);
        assertThat(refusal(1).name()).isEqualTo(WorkRun.HOLDS_WORK);
        assertThat(offer(id(1)).status()).isEqualTo("STARTED");
        assertThat(ReportedTasks.stops(f.record.value, "plan-1", now))
                .as("no stop of the hour is used")
                .isZero();
    }

    @Test
    void anUnreadAnswerIsAPendingStopThatIsAskedForAgain() {
        // Harm: a stop Porelo never confirmed is told as done, or never asked for again.
        planned(1);
        silent(61);
        answer = new TaskStops.Outcome.NoAnswer();

        final Given given = report(stalled(1));

        assertThat(given.stopped()).isFalse();
        assertThat(reason(1)).isEqualTo(WorkRun.STOP_HELD);
        assertThat(refusal(1).name()).isEqualTo(WorkRun.STOP_PENDING);

        answer = new TaskStops.Outcome.Stopped();
        work.deputyReports().resume("example", stops);
        assertThat(reason(1)).isEqualTo("STOPPED_ON_REPORT");
        assertThat(report(stalled(1)))
                .as("the same report again")
                .isEqualTo(new Given(true, given.revision()));
    }

    @Test
    void aTaskThatEndedByItselfWasNotStoppedByTheReport() {
        // Harm: a task that finished its work is told as stopped by the deputy.
        planned(1);
        silent(61);
        answer = new TaskStops.Outcome.NothingToStop();
        foundAfter = new Found.Task("box-1", State.ENDED);
        assertThat(refused(stalled(1), DEPUTY_A)).as("ended").isEqualTo("NoSuchTask");
        stopped.clear();
        found = new Found.NotFound();
        assertThat(refused(stalled(1), DEPUTY_A)).as("not there").isEqualTo("NoSuchTask");
        found = new Found.Task("another-box", State.RUNNING);
        assertThat(refused(stalled(1), DEPUTY_A)).as("another's").isEqualTo("NoSuchTask");

        assertThat(stopped).as("no other task is stopped").isEmpty();
        assertThat(f.record.value.reported()).as("nothing counted").isEmpty();
        followed(1);
        assertThat(reason(1)).as("a stop that is not the report's").isEqualTo("STOPPED");
    }

    @Test
    void aBrokenRuleNeedsAKnownRulesNameAndCountsAsAStop() {
        // Harm: a deputy stops tasks without bound by naming a rule nobody wrote.
        planned(4);
        silent(5);
        assertThat(refused(broken(1, "echo marker"), DEPUTY_A)).isEqualTo("InvalidSettings");
        assertThat(stopped).isEmpty();

        for (int task = 1; task <= 3; task++) {
            assertThat(report(broken(task, "Building")).stopped()).as("stop " + task).isTrue();
        }
        assertThat(kept(1).rule()).isEqualTo("Building");
        assertThat(kept(1).measured()).isNull();
        assertThat(report(broken(4, "Building")).stopped()).as("the fourth").isFalse();
    }

    @Test
    void aHeldOrEndedPlanTakesNoReport() {
        // Harm: a plan the person holds still loses its tasks to its deputy.
        planned(1);
        silent(61);
        final PlanWatch watch = watch();
        assertThat(
                        catchThrowableOfType(
                                        WorkRefusal.class,
                                        () ->
                                                work.deputyReports()
                                                        .report(
                                                                "example",
                                                                stalled(1),
                                                                caller("plan-1", DEPUTY_A),
                                                                watch,
                                                                true,
                                                                stops))
                                .name())
                .isEqualTo("PlanNotRunning");
        now = now.plus(Duration.ofDays(400));
        assertThat(refused(stalled(1), DEPUTY_A)).as("ended").isEqualTo("PlanNotRunning");
        assertThat(stopped).isEmpty();
    }

    @Test
    void aStartPassesOverAStoppedReportAndNeverOverATaskStillAtWork() {
        // Harm: the person cannot start stopped work again, or a second task joins a running one.
        planned(1);
        silent(61);
        report(stalled(1));
        again(1);
        assertThat(run().id()).as("a new run").isNotEqualTo("reported");

        final DeputyReportsTest other = new DeputyReportsTest();
        other.planned(4);
        other.silent(61);
        for (final int task : new int[] {2, 3, 4, 1}) {
            other.report(other.stalled(task));
        }
        assertThat(catchThrowableOfType(WorkRefusal.class, () -> other.again(1)))
                .as("the fourth reported still runs")
                .isNotNull();
        assertThat(other.offer(id(1)).status()).isEqualTo("STARTED");
    }

    /** The planner stopped, which nothing on the way catches. */
    private static final class Cut extends Error {
        private static final long serialVersionUID = 1L;
    }

    /** The planner as a start of it opens the record. */
    private WorkRun started() {
        final PlanSetup setup =
                new PlanSetup(
                        codec,
                        new PlanSchedule(f.store::board, Map::of),
                        new PlanMakers() {
                            @Override
                            public Maker maker(final Snapshot of, final String story) {
                                return maker(of);
                            }

                            @Override
                            public Maker maker(final Snapshot of) {
                                return Maker.PLANNER;
                            }
                        },
                        () -> PlanRules.DEFAULT,
                        () -> "plan-1",
                        f.told::add,
                        "host-1");
        return new WorkRun(f.store, f.store.rules, record, clock, f.told::add, f.queue, setup);
    }

    /** Plan-1 with so many tasks at work and its deputy, beside plan-2 with its own. */
    private void planned(final int tasks) {
        f.store.mark("ST1", "host-1/plan-1");
        work.order(
                "ST1",
                "Building",
                new WorkOrder.Decision("AGENT", Basis.of(f.store.board()), null, "", 1, null),
                Start.into("plan-1"));
        final Run ordered = f.record.value.runs().values().iterator().next();
        final Offer pattern = ordered.offers().getFirst();
        final List<Offer> offers = new ArrayList<>();
        final Map<String, NextStep.Progress> issues = new LinkedHashMap<>();
        final List<TaskSigns.Row> rows = new ArrayList<>();
        for (int task = 1; task <= tasks; task++) {
            offers.add(
                    offer(
                            pattern,
                            id(task),
                            pattern.binding().rule(),
                            List.of("AA" + task),
                            "alpha-" + task,
                            "box-" + task));
            issues.put("AA" + task, NextStep.Progress.start(3));
            rows.add(row(task, false));
        }
        final Run here = with(ordered, "reported", "ST1", "plan-1", offers, issues);
        final Run watching =
                with(
                        ordered,
                        "watching",
                        "ST2",
                        "plan-1",
                        List.of(deputy(pattern, DEPUTY_A, "deputy-a")),
                        Map.of());
        final Run other =
                with(
                        ordered,
                        "other",
                        "ST1",
                        "plan-2",
                        List.of(deputy(pattern, DEPUTY_B, "deputy-b")),
                        Map.of());
        f.record.value =
                f.record.value.withRuns(
                        f.record.value.generation(),
                        Map.of(
                                RunKeys.of(here), here,
                                RunKeys.of(watching), watching,
                                RunKeys.of(other), other));
        signs.listed(rows);
    }

    private static Offer deputy(final Offer pattern, final String id, final String task) {
        final WorkRule rule =
                new WorkRule(
                        List.of("Backlog"),
                        "Review",
                        null,
                        null,
                        WorkRule.Per.STORY,
                        List.of("AGENT"),
                        "Watch",
                        Map.of("agent", "model"),
                        Map.of(),
                        WorkRule.Result.ANALYSIS,
                        DEPUTY);
        return offer(pattern, id, rule, List.of(), task, task + "-box");
    }

    private static Offer offer(
            final Offer pattern,
            final String id,
            final WorkRule rule,
            final List<String> issues,
            final String task,
            final String container) {
        final NextStep.Binding binding = pattern.binding();
        return new Offer(
                id,
                pattern.arguments(),
                new NextStep.Binding(
                        binding.story(),
                        binding.repository(),
                        issues,
                        false,
                        binding.state(),
                        binding.mode(),
                        rule),
                "STARTED",
                task,
                container,
                "workstation",
                T0.toString(),
                null,
                "",
                List.of(),
                List.of(),
                null);
    }

    private static Run with(
            final Run run,
            final String id,
            final String story,
            final String plan,
            final List<Offer> offers,
            final Map<String, NextStep.Progress> issues) {
        return new Run(
                id,
                plan,
                story,
                run.to(),
                run.mode(),
                run.comment(),
                run.coordinator(),
                run.readingRounds(),
                run.issueReadingRounds(),
                run.repositories(),
                run.since(),
                offers,
                issues,
                false,
                false,
                null,
                Map.of(),
                List.of(),
                List.of());
    }

    private static TaskSigns.Row row(final int task, final boolean waits) {
        return new TaskSigns.Row("box-" + task, id(task), 0, 0, 0, waits);
    }

    private static String id(final int task) {
        return "00000000-0000-4000-8000-00000000000" + task;
    }

    /** The minutes pass with the planner looking once in each. */
    private void silent(final int minutes) {
        for (int minute = 0; minute < minutes; minute++) {
            now = now.plus(Duration.ofMinutes(1));
            observed.seen();
        }
    }

    private PlanWatch watch() {
        final Map<String, Double> estimates =
                Map.of("AA1", 20.0, "AA2", 20.0, "AA3", 20.0, "AA4", 20.0);
        return PlanWatch.of(
                "plan-1",
                f.record.value,
                estimates,
                WatchRules.BUILT_IN,
                DeputyRules.BUILT_IN,
                last,
                now);
    }

    private String mark(final int task) {
        return watch().tasks().stream()
                .filter(each -> each.task().equals("alpha-" + task))
                .map(PlanWatch.Task::mark)
                .findFirst()
                .orElse(id(task) + ".0.0");
    }

    private Asked stalled(final int task) {
        return new Asked(
                "plan-1", "alpha-" + task, Finding.STALLED, null, "No sign of work.", mark(task));
    }

    private Asked broken(final int task, final String rule) {
        return new Asked(
                "plan-1",
                "alpha-" + task,
                Finding.RULE_BROKEN,
                rule,
                "It changed another repository.",
                mark(task));
    }

    private static DeputyReports.Caller caller(final String plan, final String key) {
        final String task = key.equals(DEPUTY_A) ? "deputy-a" : "deputy-b";
        return of -> TaskRole.inPlan(of, task, key, plan, Role.Right.DECIDE);
    }

    private Given report(final Asked asked) {
        return report(asked, DEPUTY_A);
    }

    private Given report(final Asked asked, final String by) {
        return work.deputyReports()
                .report("example", asked, caller(asked.plan(), by), watch(), false, stops);
    }

    private String refused(final Asked asked, final String by) {
        final WorkRefusal refused =
                catchThrowableOfType(WorkRefusal.class, () -> report(asked, by));
        assertThat(refused).as("the report is refused").isNotNull();
        return refused.name();
    }

    /** The follower tells the end of a task as Porelo's record shows it. */
    private void followed(final int task) {
        work.report(
                "alpha-" + task,
                new Report(id(task), Event.STOPPED, "box-" + task, "workstation", (Ended) null));
    }

    /** Starts the story's work again over what an issue asks. */
    private void again(final int task) {
        final Run standing = run();
        work.order(
                "ST1",
                "Building",
                new WorkOrder.Decision("AGENT", Basis.of(f.store.board()), null, "", 1, null),
                new Start(
                        standing.id(),
                        new PassOver("AA" + task, "STOPPED_ON_REPORT", standing.id())));
    }

    private Run run() {
        return Objects.requireNonNull(f.record.value.runs().get(RunKeys.key("ST1", "plan-1")));
    }

    private Offer offer(final String id) {
        return run().offers().stream()
                .filter(offer -> offer.id().equals(id))
                .findFirst()
                .orElseThrow();
    }

    private String reason(final int task) {
        return Objects.requireNonNull(run().issues().get("AA" + task)).reason();
    }

    private StartRefusal refusal(final int task) {
        return Objects.requireNonNull(offer(id(task)).startRefusal());
    }

    private ReportedTask kept(final int task) {
        final ReportedTask kept = f.record.value.reported().get(id(task));
        assertThat(kept).as("the report kept of task " + task).isNotNull();
        return Objects.requireNonNull(kept);
    }

    private PlanEvent event(final long revision) {
        return Objects.requireNonNull(work.plans("plan-1")).kept().stream()
                .filter(event -> event.revision() == revision)
                .findFirst()
                .orElseThrow();
    }
}
