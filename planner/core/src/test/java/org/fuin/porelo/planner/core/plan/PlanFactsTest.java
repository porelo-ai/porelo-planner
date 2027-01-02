package org.fuin.porelo.planner.core.plan;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.IssuePlace;
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.WorkOrder;
import org.fuin.porelo.planner.core.WorkRule;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** The scheduler's facts read an issue's open sub-issues as steps of it. */
class PlanFactsTest {

    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

    private static Board board(final Issue... issues) {
        return new Board(
                new Revision("r1"),
                new Workflow(
                                List.of("Backlog", "Building", "Finished"),
                                List.of(),
                                List.of("Finished"))
                        .marked(List.of("Building"), null),
                List.of(
                        new Story("ST1", "One", "Backlog", "High", null, List.of("DD1"), "", null),
                        new Story("ST2", "Two", "Backlog", "High", null, List.of("RR1"), "", null)),
                List.of(issues));
    }

    private static Issue issue(
            final String id,
            final String state,
            final @Nullable String parent,
            final String... by) {
        return new Issue(id, "alpha", "An issue", state, "M", List.of(by), parent, null, "");
    }

    private static Plan plan(final Map<String, List<String>> stories) {
        return new Plan(
                "plan-1",
                PlanState.RUNNING,
                1,
                T0,
                Scope.of(stories),
                Bounds.of(T0.plusSeconds(3600), 1),
                Inputs.EMPTY,
                List.of(),
                Map.of(),
                Map.of(),
                List.of(),
                null);
    }

    private static PlanSchedule.Facts facts(final Plan plan, final Board board) {
        return PlanFacts.facts(plan, new Snapshot(1, Map.of()), board, "host-1", Map.of());
    }

    private static PlanSchedule.Item item(final PlanSchedule.Facts facts, final String issue) {
        return facts.items().stream()
                .filter(item -> item.issue().equals(issue))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no item " + issue));
    }

    @Test
    void anOpenSubIssueOfAPlanIssueIsAStepAndTimesWhatItBlocks() {
        // Harm: a receiver of an early contract is held without a time.
        final Board board =
                board(
                        issue("DD1", "Backlog", null),
                        issue("DD1.1", "Backlog", "DD1"),
                        issue("RR1", "Backlog", null, "DD1.1"));

        final PlanSchedule.Facts facts =
                facts(plan(Map.of("ST1", List.of("DD1"), "ST2", List.of("RR1"))), board);

        assertThat(item(facts, "DD1.1").parent()).as("the step's issue").isEqualTo("DD1");
        assertThat(item(facts, "DD1.1").story()).as("the step's story").isEqualTo("ST1");
        assertThat(item(facts, "RR1").blockers())
                .as("the receiver's blocker")
                .containsExactly("DD1.1");
        assertThat(item(facts, "RR1").held()).as("the receiver is timed, not held").isFalse();
    }

    @Test
    void anIssueOfNoStoryOwnsItsItemsWeighsByItsOwnPriorityAndItsMovesAreThePlans() {
        // Harm: an issue of no story is left out of the plan's facts, weighs as no priority, or
        // its move on the board is never one of the plan's events.
        final Board board =
                board(
                        issue("DD1", "Backlog", null),
                        issue("NN1", "Backlog", null).withPriority("Low"),
                        issue("NN1.1", "Backlog", "NN1"));
        final Plan plan =
                new Plan(
                        "plan-1",
                        PlanState.RUNNING,
                        1,
                        T0,
                        new Scope(
                                List.of(
                                        new Scope.Entry("DD1", "ST1"),
                                        new Scope.Entry("NN1", null))),
                        Bounds.of(T0.plusSeconds(3600), 1),
                        Inputs.EMPTY,
                        List.of(),
                        Map.of(),
                        Map.of(),
                        List.of(),
                        null);

        final PlanSchedule.Facts facts = facts(plan, board);

        assertThat(item(facts, "NN1").story()).as("its own owner").isEqualTo("NN1");
        assertThat(item(facts, "NN1.1").story()).as("its step's owner").isEqualTo("NN1");
        assertThat(item(facts, "NN1.1").parent()).as("its step's issue").isEqualTo("NN1");
        assertThat(facts.priorities())
                .as("the story's priority and the issue's own")
                .containsExactlyInAnyOrderEntriesOf(Map.of("ST1", "High", "NN1", "Low"));
        final Board moved =
                board(
                        issue("DD1", "Backlog", null),
                        issue("NN1", "Building", null).withPriority("Low"),
                        issue("NN1.1", "Backlog", "NN1"));
        assertThat(BoardStates.of(plan, moved))
                .as("the issue's state is the plan's, so its move is the plan's event")
                .containsEntry("NN1", "Building");
    }

    @Test
    void aSubIssueTheScopeHoldsOnItsOwnIsOneItemOfItsOwnOwnerNeverASecondUnderItsIssue() {
        // Harm: a sub-issue held alone beside its issue of no story is two items, and the
        // scheduler places it as a step of the issue while it belongs to its own run.
        final Board board = board(issue("NN1", "Backlog", null), issue("NN1.2", "Backlog", "NN1"));
        final Plan plan =
                new Plan(
                        "plan-1",
                        PlanState.RUNNING,
                        1,
                        T0,
                        new Scope(
                                List.of(
                                        new Scope.Entry("NN1", null),
                                        new Scope.Entry("NN1.2", null))),
                        Bounds.of(T0.plusSeconds(3600), 1),
                        Inputs.EMPTY,
                        List.of(),
                        Map.of(),
                        Map.of(),
                        List.of(),
                        null);

        final PlanSchedule.Facts facts = facts(plan, board);

        assertThat(facts.items())
                .as("one item each, the sub-issue under its own owner")
                .extracting(PlanSchedule.Item::issue, PlanSchedule.Item::story)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("NN1", "NN1"),
                        org.assertj.core.groups.Tuple.tuple("NN1.2", "NN1.2"));
    }

    @Test
    void aClosedSubIssueIsNoStep() {
        // Harm: finished work is placed again.
        final Board board = board(issue("DD1", "Backlog", null), issue("DD1.1", "Finished", "DD1"));

        final PlanSchedule.Facts facts = facts(plan(Map.of("ST1", List.of("DD1"))), board);

        assertThat(facts.items())
                .as("the issue alone")
                .extracting(PlanSchedule.Item::issue)
                .containsExactly("DD1");
    }

    @Test
    void anOpenSubIssueOfAnIssueOutsideThePlanStillHoldsItsReceiver() {
        // Harm: a wait on work the plan does not hold gets a time the plan cannot keep.
        final Board board =
                board(
                        issue("XX1", "Backlog", null),
                        issue("XX1.1", "Backlog", "XX1"),
                        issue("RR1", "Backlog", null, "XX1.1"));

        final PlanSchedule.Facts facts = facts(plan(Map.of("ST2", List.of("RR1"))), board);

        assertThat(facts.items())
                .as("the receiver alone")
                .extracting(PlanSchedule.Item::issue)
                .containsExactly("RR1");
        assertThat(item(facts, "RR1").held()).as("held without a time").isTrue();
    }

    @Test
    void workThatLandedBeforeItsRunStoppedIsDoneAndWorkThatDidNotIsNot() {
        // Harm: an issue that is done is drawn a second time as work somewhere else.
        final Board board =
                board(
                        issue("DD1", "Building", null).withPlan("host-1/plan-1"),
                        issue("DD2", "Building", null).withPlan("host-1/plan-1"));
        for (final boolean halted : new boolean[] {false, true}) {
            final org.fuin.porelo.planner.core.work.Run run =
                    new org.fuin.porelo.planner.core.work.Run(
                            "run-ST1",
                            "plan-1",
                            "ST1",
                            "Building",
                            "AGENT",
                            "",
                            "coordinator",
                            3,
                            List.of(),
                            List.of(),
                            T0.toString(),
                            List.of(LANDED),
                            Map.of(),
                            !halted,
                            halted,
                            null,
                            Map.of(),
                            List.of(),
                            List.of());

            final PlanSchedule.Facts facts =
                    PlanFacts.facts(
                            plan(Map.of("ST1", List.of("DD1", "DD2"))),
                            new Snapshot(1, Map.of("ST1@plan-1", run)),
                            board,
                            "host-1",
                            Map.of());

            assertThat(item(facts, "DD1").state())
                    .as("landed, halted %s", halted)
                    .isEqualTo(PlanSchedule.State.DONE);
            assertThat(item(facts, "DD2").state())
                    .as("not landed, halted %s", halted)
                    .isEqualTo(PlanSchedule.State.ELSEWHERE);
        }
    }

    @Test
    void aPlanWorksOnlyTheIssuesItsOwnMarkNamesAndShowsEveryOtherAsWorkedElsewhere() {
        // Harm: a plan starts an issue its Plan field does not name: one nobody released into it,
        // one another plan or another computer holds.
        final Board board =
                board(
                        issue("DD1", "Backlog", null).withPlan("host-1/plan-1"),
                        issue("DD2", "Backlog", null),
                        issue("DD3", "Backlog", null).withPlan("host-1/plan-9"),
                        issue("DD4", "Backlog", null).withPlan("host-2/plan-1"),
                        issue("DD1.1", "Backlog", "DD1"));
        final Plan plan = plan(Map.of("ST1", List.of("DD1", "DD2", "DD3", "DD4")));
        final org.fuin.porelo.planner.core.work.Run run =
                new org.fuin.porelo.planner.core.work.Run(
                        "run-ST1",
                        "plan-1",
                        "ST1",
                        "Building",
                        "AGENT",
                        "",
                        "coordinator",
                        3,
                        List.of(),
                        List.of(),
                        T0.toString(),
                        List.of(),
                        Map.of(),
                        false,
                        false,
                        null,
                        Map.of(),
                        List.of(),
                        List.of());

        final PlanSchedule.Facts facts =
                PlanFacts.facts(
                        plan,
                        new Snapshot(1, Map.of("ST1@plan-1", run)),
                        board,
                        "host-1",
                        Map.of());

        assertThat(item(facts, "DD1").state()).as("its own").isEqualTo(PlanSchedule.State.OPEN);
        assertThat(item(facts, "DD1.1").state())
                .as("a step of its own issue, by that issue's mark")
                .isEqualTo(PlanSchedule.State.OPEN);
        assertThat(item(facts, "DD2").state())
                .as("no mark")
                .isEqualTo(PlanSchedule.State.ELSEWHERE);
        assertThat(item(facts, "DD3").state())
                .as("another plan's")
                .isEqualTo(PlanSchedule.State.ELSEWHERE);
        assertThat(item(facts, "DD4").state())
                .as("another computer's plan of the same id")
                .isEqualTo(PlanSchedule.State.ELSEWHERE);
    }

    @Test
    void anIssueARunHoldsBackIsTimedByTheBlockerItWaitedForUntilThatStandsInReview() {
        // Harm: the plan shows work as ready that its run will not start, or as blocked by work
        // that is done.
        final Plan plan = plan(Map.of("ST1", List.of("DD1"), "ST2", List.of("RR1")));
        final org.fuin.porelo.planner.core.work.Run waiting =
                waiting(Map.of("RR1", List.of("DD1")));
        final Snapshot work = new Snapshot(1, Map.of("ST2@plan-1", waiting));

        assertThat(
                        item(
                                        PlanFacts.facts(
                                                plan,
                                                work,
                                                board(
                                                        issue("DD1", "Building", null),
                                                        issue("RR1", "Backlog", null)),
                                                "host-1",
                                                Map.of()),
                                        "RR1")
                                .blockers())
                .as("sent back, its link gone")
                .containsExactly("DD1");
        assertThat(
                        item(
                                        PlanFacts.facts(
                                                plan,
                                                work,
                                                board(
                                                        issue("DD1", "Finished", null),
                                                        issue("RR1", "Backlog", null, "DD1")),
                                                "host-1",
                                                Map.of()),
                                        "RR1")
                                .blockers())
                .as("done, its link still there")
                .isEmpty();
    }

    @Test
    void anIssueThatWaitsForWhatTheBoardDoesNotNameIsHeld() {
        // Harm: the plan keeps a lane free for an issue its run does not start, as only the
        // tracker knows of the wait, and the next issue of that lane waits behind it.
        final PlanSchedule.Facts facts =
                PlanFacts.facts(
                        plan(Map.of("ST1", List.of("DD1"), "ST2", List.of("RR1"))),
                        new Snapshot(1, Map.of("ST2@plan-1", waiting(Map.of()))),
                        board(issue("DD1", "Backlog", null), issue("RR1", "Backlog", null)),
                        "host-1",
                        Map.of());

        assertThat(item(facts, "RR1").held()).isTrue();
        assertThat(item(facts, "DD1").held()).as("one that waits for nothing").isFalse();
    }

    @Test
    void aBlockerTheBoardLacksHoldsTheIssueThatStillNamesIt() {
        // Harm: the plan shows an issue as ready that never starts, as its blocker was deleted and
        // the link still stands.
        final Board board = board(issue("RR1", "Backlog", null, "DD1"));

        assertThat(
                        item(
                                        facts(
                                                plan(
                                                        Map.of(
                                                                "ST1",
                                                                List.of("DD1"),
                                                                "ST2",
                                                                List.of("RR1"))),
                                                board),
                                        "RR1")
                                .held())
                .as("a blocker of the plan")
                .isTrue();
        assertThat(item(facts(plan(Map.of("ST2", List.of("RR1"))), board), "RR1").held())
                .as("one of no plan")
                .isTrue();
    }

    /** A run of the plan that holds RR1 back, with what it waited for. */
    private static final String BUILD = "11111111-1111-4111-8111-111111111111";

    private static final String LATER = "22222222-2222-4222-8222-222222222222";

    /** An offer of DD1, at work, or ended done with its work landed or not. */
    private static Offer offer(
            final String id, final Role.End end, final String status, final boolean landed) {
        final Role role =
                new Role(
                        "a role",
                        end,
                        Role.Workspace.OWN,
                        false,
                        true,
                        List.of(end == Role.End.PUSHES_WORK ? Role.Right.PUSH : Role.Right.REPORT));
        final List<NextStep.Landing> landings =
                landed
                        ? List.of(
                                new NextStep.Landing(
                                        "main", "refs/heads/main", "origin", "a".repeat(40)))
                        : List.of();
        return new Offer(
                id,
                new WorkOrder.Task(
                        "alpha", List.of("DD1"), role, "claude", "opus", null, "AGENT", "go"),
                new NextStep.Binding(
                        "ST1",
                        "alpha",
                        List.of("DD1"),
                        true,
                        "Building",
                        "AGENT",
                        new WorkRule(
                                List.of("Backlog"),
                                "Finished",
                                null,
                                null,
                                WorkRule.Per.STORY,
                                List.of("AGENT"),
                                "Build {story}",
                                Map.of("claude", "opus"),
                                role)),
                status,
                "task-1",
                null,
                null,
                status.equals("OFFERED")
                        ? null
                        : T0.plusSeconds(id.equals(BUILD) ? 60 : 600).toString(),
                status.equals("ENDED")
                        ? new Ended(
                                T0.plusSeconds(300).toString(), true, "", "done", 0, landings, null)
                        : null,
                "",
                List.of(),
                List.of(),
                null);
    }

    private static final IssuePlace GATE = IssuePlace.atGate("task-1", BUILD);

    private static final Offer LANDED = offer(BUILD, Role.End.PUSHES_WORK, "ENDED", true);

    private static final Offer PUSHED = offer(BUILD, Role.End.PUSHES_WORK, "ENDED", false);

    /** DD1 in a run of the plan that keeps its work's place, and RR1, which waits for DD1. */
    private static PlanSchedule.Facts kept(final IssuePlace place, final Offer... offers) {
        final Run run =
                new Run(
                        "run-ST1",
                        "plan-1",
                        "ST1",
                        "Building",
                        "AGENT",
                        "",
                        "coordinator",
                        3,
                        List.of(),
                        List.of(),
                        T0.toString(),
                        List.of(offers),
                        Map.of(),
                        false,
                        false,
                        null,
                        Map.of("DD1", place),
                        List.of(),
                        List.of("RR1"));
        return PlanFacts.facts(
                plan(Map.of("ST1", List.of("DD1", "RR1"))),
                new Snapshot(1, Map.of("ST1@plan-1", run)),
                board(
                        issue("DD1", "Building", null).withPlan("host-1/plan-1"),
                        issue("RR1", "Backlog", null, "DD1").withPlan("host-1/plan-1")),
                "host-1",
                Map.of());
    }

    private static PlanSchedule.Item placed(final IssuePlace place, final Offer... offers) {
        return item(kept(place, offers), "DD1");
    }

    private static Offer voided(final Offer offer) {
        return new Offer(
                offer.id(),
                offer.arguments(),
                offer.binding(),
                "VOID",
                offer.task(),
                offer.containerId(),
                offer.machine(),
                offer.since(),
                offer.ended(),
                offer.fingerprint(),
                offer.following(),
                offer.deferred(),
                offer.refusal());
    }

    @Test
    void anIssueWhoseWorkLandedIsDoneThoughItsPlaceIsKept() {
        // Harm: landed work stands in the plan as waiting at its gate, without a time, so its
        // story has no end and the person looks for a push that waits nowhere.
        assertThat(placed(GATE, LANDED).state())
                .as("landed and in review")
                .isEqualTo(PlanSchedule.State.DONE);
        assertThat(placed(GATE, voided(LANDED)).state())
                .as("carried into the run that replaced the one it was built in")
                .isEqualTo(PlanSchedule.State.DONE);
    }

    @Test
    void anIssueWhoseLandedWorkIsBeingReadIsAtWorkSinceItsReadingStarted() {
        // Harm: the plan says that work waits at its gate while a task reads it, or gives the
        // reading the agent's lane.
        final Offer reading = offer(LATER, Role.End.REPORTS_FINDINGS, "STARTED", false);
        for (final Offer build : List.of(LANDED, voided(LANDED))) {
            final PlanSchedule.Item read = placed(GATE, build, reading);

            assertThat(read.state())
                    .as("read, its build %s", build.status())
                    .isEqualTo(PlanSchedule.State.AFTER_LANDING);
            assertThat(read.since()).as("the reading's start").isEqualTo(T0.plusSeconds(600));
        }
    }

    @Test
    void anIssueWhoseWorkWaitsAtItsGateSaysSoAlsoWhileAReaderReadsItThere() {
        // Harm: work the person must let through is shown as done or as somebody else's turn.
        assertThat(placed(GATE, PUSHED).state())
                .as("the build's push")
                .isEqualTo(PlanSchedule.State.AT_GATE);
        assertThat(
                        placed(
                                        GATE,
                                        PUSHED,
                                        offer(LATER, Role.End.REPORTS_FINDINGS, "STARTED", false))
                                .state())
                .as("read where it waits")
                .isEqualTo(PlanSchedule.State.AT_GATE);
        assertThat(
                        placed(
                                        GATE.usedBy(LATER),
                                        LANDED,
                                        offer(LATER, Role.End.PUSHES_WORK, "ENDED", false))
                                .state())
                .as("a rework's push after the first landing")
                .isEqualTo(PlanSchedule.State.AT_GATE);
    }

    @Test
    void workWaitsAtItsOwnPullRequestThoughItsPushLandedOnItsBranch() {
        // Harm: forwarding the push to the task's own pull request counts as done, so what waits
        // for the merge starts before it.
        assertThat(placed(GATE.forwarded(), LANDED).state())
                .as("its pull request is open")
                .isEqualTo(PlanSchedule.State.AT_GATE);
    }

    @Test
    void workWaitsAtItsGateThoughAnotherBuildOfTheIssueLanded() {
        // Harm: a push that waits for the person is hidden by a build its place does not name.
        assertThat(placed(GATE, PUSHED, offer(LATER, Role.End.PUSHES_WORK, "ENDED", true)).state())
                .as("the push its place names")
                .isEqualTo(PlanSchedule.State.AT_GATE);
    }

    @Test
    void anIssueSentToReworkAfterItLandedIsNotDone() {
        // Harm: the plan counts an issue as done while its rework or its reading is still to come.
        for (final Role.End end : List.of(Role.End.PUSHES_WORK, Role.End.REPORTS_FINDINGS)) {
            final PlanSchedule.Item offered =
                    placed(GATE, LANDED, offer(LATER, end, "OFFERED", false));

            assertThat(offered.state())
                    .as("offered, its end %s", end)
                    .isEqualTo(PlanSchedule.State.AFTER_LANDING);
            assertThat(offered.since()).as("no task started yet").isNull();
        }
        assertThat(
                        placed(GATE, LANDED, offer(LATER, Role.End.PUSHES_WORK, "STARTED", false))
                                .state())
                .as("its rework at work")
                .isEqualTo(PlanSchedule.State.AFTER_LANDING);
    }

    @Test
    void aReworkThatHandedNothingInWaitsAtNoGateAndItsNextTryIsAtWork() {
        // Harm: a stopped rework stands as work at a gate, and so does the one started after it.
        final Offer stopped = offer(LATER, Role.End.PUSHES_WORK, "STOPPED", false);

        assertThat(placed(GATE, LANDED, stopped).state())
                .as("nothing waits at the gate")
                .isEqualTo(PlanSchedule.State.DONE);
        assertThat(
                        placed(
                                        GATE,
                                        LANDED,
                                        stopped,
                                        offer(
                                                "33333333-3333-4333-8333-333333333333",
                                                Role.End.PUSHES_WORK,
                                                "STARTED",
                                                false))
                                .state())
                .as("the next try")
                .isEqualTo(PlanSchedule.State.AFTER_LANDING);
    }

    @Test
    void anIssueThatWaitsForOneBeingReadIsTimedByItsReading() {
        // Harm: what waits for a landed issue has no time, and its story no end, though the plan
        // knows when the reading ends.
        final PlanSchedule.Item waiting =
                item(
                        kept(
                                GATE,
                                LANDED,
                                offer(LATER, Role.End.REPORTS_FINDINGS, "STARTED", false)),
                        "RR1");

        assertThat(waiting.blockers()).as("what it waits for").containsExactly("DD1");
        assertThat(waiting.held()).as("held without a time").isFalse();
    }

    private static org.fuin.porelo.planner.core.work.Run waiting(
            final Map<String, List<String>> waitedFor) {
        return new org.fuin.porelo.planner.core.work.Run(
                "run-ST2",
                "plan-1",
                "ST2",
                "Building",
                "AGENT",
                "",
                "coordinator",
                3,
                List.of(),
                List.of(),
                T0.toString(),
                List.of(),
                Map.of(),
                false,
                false,
                null,
                Map.of(),
                List.of(),
                List.of("RR1"),
                waitedFor);
    }
}
