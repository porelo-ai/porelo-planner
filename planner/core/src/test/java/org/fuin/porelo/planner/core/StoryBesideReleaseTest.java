package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.PlanRules;
import org.fuin.porelo.planner.core.plan.PlanSchedule;
import org.fuin.porelo.planner.core.plan.PlanSetup;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Order;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.Start;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Story;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * A released plan's issue starts in its own run of the story, beside the story's run of no plan
 * whose task works another of its issues, and neither run takes an issue the other works.
 */
class StoryBesideReleaseTest {

    private static final String PLAN = "plan-1";

    private final WorkRunSupport.Fixture f = WorkRunSupport.heldBack();

    private final Clock clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);

    private final FakePlanCodec codec = new FakePlanCodec();

    private final PlannedRecord planned = new PlannedRecord(f.record, codec, clock);

    private final WorkRun run =
            new WorkRun(
                    f.store,
                    f.store.rules,
                    planned,
                    clock,
                    f.told::add,
                    f.queue,
                    new PlanSetup(
                            codec,
                            new PlanSchedule(f.store::board, Map::of),
                            work -> Maker.PERSON,
                            () -> PlanRules.DEFAULT,
                            () -> PLAN,
                            f.told::add,
                            "host-1"));

    @Test
    void aReleasedIssueStartsInItsPlanBesideATaskOfNoPlanOnTheSameStory() {
        // Harm: the release's order replaces the story's run of no plan and loses the task at
        // work there, or is refused as work running, so the released issue never starts and
        // nobody is told.
        board(issue("AA1", null), issue("AA2", "host-1/" + PLAN));
        startAlone("AA1");
        final Run alone = Objects.requireNonNull(record().runs().get("ST1"));

        order(Start.into(PLAN), "AA2");

        assertThat(record().runs().get("ST1"))
                .as("the task of no plan's run is unchanged")
                .isEqualTo(alone);
        final Run planned = Objects.requireNonNull(record().runs().get("ST1@" + PLAN));
        assertThat(planned.plan()).as("the plan's run").isEqualTo(PLAN);
        assertThat(planned.offers())
                .extracting(o -> o.binding().issues())
                .as("the released issue is offered in the plan's run")
                .containsExactly(List.of("AA2"));
    }

    @Test
    void aReleaseIsRefusedAnIssueTheStorysRunOfNoPlanWorks() {
        // Harm: the plan's run and the task of no plan both take one issue and build it twice.
        board(issue("AA1", "host-1/" + PLAN), issue("AA2", "host-1/" + PLAN));
        startAlone("AA1");
        final Run alone = Objects.requireNonNull(record().runs().get("ST1"));

        assertThatThrownBy(() -> order(Start.into(PLAN), "AA1", "AA2"))
                .as("a release naming the issue the run of no plan works")
                .isInstanceOf(WorkRefusal.class)
                .hasMessageContaining("goes on with AA1");
        assertThat(record().runs())
                .as("nothing is ordered into the plan and the run of no plan stands")
                .containsOnlyKeys("ST1")
                .containsEntry("ST1", alone);
    }

    @Test
    void anOrderReplacesTheRunItNamesOrTheStorysRunOfNoPlanAndAReleaseItsOwn() {
        // Harm: the person's start from the board replaces the running plan's run of the story,
        // or a release replaces the task of no plan's run.
        board(issue("AA1", null), issue("AA2", "host-1/" + PLAN));
        startAlone("AA1");
        order(Start.into(PLAN), "AA2");
        final Run planned = Objects.requireNonNull(record().runs().get("ST1@" + PLAN));

        assertThat(StartOrders.key(record(), "ST1", Start.NONE))
                .as("a start naming no run replaces the run of no plan")
                .isEqualTo("ST1");
        assertThat(StartOrders.key(record(), "ST1", new Start(planned.id(), null, null)))
                .as("one naming the plan's run replaces that")
                .isEqualTo("ST1@" + PLAN);
        assertThat(StartOrders.key(record(), "ST1", Start.into("plan-2")))
                .as("a release makes the story's run of its own plan")
                .isEqualTo("ST1@plan-2");
    }

    @Test
    void aStartOfNoPlanOnAStoryARunningPlanHoldsIsRefusedNamingThePlan() {
        // Harm: the person's start from the board replaces or joins the running plan's run of the
        // story, so the plan loses its work or works an issue nobody released into it.
        board(issue("AA2", "host-1/" + PLAN), issue("AA3", null));
        planStarted(PLAN, "AA2");
        order(Start.into(PLAN), "AA2");
        final Map<String, Run> before = record().runs();

        assertThatThrownBy(() -> order(Start.NONE, "AA3"))
                .as("a Start of no plan")
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refused -> {
                            assertThat(refused.name()).as("why").isEqualTo("PlanRunning");
                            assertThat(refused.parameters())
                                    .as("the story and the plan named")
                                    .containsEntry("plan", PLAN)
                                    .containsEntry("story", "ST1");
                        });
        assertThat(record().runs()).as("nothing changed").isEqualTo(before);
    }

    @Test
    void theStorysAnswerIsItsRunThatRunsAndOfTwoThatRunTheRunOfNoPlan() {
        // Harm: the story's card shows a stopped run while the plan's run works the story, or the
        // plan's run while the person's own work runs beside it.
        board(issue("AA1", null), issue("AA2", "host-1/" + PLAN));
        startAlone("AA1");
        order(Start.into(PLAN), "AA2");
        final Run alone = Objects.requireNonNull(record().runs().get("ST1"));
        final Run planned = Objects.requireNonNull(record().runs().get("ST1@" + PLAN));

        assertThat(Objects.requireNonNull(run.work("ST1")).id())
                .as("both run: the run of no plan")
                .isEqualTo(alone.id());

        run.stop("ST1", alone.id());

        assertThat(Objects.requireNonNull(run.work("ST1")).id())
                .as("the one that runs")
                .isEqualTo(planned.id());
    }

    @Test
    void aStopThatNamesNoRunStopsTheRunTheStoryShows() {
        // Harm: the person stops the story they see and the other run, which they did not see,
        // stops instead, or nothing stops.
        board(issue("AA1", null), issue("AA2", "host-1/" + PLAN));
        startAlone("AA1");
        order(Start.into(PLAN), "AA2");

        run.stop("ST1", (String) null);

        assertThat(Objects.requireNonNull(record().runs().get("ST1")).stopped())
                .as("both ran: the run of no plan is shown and stops")
                .isTrue();
        assertThat(Objects.requireNonNull(record().runs().get("ST1@" + PLAN)).stopped())
                .as("the plan's run goes on")
                .isFalse();
    }

    @Test
    void anOrderDropsTheStorysRunsOfEndedPlansThatHaveNothingAtWork() {
        // Harm: runs of ended plans pile up under a story and are shown or judged as its work.
        board(issue("AA1", null));
        startAlone("AA1");
        final Run working = Objects.requireNonNull(record().runs().get("ST1"));
        final Run atWork = inPlan(working, "plan-old");
        final Run idle = inPlan(WorkRunSupport.withOffers(working, List.of()), "plan-idle");
        final Map<String, Run> runs = new java.util.LinkedHashMap<>();
        runs.put("ST1@plan-old", atWork);
        runs.put("ST1@plan-idle", idle);
        runs.put("ST1@plan-2", inPlan(WorkRunSupport.withOffers(working, List.of()), "plan-2"));
        final Snapshot stood = new Snapshot(1, runs);

        final Snapshot left =
                StartOrders.withoutEnded(
                        stood, "ST1", "ST1@plan-2", java.util.Set.of("plan-old", "plan-idle"));

        assertThat(left.runs())
                .as("the ended plan's run with a task at work stays until that task ends")
                .containsOnlyKeys("ST1@plan-old", "ST1@plan-2");
    }

    @Test
    void aStoryInARunningPlansScopeWhoseRunIsNotOrderedYetHoldsItAgainstAStartAndItsProposal() {
        // Harm: a plan whose orders a restart cut off loses its story to a Start from the board,
        // or the person is offered a proposal whose Start is then refused.
        board(issue("AA2", "host-1/" + PLAN), issue("AA3", null));
        planStarted(PLAN, "AA2");

        assertThatThrownBy(() -> order(Start.NONE, "AA3"))
                .as("the Start")
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refused ->
                                assertThat(refused.parameters())
                                        .as("names the plan")
                                        .containsEntry("plan", PLAN));
        assertThatThrownBy(() -> run.propose("ST1", "Building"))
                .as("its proposal")
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refused -> assertThat(refused.name()).as("why").isEqualTo("PlanRunning"));
        assertThat(record().runs()).as("nothing ordered").isEmpty();
    }

    @Test
    void anEndedPlanHoldsNothingAndAStartOfNoPlanTakesOverItsRun() {
        // Harm: a story stays held by a plan the person ended, so nothing starts it again.
        board(issue("AA2", "host-1/" + PLAN), issue("AA3", null));
        planStarted(PLAN, "AA2");
        order(Start.into(PLAN), "AA2");
        planEnded(PLAN);

        order(Start.NONE, "AA3");

        assertThat(Objects.requireNonNull(run.work("ST1")).plan())
                .as("the story's run now of no plan")
                .isNull();
        assertThat(record().runs()).as("the ended plan's run taken over").containsOnlyKeys("ST1");
    }

    @Test
    void aStartThatReplacesThePlansOwnRunGoesOnInThePlan() {
        // Harm: the person cannot start again the plan's own unstarted work, or the plan loses it.
        board(issue("AA2", "host-1/" + PLAN));
        planStarted(PLAN, "AA2");
        order(Start.into(PLAN), "AA2");
        final Run planRun = Objects.requireNonNull(record().runs().get("ST1@" + PLAN));

        order(new Start(planRun.id(), null), "AA2");

        assertThat(record().runs()).as("one run, the plan's").containsOnlyKeys("ST1@" + PLAN);
        assertThat(Objects.requireNonNull(record().runs().get("ST1@" + PLAN)).plan())
                .as("still in the plan")
                .isEqualTo(PLAN);
    }

    @Test
    void aStartThatPassesOverThePlansOwnReasonGoesOnInThePlan() {
        // Harm: the person cannot pass over a reason the plan's own task raised, so the plan's
        // issue waits until the plan ends.
        board(issue("AA2", "host-1/" + PLAN));
        planStarted(PLAN, "AA2");
        final Order ordered = order(Start.into(PLAN), "AA2");
        final String offer = ordered.tasks().getFirst().offer();
        run.report("task", new Report(offer, Event.STARTED, "box", "workstation", null));
        final Run failed =
                run.report(
                                "task",
                                new Report(
                                        offer,
                                        Event.ENDED,
                                        "box",
                                        "workstation",
                                        new org.fuin.porelo.planner.core.work.Ended(
                                                "2026-01-01T00:00:00Z",
                                                false,
                                                "Out of time",
                                                "",
                                                0)))
                        .work();
        assertThat(failed.issues().get("AA2").reason()).as("raised").isEqualTo("FAILED");

        order(
                new Start(
                        null,
                        new org.fuin.porelo.planner.core.work.PassOver(
                                "AA2", "FAILED", failed.id())),
                "AA2");

        assertThat(record().runs()).as("one run, the plan's").containsOnlyKeys("ST1@" + PLAN);
        assertThat(Objects.requireNonNull(record().runs().get("ST1@" + PLAN)).plan())
                .as("still in the plan")
                .isEqualTo(PLAN);
    }

    @Test
    void aReleaseWaitsForABlockerInAWorkingStateThatNoRunHereWorks() {
        // Harm: a released issue whose blocker another computer's planner works is refused as
        // work outside this planner, though only its blocker is worked there.
        board(
                issue("AA1", "Building", null, List.of()),
                issue("AA2", "Backlog", "host-1/" + PLAN, List.of("AA1")));

        order(Start.into(PLAN), "AA2");

        assertThat(record().runs())
                .as("the plan's run, waiting for its blocker")
                .containsOnlyKeys("ST1@" + PLAN);
    }

    @Test
    void anEndedPlansRunIsKeptWhileItOwesAnythingAndDroppedOnceItOwesNothing() {
        // Harm: an order drops the ended plan's run while a save, a take of the board's issues, a
        // kept place or a person's question still stands in it, and nothing gives those back.
        board(issue("AA1", null));
        final Order ordered = order(Start.NONE, "AA1");
        final Run offering = Objects.requireNonNull(record().runs().get("ST1"));
        final String offer = ordered.tasks().getFirst().offer();
        run.report("task", new Report(offer, Event.STARTED, "box", "workstation", null));
        final Run ended =
                run.report(
                                "task",
                                new Report(
                                        offer,
                                        Event.ENDED,
                                        "box",
                                        "workstation",
                                        new org.fuin.porelo.planner.core.work.Ended(
                                                "2026-01-01T00:00:00Z",
                                                false,
                                                "Out of time",
                                                "",
                                                0)))
                        .work();
        final Offer done = WorkRunSupport.offerOf(ended, offer).withClaim(null);
        final Run idle =
                inPlan(
                        WorkRunSupport.withIssues(
                                WorkRunSupport.withOffers(ended, List.of(done)), Map.of()),
                        "plan-old");
        final org.fuin.porelo.planner.core.work.Claim notSent =
                new org.fuin.porelo.planner.core.work.Claim(
                        Map.of("AA1", "Backlog"), false, false, Map.of());
        final org.fuin.porelo.planner.core.work.Claim owed =
                new org.fuin.porelo.planner.core.work.Claim(
                        Map.of("AA1", "Backlog"), true, true, Map.of());
        final NextStep.Progress progress = Objects.requireNonNull(ended.issues().get("AA1"));

        assertThat(dropped(idle)).as("owing nothing").isTrue();
        assertThat(dropped(WorkRunSupport.marked(idle, WorkRunSupport.pendingMark())))
                .as("a save in flight")
                .isFalse();
        assertThat(dropped(WorkRunSupport.withOffers(idle, offering.offers())))
                .as("an offer offered")
                .isFalse();
        assertThat(dropped(WorkRunSupport.withOffers(idle, List.of(done.withClaim(notSent)))))
                .as("a take not sent")
                .isFalse();
        assertThat(dropped(WorkRunSupport.withOffers(idle, List.of(done.withClaim(owed)))))
                .as("a take owed back")
                .isFalse();
        assertThat(dropped(placing(idle, List.of(offer)))).as("a place's offer kept").isFalse();
        assertThat(
                        dropped(
                                WorkRunSupport.withIssues(
                                        idle,
                                        Map.of(
                                                "AA1",
                                                new NextStep.Progress(
                                                        progress.rounds(),
                                                        progress.findings(),
                                                        true,
                                                        progress.reason(),
                                                        progress.answer())))))
                .as("a person asked")
                .isFalse();
    }

    @Test
    void aWriteThatChangesTwoRunsOfOneStoryIsAWriteOfThatStory() {
        // Harm: an order that drops an ended plan's run beside the run it writes is told with no
        // maker, as a write of several stories.
        board(issue("AA1", null));
        startAlone("AA1");
        final Run alone = Objects.requireNonNull(record().runs().get("ST1"));
        final Snapshot before =
                new Snapshot(1, Map.of("ST1", alone, "ST1@plan-old", inPlan(alone, "plan-old")));
        final Snapshot after =
                new Snapshot(2, Map.of("ST1", WorkRunSupport.withOffers(alone, List.of())));

        assertThat(PlanRecording.written(before, after)).as("the story written").isEqualTo("ST1");
    }

    /** Whether an order of the story drops the run of an ended plan given. */
    private static boolean dropped(final Run ended) {
        final String key = org.fuin.porelo.planner.core.work.RunKeys.of(ended);
        return !StartOrders.withoutEnded(
                        new Snapshot(1, Map.of(key, ended)),
                        "ST1",
                        "ST1",
                        java.util.Set.of("plan-old"))
                .runs()
                .containsKey(key);
    }

    /** The run keeping the offers given for its places. */
    private static Run placing(final Run run, final List<String> placeOffers) {
        return new Run(
                run.id(),
                run.plan(),
                run.story(),
                run.to(),
                run.mode(),
                run.comment(),
                run.coordinator(),
                run.readingRounds(),
                run.issueReadingRounds(),
                run.repositories(),
                run.since(),
                run.offers(),
                run.issues(),
                run.stopped(),
                run.halted(),
                run.pending(),
                run.places(),
                placeOffers,
                run.heldBack());
    }

    /** Writes the start of a plan of ST1 with the issues given, as a release does first. */
    private void planStarted(final String plan, final String issues) {
        final Map<String, String> change = new java.util.HashMap<>();
        change.put("end", "2026-01-01T12:00:00Z");
        change.put("tokens", "1000");
        change.put("story", "ST1");
        change.put("issues", issues);
        change.put("run", "run-1");
        planned.commitPlan(
                plan,
                revision ->
                        codec.line(
                                new org.fuin.porelo.planner.core.plan.PlanEvent(
                                        revision,
                                        clock.instant(),
                                        org.fuin.porelo.planner.core.plan.EventKind.PLAN_STARTED,
                                        Maker.PERSON,
                                        org.fuin.porelo.planner.core.plan.PlanReasons.STARTED_WORK,
                                        null,
                                        plan,
                                        change)));
    }

    /** Writes the person's end of a plan. */
    private void planEnded(final String plan) {
        planned.commitPlan(
                plan,
                revision ->
                        codec.line(
                                new org.fuin.porelo.planner.core.plan.PlanEvent(
                                        revision,
                                        clock.instant(),
                                        org.fuin.porelo.planner.core.plan.EventKind.PLAN_ENDED,
                                        Maker.PERSON,
                                        org.fuin.porelo.planner.core.plan.PlanReasons
                                                .ENDED_REVIEWED,
                                        null,
                                        plan,
                                        Map.of())));
    }

    /** The run as one of the plan given. */
    private static Run inPlan(final Run run, final String plan) {
        return new Run(
                java.util.UUID.randomUUID().toString(),
                plan,
                run.story(),
                run.to(),
                run.mode(),
                run.comment(),
                run.coordinator(),
                run.readingRounds(),
                run.issueReadingRounds(),
                run.repositories(),
                run.since(),
                run.offers(),
                run.issues(),
                run.stopped(),
                run.halted(),
                run.pending(),
                run.places(),
                run.placeOffers(),
                run.heldBack());
    }

    private Snapshot record() {
        return run.snapshot();
    }

    /** Orders the issue with no plan and starts its task. */
    private void startAlone(final String issue) {
        final Order order = order(Start.NONE, issue);
        for (final var task : order.tasks()) {
            run.report("task", new Report(task.offer(), Event.STARTED, "box", "workstation", null));
        }
        assertThat(Objects.requireNonNull(record().runs().get("ST1")).offers())
                .as("its task at work")
                .extracting(Offer::status)
                .contains("STARTED");
    }

    private Order order(final Start start, final String... issues) {
        return run.order(
                "ST1",
                "Building",
                new WorkOrder.Decision(
                        "AGENT",
                        Basis.of(f.store.board()),
                        null,
                        "",
                        null,
                        null,
                        List.of(issues),
                        null),
                start);
    }

    /** The story of all the issues given. */
    private void board(final Issue... issues) {
        final Board source = f.store.current;
        final Story story = source.stories().getFirst();
        f.store.current =
                new Board(
                        source.revision(),
                        source.workflow(),
                        List.of(
                                new Story(
                                        story.id(),
                                        story.title(),
                                        story.state(),
                                        story.priority(),
                                        null,
                                        java.util.Arrays.stream(issues).map(Issue::id).toList(),
                                        "",
                                        null)),
                        List.of(issues),
                        ProjectRepository.named(List.of("project", "alpha", "beta")));
    }

    private static Issue issue(final String id, final @Nullable String plan) {
        return issue(id, "Backlog", plan, List.of());
    }

    private static Issue issue(
            final String id,
            final String state,
            final @Nullable String plan,
            final List<String> blockedBy) {
        final Issue made =
                new Issue(
                        id,
                        "alpha",
                        "Issue " + id,
                        state,
                        null,
                        blockedBy,
                        null,
                        null,
                        "**What must be true.** " + id + ".");
        return plan == null ? made : made.withPlan(plan);
    }
}
