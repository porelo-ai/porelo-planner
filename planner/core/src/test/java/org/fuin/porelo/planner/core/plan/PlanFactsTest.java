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
import org.fuin.porelo.planner.store.Work;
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
                        List.of("Backlog", "Building", "Finished"), List.of(), List.of("Finished")),
                List.of(
                        new Story("ST1", "One", "Backlog", "High", null, List.of("DD1"), "", null),
                        new Story("ST2", "Two", "Backlog", "High", null, List.of("RR1"), "", null)),
                List.of(issues),
                new Work(Map.of(), List.of()));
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
                new Scope(stories),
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
                plan, new Snapshot(1, Map.of(), Map.of(), Map.of()), board, Map.of());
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
}
