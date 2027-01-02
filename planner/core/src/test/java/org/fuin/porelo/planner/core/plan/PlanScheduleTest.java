package org.fuin.porelo.planner.core.plan;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** A plan's groups are placed by list scheduling over its inputs, each with its reason. */
class PlanScheduleTest {

    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

    private static Instant at(final long minutes) {
        return T0.plus(Duration.ofMinutes(minutes));
    }

    /**
     * A plan of stories, each with its issues, and the inputs the test gives; a story the order
     * names stands for its issues, in their order, as the person orders a story's issues together.
     */
    private static Plan plan(final Inputs inputs, final Map<String, List<String>> stories) {
        final List<String> issues = new ArrayList<>();
        for (final String named : inputs.order()) {
            issues.addAll(stories.getOrDefault(named, List.of(named)));
        }
        return new Plan(
                "plan-1",
                PlanState.RUNNING,
                1,
                T0,
                Scope.of(stories),
                Bounds.of(at(12 * 60), 1),
                new Inputs(
                        issues,
                        inputs.estimates(),
                        inputs.blockers(),
                        inputs.subAgents(),
                        inputs.wip(),
                        inputs.waits()),
                List.of(),
                Map.of(),
                Map.of(),
                List.of(),
                null);
    }

    private static Inputs order(final String... stories) {
        return new Inputs(List.of(stories), Map.of(), Map.of(), Map.of(), null, Map.of());
    }

    private static PlanSchedule.Item open(
            final String issue,
            final String story,
            final String repository,
            final @Nullable Double minutes,
            final String... blockers) {
        return new PlanSchedule.Item(
                issue,
                story,
                repository,
                minutes,
                false,
                null,
                List.of(blockers),
                PlanSchedule.State.OPEN,
                null,
                false);
    }

    private static PlanSchedule.Item withState(
            final PlanSchedule.Item item,
            final PlanSchedule.State state,
            final @Nullable Instant since) {
        return new PlanSchedule.Item(
                item.issue(),
                item.story(),
                item.repository(),
                item.minutes(),
                item.remaining(),
                item.p80(),
                item.blockers(),
                state,
                since,
                item.held(),
                item.parent(),
                item.size(),
                item.leftAt());
    }

    private static PlanSchedule.Facts facts(
            final Map<String, String> priorities, final PlanSchedule.Item... items) {
        return new PlanSchedule.Facts(List.of(items), priorities);
    }

    private static Map<String, List<String>> scope(final PlanSchedule.Item... items) {
        final Map<String, List<String>> stories = new LinkedHashMap<>();
        for (final PlanSchedule.Item item : items) {
            stories.computeIfAbsent(item.story(), key -> new ArrayList<>()).add(item.issue());
        }
        return stories;
    }

    private static Placement placed(final PlanPlacements.Schedule schedule, final String group) {
        return schedule.placements().stream()
                .filter(placement -> placement.group().equals(group))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no placement of " + group));
    }

    private static PlanSchedule.Item subIssue(
            final String issue,
            final String story,
            final String repository,
            final @Nullable Double minutes,
            final String parent) {
        return new PlanSchedule.Item(
                issue,
                story,
                repository,
                minutes,
                false,
                null,
                List.of(),
                PlanSchedule.State.OPEN,
                null,
                false,
                parent);
    }

    private static Placement step(final PlanPlacements.Schedule schedule, final String step) {
        return schedule.placements().stream()
                .filter(placement -> step.equals(placement.step()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no step " + step));
    }

    // Harm: the next plan promises the uncalibrated two-hour end.
    @Test
    void aTwoHourGroupUnderAQuarterFactorEndsAfterThirtyMinutes() {
        final PlanSchedule.Item item = open("II1", "ST1", "alpha", 120.0);
        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(
                        plan(order("ST1"), scope(item)),
                        facts(Map.of(), item),
                        T0,
                        new Calibration(0.25, 3, 1, Calibration.Source.MEASURED));
        assertThat(schedule.ends().get("ST1").byEstimates())
                .as("the whole estimate is multiplied before placement")
                .isEqualTo(at(30));
    }

    // Harm: a project with too few finished stories gets placements that differ from today's.
    @Test
    void withoutAMeasurementATwoHourGroupStillEndsAfterTwoHours() {
        final PlanSchedule.Item item = open("II1", "ST1", "alpha", 120.0);
        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(
                        plan(order("ST1"), scope(item)),
                        facts(Map.of(), item),
                        T0,
                        new Calibration(1, 2, 1, Calibration.Source.NONE));
        assertThat(schedule.ends().get("ST1").byEstimates())
                .as("factor 1 leaves the estimate as it is")
                .isEqualTo(at(120));
    }

    // Harm: another plan ending silently changes an already running plan's forecast.
    @Test
    void schedulingARunningPlanUsesTheFactorFrozenAtItsStart() {
        final PlanSchedule.Item item = open("II1", "ST1", "alpha", 120.0);
        final Plan running =
                plan(order("ST1"), scope(item))
                        .measured(
                                new Calibration(0.25, 3, 1, Calibration.Source.MEASURED),
                                null,
                                null);
        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(running, facts(Map.of(), item), T0);
        assertThat(schedule.ends().get("ST1").byEstimates())
                .as("normal recomputes use the plan's frozen factor")
                .isEqualTo(at(30));
    }

    // Harm: the pessimistic forecast keeps uncalibrated durations after the ordinary end changed.
    @Test
    void aQuarterFactorScalesTheWholeP80AsWellAsTheEstimate() {
        final PlanSchedule.Item item =
                new PlanSchedule.Item(
                        "II1",
                        "ST1",
                        "alpha",
                        120.0,
                        false,
                        180.0,
                        List.of(),
                        PlanSchedule.State.OPEN,
                        null,
                        false);
        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(
                        plan(order("ST1"), scope(item)),
                        facts(Map.of(), item),
                        T0,
                        new Calibration(0.25, 3, 1, Calibration.Source.MEASURED));
        assertThat(schedule.ends().get("ST1").withEveryIssueAtP80())
                .as("the whole p80 is multiplied before placement")
                .isEqualTo(at(45));
    }

    // Harm: calibration overrides a remaining duration the person explicitly set.
    @Test
    void aRemainingFigureIsNotCalibrated() {
        final PlanSchedule.Item item =
                new PlanSchedule.Item(
                        "II1",
                        "ST1",
                        "alpha",
                        120.0,
                        true,
                        180.0,
                        List.of(),
                        PlanSchedule.State.RUNNING,
                        T0,
                        false);
        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(
                        plan(order("ST1"), scope(item)),
                        facts(Map.of(), item),
                        T0,
                        new Calibration(0.25, 3, 1, Calibration.Source.MEASURED));
        assertThat(schedule.ends().get("ST1").byEstimates())
                .as("the person's remaining minutes stay whole")
                .isEqualTo(at(120));
        assertThat(schedule.ends().get("ST1").withEveryIssueAtP80())
                .as("the person's remaining p80 stays whole")
                .isEqualTo(at(180));
    }

    @Test
    void aBlockerThatIsASubIssueStartsItsReceiverAtTheStepsEnd() {
        // Harm: an early contract is modelled as a wait for the whole delivering issue, or as a
        // hold without a time, so the receiver's start is either too late or unknown.
        final PlanSchedule.Item delivering = open("DD1", "ST1", "alpha", 100.0);
        final PlanSchedule.Item contract = subIssue("DD1.1", "ST1", "alpha", 40.0, "DD1");
        final PlanSchedule.Item receiver = open("RR1", "ST2", "beta", 30.0, "DD1.1");

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(
                        plan(order("ST1", "ST2"), scope(delivering, receiver)),
                        facts(Map.of(), delivering, contract, receiver),
                        T0);

        final Placement step = step(schedule, "DD1.1");
        assertThat(step.group()).as("the step's group").isEqualTo("ST1:DD1:DD1.1");
        assertThat(step.parent()).as("the step names its issue's group").isEqualTo("ST1:DD1");
        assertThat(step.lane()).as("the step's lane is its issue's").isEqualTo("alpha");
        assertThat(step.start()).as("the step starts first").isEqualTo(T0);
        assertThat(step.end()).as("the step takes its own minutes").isEqualTo(at(40));
        final Placement rest = placed(schedule, "ST1:DD1");
        assertThat(rest.start()).as("the issue's rest follows its step").isEqualTo(at(40));
        assertThat(rest.end()).as("the issue keeps its whole time").isEqualTo(at(100));
        assertThat(rest.needs()).as("the issue's own step is no need").isEmpty();
        final Placement waiting = placed(schedule, "ST2:RR1");
        assertThat(waiting.start()).as("the receiver starts at the step's end").isEqualTo(at(40));
        assertThat(waiting.needs()).as("the receiver needs the step").containsExactly(step.group());
    }

    @Test
    void aListedSubIssueThatWaitsForItsIssueIsAGroupAfterItAndNoStep() {
        // Harm: the issue waits for its sub-issue and the sub-issue for its issue, also through
        // another one, so the plan starts neither.
        final PlanSchedule.Item issue = open("DD1", "ST1", "alpha", 100.0);
        final PlanSchedule.Item direct =
                waiting(subIssue("DD1.1", "ST1", "alpha", 40.0, "DD1"), "DD1");
        final PlanSchedule.Item between = open("DD2", "ST1", "alpha", 20.0, "DD1");
        final PlanSchedule.Item through =
                waiting(subIssue("DD1.2", "ST1", "alpha", 40.0, "DD1"), "DD2");
        final PlanSchedule.Item free = subIssue("DD1.3", "ST1", "alpha", 10.0, "DD1");

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(
                        plan(order("ST1"), scope(issue, direct, between, through, free)),
                        facts(Map.of(), issue, direct, between, through, free),
                        T0);

        assertThat(schedule.placements().stream().map(Placement::group))
                .containsExactlyInAnyOrder(
                        "ST1:DD1", "ST1:DD1:DD1.3", "ST1:DD1.1", "ST1:DD1.2", "ST1:DD2");
        assertThat(step(schedule, "DD1.3").startsNow()).as("the one that waits not").isTrue();
        assertThat(placed(schedule, "ST1:DD1").start()).isEqualTo(at(10));
        assertThat(placed(schedule, "ST1:DD1.1").needs()).containsExactly("ST1:DD1");
        assertThat(placed(schedule, "ST1:DD1.2").needs()).containsExactly("ST1:DD2");
    }

    @Test
    void aSubIssueThePlanDoesNotListStaysAStepThoughItNamesItsIssueAsBlocker() {
        // Harm: a link from an issue's own part to the issue keeps the issue from starting.
        final PlanSchedule.Item issue = open("DD1", "ST1", "alpha", 100.0);
        final PlanSchedule.Item part =
                waiting(subIssue("DD1.1", "ST1", "alpha", 40.0, "DD1"), "DD1");

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(
                        plan(order("ST1"), scope(issue)), facts(Map.of(), issue, part), T0);

        assertThat(step(schedule, "DD1.1").startsNow()).isTrue();
        assertThat(placed(schedule, "ST1:DD1").start()).isEqualTo(at(40));
    }

    private static PlanSchedule.Item waiting(final PlanSchedule.Item item, final String blocker) {
        return new PlanSchedule.Item(
                item.issue(),
                item.story(),
                item.repository(),
                item.minutes(),
                item.remaining(),
                item.p80(),
                List.of(blocker),
                item.state(),
                item.since(),
                item.held(),
                item.parent());
    }

    @Test
    void aReceiverOfTheWholeIssueStartsAtItsEndAndNeedsItsGroup() {
        // Harm: a receiver of the whole issue is started at its step's end, before the issue is
        // built.
        final PlanSchedule.Item delivering = open("DD1", "ST1", "alpha", 100.0);
        final PlanSchedule.Item contract = subIssue("DD1.1", "ST1", "alpha", 40.0, "DD1");
        final PlanSchedule.Item receiver = open("RR1", "ST2", "beta", 30.0, "DD1");

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(
                        plan(order("ST1", "ST2"), scope(delivering, receiver)),
                        facts(Map.of(), delivering, contract, receiver),
                        T0);

        final Placement waiting = placed(schedule, "ST2:RR1");
        assertThat(waiting.start()).as("the receiver starts at the issue's end").isEqualTo(at(100));
        assertThat(waiting.needs()).as("the receiver needs the issue").containsExactly("ST1:DD1");
    }

    @Test
    void aClosedSubIssuePlacesNoStepAndItsIssueKeepsItsEstimate() {
        // Harm: work already done is placed again, or taken off the issue's time.
        final PlanSchedule.Item delivering = open("DD1", "ST1", "alpha", 100.0);
        final PlanSchedule.Item contract =
                withState(
                        subIssue("DD1.1", "ST1", "alpha", 40.0, "DD1"),
                        PlanSchedule.State.DONE,
                        null);

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(
                        plan(order("ST1"), scope(delivering)),
                        facts(Map.of(), delivering, contract),
                        T0);

        assertThat(schedule.placements()).as("one placement, the issue's").hasSize(1);
        assertThat(placed(schedule, "ST1:DD1").end())
                .as("the issue keeps its whole estimate")
                .isEqualTo(at(100));
    }

    @Test
    void theCriticalPathIsTheChainOfWaitsBackFromTheLastEnd() {
        // Harm: the person shortens work that does not set the plan's end.
        final PlanSchedule.Item delivering = open("DD1", "ST1", "alpha", 100.0);
        final PlanSchedule.Item contract = subIssue("DD1.1", "ST1", "alpha", 40.0, "DD1");
        final PlanSchedule.Item receiver = open("RR1", "ST2", "beta", 90.0, "DD1.1");
        final PlanSchedule.Item aside = open("GG1", "ST3", "gamma", 20.0);

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(
                        plan(order("ST1", "ST2", "ST3"), scope(delivering, receiver, aside)),
                        facts(Map.of(), delivering, contract, receiver, aside),
                        T0);

        assertThat(
                        schedule.placements().stream()
                                .filter(Placement::critical)
                                .map(Placement::group)
                                .toList())
                .as("the step and the receiver that ends last, nothing else")
                .containsExactlyInAnyOrder("ST1:DD1:DD1.1", "ST2:RR1");
    }

    @Test
    void aStepItsNeedsAndTheCriticalPathAreJournaledAndFoldBackAsPlaced() {
        // Harm: a restart forgets which group is a step, what a receiver needs or the critical
        // path.
        final PlanSchedule.Item delivering = open("DD1", "ST1", "alpha", 100.0);
        final PlanSchedule.Item contract = subIssue("DD1.1", "ST1", "alpha", 40.0, "DD1");
        final PlanSchedule.Item receiver = open("RR1", "ST2", "beta", 90.0, "DD1.1");
        final Plan plan = plan(order("ST1", "ST2"), scope(delivering, receiver));
        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(plan, facts(Map.of(), delivering, contract, receiver), T0);

        Plan folded = plan;
        long revision = 2;
        for (final PlanEvent event : PlanWrites.placements(plan, schedule, 0, T0)) {
            folded =
                    java.util.Objects.requireNonNull(
                            PlanFold.apply(folded, event.withRevision(revision++)));
        }

        assertThat(folded.placements())
                .as("the placements read back")
                .isEqualTo(schedule.placements());
        assertThat(PlanWrites.placements(folded, schedule, 0, T0))
                .as("nothing moved once they are kept")
                .isEmpty();
    }

    @Test
    void aPlacementWrittenBeforeStepsChangesOnceWhenItGainsItsCriticalMark() {
        // Harm: an old journal is refused, or its placements are never brought up to date.
        final PlanSchedule.Item a = open("AA1", "ST1", "alpha", 30.0);
        final Plan bare = plan(order("ST1"), scope(a));
        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(bare, facts(Map.of(), a), T0);
        final Placement now = placed(schedule, "ST1:AA1");
        final Plan old =
                new Plan(
                        bare.id(),
                        bare.state(),
                        bare.revision(),
                        bare.started(),
                        bare.scope(),
                        bare.bounds(),
                        bare.inputs(),
                        List.of(
                                new Placement(
                                        now.group(),
                                        now.lane(),
                                        now.kind(),
                                        now.order(),
                                        now.reason(),
                                        now.startsNow(),
                                        now.start(),
                                        now.end())),
                        Map.of(),
                        Map.of(),
                        List.of(),
                        null);

        assertThat(PlanWrites.placements(old, schedule, 0, T0))
                .as("one event, carrying the mark")
                .singleElement()
                .satisfies(event -> assertThat(event.change()).containsEntry("critical", "true"));
    }

    @Test
    void aPlanWithoutBlockersMarksTheGroupThatEndsLast() {
        // Harm: no group, or every group, is shown as setting the plan's end.
        final PlanSchedule.Item a = open("AA1", "ST1", "alpha", 30.0);
        final PlanSchedule.Item b = open("BB1", "ST2", "beta", 50.0);

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(
                        plan(order("ST1", "ST2"), scope(a, b)), facts(Map.of(), a, b), T0);

        assertThat(placed(schedule, "ST2:BB1").critical()).as("the last end").isTrue();
        assertThat(placed(schedule, "ST1:AA1").critical()).as("the other").isFalse();
    }

    /** A plan whose bounds name the agent of each repository and whose inputs its sub-agents. */
    private static Plan owned(
            final Map<String, String> owners,
            final Map<String, Integer> subAgents,
            final Map<String, List<String>> stories) {
        return new Plan(
                "plan-1",
                PlanState.RUNNING,
                1,
                T0,
                Scope.of(stories),
                new Bounds(at(12 * 60), 1, Map.of(), Map.of(), owners),
                new Inputs(List.of(), Map.of(), Map.of(), subAgents, null, Map.of()),
                List.of(),
                Map.of(),
                Map.of(),
                List.of(),
                null);
    }

    @Test
    void oneOwnerOfFiveRepositoriesWorksTheirTasksOneAfterAnotherOnItsLane() {
        // Harm: one agent is planned on five repositories at once, so every story looks done
        // hours before the agent can build them.
        final Map<String, String> owners = new LinkedHashMap<>();
        final List<PlanSchedule.Item> items = new ArrayList<>();
        for (int n = 1; n <= 5; n++) {
            owners.put("repo" + n, "Planner");
            items.add(open("IS" + n, "ST" + n, "repo" + n, 30.0));
        }
        final PlanSchedule.Item[] all = items.toArray(PlanSchedule.Item[]::new);

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(
                        owned(owners, Map.of(), scope(all)), facts(Map.of(), all), T0);

        assertThat(schedule.placements())
                .as("every issue on its owner's lane, on the agent's own row")
                .allSatisfy(
                        placement -> {
                            assertThat(placement.lane()).isEqualTo("Planner");
                            assertThat(placement.subLane()).isNull();
                        });
        assertThat(schedule.placements().stream().filter(Placement::startsNow))
                .as("one issue starts now")
                .hasSize(1);
        assertThat(schedule.placements().stream().map(Placement::start))
                .as("the others follow one after another")
                .containsExactly(T0, at(30), at(60), at(90), at(120));
        assertThat(schedule.ends().get("ST5").byEstimates())
                .as("the last story ends after their sum")
                .isEqualTo(at(150));
    }

    @Test
    void twoSubAgentsWorkThreeIssuesOfOneTaskAtOnceEachSubAgentATenthLonger() {
        // Harm: sub-agents shorten nothing, or the plan shows no row for the agent that works it.
        final PlanSchedule.Item a1 = open("AA1", "ST1", "alpha", 60.0);
        final PlanSchedule.Item a2 = open("AA2", "ST1", "alpha", 60.0);
        final PlanSchedule.Item a3 = open("AA3", "ST1", "alpha", 60.0);

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(
                        owned(Map.of("alpha", "Planner"), Map.of("Planner", 2), scope(a1, a2, a3)),
                        facts(Map.of(), a1, a2, a3),
                        T0);

        assertThat(placed(schedule, "ST1:AA1"))
                .as("the first issue, on the agent's own row")
                .extracting(
                        Placement::lane,
                        Placement::subLane,
                        Placement::repository,
                        Placement::startsNow,
                        Placement::start,
                        Placement::end)
                .containsExactly("Planner", null, "alpha", true, T0, at(60));
        assertThat(placed(schedule, "ST1:AA2"))
                .as("the second, on the first sub-agent's row, a tenth longer")
                .extracting(
                        Placement::subLane, Placement::startsNow, Placement::start, Placement::end)
                .containsExactly("sub-agent 1", true, T0, at(66));
        assertThat(placed(schedule, "ST1:AA3"))
                .as("the third, on the second sub-agent's row")
                .extracting(Placement::subLane, Placement::start, Placement::end)
                .containsExactly("sub-agent 2", T0, at(66));
        assertThat(schedule.ends().get("ST1").byEstimates())
                .as("the story ends with its last issue")
                .isEqualTo(at(66));
    }

    private static PlanSchedule.Item running(final String issue, final double minutes) {
        return withState(open(issue, "ST1", "alpha", minutes), PlanSchedule.State.RUNNING, T0);
    }

    @Test
    void twoIssuesAtWorkOnALaneWithoutSubAgentsStandEachOnARowOfItsOwn() {
        // Harm: two issues a task really works are drawn over each other on one row, and the
        // lane's extra row is then handed to work not yet started.
        final PlanSchedule.Item a1 = running("AA1", 60.0);
        final PlanSchedule.Item a2 = running("AA2", 30.0);
        final PlanSchedule.Item a3 = open("AA3", "ST1", "alpha", 30.0);

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(
                        owned(Map.of("alpha", "Planner"), Map.of(), scope(a1, a2, a3)),
                        facts(Map.of(), a1, a2, a3),
                        T0);

        assertThat(placed(schedule, "ST1:AA1"))
                .as("the first at work, on the agent's own row")
                .extracting(Placement::subLane, Placement::start, Placement::end)
                .containsExactly(null, T0, at(60));
        assertThat(placed(schedule, "ST1:AA2"))
                .as("the second at work, on a row beyond the lane's")
                .extracting(Placement::subLane, Placement::start, Placement::end)
                .containsExactly("sub-agent 1", T0, at(30));
        assertThat(placed(schedule, "ST1:AA3"))
                .as("work not yet started takes only the lane's own rows")
                .extracting(Placement::subLane, Placement::start)
                .containsExactly(null, at(60));
    }

    @Test
    void threeIssuesAtWorkOnALaneOfOneSubAgentStandOnThreeRows() {
        // Harm: issues at work beyond the lane's rows overlap on one row.
        final PlanSchedule.Item a1 = running("AA1", 60.0);
        final PlanSchedule.Item a2 = running("AA2", 60.0);
        final PlanSchedule.Item a3 = running("AA3", 60.0);

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(
                        owned(Map.of("alpha", "Planner"), Map.of("Planner", 1), scope(a1, a2, a3)),
                        facts(Map.of(), a1, a2, a3),
                        T0);

        assertThat(schedule.placements().stream().map(Placement::subLane))
                .as("each at work on a row of its own")
                .containsExactlyInAnyOrder(null, "sub-agent 1", "sub-agent 2");
    }

    @Test
    void aStoryListingOnlySubIssuesPlacesEachAsAGroupOfItsOwn() {
        // Harm: sub-issues the person planned vanish from the plan because their issue is not in
        // it.
        final PlanSchedule.Item parent = open("DD1", "ST1", "alpha", 100.0);
        final PlanSchedule.Item first = subIssue("DD1.1", "ST1", "alpha", 40.0, "DD1");
        final PlanSchedule.Item second = subIssue("DD1.2", "ST1", "alpha", 20.0, "DD1");

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(
                        plan(order("ST1"), scope(first, second)),
                        facts(Map.of(), parent, first, second),
                        T0);

        assertThat(schedule.placements().stream().map(Placement::group))
                .as("each listed sub-issue, as a group of its own")
                .containsExactlyInAnyOrder("ST1:DD1.1", "ST1:DD1.2");
    }

    @Test
    void aStepInAnotherRepositoryIsWorkedByItsIssuesTaskAndNamesItsIssuesRepository() {
        // Harm: a step of another repository is offered to that repository's task, which never
        // runs it, while the plan draws it on the issue's lane.
        final PlanSchedule.Item parent = open("DD1", "ST1", "alpha", 100.0);
        final PlanSchedule.Item contract = subIssue("DD1.1", "ST1", "beta", 40.0, "DD1");

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(
                        owned(Map.of("alpha", "Planner", "beta", "Core"), Map.of(), scope(parent)),
                        facts(Map.of(), parent, contract),
                        T0);

        assertThat(step(schedule, "DD1.1"))
                .as("the step, on its issue's lane and in its issue's repository")
                .extracting(Placement::lane, Placement::repository)
                .containsExactly("Planner", "alpha");
    }

    @Test
    void anIssuesRestOnTheSubAgentRowOfItsStepTakesATenthLonger() {
        // Harm: the rest of an issue a sub-agent goes on with is planned at the agent's own pace.
        final PlanSchedule.Item other = open("AA1", "ST1", "alpha", 200.0);
        final PlanSchedule.Item parent = open("DD1", "ST1", "alpha", 100.0);
        final PlanSchedule.Item contract = subIssue("DD1.1", "ST1", "alpha", 40.0, "DD1");

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(
                        owned(
                                Map.of("alpha", "Planner"),
                                Map.of("Planner", 1),
                                scope(other, parent)),
                        facts(Map.of(), other, parent, contract),
                        T0);

        assertThat(step(schedule, "DD1.1"))
                .as("the step, on the sub-agent while the agent works the longer issue")
                .extracting(Placement::subLane, Placement::start, Placement::end)
                .containsExactly("sub-agent 1", T0, at(44));
        assertThat(placed(schedule, "ST1:DD1"))
                .as("the rest of 60 minutes on the step's row, a tenth longer")
                .extracting(Placement::subLane, Placement::start, Placement::end)
                .containsExactly("sub-agent 1", at(44), at(110));
    }

    @Test
    void anIssueOfAnotherStoryInTheSameRepositoryWaitsUntilTheLanesTaskIsDone() {
        // Harm: a sub-agent is planned on another story's task, which Porelo does not run beside
        // the agent's own.
        final PlanSchedule.Item a1 = open("AA1", "ST1", "alpha", 60.0);
        final PlanSchedule.Item a2 = open("AA2", "ST1", "alpha", 30.0);
        final PlanSchedule.Item b1 = open("BB1", "ST2", "alpha", 30.0);

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(
                        owned(Map.of("alpha", "Planner"), Map.of("Planner", 2), scope(a1, a2, b1)),
                        facts(Map.of(), a1, a2, b1),
                        T0);

        assertThat(placed(schedule, "ST1:AA2").start())
                .as("the task's second issue on a sub-agent at once")
                .isEqualTo(T0);
        assertThat(placed(schedule, "ST2:BB1"))
                .as("the other story's issue, once the lane's task is done")
                .extracting(Placement::startsNow, Placement::start)
                .containsExactly(false, at(60));
    }

    @Test
    void anIssueOfNoStoryIsPlacedUnderItsOwnKeyAndHasItsOwnEnd() {
        // Harm: an issue of no story in a plan's scope is dropped from its groups and never timed.
        final PlanSchedule.Item a1 = open("AA1", "ST1", "alpha", 60.0);
        final PlanSchedule.Item b1 = open("BB1", "BB1", "alpha", 30.0);
        final PlanSchedule.Item b2 = subIssue("BB2", "BB1", "alpha", 10.0, "BB1");
        final Plan plan =
                new Plan(
                        "plan-1",
                        PlanState.RUNNING,
                        1,
                        T0,
                        new Scope(
                                List.of(
                                        new Scope.Entry("AA1", "ST1"),
                                        new Scope.Entry("BB1", null))),
                        Bounds.of(at(12 * 60), 1),
                        order("BB1", "AA1"),
                        List.of(),
                        Map.of(),
                        Map.of(),
                        List.of(),
                        null);

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(plan, facts(Map.of(), a1, b1, b2), T0);

        assertThat(schedule.placements())
                .as("the issue of no story is a group under its own key, its sub-issue a step")
                .extracting(Placement::group, Placement::step)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("BB1:BB2", "BB2"),
                        org.assertj.core.groups.Tuple.tuple("BB1", null),
                        org.assertj.core.groups.Tuple.tuple("ST1:AA1", null));
        assertThat(placed(schedule, "BB1").end())
                .as("ordered first on the shared lane: its step, then the rest of its estimate")
                .isEqualTo(at(30));
        assertThat(schedule.ends().get("BB1").byEstimates())
                .as("the issue of no story has its own planned end")
                .isEqualTo(at(30));
        assertThat(schedule.ends().get("ST1").byEstimates())
                .as("the story's end is unchanged in kind, after the lane is free")
                .isEqualTo(at(90));
    }

    @Test
    void aSubIssueOfAnotherOwnerIsAGroupOfItsOwnAndNeverAStepOfItsIssue() {
        // Harm: a sub-issue the scope holds on its own beside its issue of no story is placed as
        // a step of that issue while its group's story is its own, so the issue's end leaves out
        // its own step and the sub-issue's run is ranked inside another's task.
        final PlanSchedule.Item b1 = open("BB1", "BB1", "alpha", 30.0);
        final PlanSchedule.Item b2 = subIssue("BB2", "BB2", "alpha", 10.0, "BB1");
        final Plan plan =
                new Plan(
                        "plan-1",
                        PlanState.RUNNING,
                        1,
                        T0,
                        new Scope(
                                List.of(
                                        new Scope.Entry("BB1", null),
                                        new Scope.Entry("BB2", null))),
                        Bounds.of(at(12 * 60), 1),
                        order("BB1", "BB2"),
                        List.of(),
                        Map.of(),
                        Map.of(),
                        List.of(),
                        null);

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(plan, facts(Map.of(), b1, b2), T0);

        assertThat(schedule.placements())
                .as("each issue a group under its own key, no step")
                .extracting(Placement::group, Placement::step)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple("BB1", null),
                        org.assertj.core.groups.Tuple.tuple("BB2", null));
        assertThat(schedule.ends().get("BB1").byEstimates())
                .as("the issue's own end, its whole estimate")
                .isEqualTo(at(30));
    }

    @Test
    void thePlansOrderRanksSingleIssuesAcrossStories() {
        // Harm: the person's order of issues is read per story, so an issue of one story cannot be
        // placed between two issues of another.
        final PlanSchedule.Item a1 = open("AA1", "ST1", "alpha", 30.0);
        final PlanSchedule.Item a2 = open("AA2", "ST1", "gamma", 30.0);
        final PlanSchedule.Item b1 = open("BB1", "ST2", "alpha", 30.0);
        final Plan plan =
                new Plan(
                        "plan-1",
                        PlanState.RUNNING,
                        1,
                        T0,
                        Scope.of(Map.of("ST1", List.of("AA1", "AA2"), "ST2", List.of("BB1"))),
                        new Bounds(
                                at(12 * 60),
                                1,
                                Map.of(),
                                Map.of(),
                                Map.of("alpha", "Core", "gamma", "Core")),
                        order("AA1", "BB1", "AA2"),
                        List.of(),
                        Map.of(),
                        Map.of(),
                        List.of(),
                        null);

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(plan, facts(Map.of(), a1, a2, b1), T0);

        assertThat(placed(schedule, "ST1:AA1").start()).as("the first issue").isEqualTo(T0);
        assertThat(placed(schedule, "ST2:BB1"))
                .as("the other story's issue, between the two by the order")
                .extracting(Placement::start, Placement::reason)
                .containsExactly(at(30), PlanReasons.STORY_ORDER);
        assertThat(placed(schedule, "ST1:AA2").start())
                .as("the first story's second issue last")
                .isEqualTo(at(60));
    }

    @Test
    void anIssueHeldAloneIsTheStorysOnceAStoryListingItJoinsAndNeverTheOtherWayRound() {
        // Harm: an issue owned by both a story and itself is placed once by accident of map order,
        // so the story silently loses it and its end leaves it out.
        final Scope alone = Scope.EMPTY.with(new Scope.Entry("BB1", null));
        final Scope joined = alone.withStory("ST1", List.of("AA1", "BB1"));
        assertThat(joined.noStory("BB1")).as("no longer an issue of no story").isFalse();
        assertThat(joined.byRun()).as("the story owns it").containsOnlyKeys("ST1");

        final PlanEvent started =
                new PlanEvent(
                        1,
                        T0,
                        EventKind.PLAN_STARTED,
                        Maker.PERSON,
                        PlanReasons.STARTED_WORK,
                        null,
                        "plan-1",
                        Map.of(
                                "end",
                                at(600).toString(),
                                "tokens",
                                "1",
                                "story",
                                "BB1",
                                PlanFold.ALONE,
                                "true"));
        final PlanEvent join =
                new PlanEvent(
                        2,
                        at(5),
                        EventKind.SCOPE_CHANGED,
                        Maker.PERSON,
                        PlanReasons.STARTED_WORK,
                        null,
                        "ST1",
                        Map.of("issues", "AA1,BB1"));
        final PlanEvent again =
                new PlanEvent(
                        3,
                        at(10),
                        EventKind.SCOPE_CHANGED,
                        Maker.PERSON,
                        PlanReasons.STARTED_WORK,
                        null,
                        "BB1",
                        Map.of(PlanFold.ALONE, "true"));
        final Plan plan =
                java.util.Objects.requireNonNull(
                        PlanFold.apply(PlanFold.apply(null, started), join));
        assertThat(plan.scope().byRun()).as("folded: the story owns it").containsOnlyKeys("ST1");
        assertThat(plan.baselines()).as("its own ends went with it").containsOnlyKeys("ST1");
        assertThat(java.util.Objects.requireNonNull(PlanFold.apply(plan, again)).scope())
                .as("a story's issue stays the story's")
                .isEqualTo(plan.scope());
    }

    @Test
    void withoutOwnersEachRepositoryIsALaneAndEachIssueAGroupOfItsOwn() {
        // Harm: a project without owners loses its plan, or its groups keep the old names.
        final PlanSchedule.Item a1 = open("AA1", "ST1", "alpha", 60.0);
        final PlanSchedule.Item b1 = open("BB1", "ST1", "beta", 30.0);

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(plan(order(), scope(a1, b1)), facts(Map.of(), a1, b1), T0);

        assertThat(schedule.placements())
                .as("one placement per issue, on its repository's lane")
                .extracting(Placement::group, Placement::lane, Placement::repository)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("ST1:AA1", "alpha", "alpha"),
                        org.assertj.core.groups.Tuple.tuple("ST1:BB1", "beta", "beta"));
        assertThat(schedule.ends().get("ST1").byEstimates())
                .as("the story ends with its longer issue")
                .isEqualTo(at(60));
    }

    @Test
    void aHigherStoryWithLongerIssuesInOneRepositoryEndsFirstAndEveryPlacementSaysWhy() {
        // Harm: the shortest work goes first, so the story the person put first ends last.
        final PlanSchedule.Item a1 = open("AA1", "ST1", "alpha", 60.0);
        final PlanSchedule.Item a2 = open("AA2", "ST1", "alpha", 60.0);
        final PlanSchedule.Item b1 = open("BB1", "ST2", "alpha", 30.0);

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(
                        plan(order("ST1", "ST2"), scope(a1, a2, b1)),
                        facts(Map.of(), a1, a2, b1),
                        T0);

        assertThat(schedule.ends().get("ST1").byEstimates())
                .as("the higher story ends after its own two issues")
                .isEqualTo(at(120));
        assertThat(schedule.ends().get("ST2").byEstimates())
                .as("the lower story ends after it")
                .isEqualTo(at(150));
        assertThat(schedule.placements())
                .as("the placements in order")
                .containsExactly(
                        new Placement(
                                "ST1:AA1",
                                "alpha",
                                null,
                                "alpha",
                                Placement.GROUP,
                                1,
                                PlanReasons.STORY_ORDER,
                                true,
                                T0,
                                at(60),
                                null,
                                null,
                                List.of(),
                                true,
                                false),
                        new Placement(
                                "ST1:AA2",
                                "alpha",
                                null,
                                "alpha",
                                Placement.GROUP,
                                2,
                                PlanReasons.LANE_BUSY,
                                false,
                                at(60),
                                at(120),
                                null,
                                null,
                                List.of(),
                                true,
                                false),
                        new Placement(
                                "ST2:BB1",
                                "alpha",
                                null,
                                "alpha",
                                Placement.GROUP,
                                3,
                                PlanReasons.STORY_ORDER,
                                false,
                                at(120),
                                at(150),
                                null,
                                null,
                                List.of(),
                                true,
                                false));
    }

    @Test
    void withoutAnOrderTheBoardsPriorityDecidesAndTheOrderComesBeforeIt() {
        // Harm: the board's priority overrides the person's order, or is ignored without one.
        final PlanSchedule.Item a1 = open("AA1", "ST1", "alpha", 30.0);
        final PlanSchedule.Item b1 = open("BB1", "ST2", "alpha", 30.0);
        final PlanSchedule.Facts facts = facts(Map.of("ST1", "Low", "ST2", "High"), a1, b1);

        final PlanPlacements.Schedule byPriority =
                PlanSchedule.schedule(plan(Inputs.EMPTY, scope(a1, b1)), facts, T0);
        final PlanPlacements.Schedule byOrder =
                PlanSchedule.schedule(plan(order("ST1", "ST2"), scope(a1, b1)), facts, T0);

        assertThat(placed(byPriority, "ST2:BB1"))
                .as("the higher priority starts now")
                .extracting(Placement::startsNow, Placement::reason)
                .containsExactly(true, PlanReasons.PRIORITY);
        assertThat(placed(byPriority, "ST1:AA1"))
                .as("the lower one waits by priority")
                .extracting(Placement::startsNow, Placement::reason, Placement::start)
                .containsExactly(false, PlanReasons.PRIORITY, at(30));
        assertThat(placed(byOrder, "ST1:AA1"))
                .as("the person's order comes before the priority")
                .extracting(Placement::startsNow, Placement::reason)
                .containsExactly(true, PlanReasons.STORY_ORDER);
    }

    @Test
    void aBlockerComesBeforeAnyOrderAndTheBlockedIssueWaitsForIt() {
        // Harm: an issue starts before the issue it waits on, because its story stands first.
        final PlanSchedule.Item a1 = open("AA1", "ST1", "alpha", 30.0, "BB1");
        final PlanSchedule.Item a2 = open("AA2", "ST1", "alpha", 20.0);
        final PlanSchedule.Item b1 = open("BB1", "ST2", "beta", 60.0);

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(
                        plan(order("ST1", "ST2"), scope(a1, a2, b1)),
                        facts(Map.of(), a1, a2, b1),
                        T0);

        assertThat(placed(schedule, "ST1:AA2"))
                .as("the free issue of the story starts now")
                .extracting(Placement::startsNow, Placement::start, Placement::end)
                .containsExactly(true, T0, at(20));
        assertThat(placed(schedule, "ST2:BB1"))
                .as("the blocker starts now in its own lane")
                .extracting(Placement::startsNow, Placement::end)
                .containsExactly(true, at(60));
        assertThat(placed(schedule, "ST1:AA1"))
                .as("the blocked issue waits for its blocker's end")
                .extracting(Placement::startsNow, Placement::reason, Placement::start)
                .containsExactly(false, PlanReasons.BLOCKED_BY, at(60));
        assertThat(schedule.ends().get("ST1").byEstimates())
                .as("the story ends with its blocked issue")
                .isEqualTo(at(90));
    }

    @Test
    void aLaneWhoseTaskIsAtWorkStartsNoOtherGroupUntilItsEnd() {
        // Harm: two tasks are started in one repository at once.
        final PlanSchedule.Item b1 =
                withState(open("BB1", "ST2", "alpha", 60.0), PlanSchedule.State.RUNNING, at(-10));
        final PlanSchedule.Item a1 = open("AA1", "ST1", "alpha", 30.0);

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(
                        plan(order("ST1", "ST2"), scope(a1, b1)), facts(Map.of(), a1, b1), T0);

        assertThat(placed(schedule, "ST2:BB1"))
                .as("the group at work")
                .extracting(Placement::startsNow, Placement::reason, Placement::end)
                .containsExactly(true, PlanReasons.AT_WORK, at(50));
        assertThat(placed(schedule, "ST1:AA1"))
                .as("the first story waits for the busy lane")
                .extracting(Placement::startsNow, Placement::reason, Placement::start)
                .containsExactly(false, PlanReasons.LANE_BUSY, at(50));
    }

    @Test
    void aSubAgentShortensATaskAsItsIssuesAreSharedOutEachATenthLongerOnTheSubAgent() {
        // Harm: a lane's sub-agents change nothing in the forecast, or more than they can.
        final PlanSchedule.Item a1 = open("AA1", "ST1", "alpha", 60.0);
        final PlanSchedule.Item a2 = open("AA2", "ST1", "alpha", 30.0);
        final PlanSchedule.Item a3 = open("AA3", "ST1", "alpha", 30.0);
        final PlanSchedule.Facts facts = facts(Map.of(), a1, a2, a3);

        final PlanPlacements.Schedule alone =
                PlanSchedule.schedule(plan(Inputs.EMPTY, scope(a1, a2, a3)), facts, T0);
        final PlanPlacements.Schedule withOne =
                PlanSchedule.schedule(
                        plan(
                                new Inputs(
                                        List.of(),
                                        Map.of(),
                                        Map.of(),
                                        Map.of("alpha", 1),
                                        null,
                                        Map.of()),
                                scope(a1, a2, a3)),
                        facts,
                        T0);

        assertThat(alone.ends().get("ST1").byEstimates())
                .as("the agent alone takes every issue in turn")
                .isEqualTo(at(120));
        assertThat(placed(withOne, "ST1:AA3"))
                .as("the third issue on the sub-agent, once its first is done")
                .extracting(Placement::subLane, Placement::start, Placement::end)
                .containsExactly("sub-agent 1", at(33), at(66));
        assertThat(withOne.ends().get("ST1").byEstimates())
                .as("with a sub-agent: 60 on the agent, 33 and 33 on the sub-agent")
                .isEqualTo(at(66));
    }

    @Test
    void theWipLimitHoldsTheGroupsAtWorkAtOnce() {
        // Harm: more groups run at once than the person allowed.
        final PlanSchedule.Item a1 = open("AA1", "ST1", "alpha", 60.0);
        final PlanSchedule.Item b1 = open("BB1", "ST2", "beta", 30.0);
        final PlanSchedule.Item c1 = open("CC1", "ST3", "gamma", 30.0);

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(
                        plan(
                                new Inputs(
                                        List.of("ST1", "ST2", "ST3"),
                                        Map.of(),
                                        Map.of(),
                                        Map.of(),
                                        2,
                                        Map.of()),
                                scope(a1, b1, c1)),
                        facts(Map.of(), a1, b1, c1),
                        T0);

        assertThat(schedule.placements().stream().filter(Placement::startsNow).count())
                .as("groups starting now")
                .isEqualTo(2);
        assertThat(placed(schedule, "ST3:CC1"))
                .as("the third waits for the limit, then starts when one ends")
                .extracting(Placement::startsNow, Placement::reason, Placement::start)
                .containsExactly(false, PlanReasons.WIP_LIMIT, at(30));
    }

    @Test
    void equalInputsGiveEqualPlacementsWhateverOrderTheFactsComeInAndTiesGoByIssueId() {
        // Harm: two reads of one plan show different placements, so the person cannot trust one.
        final PlanSchedule.Item a1 = open("AA1", "ST2", "alpha", 30.0);
        final PlanSchedule.Item b1 = open("BB1", "ST1", "alpha", 30.0);
        final Plan plan = plan(Inputs.EMPTY, scope(b1, a1));

        final PlanPlacements.Schedule one =
                PlanSchedule.schedule(plan, facts(Map.of(), a1, b1), T0);
        final PlanPlacements.Schedule other =
                PlanSchedule.schedule(plan, facts(Map.of(), b1, a1), T0);

        assertThat(one).as("the same schedule").isEqualTo(other);
        assertThat(one.placements().getFirst().group())
                .as("the tie goes to the lower issue id")
                .isEqualTo("ST2:AA1");
    }

    @Test
    void aLateTaskEndsNowSoWhatWaitsForItsLaneMovesWithTheTime() {
        // Harm: a late task leaves the forecast in the past, so later stories look on time.
        final PlanSchedule.Item b1 =
                withState(open("BB1", "ST2", "alpha", 60.0), PlanSchedule.State.RUNNING, at(-90));
        final PlanSchedule.Item a1 = open("AA1", "ST1", "alpha", 30.0);
        final Plan plan = plan(order("ST1", "ST2"), scope(a1, b1));
        final PlanSchedule.Facts facts = facts(Map.of(), a1, b1);

        final PlanPlacements.Schedule now = PlanSchedule.schedule(plan, facts, T0);
        final PlanPlacements.Schedule later = PlanSchedule.schedule(plan, facts, at(30));

        assertThat(placed(now, "ST2:BB1").end())
                .as("the late task is taken to end now")
                .isEqualTo(T0);
        assertThat(now.ends().get("ST1").byEstimates())
                .as("the story behind it, after the minute a task at work holds its lane")
                .isEqualTo(at(31));
        assertThat(later.ends().get("ST1").byEstimates())
                .as("half an hour later the waiting story ends half an hour later")
                .isEqualTo(at(61));
        assertThat(placed(later, "ST1:AA1").reason())
                .as("it still waits for the lane")
                .isEqualTo(PlanReasons.LANE_BUSY);
    }

    @Test
    void aGroupWithoutAnEstimateCountsZeroAndSaysSo() {
        // Harm: an unestimated group silently holds a lane for no time, and nobody is told.
        final PlanSchedule.Item a1 = open("AA1", "ST1", "alpha", null);
        final PlanSchedule.Item b1 = open("BB1", "ST2", "alpha", 60.0);

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(
                        plan(order("ST2", "ST1"), scope(a1, b1)), facts(Map.of(), a1, b1), T0);

        assertThat(placed(schedule, "ST1:AA1"))
                .as("the unestimated group")
                .extracting(
                        Placement::startsNow, Placement::reason, Placement::start, Placement::end)
                .containsExactly(false, PlanReasons.UNESTIMATED, at(60), at(60));
    }

    @Test
    void aGroupWithoutAnEstimateBehindATaskAtWorkWaitsForTheLane() {
        // Harm: the board says a group waits for an estimate when it waits for its busy lane.
        final PlanSchedule.Item a1 =
                withState(open("AA1", "ST1", "alpha", 60.0), PlanSchedule.State.RUNNING, T0);
        final PlanSchedule.Item b1 = open("BB1", "ST2", "alpha", null);

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(
                        plan(order("ST1", "ST2"), scope(a1, b1)), facts(Map.of(), a1, b1), T0);

        assertThat(placed(schedule, "ST2:BB1"))
                .as("the unestimated group behind the task at work")
                .extracting(Placement::startsNow, Placement::reason)
                .containsExactly(false, PlanReasons.LANE_BUSY);
    }

    @Test
    void aGroupAtItsGateHasNoTimeAndFreesItsLane() {
        // Harm: work waiting for the gate blocks its repository, or shows an invented time.
        final PlanSchedule.Item a1 =
                withState(open("AA1", "ST1", "alpha", 60.0), PlanSchedule.State.AT_GATE, null);
        final PlanSchedule.Item b1 = open("BB1", "ST2", "alpha", 30.0);

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(
                        plan(order("ST1", "ST2"), scope(a1, b1)), facts(Map.of(), a1, b1), T0);

        assertThat(placed(schedule, "ST1:AA1"))
                .as("the group at its gate")
                .extracting(
                        Placement::startsNow, Placement::reason, Placement::start, Placement::end)
                .containsExactly(false, PlanReasons.WAITS_AT_GATE, null, null);
        assertThat(placed(schedule, "ST2:BB1"))
                .as("the lane is free for the next")
                .extracting(Placement::startsNow, Placement::start)
                .containsExactly(true, T0);
        assertThat(schedule.ends()).as("no end for the story at its gate").doesNotContainKey("ST1");
    }

    @Test
    void aGroupReadAfterItsLandingIsAtWorkOffTheLaneAndWhatWaitsForItStartsAtItsEnd() {
        // Harm: a landed issue being read has no time, or its reading holds the agent's lane or a
        // place under the WIP limit, or what waits for it starts before the reading ends.
        final PlanSchedule.Item a1 =
                withState(
                        sized("AA1", "ST1", "alpha", 60.0, "M"),
                        PlanSchedule.State.AFTER_LANDING,
                        at(-5));
        final PlanSchedule.Item b1 = open("BB1", "ST2", "beta", 30.0, "AA1");
        final PlanSchedule.Item c1 = open("CC1", "ST3", "alpha", 5.0);
        final Inputs one =
                new Inputs(List.of("ST1", "ST2"), Map.of(), Map.of(), Map.of(), 1, Map.of());

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(
                        plan(one, scope(a1, b1, c1)),
                        new PlanSchedule.Facts(List.of(a1, b1, c1), Map.of(), Steps.DEFAULT),
                        T0);

        final Placement read = placed(schedule, "ST1:AA1");
        assertThat(read)
                .as("the group being read")
                .extracting(Placement::reason, Placement::subLane, Placement::start)
                .containsExactly(PlanReasons.AT_WORK, Placement.READINGS, at(-5));
        assertThat(read.end()).as("the forecast end of its reading").isAfter(T0);
        assertThat(placed(schedule, "ST3:CC1").startsNow())
                .as("the next on its lane starts under a limit of one")
                .isTrue();
        final Placement waits = placed(schedule, "ST2:BB1");
        assertThat(waits.startsNow()).as("what waits for it starts now").isFalse();
        assertThat(waits.start()).as("it starts after the reading").isAfterOrEqualTo(read.end());
        assertThat(waits.needs()).as("what it needs").containsExactly("ST1:AA1");
    }

    @Test
    void aGroupWhoseReadingIsOnlyOfferedIsNotSaidToBeAtWork() {
        // Harm: the plan says a task is at work, and counts it as late, before it started.
        final PlanSchedule.Item a1 =
                withState(
                        open("AA1", "ST1", "alpha", 60.0), PlanSchedule.State.AFTER_LANDING, null);

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(plan(order("ST1"), scope(a1)), facts(Map.of(), a1), T0);

        assertThat(placed(schedule, "ST1:AA1"))
                .as("offered, not started")
                .extracting(Placement::reason, Placement::startsNow, Placement::start)
                .containsExactly(PlanReasons.WORK_LANDED, true, T0);
    }

    @Test
    void aGroupReadAfterItsLandingHasATimeWithoutAnEstimate() {
        // Harm: landed work nobody estimated counts as without a time and its story has no end.
        final PlanSchedule.Item a1 =
                withState(
                        open("AA1", "ST1", "alpha", null),
                        PlanSchedule.State.AFTER_LANDING,
                        at(-5));

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(plan(order("ST1"), scope(a1)), facts(Map.of(), a1), T0);

        assertThat(placed(schedule, "ST1:AA1").unestimated())
                .as("counts as without a time")
                .isFalse();
        assertThat(schedule.ends()).as("its story's end").containsKey("ST1");
    }

    @Test
    void anOpenPartOfALandedIssueKeepsItsPlaceInThePlan() {
        // Harm: the part has no placement, so its task starts past its lane, its blockers and the
        // limit of groups at work.
        final PlanSchedule.Item whole =
                withState(open("AA1", "ST1", "alpha", 60.0), PlanSchedule.State.DONE, null);
        final PlanSchedule.Item part = subIssue("AA1.1", "ST1", "alpha", 20.0, "AA1");
        final PlanSchedule.Item other =
                withState(open("BB1", "ST2", "alpha", 30.0), PlanSchedule.State.RUNNING, at(-5));

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(
                        plan(order("ST1", "ST2"), scope(whole, other)),
                        facts(Map.of(), whole, part, other),
                        T0);

        assertThat(placed(schedule, "ST1:AA1.1"))
                .as("the open part")
                .extracting(Placement::startsNow, Placement::start)
                .containsExactly(false, at(25));
    }

    @Test
    void aGroupANamedWaitHoldsHasNoTimeAndNeitherHasWhatWaitsOnIt() {
        // Harm: held work is forecast to start now, so it and what waits on it look on time.
        final PlanSchedule.Item a1 =
                withState(open("AA1", "ST1", "alpha", 30.0), PlanSchedule.State.ELSEWHERE, null);
        final PlanSchedule.Item b1 =
                new PlanSchedule.Item(
                        "BB1",
                        "ST2",
                        "beta",
                        45.0,
                        false,
                        null,
                        List.of(),
                        PlanSchedule.State.OPEN,
                        null,
                        true);
        final PlanSchedule.Item c1 = open("CC1", "ST3", "beta", 20.0, "BB1");
        final PlanSchedule.Item d1 = open("DD1", "ST4", "beta", 10.0);

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(
                        plan(order("ST1", "ST2", "ST3", "ST4"), scope(a1, b1, c1, d1)),
                        facts(Map.of(), a1, b1, c1, d1),
                        T0);

        assertThat(placed(schedule, "ST1:AA1"))
                .as("the group no run works")
                .extracting(Placement::startsNow, Placement::reason)
                .containsExactly(false, PlanReasons.ELSEWHERE);
        assertThat(placed(schedule, "ST2:BB1"))
                .as("the group a wait the person named holds")
                .extracting(
                        Placement::startsNow, Placement::reason, Placement::start, Placement::end)
                .containsExactly(false, PlanReasons.BLOCKED_BY, null, null);
        assertThat(placed(schedule, "ST3:CC1"))
                .as("what waits on it")
                .extracting(Placement::reason, Placement::start)
                .containsExactly(PlanReasons.BLOCKED_BY, null);
        assertThat(placed(schedule, "ST4:DD1"))
                .as("the held group keeps no lane")
                .extracting(Placement::startsNow, Placement::start)
                .containsExactly(true, T0);
        assertThat(schedule.ends())
                .as("no end for a story with work of no time")
                .doesNotContainKeys("ST2", "ST3");
    }

    @Test
    void theLongerChainOfWorkGoesFirstBetweenStoriesOfEqualOrderAndPriority() {
        // Harm: a short group that the most work waits for is put behind one nothing waits for.
        final PlanSchedule.Item a1 = open("AA1", "ST2", "alpha", 30.0);
        final PlanSchedule.Item b1 = open("BB1", "ST1", "alpha", 30.0);
        final PlanSchedule.Item c1 = open("CC1", "ST3", "beta", 120.0, "BB1");

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(
                        plan(Inputs.EMPTY, scope(a1, b1, c1)), facts(Map.of(), a1, b1, c1), T0);

        assertThat(placed(schedule, "ST1:BB1"))
                .as("the group the longer chain waits for")
                .extracting(Placement::startsNow, Placement::reason)
                .containsExactly(true, PlanReasons.CRITICAL_PATH);
        assertThat(placed(schedule, "ST2:AA1"))
                .as("the other waits by the critical path")
                .extracting(Placement::startsNow, Placement::reason)
                .containsExactly(false, PlanReasons.CRITICAL_PATH);
    }

    @Test
    void theEightiethPercentileEndIsGivenOnlyWhereEveryEstimatedIssueOfTheStoryIsMeasured() {
        // Harm: a p80 end is shown for a story part of whose work was never measured.
        final PlanSchedule.Item a1 =
                new PlanSchedule.Item(
                        "AA1",
                        "ST1",
                        "alpha",
                        60.0,
                        false,
                        90.0,
                        List.of(),
                        PlanSchedule.State.OPEN,
                        null,
                        false);
        final PlanSchedule.Item b1 = open("BB1", "ST2", "beta", 60.0);

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(
                        plan(order("ST1", "ST2"), scope(a1, b1)), facts(Map.of(), a1, b1), T0);

        assertThat(schedule.ends().get("ST1"))
                .as("the measured story")
                .isEqualTo(new PlanPlacements.Ends(at(60), at(90)));
        assertThat(schedule.ends().get("ST2"))
                .as("the unmeasured story")
                .isEqualTo(new PlanPlacements.Ends(at(60), null));
    }

    @Test
    void afterALateTaskTheRecomputeNamesEachMovedStoryItsBaselineAndTheEventThatMovedIt() {
        // Harm: a forecast slips and nobody can tell which story moved or what moved it.
        final PlanSchedule.Item b1 =
                withState(open("BB1", "ST2", "alpha", 60.0), PlanSchedule.State.RUNNING, at(-90));
        final PlanSchedule.Item a1 = open("AA1", "ST1", "alpha", 30.0);
        final PlanSchedule.Item c1 =
                withState(open("CC1", "ST3", "beta", 60.0), PlanSchedule.State.RUNNING, T0);
        final PlanSchedule.Facts facts = facts(Map.of(), a1, b1, c1);
        final Plan bare = plan(order("ST1", "ST2", "ST3"), scope(a1, b1, c1));
        final PlanPlacements.Schedule before = PlanSchedule.schedule(bare, facts, T0);
        final Map<String, Baseline> baselines = new LinkedHashMap<>();
        final Map<String, Forecast> forecasts = new LinkedHashMap<>();
        for (final String story : List.of("ST1", "ST2", "ST3")) {
            // A plan that placed before has its first forecast as each story's planned end.
            final Instant first = before.ends().get(story).byEstimates();
            baselines.put(story, new Baseline(T0, at(720), first, null));
            forecasts.put(story, new Forecast(first, null, List.of()));
        }
        final Plan plan =
                new Plan(
                        bare.id(),
                        bare.state(),
                        6,
                        bare.started(),
                        bare.scope(),
                        bare.bounds(),
                        bare.inputs(),
                        before.placements(),
                        baselines,
                        forecasts,
                        List.of(),
                        null);

        final List<PlanEvent> events =
                PlanWrites.placements(plan, PlanSchedule.schedule(plan, facts, at(30)), 7, at(30));

        final List<PlanEvent> moved =
                events.stream()
                        .filter(event -> event.reason().equals(PlanReasons.ENDS_MOVED))
                        .toList();
        assertThat(moved.stream().map(PlanEvent::subject).toList())
                .as("the stories whose ends moved, not the one on time in another lane")
                .containsExactly("ST1", "ST2");
        assertThat(moved)
                .as("each moved story's event")
                .allSatisfy(
                        event -> {
                            assertThat(event.kind()).as("its kind").isEqualTo(EventKind.PLACED);
                            assertThat(event.change().get("movedBy"))
                                    .as("the event that moved it")
                                    .isEqualTo("7");
                            assertThat(event.change().get("baseline"))
                                    .as("its baseline")
                                    .isEqualTo(at(720).toString());
                        });
        assertThat(moved.getFirst().change().get(PlanFold.END_BY_ESTIMATES))
                .as("the first story's new end")
                .isEqualTo(at(61).toString());
        assertThat(moved.getFirst().change().get("againstBaseline"))
                .as("its minutes against its baseline")
                .isEqualTo("-659");
        Plan folded = plan;
        long revision = 8;
        for (final PlanEvent event : events) {
            folded = PlanFold.apply(folded, event.withRevision(revision++));
        }
        assertThat(java.util.Objects.requireNonNull(folded).forecasts().get("ST1").endByEstimates())
                .as("the forecast the plan keeps")
                .isEqualTo(at(61));
    }

    /** A plan whose placements and forecasts are those of its schedule at a time. */
    private static Plan placedAt(
            final Plan bare, final PlanSchedule.Facts facts, final Instant at) {
        final PlanPlacements.Schedule schedule = PlanSchedule.schedule(bare, facts, at);
        final Map<String, Baseline> baselines = new LinkedHashMap<>();
        final Map<String, Forecast> forecasts = new LinkedHashMap<>();
        for (final String story : bare.scope().byRun().keySet()) {
            final PlanPlacements.Ends ends = schedule.ends().get(story);
            // A plan that placed before has its first forecast as each story's planned end.
            baselines.put(
                    story,
                    new Baseline(T0, at(720), ends == null ? at(720) : ends.byEstimates(), null));
            forecasts.put(
                    story,
                    new Forecast(
                            ends == null ? at(720) : ends.byEstimates(),
                            ends == null ? null : ends.withEveryIssueAtP80(),
                            List.of()));
        }
        return new Plan(
                bare.id(),
                bare.state(),
                6,
                bare.started(),
                bare.scope(),
                bare.bounds(),
                bare.inputs(),
                schedule.placements(),
                baselines,
                forecasts,
                List.of(),
                null);
    }

    @Test
    void aRecomputeLaterWithNothingChangedWritesNothingButALateGroupStillMoves() {
        // Harm: every write as time passes logs a move of every story, burying the real ones.
        final PlanSchedule.Item a1 = open("AA1", "ST1", "alpha", 30.0);
        final PlanSchedule.Item b1 = open("BB1", "ST2", "alpha", 45.0);
        final PlanSchedule.Item c1 =
                withState(open("CC1", "ST3", "beta", 60.0), PlanSchedule.State.RUNNING, T0);
        final PlanSchedule.Facts facts = facts(Map.of(), a1, b1, c1);
        final Plan plan = placedAt(plan(order("ST1", "ST2", "ST3"), scope(a1, b1, c1)), facts, T0);

        assertThat(
                        PlanWrites.placements(
                                plan, PlanSchedule.schedule(plan, facts, at(20)), 0, at(20)))
                .as("twenty minutes on, with nothing changed")
                .isEmpty();

        final List<PlanEvent> late =
                PlanWrites.placements(plan, PlanSchedule.schedule(plan, facts, at(75)), 0, at(75));
        assertThat(late.stream().map(PlanEvent::subject).toList())
                .as("the late group moves, and the story whose end it moved")
                .contains("ST3:CC1", "ST3")
                .doesNotContain("ST1:AA1", "ST2:BB1");
        assertThat(late)
                .as("a recompute no event of its own caused names none")
                .allSatisfy(
                        event ->
                                assertThat(event.change())
                                        .as("its change")
                                        .doesNotContainKey("movedBy"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aStorysEightiethPercentileEndIsWrittenAsSoonAsItAppearsOrGoesThoughNoGroupMoved(
            final boolean appears) {
        // Harm: a fifth issue of the size is measured, or one is reopened, and the plan goes on
        // without the end it can now tell, or shows one nothing measures any more.
        final PlanSchedule.Item plain = open("AA1", "ST1", "alpha", 120.0);
        final PlanSchedule.Item measured =
                new PlanSchedule.Item(
                        "AA1",
                        "ST1",
                        "alpha",
                        120.0,
                        false,
                        160.0,
                        List.of(),
                        PlanSchedule.State.OPEN,
                        null,
                        false);
        final PlanSchedule.Item before = appears ? plain : measured;
        final PlanSchedule.Item after = appears ? measured : plain;
        final Plan plan = placedAt(plan(order("ST1"), scope(before)), facts(Map.of(), before), T0);

        final List<PlanEvent> events =
                PlanWrites.placements(
                        plan, PlanSchedule.schedule(plan, facts(Map.of(), after), T0), 0, T0);

        assertThat(events).as("the story's ends alone").singleElement();
        assertThat(events.getFirst().subject()).as("the story").isEqualTo("ST1");
        assertThat(events.getFirst().change().get(PlanFold.END_AT_P80))
                .as("its end at the 80th percentile")
                .isEqualTo(appears ? at(160).toString() : null);
    }

    @Test
    void aWriteWhoseOnlyEventsArePlacementsNamesNoEventAsTheirCause() {
        // Harm: a recompute claims an older, unrelated event moved the forecast.
        final PlanEvent placed =
                new PlanEvent(
                        0,
                        T0,
                        EventKind.PLACED,
                        Maker.PLANNER,
                        PlanReasons.STORY_ORDER,
                        null,
                        "ST1:AA1",
                        Map.of());
        final PlanEvent started =
                new PlanEvent(
                        0,
                        T0,
                        EventKind.TASK_STARTED,
                        Maker.PLANNER,
                        PlanReasons.TASK_STARTED,
                        null,
                        "offer-1",
                        Map.of());

        assertThat(PlanWrites.movedBy(List.of(placed), 6)).as("placements alone").isZero();
        assertThat(PlanWrites.movedBy(List.of(started, placed), 6))
                .as("the write's own task start")
                .isEqualTo(7);
    }

    @Test
    void aRunningGroupWithWhatIsLeftEndsThatLongFromNowAndOneWithAnEstimateFromItsStart() {
        // Harm: the time a task already spent is counted twice, so its story looks late.
        final PlanSchedule.Item left =
                new PlanSchedule.Item(
                        "AA1",
                        "ST1",
                        "alpha",
                        30.0,
                        true,
                        null,
                        List.of(),
                        PlanSchedule.State.RUNNING,
                        at(-50),
                        false);
        final PlanSchedule.Item whole =
                withState(open("BB1", "ST2", "beta", 60.0), PlanSchedule.State.RUNNING, at(-10));

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(
                        plan(order("ST1", "ST2"), scope(left, whole)),
                        facts(Map.of(), left, whole),
                        T0);

        assertThat(placed(schedule, "ST1:AA1").end())
                .as("what is left, from now")
                .isEqualTo(at(30));
        assertThat(placed(schedule, "ST2:BB1").end())
                .as("the whole estimate, from the task's start")
                .isEqualTo(at(50));
    }

    @Test
    void anIssueWaitingOnAGroupAtItsGateHasNoTime() {
        // Harm: work that waits for a merge nobody can time is forecast to start now.
        final PlanSchedule.Item a1 =
                withState(open("AA1", "ST1", "alpha", 30.0), PlanSchedule.State.AT_GATE, null);
        final PlanSchedule.Item b1 = open("BB1", "ST2", "beta", 30.0, "AA1");

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(
                        plan(order("ST1", "ST2"), scope(a1, b1)), facts(Map.of(), a1, b1), T0);

        assertThat(placed(schedule, "ST2:BB1"))
                .as("the group waiting on the gate")
                .extracting(Placement::startsNow, Placement::reason, Placement::start)
                .containsExactly(false, PlanReasons.BLOCKED_BY, null);
    }

    @Test
    void anIssueKeepsItsGroupOnceTheIssueBeforeItIsDone() {
        // Harm: a group changes its name mid-plan, so its history and its offer lose it.
        final PlanSchedule.Item a1 = open("AA1", "ST1", "alpha", 30.0);
        final PlanSchedule.Item a2 = open("AA2", "ST1", "alpha", 30.0, "AA1");
        final Plan plan = plan(Inputs.EMPTY, scope(a1, a2));

        final PlanPlacements.Schedule before =
                PlanSchedule.schedule(plan, facts(Map.of(), a1, a2), T0);
        final PlanPlacements.Schedule after =
                PlanSchedule.schedule(
                        plan,
                        facts(Map.of(), withState(a1, PlanSchedule.State.DONE, null), a2),
                        T0);

        assertThat(before.placements().stream().map(Placement::group).toList())
                .as("the groups before")
                .containsExactly("ST1:AA1", "ST1:AA2");
        assertThat(after.placements().stream().map(Placement::group).toList())
                .as("the later issue's group once the first is done")
                .containsExactly("ST1:AA2");
    }

    @Test
    void issuesOfOneTaskInDifferentStatesArePlacedEachByItsOwnState() {
        // Harm: open issues beside one at the gate are never scheduled, or run from a task's start.
        final PlanSchedule.Item gate =
                withState(open("AA1", "ST1", "alpha", 30.0), PlanSchedule.State.AT_GATE, null);
        final PlanSchedule.Item open = open("AA2", "ST1", "alpha", 20.0);
        final PlanSchedule.Item running =
                withState(open("BB1", "ST2", "beta", 60.0), PlanSchedule.State.RUNNING, at(-10));
        final PlanSchedule.Item more = open("BB2", "ST2", "beta", 30.0);

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(
                        plan(order("ST1", "ST2"), scope(gate, open, running, more)),
                        facts(Map.of(), gate, open, running, more),
                        T0);

        assertThat(placed(schedule, "ST1:AA1").reason())
                .as("the issue at the gate")
                .isEqualTo(PlanReasons.WAITS_AT_GATE);
        assertThat(placed(schedule, "ST1:AA2"))
                .as("the open issue beside it starts now")
                .extracting(Placement::startsNow, Placement::start, Placement::end)
                .containsExactly(true, T0, at(20));
        assertThat(placed(schedule, "ST2:BB1").end()).as("the issue at work").isEqualTo(at(50));
        assertThat(placed(schedule, "ST2:BB2"))
                .as("the open issue beside it waits for the lane's one row")
                .extracting(Placement::reason, Placement::start, Placement::end)
                .containsExactly(PlanReasons.LANE_BUSY, at(50), at(80));
    }

    @Test
    void aLoneGroupAndOneDecidedByIssueIdSayJustThat() {
        // Harm: a placement claims the person's order decided what nothing decided.
        final PlanSchedule.Item a1 = open("AA1", "ST1", "alpha", 30.0);
        final PlanSchedule.Item b1 = open("BB1", "ST2", "beta", 30.0);
        final PlanSchedule.Item b2 = open("BB2", "ST3", "beta", 30.0);

        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(
                        plan(Inputs.EMPTY, scope(a1, b1, b2)), facts(Map.of(), a1, b1, b2), T0);

        assertThat(placed(schedule, "ST1:AA1").reason())
                .as("alone in its lane")
                .isEqualTo(PlanReasons.LANE_FREE);
        assertThat(placed(schedule, "ST2:BB1").reason())
                .as("first by its issue id alone")
                .isEqualTo(PlanReasons.ISSUE_ID);
        assertThat(placed(schedule, "ST3:BB2").reason())
                .as("second by its issue id alone")
                .isEqualTo(PlanReasons.ISSUE_ID);
    }

    @Test
    void theWipLimitCountsALateTaskAndAnUnestimatedOneNowAndLaterAlike() {
        // Harm: a group starts beside a task still at work, past the limit the person set.
        final PlanSchedule.Item late =
                withState(open("AA1", "ST1", "alpha", 30.0), PlanSchedule.State.RUNNING, at(-60));
        final PlanSchedule.Item b1 = open("BB1", "ST2", "beta", 30.0);
        final PlanSchedule.Item c1 = open("CC1", "ST3", "gamma", null);
        final PlanSchedule.Item d1 = open("DD1", "ST4", "delta", 10.0);
        final Inputs one =
                new Inputs(
                        List.of("ST1", "ST2", "ST3", "ST4"),
                        Map.of(),
                        Map.of(),
                        Map.of(),
                        1,
                        Map.of());

        final PlanPlacements.Schedule withLate =
                PlanSchedule.schedule(plan(one, scope(late, b1)), facts(Map.of(), late, b1), T0);
        final PlanPlacements.Schedule withZero =
                PlanSchedule.schedule(plan(one, scope(c1, d1)), facts(Map.of(), c1, d1), T0);

        assertThat(placed(withLate, "ST2:BB1"))
                .as("beside the late task")
                .extracting(Placement::startsNow, Placement::reason, Placement::start)
                .containsExactly(false, PlanReasons.WIP_LIMIT, at(1));
        assertThat(placed(withZero, "ST3:CC1").startsNow())
                .as("the unestimated group starts now")
                .isTrue();
        assertThat(placed(withZero, "ST4:DD1"))
                .as("beside it")
                .extracting(Placement::startsNow, Placement::reason, Placement::start)
                .containsExactly(false, PlanReasons.WIP_LIMIT, at(1));
    }

    @Test
    void aPlanOfGroupsPerRepositoryTakesItsIssuePlacementsOnceAtItsNextRecompute() {
        // Harm: a plan written before issues were placed one by one fails to load, keeps its old
        // groups beside the new ones, or writes them anew at every recompute.
        final PlanSchedule.Item a1 = open("AA1", "ST1", "alpha", 30.0);
        final PlanSchedule.Item a2 = open("AA2", "ST1", "alpha", 30.0);
        final PlanSchedule.Facts facts = facts(Map.of(), a1, a2);
        final Plan bare = plan(order("ST1"), scope(a1, a2));
        final Plan old =
                new Plan(
                        bare.id(),
                        bare.state(),
                        bare.revision(),
                        bare.started(),
                        bare.scope(),
                        bare.bounds(),
                        bare.inputs(),
                        List.of(
                                new Placement(
                                        "ST1:alpha",
                                        "alpha",
                                        null,
                                        null,
                                        Placement.GROUP,
                                        1,
                                        PlanReasons.LANE_FREE,
                                        true,
                                        T0,
                                        at(60))),
                        Map.of(),
                        Map.of(),
                        List.of(),
                        null);

        final List<PlanEvent> first =
                PlanWrites.placements(old, PlanSchedule.schedule(old, facts, T0), 0, T0);
        Plan folded = old;
        for (final PlanEvent event : first) {
            folded = java.util.Objects.requireNonNull(PlanFold.apply(folded, event));
        }

        assertThat(first.stream().map(PlanEvent::subject).toList())
                .as("the issues placed and the old group removed")
                .containsExactlyInAnyOrder("ST1:AA1", "ST1:AA2", "ST1:alpha");
        assertThat(folded.placements())
                .as("the issue placements, each naming its repository")
                .extracting(Placement::group, Placement::repository)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("ST1:AA1", "alpha"),
                        org.assertj.core.groups.Tuple.tuple("ST1:AA2", "alpha"));
        assertThat(PlanWrites.placements(folded, PlanSchedule.schedule(folded, facts, T0), 0, T0))
                .as("the recompute after it writes nothing")
                .isEmpty();
    }

    @Test
    void aPlansStartFreezesTheOwnersItWasStartedWithAndAStartWithoutThemNamesNone() {
        // Harm: the plan's lanes follow a later change of the work rules mid-plan, or an old
        // journal without owners does not load.
        final Map<String, String> change = new LinkedHashMap<>();
        change.put("end", at(720).toString());
        change.put("tokens", "1000");
        change.put(PlanFold.OWNERS, "alpha=Planner,beta=Planner,gamma=Core");
        change.put("story", "ST1");
        change.put("issues", "AA1");
        change.put("run", "run-1");
        final Map<String, String> old = new LinkedHashMap<>(change);
        old.remove(PlanFold.OWNERS);

        final @Nullable Plan owned =
                PlanFold.apply(
                        null,
                        new PlanEvent(
                                1,
                                T0,
                                EventKind.PLAN_STARTED,
                                Maker.PLANNER,
                                PlanReasons.STARTED_WORK,
                                null,
                                "plan-1",
                                change));
        final @Nullable Plan plain =
                PlanFold.apply(
                        null,
                        new PlanEvent(
                                1,
                                T0,
                                EventKind.PLAN_STARTED,
                                Maker.PLANNER,
                                PlanReasons.STARTED_WORK,
                                null,
                                "plan-1",
                                old));

        assertThat(java.util.Objects.requireNonNull(owned).bounds().owners())
                .as("the owners the start named")
                .containsExactly(
                        Map.entry("alpha", "Planner"),
                        Map.entry("beta", "Planner"),
                        Map.entry("gamma", "Core"));
        assertThat(java.util.Objects.requireNonNull(plain).bounds().laneOf("alpha"))
                .as("without owners a repository is its own lane")
                .isEqualTo("alpha");
    }

    private static PlanSchedule.Item sized(
            final String issue,
            final String story,
            final String repository,
            final double minutes,
            final String size,
            final String... blockers) {
        return new PlanSchedule.Item(
                issue,
                story,
                repository,
                minutes,
                false,
                null,
                List.of(blockers),
                PlanSchedule.State.OPEN,
                null,
                false,
                null,
                size);
    }

    private static PlanPlacements.Schedule stepped(
            final Plan plan, final PlanSchedule.Item... items) {
        return PlanSchedule.schedule(
                plan, new PlanSchedule.Facts(List.of(items), Map.of(), Steps.DEFAULT), T0);
    }

    @Test
    void anMIssueIsPlacedAsPlanReadingBuildCodeReadingVmRunPushAndForgeBuild() {
        // Harm: a plan forecasts an issue's end at its build, though its readings, VM run, push
        // and forge Build follow, so every story ends later than its plan says.
        final PlanSchedule.Item issue = sized("A1", "S1", "alpha", 120.0, "M");
        final PlanPlacements.Schedule schedule = stepped(plan(order("S1"), scope(issue)), issue);

        final Placement reading = placed(schedule, "S1:A1@PLAN_READING");
        final Placement build = placed(schedule, "S1:A1");
        final Placement code = placed(schedule, "S1:A1@CODE_READING");
        final Placement vm = placed(schedule, "S1:A1@VM_RUN");
        final Placement push = placed(schedule, "S1:A1@PUSH");
        final Placement forge = placed(schedule, "S1:A1@FORGE_BUILD");
        assertThat(List.of(reading, build, code, vm, push, forge))
                .as("each step a placement of its own kind, in the order the work takes them")
                .extracting(Placement::kind)
                .containsExactly(
                        "PLAN_READING", "GROUP", "CODE_READING", "VM_RUN", "PUSH", "FORGE_BUILD");
        assertThat(List.of(reading, build, code, vm, push, forge))
                .as("each step after the one before, the build keeping what its steps leave")
                .extracting(Placement::start, Placement::end)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(at(0), at(10)),
                        org.assertj.core.groups.Tuple.tuple(at(10), at(88)),
                        org.assertj.core.groups.Tuple.tuple(at(88), at(100)),
                        org.assertj.core.groups.Tuple.tuple(at(100), at(120)),
                        org.assertj.core.groups.Tuple.tuple(at(120), at(125)),
                        org.assertj.core.groups.Tuple.tuple(at(125), at(140)));
        assertThat(List.of(reading, code, vm, push, forge))
                .as("every step under its issue's group, no sub-issue")
                .allSatisfy(
                        step -> {
                            assertThat(step.parent()).as("its issue").isEqualTo("S1:A1");
                            assertThat(step.step()).as("no sub-issue").isNull();
                            assertThat(step.lane()).as("its task's lane").isEqualTo("alpha");
                        });
        assertThat(List.of(reading, code))
                .as("a reading by another model on a sub-lane of its task's lane")
                .extracting(Placement::subLane)
                .containsOnly(Placement.READINGS);
        assertThat(List.of(build, vm, push, forge))
                .as("the agent's own work on its own row")
                .extracting(Placement::subLane)
                .containsOnlyNulls();
        assertThat(build.startsNow()).as("the issue's task starts with its reading").isTrue();
        assertThat(schedule.ends().get("S1"))
                .as("the story ends with its last step")
                .extracting(PlanSchedule.Ends::byEstimates)
                .isEqualTo(at(140));
    }

    @Test
    void anIssueOfNoStoryKeysItsStepsByItsOwnIdAndEndsWithItsLastStep() {
        // Harm: a step of an issue of no story is keyed under a story it has not, so it is lost or
        // collides, and the issue's planned end stops at its build.
        final PlanSchedule.Item alone = sized("A9", "A9", "alpha", 30.0, "S");
        final PlanPlacements.Schedule schedule = stepped(plan(order("A9"), scope(alone)), alone);

        assertThat(schedule.placements())
                .as("an S issue takes no readings; its steps are keyed by its own id")
                .extracting(Placement::group)
                .containsExactly("A9", "A9@VM_RUN", "A9@PUSH", "A9@FORGE_BUILD");
        assertThat(schedule.ends().get("A9"))
                .as("its planned end is its last step's")
                .extracting(PlanSchedule.Ends::byEstimates)
                .isEqualTo(at(30 + 5 + 15));
    }

    @Test
    void anIssueWaitsForItsBlockersPushOrForgeBuildAndAPinnedBlockerTakesAPinRaise() {
        // Harm: an issue starts on work not pushed yet, or builds in another repository against a
        // pin no forge Build has published, and nothing raises that pin.
        final PlanSchedule.Item first = sized("A1", "S1", "alpha", 20.0, "XS");
        final PlanSchedule.Item here = sized("A2", "S1", "alpha", 20.0, "XS", "A1");
        final PlanSchedule.Item there = sized("B1", "S1", "beta", 20.0, "XS", "A1");
        final PlanPlacements.Schedule schedule =
                stepped(plan(order("S1"), scope(first, here, there)), first, here, there);

        assertThat(placed(schedule, "S1:A2").needs())
                .as("an issue of its blocker's repository waits for the blocker's push")
                .containsExactly("S1:A1@PUSH");
        assertThat(placed(schedule, "S1:B1").needs())
                .as("an issue of another repository waits for its blocker's forge Build")
                .containsExactly("S1:A1@FORGE_BUILD");
        final Placement raise = placed(schedule, "S1:A1@PIN_RAISE");
        assertThat(raise.needs())
                .as("the pin is raised after the blocker's forge Build")
                .containsExactly("S1:A1@FORGE_BUILD");
        assertThat(schedule.placements())
                .as(
                        "one raise, by the blocker another repository pins, none by an issue of its own")
                .extracting(Placement::group)
                .filteredOn(group -> group.endsWith("@PIN_RAISE"))
                .containsExactly("S1:A1@PIN_RAISE");
    }

    @Test
    void aBlockedIssuesPlanReadingWaitsForWhatTheIssueWaitsFor() {
        // Harm: a blocked issue's reading starts at once and starts its task, past its blocker, or
        // even takes its blocker's lane before the blocker.
        final PlanSchedule.Item first = sized("A1", "S1", "alpha", 120.0, "M");
        final PlanSchedule.Item later = sized("B1", "S1", "beta", 120.0, "M", "A1");
        final PlanPlacements.Schedule schedule =
                stepped(plan(order("S1"), scope(first, later)), first, later);

        final Placement reading = placed(schedule, "S1:B1@PLAN_READING");
        assertThat(reading.needs())
                .as("the reading waits for the blocker's forge Build, as its issue")
                .contains("S1:A1@FORGE_BUILD");
        assertThat(reading.start()).as("after that forge Build").isEqualTo(at(140));
        assertThat(placed(schedule, "S1:B1").startsNow())
                .as("the blocked issue's task does not start now")
                .isFalse();
    }

    @Test
    void anIssuesStepsAfterItsBuildComeBeforeAnotherIssueOfItsTask() {
        // Harm: another issue of the task starts between a build and its reading, VM run and push,
        // so the built issue lands late and the picture draws two issues on one row at once.
        final PlanSchedule.Item one = sized("A1", "S1", "alpha", 120.0, "M");
        final PlanSchedule.Item two = sized("A2", "S1", "alpha", 120.0, "M");
        final PlanPlacements.Schedule schedule = stepped(plan(order(), scope(one, two)), one, two);

        assertThat(
                        List.of(
                                placed(schedule, "S1:A1@CODE_READING"),
                                placed(schedule, "S1:A1@VM_RUN"),
                                placed(schedule, "S1:A1@PUSH"),
                                placed(schedule, "S1:A1@FORGE_BUILD")))
                .as("the first issue's steps follow its build at once")
                .extracting(Placement::start)
                .containsExactly(at(88), at(100), at(120), at(125));
        assertThat(placed(schedule, "S1:A2@PLAN_READING").start())
                .as("the second issue's reading after them")
                .isEqualTo(at(140));
    }

    @Test
    void noStepsAreTakenWithoutTheWorkRulesSteps() {
        // Harm: a project without steps sees its plan change shape, every forecast moved.
        final PlanSchedule.Item issue = sized("A1", "S1", "alpha", 120.0, "M");
        final PlanPlacements.Schedule schedule =
                PlanSchedule.schedule(plan(order("S1"), scope(issue)), facts(Map.of(), issue), T0);

        assertThat(schedule.placements())
                .as("the issue alone, as before")
                .extracting(Placement::group, Placement::end)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("S1:A1", at(120)));
    }
}
