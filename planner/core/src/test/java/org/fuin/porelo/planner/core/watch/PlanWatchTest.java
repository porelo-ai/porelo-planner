package org.fuin.porelo.planner.core.watch;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.DeputyRules;
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.ReadingCycle;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.TaskReport;
import org.fuin.porelo.planner.core.TaskReports;
import org.fuin.porelo.planner.core.WatchRules;
import org.fuin.porelo.planner.core.WorkOrder;
import org.fuin.porelo.planner.core.WorkRule;
import org.fuin.porelo.planner.core.watch.PlanWatch.Finding;
import org.fuin.porelo.planner.core.watch.PlanWatch.Kind;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.RefusedStarts;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.RunKeys;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** The watch of a plan names what stands still, and never a task that works or waits. */
class PlanWatchTest {

    private static final String BUILD = "11111111-1111-4111-8111-111111111111";

    private static final String REWORK = "22222222-2222-4222-8222-222222222222";

    private static final Instant BEGIN = Instant.parse("2026-01-01T00:00:00Z");

    private static final Role AUTHOR =
            new Role(
                    "author",
                    Role.End.PUSHES_WORK,
                    Role.Workspace.OWN,
                    false,
                    true,
                    List.of(Role.Right.PUSH));

    private static final Role DEPUTY =
            new Role(
                    "deputy",
                    Role.End.HANDS_BACK_RESULT,
                    Role.Workspace.NONE,
                    false,
                    true,
                    List.of(Role.Right.REPORT, Role.Right.DECIDE));

    private static final Map<String, Double> TWENTY = Map.of("AA1", 20.0, "AA2", 20.0);

    private Instant now = BEGIN;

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

    private TaskSigns signs = new TaskSigns(clock);

    private ObservedTime observed = new ObservedTime(clock);

    /** When each report was made, the first numbered 1. */
    private final List<Instant> reports = new ArrayList<>();

    private boolean reportsAnswer = true;

    private int reportsAsked;

    private final List<String> unread = new ArrayList<>();

    private LastSigns last = lastSigns();

    @Test
    void aTaskIsStalledOncePastTheEstimateTimesTheFactorAndNotAtIt() {
        // Harm: a task that hangs is never named, or one that is on time is stopped.
        final Snapshot work = working(offer(BUILD, "AA1", BEGIN));
        signs.listed(List.of(row(0, 0, false)));

        passes(60);
        assertThat(watch(work, TWENTY).findings()).as("at the bound").isEmpty();
        passes(1);
        assertThat(watch(work, TWENTY).findings())
                .as("past the bound")
                .containsExactly(new Finding(Kind.STALLED, "AA1", "alpha-1", 61, 60));
        assertThat(watch(work, TWENTY).tasks())
                .singleElement()
                .satisfies(
                        task -> {
                            assertThat(task.issues()).containsExactly("AA1");
                            assertThat(task.lastSign()).isEqualTo(BEGIN);
                            assertThat(task.noEstimate()).isFalse();
                        });
    }

    @Test
    void aTaskOfAnIssueWithoutAnEstimateSaysSoAndIsNeverStalled() {
        // Harm: the person takes silence about a hanging task for a task that works.
        final Snapshot work = working(offer(BUILD, "AA1", BEGIN));
        signs.listed(List.of(row(0, 0, false)));
        passes(600);

        final PlanWatch seen = watch(work, Map.of());

        assertThat(seen.findings()).isEmpty();
        assertThat(seen.tasks()).singleElement().matches(PlanWatch.Task::noEstimate);
    }

    @Test
    void aPlannerJustStartedReportsNoTaskAsStalledBeforeItsBoundPassedAnew() {
        // Harm: each restart of the planner has every quiet task stopped.
        final Snapshot work = working(offer(BUILD, "AA1", BEGIN));
        reports.add(BEGIN);
        now = BEGIN.plus(Duration.ofHours(2));
        restarted();
        signs.listed(List.of(row(1, 0, false)));

        assertThat(watch(work, TWENTY).findings()).as("just started").isEmpty();
        passes(60);
        assertThat(watch(work, TWENTY).findings()).as("at the bound anew").isEmpty();
        passes(1);
        assertThat(watch(work, TWENTY).findings()).as("past it").hasSize(1);
    }

    @Test
    void aGapInWhatThePlannerSawBeginsTheSilenceAnew() {
        // Harm: a computer woken from its sleep has every task of the night stopped.
        final Snapshot work = working(offer(BUILD, "AA1", BEGIN));
        signs.listed(List.of(row(0, 0, false)));
        passes(5);

        now = now.plus(Duration.ofHours(1));
        assertThat(watch(work, TWENTY).findings()).as("read before the next look").isEmpty();
        observed.seen();
        assertThat(watch(work, TWENTY).findings()).as("after the jump").isEmpty();
        passes(61);
        assertThat(watch(work, TWENTY).findings()).as("silent since").hasSize(1);
    }

    @Test
    void whileTheReportsCannotBeReadNoTaskIsStalled() {
        // Harm: a task that just reported is stopped since Porelo did not answer.
        final Snapshot work = working(offer(BUILD, "AA1", BEGIN));
        signs.listed(List.of(row(1, 0, false)));
        reportsAnswer = false;
        passes(600);

        assertThat(watch(work, TWENTY).findings()).isEmpty();
        assertThat(unread).as("why").singleElement().asString().contains("echo marker");
    }

    @Test
    void theNewestOfReportHeldItemLandingAndStartCounts() {
        // Harm: a task is stopped right after it pushed, landed, reported or began its rework.
        final Snapshot work = working(offer(BUILD, "AA1", BEGIN));
        reports.add(BEGIN);
        signs.listed(List.of(row(1, 0, false)));
        passes(300);
        signs.listed(List.of(row(1, 1, false)));
        passes(1);
        assertThat(watch(work, TWENTY).findings()).as("a held item changed").isEmpty();

        passes(300);
        signs.listed(List.of(new TaskSigns.Row("box-1", BUILD, 1, 1, 1, false)));
        assertThat(watch(work, TWENTY).findings()).as("work landed").isEmpty();

        passes(300);
        reports.add(now);
        signs.listed(List.of(new TaskSigns.Row("box-1", BUILD, 2, 1, 1, false)));
        passes(1);
        assertThat(watch(work, TWENTY).tasks())
                .as("a report")
                .singleElement()
                .satisfies(task -> assertThat(task.lastSign()).isEqualTo(reports.getLast()));

        passes(300);
        final Ended ended = new Ended(now.toString(), true, "", "", 0, List.of(), null, null);
        final Snapshot rework =
                working(
                        offer(BUILD, "AA1", BEGIN, AUTHOR, "ENDED", ended, "box-1"),
                        offer(REWORK, "AA1", now.minus(Duration.ofMinutes(1))));
        assertThat(watch(rework, TWENTY).findings()).as("a rework just started").isEmpty();
        assertThat(watch(rework, TWENTY).tasks()).as("the rework alone").hasSize(1);
        passes(61);
        assertThat(watch(rework, TWENTY).findings())
                .as("a rework silent in the task the build began")
                .hasSize(1);
    }

    @Test
    void aReworkInTheTaskOfAnEndedPlansBuildIsWatchedToo() {
        // Harm: a rework that hangs is never named, since the run its build began in is gone.
        final Snapshot alone = working(offer(REWORK, "AA1", BEGIN));
        final Snapshot rework =
                alone.withBuilds(
                        Map.of(
                                "AA1",
                                new org.fuin.porelo.planner.core.work.IssueBuild(
                                        BUILD, "alpha-1", "alpha", List.of(), null, false)));
        signs.listed(List.of(row(0, 0, false)));
        passes(61);

        assertThat(watch(rework, TWENTY).findings()).as("the kept build names the task").hasSize(1);
        assertThat(watch(alone, TWENTY).findings())
                .as("a task no build and no run names is not judged")
                .isEmpty();
        signs.listed(List.of(new TaskSigns.Row("box-1", "by-hand", 0, 0, 0, false)));
        passes(61);
        assertThat(watch(rework, TWENTY).findings()).as("a task started by hand").isEmpty();
    }

    @Test
    void aTaskThatWaitsIsNeverStalledAndItsClockStartsAnewWhenTheWaitEnds() {
        // Harm: a task is stopped since the person slept over its question.
        final Snapshot work = working(offer(BUILD, "AA1", BEGIN));
        signs.listed(List.of(row(0, 0, true)));
        passes(600);
        assertThat(watch(work, TWENTY).findings()).as("ten times the bound").isEmpty();

        signs.listed(List.of(row(0, 0, false)));
        passes(60);
        assertThat(watch(work, TWENTY).findings()).as("at the bound since").isEmpty();
        passes(1);
        assertThat(watch(work, TWENTY).findings()).as("past it").hasSize(1);
    }

    @Test
    void aTaskPoreloDoesNotListOrAnotherOneUnderItsContainerSaysNothing() {
        // Harm: a task is judged by the silence of another one.
        final Snapshot work = working(offer(BUILD, "AA1", BEGIN));
        passes(600);
        assertThat(watch(work, TWENTY).findings()).as("not listed").isEmpty();
        signs.listed(List.of(new TaskSigns.Row("box-1", "by-hand", 0, 0, 0, false)));
        passes(600);
        assertThat(watch(work, TWENTY).findings()).as("another's container").isEmpty();
    }

    @Test
    void aReportIsReadOncePerNewNumberAndAReportOrARefusalGivesANewMark() {
        // Harm: a window that reads the watch often floods porelod, or a task is stopped on what
        // was seen before its last report.
        final Snapshot work = working(offer(BUILD, "AA1", BEGIN));
        reports.add(BEGIN);
        signs.listed(List.of(row(1, 0, false)));

        final String first = mark(work);
        assertThat(mark(work)).isEqualTo(first);
        assertThat(reportsAsked).as("one report").isEqualTo(1);
        reports.add(now);
        signs.listed(List.of(row(2, 0, false)));
        final String second = mark(work);
        assertThat(second).as("after a report").isNotEqualTo(first);
        assertThat(reportsAsked).as("a new one").isEqualTo(2);
        assertThat(mark(work.withRefusedStarts(Map.of("AA1", new RefusedStarts("plan-a", 1)))))
                .as("after a refusal")
                .isNotEqualTo(second)
                .hasSizeLessThanOrEqualTo(128);
    }

    @Test
    void thePlansDeputyIsNoTaskOfItsWatch() {
        // Harm: a deputy that waits for work is reported as stalled, by itself.
        final Snapshot work = working(offer(BUILD, "AA1", BEGIN, DEPUTY, "STARTED", null, "box-1"));
        signs.listed(List.of(row(0, 0, false)));
        passes(600);

        assertThat(watch(work, TWENTY).tasks()).isEmpty();
        assertThat(watch(work, TWENTY).findings()).isEmpty();
    }

    @Test
    void aTaskWithTheRightToPlanIsNoTaskOfTheWatch() {
        // Harm: the deputy stops the plan's assistant, which is silent whenever it waits.
        final Role assistant =
                new Role(
                        "assistant",
                        Role.End.HANDS_BACK_RESULT,
                        Role.Workspace.NONE,
                        false,
                        true,
                        List.of(Role.Right.PLAN));
        final Snapshot work =
                working(offer(BUILD, "AA1", BEGIN, assistant, "STARTED", null, "box-1"));
        signs.listed(List.of(row(0, 0, false)));
        passes(600);

        assertThat(watch(work, TWENTY).tasks()).as("the tasks watched").isEmpty();
        assertThat(watch(work, TWENTY).findings()).as("the findings").isEmpty();
    }

    @Test
    void roundsAreExceededOnlyOnceTheyAreUsedUp() {
        // Harm: an issue stopped at its first blocking reading is taken as out of rounds.
        assertThat(watch(reading(new ReadingCycle.Rounds(1, 3, true)), TWENTY).findings())
                .as("round 1 of 3 stopped")
                .isEmpty();
        assertThat(watch(reading(new ReadingCycle.Rounds(3, 3, false)), TWENTY).findings())
                .as("the last round passed")
                .isEmpty();
        assertThat(watch(reading(new ReadingCycle.Rounds(3, 3, true)), TWENTY).findings())
                .containsExactly(new Finding(Kind.ROUNDS_EXCEEDED, "AA1", null, 3, 3));
    }

    @Test
    void aRoundsFindingNamesTheTaskAtWorkOnItsIssueAlone() {
        // Harm: a task that works on past the last round cannot be reported, or another issue's
        // task is stopped for it.
        final Run own = run("plan-a", "AA1", stopped(), offer(BUILD, "AA1", BEGIN));
        final Run other = run("plan-a", "AA1", stopped(), offer(BUILD, "AA2", BEGIN));

        assertThat(watch(snapshot(own), TWENTY).findings())
                .containsExactly(new Finding(Kind.ROUNDS_EXCEEDED, "AA1", "alpha-1", 3, 3));
        assertThat(watch(snapshot(other), TWENTY).findings())
                .containsExactly(new Finding(Kind.ROUNDS_EXCEEDED, "AA1", null, 3, 3));
    }

    @Test
    void startsAreRefusedOnceTheRetriesAreUsedUp() {
        // Harm: the person is asked before the deputy tried again, or never.
        assertThat(refused(1, DeputyRules.BUILT_IN)).as("one refusal").isEmpty();
        assertThat(refused(2, DeputyRules.BUILT_IN))
                .containsExactly(new Finding(Kind.STARTS_REFUSED, "AA1", null, 2, 2));
        assertThat(refused(3, new DeputyRules(3))).as("three of three retries").isEmpty();
        assertThat(refused(4, new DeputyRules(3)))
                .containsExactly(new Finding(Kind.STARTS_REFUSED, "AA1", null, 4, 4));
        assertThat(refused(1, new DeputyRules(0))).as("no retry given").hasSize(1);
    }

    @Test
    void eachPlanSeesItsOwnTasksAndIssuesAlone() {
        // Harm: a deputy stops a task of another plan.
        final Run a = run("plan-a", "AA1", stopped(), offer(BUILD, "AA1", BEGIN));
        final Run b =
                run(
                        "plan-b",
                        "AA2",
                        stopped(),
                        offer(REWORK, "AA2", BEGIN, AUTHOR, "STARTED", null, "box-2"));
        final Snapshot work =
                snapshot(a, b)
                        .withRefusedStarts(
                                Map.of(
                                        "AA1", new RefusedStarts("plan-a", 2),
                                        "AA2", new RefusedStarts("plan-b", 2)));
        signs.listed(List.of(row(0, 0, false), new TaskSigns.Row("box-2", REWORK, 0, 0, 0, false)));
        passes(61);

        for (final String plan : List.of("plan-a", "plan-b")) {
            final String issue = plan.equals("plan-a") ? "AA1" : "AA2";
            final PlanWatch seen = watch(plan, work, TWENTY, DeputyRules.BUILT_IN);
            assertThat(seen.tasks())
                    .as("the tasks of " + plan)
                    .singleElement()
                    .satisfies(task -> assertThat(task.issues()).containsExactly(issue));
            assertThat(seen.findings()).as("three of " + plan).hasSize(3);
            assertThat(seen.findings()).extracting(Finding::issue).containsOnly(issue);
        }
    }

    private String mark(final Snapshot work) {
        return watch(work, TWENTY).tasks().getFirst().mark();
    }

    private List<Finding> refused(final int count, final DeputyRules rules) {
        final Snapshot work =
                snapshot(run("plan-a", "AA1", NextStep.Progress.start(3)))
                        .withRefusedStarts(Map.of("AA1", new RefusedStarts("plan-a", count)));
        return watch("plan-a", work, TWENTY, rules).findings();
    }

    private PlanWatch watch(final Snapshot work, final Map<String, Double> estimates) {
        return watch("plan-a", work, estimates, DeputyRules.BUILT_IN);
    }

    private PlanWatch watch(
            final String plan,
            final Snapshot work,
            final Map<String, Double> estimates,
            final DeputyRules rules) {
        return PlanWatch.of(plan, work, estimates, WatchRules.BUILT_IN, rules, last, now);
    }

    /** The minutes pass with the planner looking once in each. */
    private void passes(final int minutes) {
        for (int i = 0; i < minutes; i++) {
            now = now.plus(Duration.ofMinutes(1));
            observed.seen();
        }
    }

    private void restarted() {
        signs = new TaskSigns(clock);
        observed = new ObservedTime(clock);
        last = lastSigns();
    }

    private LastSigns lastSigns() {
        return new LastSigns(
                signs,
                observed,
                (container, after) -> {
                    reportsAsked++;
                    if (!reportsAnswer) {
                        throw new TaskRecords.Unanswered("echo marker");
                    }
                    final List<TaskReport> read = new ArrayList<>();
                    for (long seq = after + 1; seq <= reports.size(); seq++) {
                        read.add(
                                new TaskReport(
                                        seq,
                                        "progress",
                                        "echo marker",
                                        reports.get((int) seq - 1).toString()));
                    }
                    return new TaskReports.Page(read, reports.size(), false);
                },
                unread::add);
    }

    private static TaskSigns.Row row(final long reports, final long held, final boolean waits) {
        return new TaskSigns.Row("box-1", BUILD, reports, held, 0, waits);
    }

    private static NextStep.Progress stopped() {
        return new NextStep.Progress(
                new ReadingCycle.Rounds(3, 3, true), List.of(), true, "ROUND_LIMIT", "");
    }

    private static Snapshot reading(final ReadingCycle.Rounds rounds) {
        return snapshot(
                run(
                        "plan-a",
                        "AA1",
                        new NextStep.Progress(rounds, List.of(), rounds.stopped(), "NONE", "")));
    }

    private static Snapshot working(final Offer... offers) {
        return snapshot(run("plan-a", "AA1", NextStep.Progress.start(3), offers));
    }

    private static Snapshot snapshot(final Run... runs) {
        final Map<String, Run> kept = new HashMap<>();
        for (final Run run : runs) {
            kept.put(RunKeys.of(run), run);
        }
        return new Snapshot(1, kept);
    }

    private static Offer offer(final String id, final String issue, final Instant since) {
        return offer(id, issue, since, AUTHOR, "STARTED", null, "box-1");
    }

    private static Offer offer(
            final String id,
            final String issue,
            final Instant since,
            final Role role,
            final String status,
            final @Nullable Ended ended,
            final String container) {
        final WorkRule rule =
                new WorkRule(
                        List.of("Backlog"),
                        "Review",
                        null,
                        null,
                        WorkRule.Per.STORY,
                        List.of("AGENT"),
                        "Build",
                        Map.of("agent", "model"),
                        Map.of(),
                        role.end() == Role.End.HANDS_BACK_RESULT ? WorkRule.Result.ANALYSIS : null,
                        role);
        return new Offer(
                id,
                new WorkOrder.Task(
                        "alpha", List.of(issue), role, "agent", "model", null, "AGENT", "Build"),
                new NextStep.Binding(
                        "ST1", "alpha", List.of(issue), false, "Building", "AGENT", rule),
                status,
                "alpha-1",
                container,
                "workstation",
                since.toString(),
                ended,
                "",
                List.of(),
                List.of(),
                null);
    }

    private static Run run(
            final String plan,
            final String issue,
            final NextStep.Progress progress,
            final Offer... offers) {
        return new Run(
                "run-" + issue,
                plan,
                issue,
                "Building",
                "AGENT",
                "",
                "coordinator",
                3,
                List.of(),
                List.of(),
                BEGIN.toString(),
                List.of(offers),
                Map.of(issue, progress),
                false,
                false,
                null,
                Map.of(),
                List.of(),
                List.of());
    }
}
