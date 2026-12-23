package org.fuin.porelo.planner.core.plan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.plan.DraftCheck.Kind;
import org.fuin.porelo.planner.core.plan.DraftCheck.Settle;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** A draft names each check that stands against its release, over the board read now. */
class DraftCheckTest {

    /** This planner's host id. */
    private static final String HOST = "host-1";

    private static final Instant T0 = Instant.parse("2026-12-17T08:00:00Z");

    /** Backlog is the state before the first measured one, Implementing. */
    private static final Workflow WORKFLOW =
            new Workflow(
                            List.of(
                                    "Backlog",
                                    "Implementing",
                                    "Review",
                                    "Rework",
                                    "Finishing",
                                    "Done"),
                            List.of(),
                            List.of("Done"),
                            List.of("Implementing", "Review", "Finishing"))
                    .marked(List.of("Implementing"), "Review");

    static Board board(final Issue... issues) {
        return new Board(
                new Revision("r1"),
                WORKFLOW,
                List.of(
                        new Story(
                                "ST1",
                                "One",
                                "Backlog",
                                "High",
                                null,
                                List.of("AA1", "AA3"),
                                "",
                                null),
                        new Story("ST2", "Two", "Backlog", "High", null, List.of("BB1"), "", null)),
                List.of(issues));
    }

    static Issue issue(
            final String id,
            final String state,
            final @Nullable Double estimate,
            final @Nullable String parent,
            final String... by) {
        return new Issue(
                id,
                "alpha",
                "An issue",
                state,
                "M",
                List.of(by),
                parent,
                null,
                "",
                Worker.AGENT,
                Risk.ORDINARY,
                estimate,
                null);
    }

    /** A draft of the issues given, in their order. */
    static Plan draft(final Scope.Entry... entries) {
        return new Plan(
                "plan-2",
                PlanState.DRAFT,
                1,
                T0,
                new Scope(List.of(entries)),
                Bounds.of(T0.plusSeconds(12 * 3600), 1),
                Inputs.EMPTY,
                List.of(),
                Map.of(),
                Map.of(),
                List.of(),
                null);
    }

    @Test
    void aSettledDraftOfTwoStoriesAndAnIssueOfNoStoryHasNoCheck() {
        // Harm: a draft the person may release is held by a check that names nothing true.
        final Board board =
                board(
                        issue("AA1", "Backlog", 30.0, null),
                        issue("AA1.1", "Backlog", 10.0, "AA1", "AA1"),
                        issue("BB1", "Backlog", 20.0, null, "AA1"),
                        issue("NN1", "Backlog", 15.0, null, "DD9"),
                        issue("DD9", "Done", 5.0, null));

        final List<DraftCheck.Check> checks =
                DraftCheck.check(
                        draft(
                                new Scope.Entry("AA1", "ST1"),
                                new Scope.Entry("AA1.1", "ST1"),
                                new Scope.Entry("BB1", "ST2"),
                                new Scope.Entry("NN1", null)),
                        board,
                        HOST,
                        true);

        assertThat(checks).as("a blocker in the draft or done holds nothing").isEmpty();
    }

    @Test
    void anIssueWhoseStoryAnotherRunningPlanHoldsIsNamedWithThatPlan() {
        // Harm: a release over a story another running plan works keeps the old run's plan and
        // drops its own issue without a word, or two plans work one story.
        final Board board =
                board(issue("AA1", "Backlog", 30.0, null), issue("BB1", "Backlog", 20.0, null));

        final List<DraftCheck.Check> checks =
                DraftCheck.check(
                        draft(new Scope.Entry("AA1", "ST1"), new Scope.Entry("BB1", "ST2")),
                        board,
                        HOST,
                        true,
                        Map.of("ST1", "plan-1"));

        assertThat(checks)
                .extracting(
                        DraftCheck.Check::kind,
                        DraftCheck.Check::issue,
                        DraftCheck.Check::names,
                        DraftCheck.Check::settles)
                .containsExactly(
                        tuple(Kind.STORY_HELD, "AA1", "plan-1", List.of(Settle.LEAVE_OUT)));
    }

    @Test
    void aBlockerInAWorkingStateThatNoRunHereWorksLetsItsIssueWaitInThePlan() {
        // Harm: a release is held, or its issue named as worked outside the planner, only because
        // what it waits for is worked by the planner of another computer; the issue would simply
        // wait for its blocker in the plan.
        final Board board =
                board(
                        issue("AA1", "Backlog", 30.0, null, "OO1", "BL1"),
                        issue("OO1", "Implementing", 10.0, null),
                        issue("BL1", "Backlog", 10.0, null));

        final List<DraftCheck.Check> checks =
                DraftCheck.check(draft(new Scope.Entry("AA1", "ST1")), board, HOST, true);

        assertThat(checks)
                .as("a blocker in a working state waits; one nobody works is named")
                .extracting(DraftCheck.Check::kind, DraftCheck.Check::names)
                .containsExactly(tuple(Kind.DEPENDENCY_OUTSIDE, "BL1"));
    }

    @Test
    void eachOpenCheckIsNamedWithWhatThePersonMayDo() {
        // Harm: a release starts an issue another plan works, one not ready to be built, or one
        // whose dependency nobody builds.
        final Board board =
                board(
                        issue("AA1", "Backlog", 30.0, null, "OO1", "HH1"),
                        issue("AA3", "Implementing", 30.0, null),
                        issue("BB1", "Backlog", null, null),
                        issue("HH1", "Backlog", 10.0, null).withPlan("host-1/plan-1"),
                        issue("OO1", "Backlog", 10.0, null),
                        issue("PP1", "Backlog", 10.0, null).withPlan("host-1/plan-1"));

        final List<DraftCheck.Check> checks =
                DraftCheck.check(
                        draft(
                                new Scope.Entry("AA1", "ST1"),
                                new Scope.Entry("AA3", "ST1"),
                                new Scope.Entry("BB1", "ST2"),
                                new Scope.Entry("PP1", null)),
                        board,
                        HOST,
                        true);

        assertThat(checks)
                .as("the checks, in the draft's order")
                .extracting(
                        DraftCheck.Check::kind,
                        DraftCheck.Check::issue,
                        DraftCheck.Check::names,
                        DraftCheck.Check::settles)
                .containsExactly(
                        tuple(
                                Kind.DEPENDENCY_OUTSIDE,
                                "AA1",
                                "OO1",
                                List.of(Settle.TAKE_IN, Settle.LEAVE_OUT)),
                        tuple(
                                Kind.NOT_IN_BACKLOG,
                                "AA3",
                                "Implementing",
                                List.of(Settle.LEAVE_OUT)),
                        tuple(Kind.NO_ESTIMATE, "BB1", null, List.of(Settle.LEAVE_OUT)),
                        tuple(Kind.HELD_BY_PLAN, "PP1", "plan-1", List.of(Settle.LEAVE_OUT)));
    }

    @Test
    void aSubIssueOfAnIssueARunningPlanHoldsIsHeldByThatPlan() {
        // Harm: a sub-issue is built twice, as a step of one plan and as an issue of another.
        final Board board =
                board(
                        issue("AA1", "Backlog", 30.0, null).withPlan("host-1/plan-1"),
                        issue("AA1.1", "Backlog", 5.0, "AA1"));

        final List<DraftCheck.Check> checks =
                DraftCheck.check(draft(new Scope.Entry("AA1.1", "ST1")), board, HOST, true);

        assertThat(checks)
                .extracting(DraftCheck.Check::kind, DraftCheck.Check::names)
                .containsExactly(tuple(Kind.HELD_BY_PLAN, "plan-1"));
    }

    @Test
    void anIssueWhoseOpenSubIssueAnotherPlanMarksIsHeldByThatPlan() {
        // Harm: two plans work one sub-issue, one as an issue and one as a step of its parent.
        final Board board =
                board(
                        issue("AA1", "Backlog", 30.0, null),
                        issue("AA1.1", "Backlog", 5.0, "AA1").withPlan("host-1/plan-1"));

        final List<DraftCheck.Check> checks =
                DraftCheck.check(draft(new Scope.Entry("AA1", "ST1")), board, HOST, true);

        assertThat(checks)
                .extracting(
                        DraftCheck.Check::kind, DraftCheck.Check::issue, DraftCheck.Check::names)
                .containsExactly(tuple(Kind.HELD_BY_PLAN, "AA1", "plan-1"));
    }

    @Test
    void theFieldOfAnotherComputerHoldsAnIssueAndTheDraftsOwnMarkHoldsNothing() {
        // Harm: a plan of another computer, which this planner keeps no record of, loses its
        // issue to a draft here; or a draft is held by its own mark.
        final Board board =
                board(
                        issue("AA1", "Backlog", 30.0, null).withPlan("host-9/plan-7"),
                        issue("BB1", "Backlog", 20.0, null).withPlan("host-1/plan-2"));

        final List<DraftCheck.Check> checks =
                DraftCheck.check(
                        draft(new Scope.Entry("AA1", "ST1"), new Scope.Entry("BB1", "ST2")),
                        board,
                        HOST,
                        true);

        assertThat(checks)
                .extracting(
                        DraftCheck.Check::kind, DraftCheck.Check::issue, DraftCheck.Check::names)
                .as("held by the other computer's plan, by its id; the draft's own mark free")
                .containsExactly(tuple(Kind.HELD_BY_PLAN, "AA1", "plan-7"));
    }

    @Test
    void anIssueOffTheBoardOrOutsideItsStoryIsNamed() {
        // Harm: a release orders a story's work for an issue the story does not need.
        final Board board = board(issue("BB1", "Backlog", 20.0, null));

        final List<DraftCheck.Check> checks =
                DraftCheck.check(
                        draft(new Scope.Entry("BB1", "ST1"), new Scope.Entry("ZZ1", null)),
                        board,
                        HOST,
                        true);

        assertThat(checks)
                .extracting(
                        DraftCheck.Check::kind, DraftCheck.Check::issue, DraftCheck.Check::names)
                .containsExactly(
                        tuple(Kind.NOT_IN_STORY, "BB1", "ST1"),
                        tuple(Kind.NOT_ON_BOARD, "ZZ1", null));
    }

    @Test
    void aPlanFieldThatIsNoMarkOfAPlanHoldsItsIssueByItsText() {
        // Harm: a release refuses at the last step, or a running plan loses an issue, whose
        // field holds a text no planner wrote, though the draft read it as free.
        final Board board =
                board(
                        issue("AA1", "Backlog", 30.0, null).withPlan(" marker "),
                        issue("BB1", "Backlog", 20.0, null).withPlan("  "));

        final List<DraftCheck.Check> checks =
                DraftCheck.check(
                        draft(new Scope.Entry("AA1", "ST1"), new Scope.Entry("BB1", "ST2")),
                        board,
                        HOST,
                        true);

        assertThat(checks)
                .extracting(
                        DraftCheck.Check::kind, DraftCheck.Check::issue, DraftCheck.Check::names)
                .as("held by the text as it stands; a blank field is free")
                .containsExactly(tuple(Kind.HELD_BY_PLAN, "AA1", "marker"));
    }

    @Test
    void aDraftOnAStoreWithoutThePlanFieldIsNotReadyAndNamesTheField() {
        // Harm: the person learns only at the release that the project's board cannot hold a
        // plan, after every check read the draft as ready.
        final Board board =
                board(issue("AA1", "Backlog", 30.0, null), issue("BB1", "Backlog", 20.0, null));

        final List<DraftCheck.Check> checks =
                DraftCheck.check(
                        draft(new Scope.Entry("AA1", "ST1"), new Scope.Entry("BB1", "ST2")),
                        board,
                        HOST,
                        false);

        assertThat(checks)
                .extracting(
                        DraftCheck.Check::kind,
                        DraftCheck.Check::issue,
                        DraftCheck.Check::names,
                        DraftCheck.Check::settles)
                .as("one check, on the draft's first issue, naming the field, settled outside")
                .containsExactly(tuple(Kind.NO_PLAN_FIELD, "AA1", "Plan", List.of()));
    }

    @Test
    void aBlockerInReviewOrLaterHoldsNothing() {
        // Harm: a release is refused for a blocker that is built, though a running plan would let
        // the issue start.
        final Board board =
                board(
                        issue("AA1", "Backlog", 30.0, null, "RV1", "FI1", "DD1"),
                        issue("RV1", "Review", null, null),
                        issue("FI1", "Finishing", null, null),
                        issue("DD1", "Done", null, null));

        final List<DraftCheck.Check> checks =
                DraftCheck.check(draft(new Scope.Entry("AA1", "ST1")), board, HOST, true);

        assertThat(checks).as("built, whatever comes after").isEmpty();
    }

    @Test
    void aBlockerSentBackToReworkIsNamedAsADependencyOutside() {
        // Harm: a release starts an issue on work the person's review sent back.
        final Board board =
                board(
                        issue("AA1", "Backlog", 30.0, null, "RW1"),
                        issue("RW1", "Rework", null, null));

        final List<DraftCheck.Check> checks =
                DraftCheck.check(draft(new Scope.Entry("AA1", "ST1")), board, HOST, true);

        assertThat(checks)
                .extracting(DraftCheck.Check::kind, DraftCheck.Check::names)
                .containsExactly(tuple(Kind.DEPENDENCY_OUTSIDE, "RW1"));
    }

    @Test
    void aRunningPlanHoldsAnIssueBackForTheSameBlockersAsADraft() {
        // Harm: a released issue waits for good on a blocker the draft called built.
        for (final PlanState state : List.of(PlanState.DRAFT, PlanState.RUNNING)) {
            assertThat(heldBack(state, "Finishing")).as("%s, blocker built", state).isFalse();
            assertThat(heldBack(state, "Rework")).as("%s, blocker sent back", state).isTrue();
        }
    }

    /** Whether a plan in a state holds AA1 back while its blocker outside the plan stands so. */
    private static boolean heldBack(final PlanState state, final String blocker) {
        final Plan draft = draft(new Scope.Entry("AA1", "ST1"));
        final Plan plan =
                new Plan(
                        draft.id(),
                        state,
                        draft.revision(),
                        draft.started(),
                        draft.scope(),
                        draft.bounds(),
                        draft.inputs(),
                        List.of(),
                        Map.of(),
                        Map.of(),
                        List.of(),
                        null);
        return PlanFacts.facts(
                        plan,
                        new org.fuin.porelo.planner.core.work.Snapshot(
                                1, Map.of(), Map.of(), Map.of()),
                        board(
                                issue("AA1", "Backlog", 30.0, null, "BL1"),
                                issue("BL1", blocker, null, null)),
                        HOST,
                        Map.of())
                .items()
                .stream()
                .filter(item -> item.issue().equals("AA1"))
                .findFirst()
                .orElseThrow()
                .held();
    }
}
