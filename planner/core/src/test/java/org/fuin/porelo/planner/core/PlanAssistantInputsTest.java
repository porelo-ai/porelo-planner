package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.fuin.porelo.planner.core.PlanTest.Planned;
import org.fuin.porelo.planner.core.plan.AssistantChange;
import org.fuin.porelo.planner.core.plan.EventKind;
import org.fuin.porelo.planner.core.plan.Forecast;
import org.fuin.porelo.planner.core.plan.Inputs;
import org.fuin.porelo.planner.core.plan.InputsChange;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.Placement;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.plan.PlanFold;
import org.fuin.porelo.planner.core.plan.PlanHeld;
import org.fuin.porelo.planner.core.plan.PlanJournal;
import org.fuin.porelo.planner.core.plan.PlanReasons;
import org.fuin.porelo.planner.core.plan.PlanRules;
import org.fuin.porelo.planner.core.plan.PlanSchedule;
import org.fuin.porelo.planner.core.plan.PlanSetup;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanStore;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** A plan's assistant changes its own plan's inputs within the person's, and nothing else. */
class PlanAssistantInputsTest {

    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

    private static final String KEY = "77777777-7777-4777-8777-777777777777";

    private static final Role ASSISTANT =
            new Role(
                    "assistant",
                    Role.End.HANDS_BACK_RESULT,
                    Role.Workspace.NONE,
                    false,
                    true,
                    List.of(Role.Right.REPORT, Role.Right.PLAN));

    private static final InputsChange NOTHING =
            new InputsChange(null, null, null, null, null, null, null);

    private final Planned p = new Planned();

    /** The offers of the plan's own issues. */
    private List<Offered> offers = List.of();

    @BeforeEach
    void aPlanOfThreeIssuesInTwoRepositories() {
        p.rules.set(new PlanRules(12, 1_000_000, Map.of("alpha", "Builder")));
        board(Map.of());
        offers = p.order("ST1");
    }

    /** AA1 of 60 and AA3 of 40 minutes in alpha, BB1 of 30 in beta; each issue's blockers given. */
    private void board(final Map<String, List<String>> blockers) {
        final Board was = p.f.store.current;
        p.f.store.current =
                new Board(
                        was.revision(),
                        was.workflow(),
                        List.of(
                                new Story(
                                        "ST1",
                                        "Story",
                                        "Backlog",
                                        "High",
                                        null,
                                        List.of("AA1", "AA3", "BB1"),
                                        "",
                                        null),
                                new Story(
                                        "ST2",
                                        "Other",
                                        "Backlog",
                                        "High",
                                        null,
                                        List.of("CC1"),
                                        "",
                                        null)),
                        List.of(
                                issue("AA1", "alpha", 60, blockers, was),
                                issue("AA3", "alpha", 40, blockers, was),
                                issue("BB1", "beta", 30, blockers, was),
                                issue("CC1", "alpha", 10, blockers, was)),
                        ProjectRepository.named(List.of("own", "alpha", "beta")));
    }

    private static Issue issue(
            final String id,
            final String repository,
            final double minutes,
            final Map<String, List<String>> blockers,
            final Board was) {
        final Issue issue =
                new Issue(
                        id,
                        repository,
                        id,
                        was.issue(id).map(Issue::state).orElse("Backlog"),
                        "M",
                        blockers.getOrDefault(id, List.of()),
                        null,
                        null,
                        "**What must be true.** Preserve work.",
                        null,
                        null,
                        minutes,
                        null);
        final @Nullable String mark = was.issue(id).map(Issue::plan).orElse(null);
        return mark == null ? issue : issue.withPlan(mark);
    }

    /** The assistant of a plan, as its key names it. */
    private static DeputyReports.Caller assistant(final String key, final String plan) {
        return work -> new TaskRole(key, ASSISTANT, null, plan);
    }

    private Plans.InputChanged change(final AssistantChange change) {
        return change(change, p.plan().revision());
    }

    private Plans.InputChanged change(final AssistantChange change, final long seen) {
        return change(p.plans(), change, seen, DeputyAnswers.Hold.GOES_ON);
    }

    private Plans.InputChanged change(
            final Plans plans,
            final AssistantChange change,
            final long seen,
            final DeputyAnswers.Hold hold) {
        return plans.changeInputs(
                new Plans.InputCall(change, "It took longer.", seen),
                assistant(KEY, plans.id()),
                hold,
                p.f.store.board(),
                "project");
    }

    private void person(
            final @Nullable Map<String, Integer> subAgents, final @Nullable Integer wip) {
        p.plans()
                .setInputs(
                        p.plan().revision(),
                        new InputsChange(null, subAgents, wip, null, null, null, null),
                        "project");
    }

    private void refused(
            final String name, final Map<String, Object> names, final AssistantChange change) {
        refused(name, names, change, p.plan().revision(), DeputyAnswers.Hold.GOES_ON);
    }

    private void refused(
            final String name,
            final Map<String, Object> names,
            final AssistantChange change,
            final long seen,
            final DeputyAnswers.Hold hold) {
        final List<PlanEvent> before = p.events();
        assertThatThrownBy(() -> change(p.plans(), change, seen, hold))
                .as("%s seen at %s", change, seen)
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refusal -> {
                            assertThat(refusal.name()).as("the refusal").isEqualTo(name);
                            assertThat(refusal.parameters())
                                    .as("it names")
                                    .containsAllEntriesOf(names);
                        });
        assertThat(p.events()).as("the events after a refusal").isEqualTo(before);
    }

    private Instant end() {
        return Objects.requireNonNull(p.plan().forecasts().get("ST1")).endByEstimates();
    }

    private static Placement placed(final Plan plan, final String issue) {
        return plan.placements().stream()
                .filter(placement -> placement.group().equals("ST1:" + issue))
                .findFirst()
                .orElseThrow();
    }

    /** The plan as it would be placed now, whatever was written when. */
    private Plan placedNow() {
        return p.plans().preview(p.plan().revision(), NOTHING, null, "project").plan();
    }

    // ---- what each change does ----

    @Test
    void whatIsLeftOfAnIssueMovesTheForecastAsOneEventWithItsMakerAndReason() {
        // Harm: nobody can tell who shortened the plan and why, or the issue's estimate on the
        // tracker is overwritten.
        final Board board = p.f.store.current;
        final int saves = p.f.store.saves;
        final long seen = p.plan().revision();
        final Instant before = end();

        final Plans.InputChanged done =
                change(new AssistantChange.RemainingEstimate("AA3", 10), seen);

        assertThat(p.events(EventKind.INPUT_CHANGED))
                .as("the changes")
                .singleElement()
                .satisfies(
                        event -> {
                            assertThat(event.maker())
                                    .as("its maker")
                                    .isEqualTo(Maker.task("assistant", KEY));
                            assertThat(event.reason().text())
                                    .as("its reason")
                                    .isEqualTo("It took longer.");
                            assertThat(event.revision())
                                    .as("the revision answered")
                                    .isEqualTo(done.revision())
                                    .isEqualTo(seen + 1);
                        });
        assertThat(end()).as("30 minutes less").isEqualTo(before.minus(Duration.ofMinutes(30)));
        assertThat(done.plan()).as("the plan answered is the one that stands").isEqualTo(p.plan());
        assertThat(p.plan().inputs().remaining())
                .as("what is kept, with when it was set")
                .isEqualTo(Map.of("AA3", new Inputs.Remaining(10, T0)));
        assertThat(p.plan().bounds().owners())
                .as("the owners")
                .isEqualTo(Map.of("alpha", "Builder"));
        assertThat(p.f.store.current).as("the board").isSameAs(board);
        assertThat(p.f.store.saves).as("saves of the board").isEqualTo(saves);
    }

    @Test
    void aBlockerOfThePlanHoldsTheIssueBackInThisPlanAlone() {
        // Harm: the issue starts before what it needs, or the tracker shows a blocker nobody set.
        board(Map.of("AA3", List.of("AA1")));
        final Board board = p.f.store.current;
        assertThat(placed(p.plan(), "BB1").startsNow()).as("free to start before").isTrue();
        final Instant before = end();

        change(new AssistantChange.PlanBlocker("BB1", "AA3"));

        assertThat(placed(p.plan(), "BB1"))
                .as("the issue held back")
                .extracting(Placement::startsNow, Placement::reason)
                .containsExactly(false, PlanReasons.BLOCKED_BY);
        assertThat(end()).as("the forecast").isAfter(before);
        assertThat(p.plan().inputs().planBlockers())
                .as("the plan's own blockers")
                .isEqualTo(Map.of("BB1", List.of("AA3")));
        assertThat(p.f.store.current).as("the board").isSameAs(board);
        assertThat(p.events(EventKind.INPUT_CHANGED)).as("the changes").hasSize(1);
    }

    @Test
    void aLanesSubAgentsGoAsHighAsThePersonSetThemAndThePersonsValueStays() {
        // Harm: the assistant buys more than the person allowed, or its lower value takes the
        // person's away for good.
        final AssistantChange one = new AssistantChange.SubAgents("Builder", 1);
        refused("BoundReached", Map.of("lane", "Builder", "most", 0), one);
        person(Map.of("Builder", 1), null);
        final Instant parallel = end();

        change(new AssistantChange.SubAgents("Builder", 0));

        assertThat(end()).as("one after the other").isAfter(parallel);
        assertThat(p.plan().inputs().subAgents()).as("in force").containsEntry("Builder", 0);
        assertThat(p.plan().inputs().person().subAgents())
                .as("the person's")
                .containsEntry("Builder", 1);
        change(one);
        assertThat(end()).as("side by side again").isEqualTo(parallel);
        refused(
                "BoundReached",
                Map.of("lane", "Builder", "most", 1),
                new AssistantChange.SubAgents("Builder", 2));
        assertThat(p.plan().bounds().owners()).as("the owners").containsKey("alpha");
    }

    @Test
    void theWipLimitGoesAsHighAsThePersonSetItAndIsLiftedToThePersons() {
        // Harm: the assistant raises the person's limit, or lifting its own takes the person's.
        person(null, 2);
        final Instant wide = end();

        change(new AssistantChange.WipLimit(1L));

        assertThat(end()).as("one task at a time").isAfter(wide);
        assertThat(p.plan().inputs().wip()).as("in force").isEqualTo(1);
        refused("BoundReached", Map.of("most", 2), new AssistantChange.WipLimit(3L));
        change(new AssistantChange.WipLimit(null));
        assertThat(p.plan().inputs().wip()).as("the person's again").isEqualTo(2);
        assertThat(end()).as("two tasks at a time again").isEqualTo(wide);
    }

    @Test
    void whereThePersonSetNoWipLimitAnyIsSetAndLiftedToNone() {
        // Harm: the assistant cannot slow a plan down, or a limit it set stays for ever.
        change(new AssistantChange.WipLimit(7L));
        assertThat(p.plan().inputs().wip()).as("in force").isEqualTo(7);
        assertThat(p.plan().inputs().person().wip()).as("the person's").isNull();

        change(new AssistantChange.WipLimit(null));

        assertThat(p.plan().inputs().wip()).as("no limit").isNull();
    }

    @Test
    void aValueThePersonSetsAfterwardsMakesTheirsAndTheOneInForceNew() {
        // Harm: the person's new limit is overruled by what the assistant set before.
        person(Map.of("Builder", 2), 5);
        change(new AssistantChange.SubAgents("Builder", 1));
        change(new AssistantChange.WipLimit(1L));
        change(new AssistantChange.RemainingEstimate("AA1", 5));

        person(null, 4);

        assertThat(p.plan().inputs())
                .as("the WIP limit alone is new")
                .returns(4, Inputs::wip)
                .returns(new Inputs.Person(Map.of("Builder", 2), 4), Inputs::person)
                .returns(Map.of("Builder", 1), Inputs::subAgents)
                .returns(Map.of("AA1", new Inputs.Remaining(5, T0)), Inputs::remaining);
        person(Map.of("Builder", 3), null);
        assertThat(p.plan().inputs().subAgents())
                .as("the sub-agents in force")
                .isEqualTo(Map.of("Builder", 3));
        assertThat(p.plan().inputs().wip()).as("the limit stays").isEqualTo(4);
    }

    @Test
    void takingAVariantOverKeepsThePersonsSubAgentsOfALaneItDoesNotName() {
        // Harm: a variant that says nothing of a lane makes the assistant's lower value the
        // person's own.
        p.plans()
                .keepVariant(
                        p.plan().revision(),
                        "narrow",
                        new InputsChange(null, Map.of("Builder", 1), null, null, null, null, null),
                        "project");
        person(Map.of("beta", 2), null);
        change(new AssistantChange.SubAgents("beta", 1));

        p.plans().takeVariant(p.plan().revision(), "narrow", "project");

        assertThat(p.plan().inputs().person().subAgents())
                .as("the person's")
                .isEqualTo(Map.of("Builder", 1, "beta", 2));
    }

    @Test
    void takingAVariantOverMakesItsValuesThePersonsWhereTheAssistantPutTheSameInForce() {
        // Harm: the person takes lower limits, and the assistant raises them past what they took.
        p.plans()
                .keepVariant(
                        p.plan().revision(),
                        "narrow",
                        new InputsChange(null, Map.of("Builder", 1), 2, null, null, null, null),
                        "project");
        person(Map.of("Builder", 3), 4);
        change(new AssistantChange.SubAgents("Builder", 1));
        change(new AssistantChange.WipLimit(2L));

        p.plans().takeVariant(p.plan().revision(), "narrow", "project");

        assertThat(p.plan().inputs().person())
                .as("the person's")
                .isEqualTo(new Inputs.Person(Map.of("Builder", 1), 2));
    }

    @Test
    void aVariantKeepsThePersonsValuesNeverThoseTheAssistantPutInForce() {
        // Harm: a variant about the order alone takes the person's limits away for good.
        person(Map.of("Builder", 3), 4);
        change(new AssistantChange.SubAgents("Builder", 1));
        change(new AssistantChange.WipLimit(2L));
        p.plans()
                .keepVariant(
                        p.plan().revision(),
                        "order",
                        new InputsChange(
                                List.of("BB1", "AA1", "AA3"), null, null, null, null, null, null),
                        "project");

        change(new AssistantChange.WipLimit(3L));

        p.plans().takeVariant(p.plan().revision(), "order", "project");

        assertThat(p.plan().inputs().person())
                .as("the person's")
                .isEqualTo(new Inputs.Person(Map.of("Builder", 3), 4));
    }

    // ---- a remaining estimate over time ----

    @Test
    void whatIsLeftOfAWaitingIssueDoesNotRunDown() {
        // Harm: an issue nobody works seems done after an hour.
        change(new AssistantChange.RemainingEstimate("AA1", 20));

        p.clock.now = T0.plus(Duration.ofMinutes(45));

        final Placement now = placed(placedNow(), "AA1");
        assertThat(Duration.between(now.start(), now.end()))
                .as("the time the issue takes")
                .isEqualTo(Duration.ofMinutes(20));
    }

    @Test
    void whatIsLeftOfARunningIssueRunsDownFromWhenItWasSetAndNeverBelowNothing() {
        // Harm: the plan's end moves away with every minute worked, or lies in the past.
        started("AA1");
        p.clock.now = T0.plus(Duration.ofMinutes(10));
        change(new AssistantChange.RemainingEstimate("AA1", 20));
        final Instant ends = T0.plus(Duration.ofMinutes(30));
        assertThat(placed(p.plan(), "AA1").end()).as("as it was set").isEqualTo(ends);

        p.clock.now = T0.plus(Duration.ofMinutes(25));
        assertThat(placed(placedNow(), "AA1").end()).as("while it is worked").isEqualTo(ends);

        p.clock.now = T0.plus(Duration.ofMinutes(50));
        assertThat(placed(placedNow(), "AA1").end()).as("used up").isEqualTo(p.clock.now);
    }

    @Test
    void whatWasSetBeforeTheIssueBeganRunsDownFromItsStart() {
        // Harm: the time an issue waited is taken off its work.
        change(new AssistantChange.RemainingEstimate("AA1", 20));
        p.clock.now = T0.plus(Duration.ofMinutes(30));

        started("AA1");

        p.clock.now = T0.plus(Duration.ofMinutes(35));
        assertThat(placed(placedNow(), "AA1").end())
                .as("20 minutes from its start")
                .isEqualTo(T0.plus(Duration.ofMinutes(50)));
    }

    private void started(final String issue) {
        final Offered offer =
                offers.stream()
                        .filter(each -> each.task().issues().contains(issue))
                        .findFirst()
                        .orElseThrow();
        p.report(offer, Event.STARTED);
    }

    // ---- the same call ----

    @Test
    void theSameCallCountsOnceAndIsJudgedByNothingAnew() {
        // Harm: a lost answer makes the assistant change the plan twice, or it is told that its
        // own change stands in its way.
        final AssistantChange left = new AssistantChange.RemainingEstimate("AA1", 20);
        final long seen = p.plan().revision();
        final long first = change(left, seen).revision();
        person(null, 3);
        p.plans()
                .held(
                        List.of(
                                new PlanHeld(
                                        PlanHeld.Code.MEMORY_SHORT,
                                        "Too little memory.",
                                        List.of())));
        final List<PlanEvent> events = p.events();

        final Plans.InputChanged again = change(p.plans(), left, seen, DeputyAnswers.Hold.HELD);

        assertThat(again.revision()).as("the first's revision").isEqualTo(first);
        assertThat(again.plan()).as("the plan as it stands").isEqualTo(p.plan());
        assertThat(p.events()).as("the events").isEqualTo(events);
        assertThat(change(reopened(), left, seen, DeputyAnswers.Hold.UNKNOWN).revision())
                .as("after a restart of the planner")
                .isEqualTo(first);
        p.plans().end(p.plan().revision(), "project");
        assertThat(change(left, seen).revision()).as("in the ended plan").isEqualTo(first);
    }

    /** The plan as a planner started anew reads it from what was kept. */
    private Plans reopened() {
        final WorkRun run =
                new WorkRun(
                        p.f.store,
                        p.f.store.rules,
                        p.record,
                        p.clock,
                        p.told::add,
                        p.f.queue,
                        new PlanSetup(
                                p.codec,
                                new PlanSchedule(p.f.store::board, Map::of),
                                work -> Maker.PERSON,
                                p.rules::get,
                                () -> "plan-9",
                                p.told::add,
                                "host-1"));
        return Objects.requireNonNull(run.plans("plan-1"));
    }

    @Test
    void anotherTaskAnotherReasonOrAnotherValueIsAnotherCall() {
        // Harm: a call is answered as done though nothing of it was.
        final AssistantChange left = new AssistantChange.RemainingEstimate("AA1", 20);
        final long seen = p.plan().revision();
        change(left, seen);

        refused(
                "PlanChanged",
                Map.of("project", "project"),
                new AssistantChange.RemainingEstimate("AA1", 21),
                seen,
                DeputyAnswers.Hold.GOES_ON);
        final Plans plans = p.plans();
        assertThatThrownBy(
                        () ->
                                plans.changeInputs(
                                        new Plans.InputCall(left, "It took longer.", seen),
                                        assistant("another", "plan-1"),
                                        DeputyAnswers.Hold.GOES_ON,
                                        p.f.store.board(),
                                        "project"))
                .as("another task")
                .hasMessageContaining("changed since");
        assertThatThrownBy(
                        () ->
                                plans.changeInputs(
                                        new Plans.InputCall(left, "Another reason.", seen),
                                        assistant(KEY, "plan-1"),
                                        DeputyAnswers.Hold.GOES_ON,
                                        p.f.store.board(),
                                        "project"))
                .as("another reason")
                .hasMessageContaining("changed since");
    }

    @Test
    void theFoldOfTheSameEventsGivesTheSamePlan() {
        // Harm: a restart reads another plan than the one that ran.
        person(Map.of("Builder", 2), 5);
        change(new AssistantChange.RemainingEstimate("AA1", 20));
        change(new AssistantChange.PlanBlocker("BB1", "AA3"));
        change(new AssistantChange.SubAgents("Builder", 1));
        change(new AssistantChange.WipLimit(1L));

        Plan folded = null;
        for (final PlanEvent event : p.events()) {
            folded = PlanFold.apply(folded, event);
        }

        assertThat(folded).as("the plan of the events alone").isEqualTo(p.plan());
    }

    // ---- what is refused ----

    @Test
    void aTaskOfAnotherPlanOrWithoutTheRightChangesNothing() {
        // Harm: any task of the project steers a plan that is not its own.
        final Offered builder = offers.getFirst();
        started(builder.task().issues().getFirst());
        final List<PlanEvent> events = p.events();
        final Plans.InputCall call =
                new Plans.InputCall(new AssistantChange.WipLimit(1L), "Slow.", 1);

        for (final Map.Entry<String, String> each :
                Map.of("plan-1", "NeedsRight", "plan-2", "NotThisPlan").entrySet()) {
            final DeputyReports.Caller judged =
                    work ->
                            TaskRole.inPlan(
                                    work, "task", builder.offer(), each.getKey(), Role.Right.PLAN);
            assertThatThrownBy(
                            () ->
                                    Objects.requireNonNull(p.run.plans(each.getKey()))
                                            .changeInputs(
                                                    call,
                                                    judged,
                                                    DeputyAnswers.Hold.GOES_ON,
                                                    p.f.store.board(),
                                                    "project"))
                    .as("a builder in %s", each.getKey())
                    .isInstanceOfSatisfying(
                            WorkRefusal.class,
                            refusal ->
                                    assertThat(refusal.name())
                                            .as("the refusal")
                                            .isEqualTo(each.getValue()));
        }
        assertThat(p.events()).as("the plan's events").isEqualTo(events);
    }

    @Test
    void anUnknownPlanIsNoneAndGetsNoJournal() {
        // Harm: a mistyped id leaves a plan behind.
        final Plans none = Objects.requireNonNull(p.run.plans("plan-7"));

        assertThatThrownBy(
                        () ->
                                change(
                                        none,
                                        new AssistantChange.WipLimit(1L),
                                        1,
                                        DeputyAnswers.Hold.GOES_ON))
                .as("a plan the project does not hold")
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refusal -> assertThat(refusal.name()).as("it").isEqualTo("NoPlan"));
        assertThat(p.record.written()).as("the plans written to").doesNotContain("plan-7");
    }

    @Test
    void aPlanHeldPastABoundOrEndedTakesNoChangeAndOneNotLookedAtYetIsBusy() {
        // Harm: the assistant changes a plan the person stopped.
        final AssistantChange wip = new AssistantChange.WipLimit(1L);
        final long seen = p.plan().revision();
        final Map<String, Object> held = Map.of("plan", "plan-1", "state", "HELD");
        refused("PlanNotRunning", held, wip, seen, DeputyAnswers.Hold.HELD);
        refused("PlanNotRunning", held, wip, seen, DeputyAnswers.Hold.OVER_BOUND);
        assertThatThrownBy(() -> change(p.plans(), wip, seen, DeputyAnswers.Hold.UNKNOWN))
                .as("before the first look")
                .isInstanceOf(StoreException.Busy.class);

        // Its deputy's silence keeps this plan alone, which no pass says of the project.
        p.plans().held(List.of(new PlanHeld(PlanHeld.Code.NO_DEPUTY)));
        refused("PlanNotRunning", held, wip, p.plan().revision(), DeputyAnswers.Hold.GOES_ON);
        p.plans().held(List.of());

        p.clock.now = p.plan().bounds().end();
        refused(
                "PlanNotRunning",
                Map.of("plan", "plan-1", "state", "ENDED"),
                wip,
                seen,
                DeputyAnswers.Hold.HELD);
    }

    @Test
    void placementsTasksAndNamesSinceTheRevisionSeenDoNotCount() {
        // Harm: a busy plan refuses every change of its assistant.
        final long seen = p.plan().revision();
        started("AA1");
        p.plans().rename(p.plan().revision(), "Another name", "project");
        assertThat(p.plan().revision()).as("the plan went on").isGreaterThan(seen);

        change(new AssistantChange.WipLimit(1L), seen);

        assertThat(p.plan().inputs().wip()).as("in force").isEqualTo(1);
    }

    /** What changes a plan so that its assistant has to look anew. */
    enum Since {
        INPUT,
        BOUND,
        SCOPE,
        STATE
    }

    @ParameterizedTest
    @EnumSource(Since.class)
    void aChangeOfWhatWasJudgedSinceTheRevisionSeenIsRefused(final Since since) {
        // Harm: the assistant decides on a plan the person changed meanwhile.
        final long seen = p.plan().revision();
        switch (since) {
            case INPUT -> person(null, 3);
            case BOUND -> event(EventKind.BOUND_CHANGED, Map.of("tokens", "5000000"));
            case SCOPE -> event(EventKind.SCOPE_CHANGED, Map.of("issues", "CC1"));
            case STATE -> {
                p.plans()
                        .held(
                                List.of(
                                        new PlanHeld(
                                                PlanHeld.Code.MEMORY_SHORT,
                                                "Too little.",
                                                List.of())));
                p.plans().held(List.of());
            }
        }

        refused(
                "PlanChanged",
                Map.of("project", "project"),
                new AssistantChange.WipLimit(1L),
                seen,
                DeputyAnswers.Hold.GOES_ON);
        change(new AssistantChange.WipLimit(1L));
        assertThat(p.plan().inputs().wip()).as("after a new look").isEqualTo(1);
    }

    private void event(final EventKind kind, final Map<String, String> change) {
        p.record.commitPlan(
                "plan-1",
                revision ->
                        p.codec.line(
                                new PlanEvent(
                                        revision,
                                        p.clock.instant(),
                                        kind,
                                        Maker.PERSON,
                                        PlanReasons.INPUTS_SET,
                                        null,
                                        "ST2",
                                        change)));
    }

    @Test
    void aRevisionTheLogKeepsNoMoreIsRefusedAsChanged() {
        // Harm: a change the log dropped is taken for none.
        final PlannedRecord little =
                new PlannedRecord(
                        p.f.record,
                        p.codec,
                        p.clock,
                        new PlanStore.Retention(Duration.ofDays(7), 2, 16L * 1024 * 1024));
        final List<PlanStore.Line> lines =
                p.record.plan("plan-1").read(1, Integer.MAX_VALUE).lines();
        little.plan("plan-1").committed(lines);
        for (int renames = 0; renames < 3; renames++) {
            final String name = "Name " + renames;
            little.commitPlan(
                    "plan-1",
                    revision ->
                            p.codec.line(
                                    new PlanEvent(
                                            revision,
                                            T0,
                                            EventKind.PLAN_RENAMED,
                                            Maker.PERSON,
                                            PlanReasons.RENAMED,
                                            null,
                                            "plan-1",
                                            Map.of(PlanFold.NAME, name))));
        }
        final PlanJournal journal = little.plan("plan-1");
        final Plans plans = reopened(little);

        assertThatThrownBy(
                        () ->
                                change(
                                        plans,
                                        new AssistantChange.WipLimit(1L),
                                        1,
                                        DeputyAnswers.Hold.GOES_ON))
                .as("a revision dropped from the log")
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refusal -> assertThat(refusal.name()).as("it").isEqualTo("PlanChanged"));
        change(
                plans,
                new AssistantChange.WipLimit(1L),
                journal.last() - 1,
                DeputyAnswers.Hold.GOES_ON);
        assertThat(Objects.requireNonNull(plans.plan()).inputs().wip())
                .as("seen as far as the log goes")
                .isEqualTo(1);
    }

    private Plans reopened(final PlannedRecord record) {
        return new Plans(
                "plan-1",
                record,
                new PlanSetup(
                        p.codec,
                        new PlanSchedule(p.f.store::board, Map::of),
                        work -> Maker.PERSON,
                        p.rules::get,
                        () -> "plan-9",
                        p.told::add,
                        "host-1"),
                p.clock,
                p.f.store::board,
                () -> {
                    throw new IllegalStateException("no save is read");
                },
                new java.util.concurrent.atomic.AtomicInteger());
    }

    @Test
    void valuesOutOfTheirBoundsAreRefusedBeforeThePersonsBoundIsLookedAt() {
        // Harm: the assistant is told to ask the person for more of what nobody may have.
        final Map<String, Object> project = Map.of("project", "project");
        for (final AssistantChange change :
                List.of(
                        new AssistantChange.RemainingEstimate("AA1", 0),
                        new AssistantChange.RemainingEstimate("AA1", 100_001),
                        new AssistantChange.SubAgents("Builder", 5),
                        new AssistantChange.SubAgents("Builder", -1),
                        new AssistantChange.WipLimit(0L),
                        new AssistantChange.WipLimit(1L << 40))) {
            refused("InvalidInput", project, change);
        }
        final AssistantChange wip = new AssistantChange.WipLimit(1L);
        refused("InvalidInput", project, wip, p.plan().revision() + 1, DeputyAnswers.Hold.GOES_ON);
        refused("InvalidInput", project, wip, 0, DeputyAnswers.Hold.GOES_ON);
        refused(
                "InvalidInput",
                Map.of("project", "project", "lane", "alpha"),
                new AssistantChange.SubAgents("alpha", 0));
        change(new AssistantChange.RemainingEstimate("AA1", 100_000));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "two\nlines"})
    void aReasonThatIsNoLineOfWordsIsRefused(final String reason) {
        // Harm: a change of the plan stands with nothing that says why.
        final long seen = p.plan().revision();

        assertThatThrownBy(
                        () ->
                                p.plans()
                                        .changeInputs(
                                                new Plans.InputCall(
                                                        new AssistantChange.WipLimit(1L),
                                                        reason,
                                                        seen),
                                                assistant(KEY, "plan-1"),
                                                DeputyAnswers.Hold.GOES_ON,
                                                p.f.store.board(),
                                                "project"))
                .as("the reason '%s'", reason)
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refusal -> assertThat(refusal.name()).as("it").isEqualTo("InvalidInput"));
    }

    @Test
    void anIssueOfAnotherPlanIsRefusedByItsId() {
        // Harm: one plan's assistant changes what another plan works.
        refused(
                "NotInPlan",
                Map.of("plan", "plan-1", "issue", "CC1"),
                new AssistantChange.RemainingEstimate("CC1", 5));
        refused(
                "NotInPlan",
                Map.of("plan", "plan-1", "issue", "CC1"),
                new AssistantChange.PlanBlocker("CC1", "CC2"));
        refused(
                "NotInPlan",
                Map.of("plan", "plan-1", "issue", "CC1"),
                new AssistantChange.PlanBlocker("AA1", "CC1"));
    }

    @Test
    void aBlockerThatMakesACircleIsRefusedWhoeverSetTheOthers() {
        // Harm: two issues wait for each other and the plan never ends.
        final Map<String, Object> waits = Map.of("project", "project", "issue", "AA1");
        refused("InvalidInput", waits, new AssistantChange.PlanBlocker("AA1", "AA1"));

        board(Map.of("AA3", List.of("AA1")));
        change(new AssistantChange.PlanBlocker("BB1", "AA3"));

        refused("InvalidInput", waits, new AssistantChange.PlanBlocker("AA1", "BB1"));
    }

    @Test
    void aBlockerThatWaitsForAnIssueOfTheSameWaitingTaskIsRefused() {
        // Harm: the task waits for a blocker that waits for the task, and both stand for ever.
        assertThat(offers).as("one task of both").anyMatch(o -> o.task().issues().size() == 2);
        change(new AssistantChange.PlanBlocker("BB1", "AA1"));

        refused(
                "InvalidInput",
                Map.of("project", "project", "issue", "AA3"),
                new AssistantChange.PlanBlocker("AA3", "BB1"));
        change(new AssistantChange.PlanBlocker("AA3", "AA1"));
    }

    @Test
    void aBlockerThatASubIssueOfTheIssueHoldsBackIsRefused() {
        // Harm: the issue waits for its sub-issue, that for the blocker, and that for the issue.
        final Board was = p.f.store.current;
        final List<Issue> issues = new java.util.ArrayList<>(was.issues());
        issues.add(child("AA1.1", "AA1", List.of("BB1")));
        p.f.store.current =
                new Board(
                        was.revision(), was.workflow(), was.stories(), issues, was.repositories());

        refused(
                "InvalidInput",
                Map.of("project", "project", "issue", "BB1"),
                new AssistantChange.PlanBlocker("BB1", "AA1"));
    }

    private static Issue child(final String id, final String parent, final List<String> blockers) {
        return new Issue(
                id, "alpha", id, "Backlog", "S", blockers, parent, null, "Text.", null, null, 5.0,
                null);
    }

    @Test
    void aBlockerARunStillWaitsForCountsForACircle() {
        // Harm: a link gone from the board while its blocker is reworked closes a circle unseen.
        final Snapshot work = p.f.record.value;
        final Map<String, Run> runs = new LinkedHashMap<>();
        work.runs().forEach((key, run) -> runs.put(key, waiting(run)));
        p.f.record.value = work.withRuns(work.generation(), runs);

        refused(
                "InvalidInput",
                Map.of("project", "project", "issue", "AA1"),
                new AssistantChange.PlanBlocker("AA1", "BB1"));
    }

    /** The run with BB1 held back for AA1, which no link of the board says. */
    private static Run waiting(final Run run) {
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
                run.placeOffers(),
                List.of("BB1"),
                Map.of("BB1", List.of("AA1")),
                run.seenDone(),
                run.issue(),
                run.lastReleaseEnd(),
                run.analysis());
    }

    @Test
    void aBlockerTheIssueHasAlreadyChangesNothing() {
        // Harm: the plan's log fills with changes that change nothing.
        board(Map.of("AA3", List.of("AA1")));
        change(new AssistantChange.PlanBlocker("BB1", "AA3"));
        final List<PlanEvent> events = p.events();
        final long stands = p.plan().revision();

        for (final AssistantChange has :
                List.of(
                        new AssistantChange.PlanBlocker("AA3", "AA1"),
                        new AssistantChange.PlanBlocker("BB1", "AA3"))) {
            assertThat(change(has).revision()).as("%s", has).isEqualTo(stands);
        }

        assertThat(p.events()).as("the events").isEqualTo(events);
    }

    @Test
    void anEventTooLongForTheLogLeavesThePlanAsItWas() {
        // Harm: a change stands without the placements it gave, or half of them.
        p.codec.tooLong = event -> event.kind() == EventKind.PLACED;
        final Plan before = p.plan();

        refused(
                "InvalidInput",
                Map.of("project", "project"),
                new AssistantChange.RemainingEstimate("AA3", 10));

        assertThat(p.plan()).as("the plan").isEqualTo(before);
        assertThat(before.forecasts().get("ST1"))
                .as("its forecast stands")
                .isInstanceOf(Forecast.class);
    }
}
