package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.fuin.porelo.planner.core.plan.Bounds;
import org.fuin.porelo.planner.core.plan.EventKind;
import org.fuin.porelo.planner.core.plan.InputsChange;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.Placement;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.plan.PlanReasons;
import org.fuin.porelo.planner.core.plan.PlanRules;
import org.fuin.porelo.planner.core.plan.PlanSchedule;
import org.fuin.porelo.planner.core.plan.PlanSetup;
import org.fuin.porelo.planner.core.porelo.OfferStarts;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.Start;
import org.fuin.porelo.planner.core.work.StorySplit;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Worker;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The issues a split made join the running plan that works their story: they get its mark, stand in
 * its scope and start in the story's run, and a stop on the way leaves none half joined.
 */
class PlanJoinsTest {

    private static final String PLAN = "plan-1";

    private static final String KEY = "ST1@" + PLAN;

    private static final String MARK = "host-1/" + PLAN;

    private final WorkRunSupport.Fixture f = WorkRunSupport.heldBack();

    private final Clock clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);

    private final FakePlanCodec codec = new FakePlanCodec();

    private final PlannedRecord planned = new PlannedRecord(f.record, codec, clock);

    private WorkRun run = opened();

    /** ST1 runs in the plan: AA1 is at work, BB2 waits for it, and AA3 was made since. */
    @BeforeEach
    void aPlanAtWork() {
        board(
                issue("AA1", "alpha").withPlan(MARK),
                issue("BB2", "beta", "AA1").withPlan(MARK),
                issue("AA3", "alpha"));
        started("AA1,BB2");
        run.order(
                "ST1",
                "Building",
                new WorkOrder.Decision(
                        "AGENT",
                        Basis.of(f.store.board()),
                        null,
                        "",
                        null,
                        null,
                        List.of("AA1", "BB2"),
                        null),
                Start.into(PLAN));
        report(standing().offers().getFirst(), Event.STARTED, null);
        assertThat(standing().heldBack()).as("the plan's own waiting issue").containsExactly("BB2");
    }

    @Test
    void theIssueOfASplitIsCountedAndWorkedInThePlan() {
        // Harm: a split makes issues that nobody works, or that nobody counts.
        plans().setInputs(
                        plan().revision(),
                        new InputsChange(
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                Map.of("ST1", new Bounds.StoryBound(1, 30))),
                        "project");
        final PlanSplits splits = Objects.requireNonNull(run.splits());
        splits.saves(new Made("AA3"));

        final StorySplit split =
                splits.split(
                        PLAN,
                        new SplitCall(
                                "ST1",
                                List.of(new SplitCall.Issue("One", "It holds.", 30, "alpha")),
                                "Too large.",
                                plan().revision()),
                        work -> new TaskRole("key", ASSISTANT, null, PLAN),
                        DeputyAnswers.Hold.GOES_ON,
                        "project");

        assertThat(split.done()).as("nothing left to do").isTrue();
        assertThat(plan().bounds().usedOf("ST1"))
                .as("used of the bound")
                .isEqualTo(new Bounds.StoryUsed(1, 30));
        assertJoinedOnce();
    }

    /** Makes the one issue the board shows already. */
    private record Made(String issue) implements SplitSaves {

        @Override
        public Fate make(final String group, final NewIssue asked) {
            return new Fate.Made(issue);
        }

        @Override
        public Fate found(final String group, final NewIssue asked, final Set<String> others) {
            return new Fate.Made(issue);
        }

        @Override
        public Fate placed(final String group, final String made, final boolean first) {
            return new Fate.Made(made);
        }
    }

    private static final Role ASSISTANT =
            new Role(
                    "assistant",
                    Role.End.HANDS_BACK_RESULT,
                    Role.Workspace.NONE,
                    false,
                    true,
                    List.of(Role.Right.REPORT, Role.Right.PLAN));

    @Test
    void anIssueTheRunHoldsBackIsOfferedWhileItsOtherTaskWorks() {
        // Harm: a joined issue waits in the run until every other task of the story has ended.
        marked("AA3");
        standing(copied(standing(), "Building", List.of("BB2", "AA3"), standing().offers()));

        run.freed();

        assertThat(offered()).as("offered beside the task at work").containsExactly("AA3");
    }

    @Test
    void aJoinedIssueIsMarkedStandsInTheScopeAndStartsBesideThePlansOthers() {
        // Harm: a split's issue is never worked, another planner takes it, or the plan loses the
        // issues it had of the story.
        final SplitJoins.Joined joined = join("AA3");

        assertThat(joined.joined()).as("joined").containsExactly("AA3");
        assertThat(joined.outside()).as("left outside").isEmpty();
        assertThat(field("AA3")).as("the field Plan").isEqualTo(MARK);
        assertThat(plan().scope().ids())
                .as("the plan's issues, each once")
                .containsExactly("AA1", "BB2", "AA3");
        assertThat(standing().heldBack()).as("what waited still waits").containsExactly("BB2");
        assertThat(f.record.value.markings()).as("nothing is left to settle").isEmpty();
        report(offerOf("AA3"), Event.STARTED, null);
        assertThat(offerOf("AA3").status()).as("its task").isEqualTo("STARTED");
    }

    @Test
    void theWriteThatJoinsAnIssuePlacesItAsWorkThatOnlyWaitsForItsTurn() {
        // Harm: the forecast leaves the new work out, or shows it blocked by nothing, until
        // something else of the plan changes.
        change("AA3", issue -> issue("AA3", "alpha", 90.0));
        final long before = plan().revision();

        join("AA3");

        final List<PlanEvent> events =
                plans().kept().stream().filter(event -> event.revision() > before).toList();
        final PlanEvent scope = events.getFirst();
        assertThat(scope.kind()).as("first of the write").isEqualTo(EventKind.SCOPE_CHANGED);
        assertThat(scope.maker()).as("its maker").isEqualTo(Maker.PLANNER);
        assertThat(placement("AA3").reason()).as("why it waits").isEqualTo(PlanReasons.LANE_BUSY);
        assertThat(placement("AA3").start()).as("its forecast start").isNotNull();
        assertThat(events)
                .as("the story's end moved by the join")
                .filteredOn(event -> event.kind() == EventKind.PLACED)
                .filteredOn(event -> event.subject().equals("ST1"))
                .isNotEmpty()
                .allSatisfy(
                        event ->
                                assertThat(event.change())
                                        .as("its cause")
                                        .containsEntry("movedBy", Long.toString(scope.revision())));
    }

    @Test
    void aJoinedIssueWithABlockerWaitsInTheRunAsAnyOther() {
        // Harm: a new issue is built beside the work it builds on.
        change("AA3", issue -> issue("AA3", "alpha", "AA1"));

        assertThat(join("AA3").joined()).as("joined").containsExactly("AA3");

        assertThat(offered()).as("nothing offered").isEmpty();
        assertThat(standing().heldBack()).as("held back").containsExactly("BB2", "AA3");
        assertThat(placement("AA3").reason()).as("why").isEqualTo(PlanReasons.BLOCKED_BY);
    }

    @Test
    void anIssueThePersonMadeInTheStoryStaysOutsideThePlan() {
        // Harm: the plan works an issue nobody released into it.
        final List<Issue> issues = new ArrayList<>(f.store.current.issues());
        issues.add(issue("AA4", "alpha"));
        board(issues.toArray(Issue[]::new));

        join("AA3");
        run.freed();
        run.clearEndedMarks();

        assertThat(plan().scope().holds("AA4")).as("in the scope").isFalse();
        assertThat(field("AA4")).as("the field Plan").isNull();
        assertThat(standing().heldBack()).as("in the run").doesNotContain("AA4");
        assertThat(offered()).as("offered").containsExactly("AA3");
    }

    @Test
    void theSameJoinAgainWritesNothing() {
        // Harm: a call sent again after a lost answer joins the issues twice.
        join("AA3");
        final long revision = plan().revision();
        final int saves = f.store.saves;

        assertThat(join("AA3").joined()).as("the same answer").containsExactly("AA3");

        assertThat(plan().revision()).as("the plan").isEqualTo(revision);
        assertThat(f.store.saves).as("the tracker").isEqualTo(saves);
        assertThat(offered()).as("one offer").containsExactly("AA3");
    }

    @Test
    void aJoinCutOffAfterItsNoteEndsAtTheNextStart() {
        // Harm: the issue stands outside the plan for good, though its split was taken.
        f.queue.failure = new AssertionError("stopped");
        assertStopped();
        assertThat(field("AA3")).as("not marked yet").isNull();

        restarted();

        assertJoinedOnce();
    }

    @Test
    void aJoinCutOffAfterItsMarksKeepsThemAndEndsAtTheNextStart() {
        // Harm: the next start takes the marks for those of a release cut off, clears them, and
        // another planner starts the issues.
        stopAfterTheMarks();

        restarted();

        assertJoinedOnce();
    }

    @Test
    void aJoinKeepsWhatARefusedReleaseStillHasToTakeOffTheBoard() {
        // Harm: the join drops the note, and a blocker neither the plan nor the person knows of
        // holds its issue for good.
        stopAfterTheMarks();
        final org.fuin.porelo.planner.core.work.Marking note =
                java.util.Objects.requireNonNull(f.record.value.markings().get(PLAN));
        f.record.value =
                f.record.value.withMarkings(
                        f.record.value.generation() + 1,
                        java.util.Map.of(PLAN, note.withBlockers(Map.of("AA1", List.of("BB2")))));
        f.store.setBlockedBy(f.store.current.revision(), "AA1", List.of("BB2"));

        restarted();

        assertThat(f.store.current.issue("AA1").orElseThrow().blockedBy())
                .as("the refused release's blocker")
                .isEmpty();
        assertJoinedOnce();
    }

    @Test
    void aJoinCutOffAfterItsEventIsAnsweredAndChangesNothingMore() {
        // Harm: the issues join a second time, or their marks are cleared, after a restart.
        join("AA3");

        restarted();

        assertJoinedOnce();
    }

    @Test
    void aPassBesideAJoinThatCannotEndYetLeavesItsMarks() {
        // Harm: a pass over the offers frees issues that are about to join, and they are lost to
        // the plan or taken by another planner.
        stopAfterTheMarks();
        final Run goesOn = standing();
        standing(WorkRunSupport.marked(goesOn, WorkRunSupport.pendingMark()));

        run.clearEndedMarks();

        assertThat(field("AA3")).as("the mark while a save of the run flies").isEqualTo(MARK);
        assertThat(plan().scope().holds("AA3")).as("not joined yet").isFalse();

        standing(goesOn);
        run.clearEndedMarks();

        assertJoinedOnce();
    }

    @Test
    void aPlanThatEndsBeforeItsIssuesJoinLeavesThemOutsideAndUnmarked() {
        // Harm: the issues of a split stay held by a plan that is over.
        f.store.onSave =
                () -> {
                    f.store.onSave = null;
                    ended();
                    marksWritten();
                };

        final SplitJoins.Joined joined = join("AA3");

        assertThat(joined.joined()).as("joined").isEmpty();
        assertThat(joined.outside()).as("told to the caller").containsExactly("AA3");
        assertOutside();
    }

    @Test
    void aRunStoppedBeforeItsIssuesJoinLeavesThemOutsideAndUnmarked() {
        // Harm: a run the person stopped is given new work, or its issues stay held by the plan.
        f.store.onSave =
                () -> {
                    f.store.onSave = null;
                    standing(WorkRunSupport.copied(standing(), true, false));
                    marksWritten();
                };

        assertThat(join("AA3").outside()).as("told to the caller").containsExactly("AA3");

        assertThat(standing().heldBack()).as("in the run").doesNotContain("AA3");
        assertOutside();
    }

    @Test
    void aPlanThatEndsWhileThePlannerIsAwayLeavesTheMarkedIssuesUnmarked() {
        // Harm: as above, with a stop between the marks and the plan's end.
        stopAfterTheMarks();
        ended();
        marksWritten();

        restarted();

        assertOutside();
        assertThat(join("AA3").outside()).as("told to the caller").containsExactly("AA3");
    }

    @Test
    void anIssueAnotherPlanHoldsStaysOutsideAndTheOthersJoin() {
        // Harm: the join writes over another plan's claim, or one such issue keeps out the rest.
        final List<Issue> issues = new ArrayList<>(f.store.current.issues());
        issues.add(issue("AA4", "alpha").withPlan("host-9/plan-7"));
        board(issues.toArray(Issue[]::new));

        final SplitJoins.Joined joined = join("AA4", "AA3", "AA9");

        assertThat(joined.joined()).as("joined").containsExactly("AA3");
        assertThat(joined.outside())
                .as("another plan's, and one the board lacks")
                .containsExactlyInAnyOrder("AA4", "AA9");
        assertThat(field("AA4")).as("another plan's field").isEqualTo("host-9/plan-7");
        assertThat(plan().scope().ids()).as("the scope").containsExactly("AA1", "BB2", "AA3");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anIssueAPassingGapHidesJoinsOnceItIsSeen(final boolean stopped) {
        // Harm: one read that missed the new issue leaves it outside its plan for good.
        if (stopped) {
            stopAfterTheMarks();
        }
        final Board whole = f.store.current;
        f.store.current = without("AA3");

        if (stopped) {
            restarted();
        } else {
            assertThatThrownBy(() -> join("AA3"))
                    .as("the join of an issue the board misses")
                    .isInstanceOf(StoreException.Busy.class);
        }
        assertThat(f.record.value.markings().isEmpty()).as("no join is noted").isEqualTo(!stopped);

        f.store.current = whole;
        if (stopped) {
            run.clearEndedMarks();
        } else {
            join("AA3");
        }

        assertJoinedOnce();
    }

    @Test
    void moreIssuesThanOneEventNamesStayOutsideUnmarked() {
        // Harm: a join that can never be written is tried for ever, its issues held by the plan.
        final List<Issue> issues = new ArrayList<>(f.store.current.issues());
        final String[] made =
                IntStream.range(0, 3)
                        .mapToObj(at -> "alpha#" + (100_000_000 + at))
                        .toArray(String[]::new);
        Stream.of(made).map(id -> issue(id, "alpha")).forEach(issues::add);
        board(issues.toArray(Issue[]::new));
        codec.tooLong = event -> event.kind() == EventKind.SCOPE_CHANGED;

        assertThat(join(made).outside()).as("outside").containsExactlyInAnyOrder(made);

        assertThat(field(made[0])).as("the field Plan").isNull();
        assertThat(f.record.value.markings()).as("nothing is left to settle").isEmpty();
        assertThat(f.told).as("told, never silent").anyMatch(line -> line.contains(PLAN));
    }

    @Test
    void aJoinedIssueNoKeyFitsAsksForOneAndWaitsInItsPlan() {
        // Harm: a joined issue without a key is dropped, or asks nobody.
        join("AA3");
        final String offer = offerOf("AA3").id();

        run.keyMissing(KEY, offer, WorkRun.NO_CERTIFIED_KEY);

        assertThat(standing().issues().get("AA3").reason())
                .as("asks as any other issue")
                .isEqualTo(WorkRun.NO_CERTIFIED_KEY);
        assertThat(
                        OfferStarts.waiting(run.snapshot(), f.store.board(), f.store.work, Set.of())
                                .candidates())
                .as("still waits to start in its plan")
                .anySatisfy(
                        candidate -> {
                            assertThat(candidate.offered().offer()).isEqualTo(offer);
                            assertThat(candidate.plan()).isEqualTo(PLAN);
                        });
    }

    /** What stands in the way of a join. */
    private enum Obstacle {
        PLAN_ENDED("PlanNotRunning"),
        NO_RUN("NotInPlan"),
        STOPPED("NotInPlan"),
        HALTED("NotInPlan"),
        OVER("NotInPlan"),
        BUILDS_NOTHING("NotInPlan");

        private final String refusal;

        Obstacle(final String refusal) {
            this.refusal = refusal;
        }
    }

    @ParameterizedTest
    @EnumSource(Obstacle.class)
    void aStoryNothingOfThePlanGoesOnInTakesNoIssue(final Obstacle obstacle) {
        // Harm: issues are made for a plan that never starts them, or join it and wait for good.
        put(obstacle);
        final long revision = plan().revision();

        assertThatThrownBy(() -> joins().refuseUnlessTakes(PLAN, "ST1"))
                .as("asked before the issues are made")
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refused ->
                                assertThat(refused.name()).as("why").isEqualTo(obstacle.refusal));
        if (obstacle == Obstacle.OVER) {
            // The issue made since is work of the story, so its run goes on.
            return;
        }
        assertThat(join("AA3").outside()).as("a join all the same").containsExactly("AA3");
        assertThat(plan().revision()).as("the plan is as it was").isEqualTo(revision);
        assertThat(field("AA3")).as("the field Plan").isNull();
    }

    @Test
    void aRunThatEndedWhileTheIssuesWereMadeTakesThem() {
        // Harm: a split whose story's last task ends meanwhile leaves its issues unworked.
        final Issue made = f.store.current.issue("AA3").orElseThrow();
        put(Obstacle.OVER);
        final List<Issue> issues = new ArrayList<>(f.store.current.issues());
        issues.add(made);
        board(issues.toArray(Issue[]::new));

        assertThat(join("AA3").joined()).as("joined").containsExactly("AA3");
        assertThat(offered()).as("offered").containsExactly("AA3");
    }

    @Test
    void aRunWhoseSaveIsInFlightIsAskedAgainLater() {
        // Harm: a join writes over what the run's save is about to record.
        final Run goesOn = standing();
        standing(WorkRunSupport.marked(goesOn, WorkRunSupport.pendingMark()));

        assertThatThrownBy(() -> joins().refuseUnlessTakes(PLAN, "ST1"))
                .as("before the issues are made")
                .isInstanceOf(StoreException.Busy.class);
        assertThatThrownBy(() -> join("AA3"))
                .as("the join itself")
                .isInstanceOf(StoreException.Busy.class);
        assertThat(field("AA3")).as("nothing written").isNull();

        standing(goesOn);
        assertThatCode(() -> joins().refuseUnlessTakes(PLAN, "ST1"))
                .as("once it ended")
                .doesNotThrowAnyException();
        assertThat(join("AA3").joined()).as("joined then").containsExactly("AA3");
    }

    private void put(final Obstacle obstacle) {
        final Run now = standing();
        switch (obstacle) {
            case PLAN_ENDED -> ended();
            case NO_RUN ->
                    f.record.value =
                            f.record.value.withRuns(f.record.value.generation() + 1, Map.of());
            case STOPPED -> standing(WorkRunSupport.copied(now, true, false));
            case HALTED -> standing(WorkRunSupport.copied(now, false, true));
            case OVER -> {
                board(
                        issue("AA1", "alpha").withPlan(MARK).withState("Review"),
                        issue("BB2", "beta").withPlan(MARK).withState("Review"));
                standing(copied(now, "Building", List.of(), List.of()));
            }
            case BUILDS_NOTHING -> standing(copied(now, "Reading", now.heldBack(), now.offers()));
        }
    }

    /** Has the join of AA3 stop as the planner does, with whatever stands by then. */
    private void assertStopped() {
        assertThatThrownBy(() -> join("AA3")).as("a stop").isInstanceOf(Throwable.class);
        assertThat(plan().scope().holds("AA3")).as("not joined yet").isFalse();
        assertThat(f.record.value.markings()).as("noted").containsKey(PLAN);
    }

    private void stopAfterTheMarks() {
        f.store.onSave =
                () -> {
                    f.store.onSave = null;
                    f.record.onLock =
                            () -> {
                                throw new AssertionError("stopped");
                            };
                };
        assertStopped();
        assertThat(field("AA3")).as("marked").isEqualTo(MARK);
    }

    /** The queue tells of each group sent so far that it is written. */
    private void marksWritten() {
        f.queue.groups.forEach(
                group -> f.queue.known.put(group.id(), new CommandQueue.Known.Written(List.of())));
    }

    private void restarted() {
        run = opened();
        run.savesEnded();
    }

    /** One end state: joined, marked and offered once, nothing noted, the same call answered. */
    private void assertJoinedOnce() {
        assertThat(plan().scope().ids()).as("the scope").containsExactly("AA1", "BB2", "AA3");
        assertThat(field("AA3")).as("the field Plan").isEqualTo(MARK);
        assertThat(offered()).as("offered once").containsExactly("AA3");
        assertThat(plans().kept())
                .as("one event")
                .filteredOn(event -> event.kind() == EventKind.SCOPE_CHANGED)
                .hasSize(1);
        assertThat(f.record.value.markings()).as("nothing is left to settle").isEmpty();
        final long revision = plan().revision();
        assertThat(join("AA3").joined()).as("the same call").containsExactly("AA3");
        assertThat(plan().revision()).as("which changes nothing").isEqualTo(revision);
    }

    private void assertOutside() {
        assertThat(plan().scope().ids()).as("the scope").containsExactly("AA1", "BB2");
        assertThat(field("AA3")).as("the field Plan").isNull();
        assertThat(f.store.current.issue("AA3").orElseThrow().state())
                .as("its state")
                .isEqualTo("Backlog");
        assertThat(offered()).as("offered").isEmpty();
        assertThat(f.record.value.markings()).as("nothing is left to settle").isEmpty();
    }

    private WorkRun opened() {
        return new WorkRun(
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
    }

    private PlanJoins joins() {
        return Objects.requireNonNull(run.joins());
    }

    private SplitJoins.Joined join(final String... issues) {
        return joins().join(PLAN, "ST1", new LinkedHashSet<>(List.of(issues)));
    }

    private Plans plans() {
        return Objects.requireNonNull(run.plans(PLAN));
    }

    private Plan plan() {
        return Objects.requireNonNull(plans().plan());
    }

    private Placement placement(final String issue) {
        return plan().placements().stream()
                .filter(placement -> placement.group().equals("ST1:" + issue))
                .findFirst()
                .orElseThrow();
    }

    private Run standing() {
        return Objects.requireNonNull(f.record.value.runs().get(KEY));
    }

    private void standing(final Run changed) {
        final Snapshot now = f.record.value;
        f.record.value = now.withRuns(now.generation() + 1, Map.of(KEY, changed));
    }

    private List<String> offered() {
        return standing().offers().stream()
                .filter(offer -> offer.status().equals("OFFERED"))
                .flatMap(offer -> offer.binding().issues().stream())
                .toList();
    }

    private Offer offerOf(final String issue) {
        return standing().offers().stream()
                .filter(offer -> offer.binding().issues().contains(issue))
                .findFirst()
                .orElseThrow();
    }

    private void report(
            final Offer offer,
            final Event event,
            final org.fuin.porelo.planner.core.work.@Nullable Ended ended) {
        run.report(
                "task-" + offer.binding().issues().getFirst(),
                new Report(offer.id(), event, "box", "workstation", ended));
    }

    private @Nullable String field(final String issue) {
        return f.store.current.issue(issue).orElseThrow().plan();
    }

    private void marked(final String issue) {
        change(issue, each -> each.withPlan(MARK));
    }

    private void change(final String id, final UnaryOperator<Issue> change) {
        f.store.current = WorkRunSupport.changed(f.store.current, id, change);
    }

    /** Writes the start of the plan with the story's issues, as its release does. */
    private void started(final String issues) {
        event(
                EventKind.PLAN_STARTED,
                PlanReasons.STARTED_WORK,
                Map.of(
                        "end",
                        "2026-01-01T12:00:00Z",
                        "tokens",
                        "1000",
                        "story",
                        "ST1",
                        "issues",
                        issues,
                        "run",
                        "run-1"));
    }

    private void ended() {
        event(EventKind.PLAN_ENDED, PlanReasons.ENDED_BY_PERSON, Map.of());
    }

    private void event(
            final EventKind kind,
            final org.fuin.porelo.planner.core.plan.Reason reason,
            final Map<String, String> change) {
        planned.commitPlan(
                PLAN,
                revision ->
                        codec.line(
                                new PlanEvent(
                                        revision,
                                        clock.instant(),
                                        kind,
                                        Maker.PERSON,
                                        reason,
                                        null,
                                        PLAN,
                                        change)));
    }

    /** The board as a read gives it that could not read one issue. */
    private Board without(final String issue) {
        final Board of = f.store.current;
        final Story story = of.stories().getFirst();
        return new Board(
                of.revision(),
                of.workflow(),
                List.of(
                        new Story(
                                story.id(),
                                story.title(),
                                story.state(),
                                story.priority(),
                                null,
                                story.issues().stream().filter(id -> !id.equals(issue)).toList(),
                                "",
                                null,
                                false)),
                of.issues().stream().filter(each -> !each.id().equals(issue)).toList(),
                ProjectRepository.named(List.of("project", "alpha", "beta")));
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
                                        Stream.of(issues).map(Issue::id).toList(),
                                        "",
                                        null)),
                        List.of(issues),
                        ProjectRepository.named(List.of("project", "alpha", "beta")));
    }

    private static Issue issue(final String id, final String repository, final String... blockers) {
        return issue(id, repository, 30.0, blockers);
    }

    private static Issue issue(
            final String id,
            final String repository,
            final double minutes,
            final String... blockers) {
        return new Issue(
                id,
                repository,
                "Issue " + id,
                "Backlog",
                null,
                List.of(blockers),
                null,
                null,
                "**What must be true.** " + id + ".",
                Worker.AGENT,
                Risk.ORDINARY,
                minutes,
                null);
    }

    /** The run in another state, with other issues held back and other offers. */
    private static Run copied(
            final Run run, final String to, final List<String> heldBack, final List<Offer> offers) {
        return new Run(
                run.id(),
                run.plan(),
                run.story(),
                to,
                run.mode(),
                run.comment(),
                run.coordinator(),
                run.readingRounds(),
                run.issueReadingRounds(),
                run.repositories(),
                run.since(),
                offers,
                run.issues(),
                run.stopped(),
                run.halted(),
                run.pending(),
                run.places(),
                run.placeOffers(),
                heldBack);
    }
}
