package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** Many issues moved in one call: each move judged, the allowed ones saved together. */
class MoveIssuesTest {

    private static final List<String> STATES =
            List.of("Idea", "Backlog", "Building", "Review", "Finished", "Rejected");

    private static final Moves.Runs NO_RUNS = (issue, stories) -> false;

    private static final MovePreview.Running NOTHING_RUNS = (issues, stories) -> List.of();

    private final Board board =
            board(
                    issue("PL1", "Backlog", null),
                    issue("PL2", "Review", null),
                    issue("PL3", "Review", null),
                    issue("PL4", "Backlog", null),
                    issue("PL5", "Idea", null),
                    issue("PL6", "Review", null),
                    issue("PL6.1", "Backlog", "PL6"));

    private static Board board(final Issue... issues) {
        return new Board(
                new Revision("r1"),
                new Workflow(STATES, List.of(), List.of("Finished", "Rejected"))
                        .marked(List.of("Building"), "Review"),
                List.of(),
                List.of(issues));
    }

    private static Issue issue(final String id, final String state, final @Nullable String parent) {
        return new Issue(id, "porelo-planner", "An issue", state, "S", List.of(), parent, null, "");
    }

    private static MoveIssues.Ask ask(final String issue, final String to) {
        return new MoveIssues.Ask(issue, to, null);
    }

    private MoveIssues.Judged judge(final boolean keepsReasons, final MoveIssues.Ask... asks) {
        return MoveIssues.judge(board, List.of(asks), keepsReasons, NOTHING_RUNS, NO_RUNS);
    }

    /** The name of the item's refusal, or empty for an item not refused. */
    private static String refusalName(final MoveIssues.Item item) {
        final @Nullable RuntimeException refusal = item.refusal();
        if (refusal instanceof Moves.Refused refused) {
            return refused.name();
        }
        return refusal instanceof WorkRefusal work ? work.name() : "";
    }

    @Test
    void fiveMovesOfWhichTwoBreakARuleSaveThreeInOneSaveAndNameTheTwoWithTheirReasons() {
        // Harm: one broken move holding back the others, or dropped without its reason.
        final MoveIssues.Judged judged =
                judge(
                        true,
                        ask("PL1", "Review"),
                        ask("PL2", "Rejected"),
                        ask("PL3", "Rejected"),
                        ask("PL4", "Nowhere"),
                        new MoveIssues.Ask("PL5", "Backlog", "Why not."));

        assertThat(judged.items())
                .as("every move answered once, in the order sent")
                .extracting(MoveIssues.Item::issue)
                .containsExactly("PL1", "PL2", "PL3", "PL4", "PL5");
        assertThat(judged.items())
                .as("what became of each move")
                .extracting(MoveIssues.Item::outcome)
                .containsExactly(
                        MoveIssues.Outcome.SAVED,
                        MoveIssues.Outcome.SAVED,
                        MoveIssues.Outcome.SAVED,
                        MoveIssues.Outcome.REFUSED,
                        MoveIssues.Outcome.REFUSED);
        assertThat(judged.items().get(3).refusal())
                .as("the unknown state's refusal, as the call alone words it")
                .isInstanceOfSatisfying(
                        Moves.Refused.class,
                        refused -> {
                            assertThat(refused.name()).as("name").isEqualTo("StateNotAllowed");
                            assertThat(refused.parameters())
                                    .as("the issue it is about")
                                    .containsEntry("item", "PL4");
                        });
        assertThat(refusalName(judged.items().get(4)))
                .as("a reason on a move into an open state")
                .isEqualTo("MoveNotAllowed");
        assertThat(judged.planned().issues())
                .as("the three moves allowed, written together")
                .containsOnly(
                        Map.entry("PL1", "Review"),
                        Map.entry("PL2", "Rejected"),
                        Map.entry("PL3", "Rejected"));
        assertThat(judged.moves()).as("only the allowed moves are carried").hasSize(3);
        assertThat(judged.saves()).as("a save is needed").isTrue();
        assertThat(judged.preview().targets().keySet())
                .as("the save checks exactly the issues it changes")
                .containsExactly("PL1", "PL2", "PL3");
    }

    @Test
    void aMoveToTheStateAnIssueStandsInIsUnchangedAndWritesNothing() {
        // Harm: a save and a commit for a move that changes nothing.
        final MoveIssues.Judged judged = judge(false, ask("PL1", "Backlog"));

        assertThat(judged.items())
                .as("the one move")
                .singleElement()
                .satisfies(
                        item -> {
                            assertThat(item.outcome())
                                    .as("outcome")
                                    .isEqualTo(MoveIssues.Outcome.UNCHANGED);
                            assertThat(item.state())
                                    .as("the state it stands in")
                                    .isEqualTo("Backlog");
                        });
        assertThat(judged.saves()).as("nothing to save").isFalse();
        assertThat(judged.preview()).as("nothing to check the targets of").isNull();
    }

    @Test
    void aMoveOverRunningWorkIsRefusedAsWorkRunningAndTheOthersAreSaved() {
        // Harm: work stopped under a move that no person confirmed.
        final MovePreview.Running running =
                (issues, stories) ->
                        issues.contains("PL1")
                                ? List.of(
                                        new MovePreview.Owned(
                                                "ST1", "run-1", List.of("task-1"), List.of()))
                                : List.of();

        final MoveIssues.Judged judged =
                MoveIssues.judge(
                        board,
                        List.of(ask("PL1", "Review"), ask("PL2", "Rejected")),
                        false,
                        running,
                        NO_RUNS);

        assertThat(judged.items().get(0).refusal())
                .as("the move over running work")
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refusal -> {
                            assertThat(refusal.name()).as("name").isEqualTo("WorkRunning");
                            assertThat(refusal.parameters())
                                    .as("the story and its tasks")
                                    .containsEntry("story", "ST1")
                                    .containsEntry("tasks", List.of("task-1"));
                        });
        assertThat(judged.planned().issues())
                .as("the other move is saved")
                .containsOnly(Map.entry("PL2", "Rejected"));
    }

    @Test
    void anIssueNamedTwiceIsRefusedEachTimeAndTheOthersAreSaved() {
        // Harm: whichever of two moves of one issue came last winning unseen.
        final MoveIssues.Judged judged =
                judge(false, ask("PL1", "Review"), ask("PL1", "Rejected"), ask("PL2", "Rejected"));

        assertThat(judged.items())
                .as("what became of each move")
                .extracting(MoveIssuesTest::refusalName, MoveIssues.Item::outcome)
                .containsExactly(
                        tuple("MoveNotAllowed", MoveIssues.Outcome.REFUSED),
                        tuple("MoveNotAllowed", MoveIssues.Outcome.REFUSED),
                        tuple("", MoveIssues.Outcome.SAVED));
        assertThat(judged.planned().issues())
                .as("only the issue named once is written")
                .containsOnly(Map.entry("PL2", "Rejected"));
    }

    @Test
    void aParentAndItsSubIssueClosedTogetherAreSavedWhereTheParentAloneIsRefused() {
        // Harm: a move the window could make as one batch refused because its parts were judged
        // one by one.
        final MoveIssues.Judged together =
                judge(false, ask("PL6", "Rejected"), ask("PL6.1", "Rejected"));
        assertThat(together.planned().issues())
                .as("both closed in one save")
                .containsOnly(Map.entry("PL6", "Rejected"), Map.entry("PL6.1", "Rejected"));

        final MoveIssues.Judged alone =
                judge(false, ask("PL6", "Rejected"), ask("PL2", "Rejected"));
        assertThat(alone.items())
                .as("the parent closed over its open sub-issue, and the other move")
                .extracting(MoveIssuesTest::refusalName, MoveIssues.Item::outcome)
                .containsExactly(
                        tuple("MoveNotAllowed", MoveIssues.Outcome.REFUSED),
                        tuple("", MoveIssues.Outcome.SAVED));
        assertThat(alone.planned().issues())
                .as("the other move is saved")
                .containsOnly(Map.entry("PL2", "Rejected"));
    }

    @Test
    void aStoreThatKeepsNoReasonRefusesOnlyTheMoveThatCarriesOne() {
        // Harm: a sentence dropped unsaid, or the whole batch refused over one sentence.
        final MoveIssues.Judged judged =
                judge(
                        false,
                        new MoveIssues.Ask("PL1", "Rejected", "Done."),
                        ask("PL2", "Rejected"));

        assertThat(judged.items())
                .as("what became of each move")
                .extracting(MoveIssuesTest::refusalName, MoveIssues.Item::outcome)
                .containsExactly(
                        tuple("MoveNotAllowed", MoveIssues.Outcome.REFUSED),
                        tuple("", MoveIssues.Outcome.SAVED));
    }

    @Test
    void anIssueTheBoardLacksIsRefusedAsNoSuchIssueAndTheOthersAreSaved() {
        // Harm: a missing issue turning a whole batch into an error nothing is saved under.
        final MoveIssues.Judged judged = judge(false, ask("PL9", "Review"), ask("PL2", "Rejected"));

        assertThat(judged.items())
                .as("what became of each move")
                .extracting(MoveIssuesTest::refusalName, MoveIssues.Item::outcome)
                .containsExactly(
                        tuple("NoSuchIssue", MoveIssues.Outcome.REFUSED),
                        tuple("", MoveIssues.Outcome.SAVED));
    }

    private static MoveIssues.Ask through(
            final String issue, final List<String> through, final String to) {
        return new MoveIssues.Ask(issue, to, null, through);
    }

    @Test
    void anIssueFoundInAStateItWouldPassIsChangedSinceTheCallerSawIt() {
        // Harm: a state a person set since the read is refused as a wrong way, so the caller
        // repairs its way instead of reading the issue again.
        final MoveIssues.Judged judged =
                judge(
                        false,
                        new MoveIssues.Ask("PL1", "Review", null, List.of("Backlog"), "Idea"),
                        new MoveIssues.Ask("PL5", "Review", null, List.of("Backlog"), "Idea"));

        changed(judged.items().get(0));
        assertThat(judged.items().get(1).outcome())
                .as("PL5 stands where the caller saw it")
                .isEqualTo(MoveIssues.Outcome.SAVED);
    }

    @Test
    void anIssueFoundAtItsTargetIsNotTakenBackThroughItsStages() {
        // Harm: an issue a person moved to the target already is taken back to a stage over the
        // person's move; or a plain move someone made already is told as a change.
        final MoveIssues.Judged judged =
                judge(
                        false,
                        new MoveIssues.Ask("PL2", "Review", null, List.of("Backlog"), "Idea"),
                        new MoveIssues.Ask("PL3", "Review", null, List.of(), "Idea"));

        changed(judged.items().get(0));
        assertThat(judged.items().get(1).outcome())
                .as("PL3 stands at its target and passes nothing")
                .isEqualTo(MoveIssues.Outcome.UNCHANGED);
    }

    @Test
    void anIssueWhoseStateTheCallerDidNotSayIsNotToldAsChanged() {
        // Harm: a caller that names no state it saw is told of a change nobody made, and its
        // repeated call is refused.
        final MoveIssues.Judged judged =
                judge(false, new MoveIssues.Ask("PL3", "Review", null, List.of(), null));

        assertThat(judged.items().getFirst().refusal()).as("no refusal").isNull();
        assertThat(judged.items().getFirst().outcome())
                .as("PL3 stands at its target")
                .isEqualTo(MoveIssues.Outcome.UNCHANGED);
    }

    private static void changed(final MoveIssues.Item item) {
        assertThat(item.refusal())
                .as("%s stands elsewhere than the caller saw it", item.issue())
                .isInstanceOfSatisfying(
                        StoreException.Changed.class,
                        changed -> assertThat(changed.ids()).containsExactly(item.issue()));
    }

    @Test
    void anIssueMovedThroughStagesIsJudgedStepByStepAndSavedToItsTarget() {
        // Harm: an agent taking an issue through its stages with a call per state, or a stage
        // passed without the rules a move of its own meets.
        final MoveIssues.Judged judged =
                judge(false, through("PL5", List.of("Backlog"), "Review"), ask("PL2", "Rejected"));

        assertThat(judged.items())
                .extracting(
                        MoveIssues.Item::issue, MoveIssues.Item::outcome, MoveIssues.Item::state)
                .containsExactly(
                        tuple("PL5", MoveIssues.Outcome.SAVED, "Review"),
                        tuple("PL2", MoveIssues.Outcome.SAVED, "Rejected"));
        assertThat(judged.planned().issues())
                .as("the save carries the target; the app writes the stages before it")
                .containsOnly(Map.entry("PL5", "Review"), Map.entry("PL2", "Rejected"));
    }

    @Test
    void aRefusedStepRefusesTheIssuesWholeMoveNamingTheStepWhileTheOthersAreSaved() {
        // Harm: half of an issue's stages written before a stage the rules refuse, or the refused
        // stage left unnamed.
        final MoveIssues.Judged judged =
                judge(
                        false,
                        through("PL5", List.of("Backlog", "Nowhere"), "Review"),
                        ask("PL2", "Rejected"));

        assertThat(judged.items().get(0).outcome()).isEqualTo(MoveIssues.Outcome.REFUSED);
        assertThat(judged.items().get(0).refusal())
                .as("the step named by the state it leaves, judged after the step before it")
                .isInstanceOfSatisfying(
                        Moves.Refused.class,
                        refused -> {
                            assertThat(refused.name()).isEqualTo("StateNotAllowed");
                            assertThat(refused.parameters())
                                    .containsEntry("item", "PL5")
                                    .containsEntry("from", "Backlog")
                                    .containsEntry("to", "Nowhere");
                        });
        assertThat(judged.planned().issues())
                .as("nothing of the refused issue's move is saved")
                .containsOnly(Map.entry("PL2", "Rejected"));
    }

    @Test
    void aClosedStateTheIssuesOwnStateTheTargetOrAStateTwiceOnTheWayIsRefused() {
        // Harm: an issue closed and reopened on its way, or a stage written twice for nothing.
        for (final List<String> way :
                List.of(
                        List.of("Finished"),
                        List.of("Idea"),
                        List.of("Review"),
                        List.of("Backlog", "Backlog"))) {
            final MoveIssues.Judged judged = judge(false, through("PL5", way, "Review"));

            assertThat(refusalName(judged.items().get(0)))
                    .as("the way through %s", way)
                    .isEqualTo("MoveNotAllowed");
            assertThat(judged.saves()).as("nothing saved through %s", way).isFalse();
        }
    }

    private static MoveIssues.Judged judgeOn(final Board on, final MoveIssues.Ask... asks) {
        return MoveIssues.judge(on, List.of(asks), false, NOTHING_RUNS, NO_RUNS);
    }

    @Test
    void aParentAndItsSubIssueRejectedTogetherThroughStagesAreBothSaved() {
        // Harm: the parent refused for its sub-issue standing open in the stage it passes, though
        // both are saved in one batch to the closed state.
        final Board open = board(issue("PL6", "Review", null), issue("PL6.1", "Backlog", "PL6"));

        final MoveIssues.Judged judged =
                judgeOn(
                        open,
                        through("PL6", List.of("Idea"), "Rejected"),
                        through("PL6.1", List.of("Idea"), "Rejected"));

        assertThat(judged.items())
                .extracting(MoveIssuesTest::refusalName, MoveIssues.Item::outcome)
                .containsExactly(
                        tuple("", MoveIssues.Outcome.SAVED), tuple("", MoveIssues.Outcome.SAVED));
        assertThat(judged.planned().issues())
                .containsOnly(Map.entry("PL6", "Rejected"), Map.entry("PL6.1", "Rejected"));
    }

    @Test
    void aStageIsJudgedInTheOrderTheStatesAreSavedNotAsIfEveryMoveTookItsStageAtOnce() {
        // Harm: a sub-issue accepted into an open stage while its parent is still closed, because
        // the parent's stage into another state is saved after it.
        final Board closed =
                board(issue("PL6", "Rejected", null), issue("PL6.1", "Rejected", "PL6"));

        final MoveIssues.Judged judged =
                judgeOn(
                        closed,
                        through("PL6.1", List.of("Backlog"), "Rejected"),
                        through("PL6", List.of("Idea"), "Rejected"));

        assertThat(judged.items())
                .as("the sub-issue's stage saved first is refused, the parent's stands")
                .extracting(MoveIssuesTest::refusalName, MoveIssues.Item::outcome)
                .containsExactly(
                        tuple("MoveNotAllowed", MoveIssues.Outcome.REFUSED),
                        tuple("", MoveIssues.Outcome.SAVED));
    }

    @Test
    void aReasonIsJudgedWithTheLastStepAlone() {
        // Harm: a reason refused because a stage on the way is open, or kept on a stage.
        final MoveIssues.Judged judged =
                judge(
                        true,
                        new MoveIssues.Ask(
                                "PL5", "Rejected", "Not needed any more.", List.of("Backlog")));

        assertThat(judged.items().get(0).outcome()).isEqualTo(MoveIssues.Outcome.SAVED);
        assertThat(judged.planned().issueReasons()).containsKey("PL5");
    }
}
