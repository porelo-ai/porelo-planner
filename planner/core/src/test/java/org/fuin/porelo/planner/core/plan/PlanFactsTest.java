package org.fuin.porelo.planner.core.plan;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;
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
        return PlanFacts.facts(
                plan, new Snapshot(1, Map.of(), Map.of(), Map.of()), board, "host-1", Map.of());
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
                        new Snapshot(1, Map.of("ST1@plan-1", run), Map.of(), Map.of()),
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
        final Snapshot work = new Snapshot(1, Map.of("ST2@plan-1", waiting), Map.of(), Map.of());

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
                        new Snapshot(
                                1, Map.of("ST2@plan-1", waiting(Map.of())), Map.of(), Map.of()),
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
