package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.plan.DraftCheck;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.Placement;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanReasons;
import org.fuin.porelo.planner.core.plan.PlanRules;
import org.fuin.porelo.planner.core.plan.PlanSchedule;
import org.fuin.porelo.planner.core.plan.PlanSetup;
import org.fuin.porelo.planner.core.plan.PlanState;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** A draft is answered placed as its release would start it, and placing it writes nothing. */
class PlacedDraftTest {

    /** An issue of no story, by a tracker reference, as an order of its own needs. */
    private static final String ALONE = "beta#2";

    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

    private final WorkRunSupport.Fixture f = new WorkRunSupport.Fixture();

    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

    private final FakePlanCodec codec = new FakePlanCodec();

    private int drawn;

    private final WorkRun run =
            new WorkRun(
                    f.store,
                    f.store.rules,
                    new PlannedRecord(f.record, codec, clock),
                    clock,
                    f.told::add,
                    f.queue,
                    new PlanSetup(
                            codec,
                            new PlanSchedule(f.store::board, Map::of),
                            work -> Maker.PERSON,
                            () -> PlanRules.of(f.store.work.plan()),
                            new Supplier<>() {

                                @Override
                                public String get() {
                                    return "plan-" + ++drawn;
                                }
                            },
                            f.told::add,
                            "host-1"));

    /**
     * Story ST1 (Low) with AA1 and AA2 of alpha, AA2 without an estimate, and story ST2 (High) with
     * AA3 of alpha and BB1 of beta, which waits on {@link #ALONE}.
     */
    private void board() {
        final Board source = f.store.current;
        final Workflow workflow = source.workflow();
        f.store.work =
                new Work(
                        f.store.work.rules(),
                        f.store.work.faults(),
                        f.store.work.roles(),
                        new Work.PlanBounds(12, 1000, Map.of("alpha", "Core", "beta", "Frontend")));
        f.store.current =
                new Board(
                        source.revision(),
                        new Workflow(
                                        workflow.states(),
                                        workflow.phases(),
                                        workflow.closed(),
                                        List.of("Building", "Reading", "Review"))
                                .marked(workflow.working(), workflow.review()),
                        List.of(
                                story("ST1", "Low", "AA1", "AA2"),
                                story("ST2", "High", "AA3", "BB1")),
                        List.of(
                                issue("AA1", "alpha", 30.0),
                                issue("AA2", "alpha", null),
                                issue("AA3", "alpha", 20.0),
                                issue("BB1", "beta", 45.0, ALONE),
                                issue(ALONE, "beta", 15.0)),
                        ProjectRepository.named(List.of("project", "alpha", "beta")),
                        List.of(),
                        true);
    }

    private static Story story(final String id, final String priority, final String... issues) {
        return new Story(
                id, "Story " + id, "Backlog", priority, null, List.of(issues), "Text", null);
    }

    private static Issue issue(
            final String id,
            final String repository,
            final @Nullable Double estimate,
            final String... blockedBy) {
        return new Issue(
                        id,
                        repository,
                        "Issue " + id,
                        "Backlog",
                        null,
                        List.of(blockedBy),
                        null,
                        null,
                        "**What must be true.** It is built.",
                        Worker.AGENT,
                        Risk.ORDINARY,
                        estimate,
                        null)
                .withNames(
                        new org.fuin.porelo.planner.store.ItemNames(id, id, "example-org/" + id));
    }

    private static Scope.Entry entry(final String issue, final String story) {
        return new Scope.Entry(issue, story);
    }

    private static Placement placed(final Plan plan, final String group) {
        return plan.placements().stream()
                .filter(placement -> placement.group().equals(group))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no placement of " + group));
    }

    private static List<String> lanes(final Plan plan) {
        return plan.placements().stream().map(each -> each.lane() + " " + each.group()).toList();
    }

    @Test
    void aDraftIsPlacedInItsAgentsLanesWhateverItsOpenChecksAndNothingIsWritten() {
        // Harm: the person sees no picture before the release, an issue without a time is missing
        // from it, or looking at a draft writes to its log or to the board.
        board();
        final PlanReleases.Draft made =
                run.releases()
                        .create(
                                new Scope(
                                        List.of(
                                                entry("AA1", "ST1"),
                                                entry("AA2", "ST1"),
                                                entry("AA3", "ST2"),
                                                entry("BB1", "ST2"))),
                                "project");
        final String id = made.plan().id();
        final Plans plans = Objects.requireNonNull(run.plans(id), "the draft");
        final Snapshot before = run.snapshot();
        final int events = plans.kept().size();

        final PlanReleases.Draft read = run.releases().read(plans, true, "project");

        assertThat(read.checks())
                .as("the checks beside the picture")
                .extracting(DraftCheck.Check::kind)
                .containsExactly(DraftCheck.Kind.NO_ESTIMATE, DraftCheck.Kind.DEPENDENCY_OUTSIDE);
        final Plan plan = read.plan();
        assertThat(lanes(plan))
                .as("each issue in its agent's lane, the one without a time last")
                .containsExactlyInAnyOrder(
                        "Core ST2:AA3", "Core ST1:AA1", "Core ST1:AA2", "Frontend ST2:BB1");
        assertThat(placed(plan, "ST2:AA3").start()).as("the High story first").isEqualTo(NOW);
        assertThat(placed(plan, "ST2:AA3").end())
                .as("its estimate")
                .isEqualTo(NOW.plus(Duration.ofMinutes(20)));
        assertThat(placed(plan, "ST1:AA1").end())
                .as("the Low story's issue after it")
                .isEqualTo(NOW.plus(Duration.ofMinutes(50)));
        final Placement unestimated = placed(plan, "ST1:AA2");
        assertThat(unestimated.unestimated()).as("AA2 has no estimate").isTrue();
        assertThat(unestimated.start()).as("placed in its turn").isNotNull();
        assertThat(placed(plan, "ST1:AA1").unestimated()).as("AA1 has one").isFalse();
        final Placement waiting = placed(plan, "ST2:BB1");
        assertThat(waiting.start()).as("no time while its blocker is outside").isNull();
        assertThat(waiting.reason()).as("why").isEqualTo(PlanReasons.BLOCKED_BY);
        assertThat(Objects.requireNonNull(plan.forecasts().get("ST1")).endByEstimates())
                .as("ST1 ends with what is estimated of it")
                .isEqualTo(NOW.plus(Duration.ofMinutes(50)));
        assertThat(plan.state()).as("still a draft").isEqualTo(PlanState.DRAFT);
        assertThat(plan.revision()).as("at its revision").isEqualTo(made.plan().revision());
        assertThat(run.snapshot()).as("the work record as it was").isEqualTo(before);
        assertThat(plans.kept()).as("no event of the read").hasSize(events);
        assertThat(f.store.saves).as("nothing saved on the board").isZero();
        assertThat(Objects.requireNonNull(plans.plan(), "kept").placements())
                .as("the draft kept holds no placement")
                .isEmpty();
    }

    @Test
    void anIssueWithoutAnEstimateNeverMovesItsStorysEnd() {
        // Harm: the story seems to take as long as another story's work its unestimated issue
        // queues behind.
        board();
        final PlanReleases.Draft draft =
                run.releases()
                        .create(
                                new Scope(
                                        List.of(
                                                entry("AA3", "ST2"),
                                                entry("AA2", "ST1"),
                                                new Scope.Entry(ALONE, null))),
                                "project");

        final Plan plan = draft.plan();
        assertThat(placed(plan, "ST1:AA2").end()).as("its turn").isNotNull();
        assertThat(Objects.requireNonNull(plan.forecasts().get("ST1")).endByEstimates())
                .as("nothing of ST1 is estimated, so no end is forecast and the plan's stands")
                .isEqualTo(plan.bounds().end());
    }

    @Test
    void anIssueWaitingOnAnIssueTheBoardDoesNotHoldHasNoTime() {
        // Harm: the picture promises a time for an issue whose open check says it waits for work
        // no plan does.
        board();
        final Board source = f.store.current;
        final List<Issue> issues = new ArrayList<>(source.issues());
        issues.removeIf(issue -> issue.id().equals(ALONE));
        f.store.current =
                new Board(
                        source.revision(),
                        source.workflow(),
                        source.stories(),
                        issues,
                        source.repositories());

        final PlanReleases.Draft draft =
                run.releases().create(new Scope(List.of(entry("BB1", "ST2"))), "project");

        assertThat(draft.checks()).as("its check").hasSize(1);
        assertThat(placed(draft.plan(), "ST2:BB1").start()).as("no time").isNull();
    }

    @Test
    void theReleasedPlanPlacesTheSameIssuesInTheSameLanesAndOrderAsItsDraft() {
        // Harm: the person releases one picture and gets another.
        board();
        final PlanReleases.Draft draft =
                run.releases()
                        .create(
                                new Scope(
                                        List.of(
                                                entry("AA1", "ST1"),
                                                entry("AA3", "ST2"),
                                                new Scope.Entry(ALONE, null))),
                                "project");
        assertThat(draft.checks()).as("a draft that may be released").isEmpty();
        assertThat(draft.plan().placements()).as("the draft's picture").hasSize(3);
        final Plans plans = Objects.requireNonNull(run.plans(draft.plan().id()), "the draft");
        final PlanReleases.Released released =
                run.releases()
                        .release(
                                plans,
                                draft.plan().revision(),
                                // The rig's rules name fewer tokens than a release takes.
                                new org.fuin.porelo.planner.core.plan.PlanDrafts.Given(
                                        draft.plan().bounds().end(), PlanRules.TOKENS),
                                "project");
        assertThat(released.orders())
                .as("each ordered")
                .hasSize(3)
                .allMatch(order -> order.refused() == null);

        final Plan running = Objects.requireNonNull(plans.plan(), "the running plan");
        assertThat(running.state()).as("released").isEqualTo(PlanState.RUNNING);
        assertThat(lanes(running)).as("lanes and order").isEqualTo(lanes(draft.plan()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Review", "Finishing"})
    void aDraftWhoseIssueWaitsForOneInReviewOrLaterIsPlacedAndReleased(final String built) {
        // Harm: a draft is refused, and its picture shows no time, for a blocker that is built and
        // that the running plan would hold nothing for.
        board();
        final Board source = f.store.current;
        final List<Issue> issues = new ArrayList<>(source.issues());
        issues.replaceAll(issue -> issue.id().equals(ALONE) ? issue.withState(built) : issue);
        final Workflow workflow = source.workflow();
        final List<String> states = new ArrayList<>(workflow.states());
        states.add(states.indexOf("Review") + 1, "Finishing");
        final List<String> measured = new ArrayList<>(workflow.measured());
        measured.add("Finishing");
        f.store.current =
                new Board(
                        source.revision(),
                        new Workflow(states, workflow.phases(), workflow.closed(), measured)
                                .marked(workflow.working(), workflow.review()),
                        source.stories(),
                        issues,
                        source.repositories());

        final PlanReleases.Draft draft =
                run.releases().create(new Scope(List.of(entry("BB1", "ST2"))), "project");

        assertThat(draft.checks()).as("nothing stands against it").isEmpty();
        assertThat(placed(draft.plan(), "ST2:BB1").start()).as("its picture").isEqualTo(NOW);
        final Plans plans = Objects.requireNonNull(run.plans(draft.plan().id()), "the draft");
        run.releases()
                .release(
                        plans,
                        draft.plan().revision(),
                        new org.fuin.porelo.planner.core.plan.PlanDrafts.Given(
                                draft.plan().bounds().end(), PlanRules.TOKENS),
                        "project");
        assertThat(Objects.requireNonNull(plans.plan(), "the running plan").state())
                .as("released")
                .isEqualTo(PlanState.RUNNING);
    }
}
