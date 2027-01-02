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
import org.fuin.porelo.planner.core.porelo.OfferTakes.Take;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.IssueBuild;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Start;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.Wait;
import org.fuin.porelo.planner.store.Warning;
import org.fuin.porelo.planner.store.Worker;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * A plan's release gives an issue to the task of the issues that block it, where nothing else holds
 * it, and tells that task which comes after which.
 */
class OneTaskReleaseTest {

    private static final String PLAN = "plan-1";

    private final WorkRunSupport.Fixture f = WorkRunSupport.heldBack();

    private final Clock clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);

    private final FakePlanCodec codec = new FakePlanCodec();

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
                            new PlanSchedule(f.store::board),
                            work -> Maker.PERSON,
                            () -> PlanRules.DEFAULT,
                            () -> PLAN,
                            f.told::add,
                            "host-1"));

    @Test
    void issuesThatWaitOnlyForEachOtherGoToOneTaskInTheOrderOfTheirBlockers() {
        // Harm: an issue waits for a review nobody needs and is built in a task of its own, beside
        // the work it builds on; or a sub-agent works it beside its blocker.
        board(issue("AA1"), issue("AA2", "AA1"), issue("AA3", "AA2", "AA1"));

        released("AA3", "AA2", "AA1");

        assertThat(offered()).containsExactly(List.of("AA1", "AA2", "AA3"));
        assertThat(standing().heldBack()).as("none waits").isEmpty();
        assertThat(standing().offers().getFirst().arguments().prompt())
                .as("the task is told which comes after which")
                .contains("AA2 comes after AA1")
                .contains("AA3 comes after AA2 and AA1");
    }

    @Test
    void anIssueNothingInItsTaskBlocksIsTiedToNoOrder() {
        // Harm: a task works issues one after another that its sub-agents could work side by side.
        board(issue("AA1"), issue("AA2"));

        released("AA2", "AA1");

        assertThat(offered()).containsExactly(List.of("AA2", "AA1"));
        assertThat(standing().offers().getFirst().arguments().prompt())
                .doesNotContain("comes after");
    }

    @Test
    void issuesThatBlockEachOtherInACycleKeepWaitingAndWhatWaitsForThemToo() {
        // Harm: a task is given work that can be begun at no issue.
        board(issue("AA1", "AA2"), issue("AA2", "AA1"), issue("AA3", "AA2"), issue("AA4"));

        released("AA1", "AA2", "AA3", "AA4");

        assertThat(offered()).containsExactly(List.of("AA4"));
        assertThat(standing().heldBack()).containsExactlyInAnyOrder("AA1", "AA2", "AA3");
    }

    @Test
    void anIssueThatAlsoWaitsForSomethingOutsideTheTaskKeepsWaiting() {
        // Harm: work starts on a blocker that is not done.
        board(
                issue("AA1"),
                issue("AA2", "AA1").withWaits(List.of(WorkRunSupport.waitOn(false))),
                issue("AA3", "AA2"),
                in("beta", "BB1"),
                issue("AA4", "AA1", "BB1"));

        released("AA1", "AA2", "AA3", "BB1", "AA4");

        assertThat(offered()).containsExactly(List.of("AA1"), List.of("BB1"));
        assertThat(standing().heldBack()).containsExactlyInAnyOrder("AA2", "AA3", "AA4");
    }

    @Test
    void anIssueWhoseBlockerTheReleaseDoesNotNameKeepsWaiting() {
        // Harm: an issue goes to a task that does not hold the work it builds on, as where a
        // person works the blocker.
        board(
                issue("AA1").withWorkerAndRisk(Worker.MANUAL, Risk.ORDINARY),
                issue("AA2", "AA1"),
                issue("AA3"),
                issue("AA4", "AA3"),
                issue("AA5"));

        released("AA2", "AA4", "AA5");

        assertThat(offered()).containsExactly(List.of("AA5"));
        assertThat(standing().heldBack()).containsExactlyInAnyOrder("AA2", "AA4");
    }

    @Test
    void aSubIssueThatWaitsForItsIssueGoesToItsTaskAfterIt() {
        // Harm: a sub-issue waits for a review of the issue whose task owns it.
        board(issue("AA1"), under("AA1", issue("AA1.1", "AA1")));

        released("AA1", "AA1.1");

        assertThat(offered()).containsExactly(List.of("AA1", "AA1.1"));
        assertThat(standing().heldBack()).as("none waits").isEmpty();
        assertThat(standing().offers().getFirst().arguments().prompt())
                .as("the task is told which comes after which")
                .contains("AA1.1 comes after AA1");
    }

    @Test
    void aBlockerTheTrackerSaysWaitsHoldsBackWhatComesAfterItToo() {
        // Harm: an issue starts without its blocker, which the tracker says waits again.
        board(issue("AA1"), issue("AA2", "AA1"), issue("AA3"));
        final Wait opened = WorkRunSupport.waitOn(false);
        f.store.waitsNow = Map.of("AA1", List.of(opened), "AA2", List.of(), "AA3", List.of());

        released("AA1", "AA2", "AA3");

        assertThat(offered()).containsExactly(List.of("AA3"));
        assertThat(standing().heldBack()).containsExactlyInAnyOrder("AA1", "AA2");
    }

    @Test
    void anIssueWaitsForABlockerThatGoesBackToTheTaskThatBuiltIt() {
        // Harm: both start side by side, as the blocker's rework goes to its own task, and the
        // issue's task is told to wait for work it never sees.
        board(issue("AA1"), issue("AA2", "AA1"), issue("AA3"));
        f.record.value = f.record.value.withBuilds(Map.of("AA1", builtIn("earlier")));

        released("AA1", "AA2", "AA3");

        assertThat(offered()).containsExactly(List.of("AA1"), List.of("AA3"));
        assertThat(standing().heldBack()).containsExactly("AA2");
    }

    @Test
    void issuesOneTaskBuiltBeforeGoBackToItInTheOrderOfTheirBlockers() {
        // Harm: the rework of one task's work is torn apart and waits for a review between.
        board(issue("AA1"), issue("AA2", "AA1"));
        f.record.value =
                f.record.value.withBuilds(
                        Map.of("AA1", builtIn("earlier"), "AA2", builtIn("earlier")));

        released("AA1", "AA2");

        assertThat(offered()).containsExactly(List.of("AA1", "AA2"));
        assertThat(standing().heldBack()).isEmpty();
    }

    @Test
    void aStartFromTheBoardStillRefusesABlockedIssueBesideItsBlocker() {
        // Harm: a person's start builds on work nobody read, which only a plan's release orders.
        board(issue("AA1"), issue("AA2", "AA1"));

        assertThatThrownBy(() -> order(Start.NONE, "AA1", "AA2"))
                .isInstanceOf(WorkRefusal.class)
                .hasMessageContaining("AA2 waits on AA1");
    }

    @Test
    void anOfferJudgedAnewStandsWhileAnIssueWaitsOnlyForTheOneBeforeItInTheTask() {
        // Harm: any edit of the issues between the release and the start voids the one task, as
        // one of its issues is blocked by another of it.
        board(issue("AA1"), issue("AA2", "AA1"));
        released("AA1", "AA2");
        edited("AA1");

        final Take take = run.take(standing().offers().getFirst().id());

        assertThat(take).isInstanceOf(Take.Taken.class);
        assertThat(f.store.board().issues()).extracting(Issue::state).containsOnly("Building");
        assertThat(f.store.board().issue("AA2").orElseThrow().blockedBy())
                .as("the link stands until the blocker stands in review")
                .containsExactly("AA1");
    }

    @Test
    void aTaskWhoseBlockerIsHeldBeforeItsStartIsVoidAndBothWait() {
        // Harm: the task starts without the work the rest of it builds on.
        board(issue("AA1"), issue("AA2", "AA1"));
        released("AA1", "AA2");
        f.store.current =
                WorkRunSupport.changed(
                        f.store.current,
                        "AA1",
                        i ->
                                i.withWarnings(List.of(Warning.parentOutsideProject()))
                                        .withVersion(new Version("edited")));

        final Take take = run.take(standing().offers().getFirst().id());

        assertThat(take).isInstanceOf(Take.Lost.class);
        assertThat(standing().heldBack()).containsExactly("AA1", "AA2");
        run.freed();
        assertThat(WorkRun.placeStarts(standing(), f.store.board(), f.store.work)).isEmpty();
    }

    @Test
    void aLinkMadeAfterTheReleaseVoidsTheTaskThatWasNotToldOfIt() {
        // Harm: sub-agents work two issues side by side that a person has since put in an order,
        // or that now block each other.
        board(issue("AA1"), issue("AA2"));
        released("AA1", "AA2");
        f.store.current =
                WorkRunSupport.changed(
                        f.store.current,
                        "AA2",
                        i -> linked(i, List.of("AA1")).withVersion(new Version("edited")));

        assertThat(run.take(standing().offers().getFirst().id())).isInstanceOf(Take.Lost.class);

        run.freed();
        assertThat(offered()).as("the blocker alone is offered again").contains(List.of("AA1"));
        assertThat(standing().heldBack()).containsExactly("AA2");
    }

    @Test
    void afterTheOneTaskFailedTheBlockerStartsAgainAndTheOtherOnceItStandsInReview() {
        // Harm: neither issue of a failed task can be started again, as one blocks the other.
        board(issue("AA1"), issue("AA2", "AA1"));
        released("AA1", "AA2");
        final String offer = standing().offers().getFirst().id();
        run.report("task", new Report(offer, Event.STARTED, "box", "workstation", null));
        run.report(
                "task",
                new Report(
                        offer,
                        Event.ENDED,
                        "box",
                        "workstation",
                        new Ended("2026-01-01T00:00:00Z", false, "Out of time", "", 0)));
        assertThat(standing().issues().get("AA1").reason()).isEqualTo("FAILED");
        assertThat(standing().issues().get("AA2").reason()).isEqualTo("FAILED");

        assertThatThrownBy(() -> order(again("AA2"), "AA2"))
                .as("its blocker is not built")
                .isInstanceOf(WorkRefusal.class)
                .hasMessageContaining("AA2 waits on AA1");
        order(again("AA1"), "AA1");
        assertThat(offered()).containsExactly(List.of("AA1"));
        assertThat(standing().issues().get("AA2").needsYou()).as("still asks").isTrue();
    }

    @Test
    void whatIsLeftOfATaskWhoseBlockerThePlanLostWaitsInTheRun() {
        // Harm: one issue of a task is taken out of the plan and the rest of the task never
        // starts, with no word to the person.
        board(issue("AA1"), issue("AA2", "AA1"), issue("AA3"));
        released("AA1", "AA2", "AA3");
        f.store.current = WorkRunSupport.changed(f.store.current, "AA1", i -> i.withPlan(null));

        assertThat(run.take(standing().offers().getFirst().id())).isInstanceOf(Take.Lost.class);

        assertThat(standing().heldBack()).containsExactly("AA2", "AA3");
        run.freed();
        assertThat(offered()).as("what waits for nothing").containsExactly(List.of("AA3"));
        f.store.current =
                WorkRunSupport.changed(f.store.current, "AA1", i -> i.withState("Review"));
        run.freed();
        assertThat(offered()).containsExactly(List.of("AA3"), List.of("AA2"));
    }

    @Test
    void whatIsLeftOfATaskWhoseBlockerAnotherTookWaitsInTheRunAndTheOtherIsNotOurs() {
        // Harm: another planner or a person works one issue of a task, and the rest of it never
        // starts; or the plan takes up what is theirs.
        board(issue("AA1"), issue("AA2", "AA1"), issue("AA3"));
        released("AA1", "AA2", "AA3");
        f.store.current =
                WorkRunSupport.changed(
                        WorkRunSupport.changed(
                                f.store.current, "AA1", i -> i.withState("Building")),
                        "AA3",
                        i -> i.withPlan("host-2/plan-9"));

        assertThat(run.take(standing().offers().getFirst().id())).isInstanceOf(Take.Lost.class);

        assertThat(standing().heldBack()).containsExactly("AA2");
    }

    @Test
    void anIssueThatWaitsCountsInTheKeysOnlyWhileThePlanMayStartIt() {
        // Harm: the person is asked to certify keys for issues the plan never starts.
        board(issue("AA1"), in("beta", "BB1", "AA1"));
        released("AA1", "BB1");
        final Board sound = f.store.current;
        assertThat(keys(sound)).isEqualTo(1);

        assertThat(keys(WorkRunSupport.changed(sound, "BB1", i -> i.withPlan(null))))
                .as("taken out of the plan")
                .isZero();
        assertThat(keys(WorkRunSupport.changed(sound, "BB1", i -> i.withPlan("host-1/plan-9"))))
                .as("another plan's")
                .isZero();
        assertThat(
                        keys(
                                WorkRunSupport.changed(
                                        sound,
                                        "BB1",
                                        i ->
                                                i.withWarnings(
                                                        List.of(Warning.parentOutsideProject())))))
                .as("a warning holds it")
                .isZero();
    }

    @Test
    void eachTaskTakesTheSubAgentsItsLaneHasWhenItIsOrdered() {
        // Harm: a task runs with another number of sub-agents than the plan shows for its lane, or
        // one offered after the release, as a builder put off or started again, with none at all.
        board(issue("AA1"), issue("AA2"));
        released("AA1", "AA2");
        assertThat(subAgents()).as("a lane given none has 0").containsExactly(0);

        subAgents(2);

        assertThat(subAgents()).as("a task ordered before keeps its number").containsExactly(0);
        f.store.current =
                WorkRunSupport.changed(
                        f.store.current,
                        "AA2",
                        i -> linked(i, List.of("AA1")).withVersion(new Version("edited")));
        assertThat(run.take(standing().offers().getFirst().id())).isInstanceOf(Take.Lost.class);
        run.freed();
        final Offer freed = last();
        assertThat(freed.binding().issues()).containsExactly("AA1");
        assertThat(freed.arguments().subAgents()).as("the builder offered anew").isEqualTo(2);

        run.report("task", new Report(freed.id(), Event.STARTED, "box", "workstation", null));
        run.report(
                "task",
                new Report(
                        freed.id(),
                        Event.ENDED,
                        "box",
                        "workstation",
                        new Ended("2026-01-01T00:00:00Z", false, "Out of time", "", 0)));
        subAgents(1);
        order(again("AA1"), "AA1");

        assertThat(last().arguments().subAgents()).as("ordered in a lane with 1").isEqualTo(1);
    }

    @Test
    void aTaskOfNoLaneTakesNoNumberOfSubAgents() {
        // Harm: a task over the whole project gets no sub-agents by a plan that shows no lane for
        // it.
        final Role reader = Roles.READER;
        final Role whole =
                new Role(
                        "whole",
                        Role.End.REPORTS_FINDINGS,
                        Role.Workspace.ALL_REPOSITORIES,
                        false,
                        false,
                        List.of());
        board(issue("AA1"));

        assertThat(given("alpha", reader, java.util.Map.of())).as("a lane given none").isZero();
        assertThat(given("alpha", whole, java.util.Map.of())).as("every repository").isNull();
        assertThat(given("project", reader, java.util.Map.of()))
                .as("the project's own repository")
                .isNull();
        assertThat(given("project", reader, java.util.Map.of("project", "Coordinator")))
                .as("held by the lane of its agent")
                .isZero();
    }

    /** The number a new task of a plan takes whose rules name the agents of the repositories. */
    private @Nullable Integer given(
            final String repository, final Role role, final java.util.Map<String, String> owners) {
        final org.fuin.porelo.planner.core.plan.Plan plan =
                org.fuin.porelo.planner.core.plan.PlanFold.apply(
                        null,
                        org.fuin.porelo.planner.core.plan.PlanDrafts.drafted(
                                        PLAN,
                                        new org.fuin.porelo.planner.core.plan.Scope(
                                                List.of(
                                                        new org.fuin.porelo.planner.core.plan.Scope
                                                                .Entry("AA1", "ST1"))),
                                        new PlanRules(
                                                PlanRules.DEFAULT.hours(),
                                                PlanRules.DEFAULT.tokens(),
                                                owners),
                                        Maker.PERSON,
                                        null,
                                        clock.instant())
                                .withRevision(1));
        final WorkRule rule = f.store.work.rules().get("Building");
        return new RunSaves(
                        null,
                        f.store,
                        f.store.rules,
                        f.record,
                        f.told::add,
                        f.queue,
                        id -> plan,
                        (work, draft) -> work)
                .offer(
                        new NextStep.Planned(
                                new WorkOrder.Task(
                                        repository,
                                        List.of("AA1"),
                                        role,
                                        "agent",
                                        "model",
                                        null,
                                        "AGENT",
                                        "Work"),
                                "Building",
                                rule,
                                ""),
                        "ST1",
                        PLAN)
                .arguments()
                .subAgents();
    }

    /** Gives the plan's lane alpha the number of sub-agents, as the person does. */
    private void subAgents(final int count) {
        final Plans plans = Objects.requireNonNull(run.plans(PLAN), "the plan");
        plans.setInputs(
                Objects.requireNonNull(plans.plan(), "the plan").revision(),
                new org.fuin.porelo.planner.core.plan.InputsChange(
                        null, java.util.Map.of("alpha", count), null, null, null, null, null),
                "project");
    }

    /** The number each offer that waits to start was ordered with. */
    private List<@Nullable Integer> subAgents() {
        final List<@Nullable Integer> numbers = new java.util.ArrayList<>();
        standing().offers().stream()
                .filter(offer -> offer.status().equals("OFFERED"))
                .forEach(offer -> numbers.add(offer.arguments().subAgents()));
        return numbers;
    }

    private Offer last() {
        return standing().offers().getLast();
    }

    private int keys(final Board board) {
        return WorkRun.waitingToStart(standing(), board, f.store.work).size();
    }

    private static IssueBuild builtIn(final String task) {
        return new IssueBuild(
                "00000000-0000-4000-8000-000000000001", task, "alpha", List.of(), null, false);
    }

    private Start again(final String issue) {
        return new Start(
                null,
                new org.fuin.porelo.planner.core.work.PassOver(issue, "FAILED", standing().id()));
    }

    /** Orders the story's issues given as the release of the plan does. */
    private void released(final String... issues) {
        order(Start.into(PLAN), issues);
    }

    private void order(final Start start, final String... issues) {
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
                        List.of(issues),
                        null),
                start);
    }

    private Run standing() {
        return Objects.requireNonNull(run.work("ST1"));
    }

    /** The issues of each offer that waits to start. */
    private List<List<String>> offered() {
        return standing().offers().stream()
                .filter(offer -> offer.status().equals("OFFERED"))
                .map(Offer::binding)
                .map(NextStep.Binding::issues)
                .toList();
    }

    /** Changes nothing of an issue but its version, as an edit of its text on the tracker does. */
    private void edited(final String id) {
        f.store.current =
                WorkRunSupport.changed(
                        f.store.current, id, i -> i.withVersion(new Version("edited")));
    }

    /** The story of all the issues given, each marked as the plan's. */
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
                                        java.util.Arrays.stream(issues)
                                                .filter(issue -> issue.parent() == null)
                                                .map(Issue::id)
                                                .toList(),
                                        "",
                                        null)),
                        java.util.Arrays.stream(issues)
                                .map(issue -> issue.withPlan("host-1/" + PLAN))
                                .toList(),
                        ProjectRepository.named(List.of("project", "alpha", "beta")));
    }

    private static Issue issue(final String id, final String... blockers) {
        return made(id, "alpha", List.of(blockers), null);
    }

    private static Issue in(final String repository, final String id, final String... blockers) {
        return made(id, repository, List.of(blockers), null);
    }

    private static Issue under(final String parent, final Issue issue) {
        return made(issue.id(), issue.repository(), issue.blockedBy(), parent);
    }

    private static Issue linked(final Issue issue, final List<String> blockers) {
        return made(issue.id(), issue.repository(), blockers, issue.parent())
                .withPlan(issue.plan());
    }

    private static Issue made(
            final String id,
            final String repository,
            final List<String> blockers,
            final @Nullable String parent) {
        return new Issue(
                id,
                repository,
                "Issue " + id,
                "Backlog",
                null,
                blockers,
                parent,
                null,
                "**What must be true.** " + id + ".");
    }
}
