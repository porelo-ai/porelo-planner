package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** Stories moved by the agents' call for states, by the rules the window's moves keep. */
class MoveIssuesStoryTest {

    private static final List<String> STATES =
            List.of("Idea", "Backlog", "Building", "Review", "Finished", "Rejected");

    private final Board board =
            new Board(
                    new Revision("r1"),
                    new Workflow(
                                    STATES,
                                    List.of(),
                                    List.of("Finished", "Rejected"),
                                    List.of("Building"))
                            .marked(List.of("Building"), "Review"),
                    List.of(
                            story("ST1", "Backlog", "PL1"),
                            story("ST2", "Backlog", "PL2"),
                            story("ST3", "Review", "PL3"),
                            story("ST4", "Idea", "PL4"),
                            story("ST5", "Idea")),
                    List.of(
                            issue("PL1", "Backlog"),
                            issue("PL2", "Backlog"),
                            issue("PL3", "Review"),
                            issue("PL4", "Rejected")));

    private static Story story(final String id, final String state, final String... issues) {
        return new Story(id, "A story", state, "High", null, List.of(issues), "", null);
    }

    private static Issue issue(final String id, final String state) {
        return new Issue(id, "porelo-planner", "An issue", state, "S", List.of(), null, null, "");
    }

    private MoveIssues.Judged judge(final MoveIssues.Ask... asks) {
        return MoveIssues.judge(board, List.of(asks), true);
    }

    private static String refusalName(final MoveIssues.Item item) {
        final @Nullable RuntimeException refusal = item.refusal();
        if (refusal instanceof Moves.Refused refused) {
            return refused.name();
        }
        return refusal instanceof WorkRefusal work ? work.name() : "";
    }

    @Test
    void aStoryRejectedWithAReasonIsSavedAndClosesItsOpenIssuesWithIt() {
        // Harm: an agent cannot reject a story at all; its id answers NoSuchIssue.
        final MoveIssues.Judged judged =
                judge(new MoveIssues.Ask("ST1", "Rejected", "Not needed after all."));

        final MoveIssues.Item item = judged.items().getFirst();
        assertThat(item.outcome())
                .as("the story's move, %s", item.refusal())
                .isEqualTo(MoveIssues.Outcome.SAVED);
        assertThat(item.state()).as("its state after the save").isEqualTo("Rejected");
        assertThat(judged.planned().stories())
                .as("the story's own write")
                .containsEntry("ST1", "Rejected");
        assertThat(judged.planned().issues())
                .as("its open issue closed with it")
                .containsEntry("PL1", "Rejected");
        assertThat(judged.planned().storyReasons())
                .as("the reason kept with the story")
                .containsEntry("ST1", new Writes.Reason("Rejected", "Not needed after all."));
    }

    @Test
    void anAgentsCallNeverSetsAStoryOrAnIssueFinished() {
        // Harm: an agent finishes work only the person accepts, after the live test.
        final MoveIssues.Judged judged =
                judge(
                        new MoveIssues.Ask("ST3", "Finished", null),
                        new MoveIssues.Ask("PL1", "Finished", null));

        assertThat(judged.items())
                .as("a story whose issues all stand in Review, and an issue")
                .extracting(MoveIssues.Item::outcome)
                .containsExactly(MoveIssues.Outcome.REFUSED, MoveIssues.Outcome.REFUSED);
        assertThat(judged.items())
                .as("their refusals")
                .extracting(MoveIssuesStoryTest::refusalName)
                .containsExactly("MoveNotAllowed", "MoveNotAllowed");
        assertThat(judged.planned().none()).as("nothing written").isTrue();
    }

    @Test
    void aStoryPassesNoStatesOnItsWay() {
        final MoveIssues.Item item =
                judge(new MoveIssues.Ask("ST5", "Backlog", null, List.of("Idea")))
                        .items()
                        .getFirst();

        assertThat(item.outcome()).as("the move").isEqualTo(MoveIssues.Outcome.REFUSED);
        assertThat(refusalName(item)).as("its refusal").isEqualTo("MoveNotAllowed");
    }

    @Test
    void beforeBuildingIsBeforeTheFirstMeasuredStateThoughEarlierStatesHaveWork() {
        // Harm: on Porelo's own workflow, whose analysis and estimation states have work rules
        // before Backlog, a story with no issue left is shown in another state than its tracker's.
        final Workflow workflow =
                new Workflow(
                                List.of(
                                        "Idea",
                                        "In analysis",
                                        "Analyzed",
                                        "Backlog",
                                        "Implementing",
                                        "Review",
                                        "Finished",
                                        "Rejected"),
                                List.of(),
                                List.of("Finished", "Rejected"),
                                List.of("Implementing"))
                        .marked(List.of("In analysis", "Implementing"), "Review");

        assertThat(workflow.beforeBuilding("Backlog")).as("Backlog").isTrue();
        assertThat(workflow.beforeBuilding("Implementing")).as("F itself").isFalse();
        assertThat(workflow.beforeBuilding("Rejected")).as("a closed state").isFalse();
    }

    @Test
    void aStoryWhoseIssueListIsNotWholeHasAnIssueLeft() {
        // Harm: a story whose open issues lie past one page is moved as if it had none.
        final Board partial =
                new Board(
                        new Revision("r1"),
                        board.workflow(),
                        List.of(
                                new Story(
                                        "ST6",
                                        "A story",
                                        "Idea",
                                        false,
                                        "High",
                                        null,
                                        List.of("PL4"),
                                        "",
                                        null,
                                        false,
                                        null,
                                        List.of()),
                                new Story(
                                        "ST7",
                                        "A story",
                                        "Idea",
                                        false,
                                        "High",
                                        null,
                                        List.of("PL4", "XX9"),
                                        "",
                                        null,
                                        true,
                                        null,
                                        List.of())),
                        List.of(issue("PL4", "Rejected")));

        assertThat(partial.noIssueLeft("ST6")).as("a list not whole").isFalse();
        assertThat(partial.noIssueLeft("ST7")).as("an issue the board lacks").isFalse();
    }

    @Test
    void aStoryEntersAWorkingStateOnlyByItsWork() {
        final MoveIssues.Item item =
                judge(new MoveIssues.Ask("ST1", "Building", null)).items().getFirst();

        assertThat(item.outcome()).as("the move").isEqualTo(MoveIssues.Outcome.REFUSED);
        assertThat(refusalName(item)).as("its refusal").isEqualTo("EnteredOnlyByWork");
    }

    @Test
    void anOpenStoryWithIssuesLeftFollowsThemAndIsNotMovedToAnotherOpenState() {
        final MoveIssues.Item item =
                judge(new MoveIssues.Ask("ST1", "Idea", null)).items().getFirst();

        assertThat(item.outcome()).as("the move").isEqualTo(MoveIssues.Outcome.REFUSED);
        assertThat(refusalName(item)).as("its refusal").isEqualTo("MoveNotAllowed");
    }

    @Test
    void aStoryWithNoIssueLeftIsMovedBackByItsOwnState() {
        // Harm: a story accepted at its tracker whose one issue is rejected never goes back, and
        // the board, its page and GitHub disagree.
        final Board accepted =
                new Board(
                        new Revision("r1"),
                        board.workflow(),
                        List.of(story("ST4", "Backlog", "PL4"), story("ST5", "Backlog")),
                        List.of(issue("PL4", "Rejected")));
        final MoveIssues.Judged judged =
                MoveIssues.judge(
                        accepted,
                        List.of(
                                new MoveIssues.Ask("ST4", "Idea", null),
                                new MoveIssues.Ask("ST5", "Idea", null)),
                        true);

        assertThat(judged.items())
                .as("both moves")
                .extracting(MoveIssues.Item::outcome)
                .containsExactly(MoveIssues.Outcome.SAVED, MoveIssues.Outcome.SAVED);
        assertThat(judged.planned().stories())
                .as("each story's own write")
                .containsEntry("ST4", "Idea")
                .containsEntry("ST5", "Idea");
        assertThat(judged.planned().issues()).as("its rejected issue left as it is").isEmpty();
    }

    @Test
    void ofSeveralStoriesOnlyThoseWithNoIssueLeftAreKeptFromBacklog() {
        // Harm: an assistant sends stories nobody can build to Backlog among others, or one such
        // story keeps the others from their moves.
        final MoveIssues.Judged judged =
                judge(
                        new MoveIssues.Ask("ST4", "Backlog", null),
                        new MoveIssues.Ask("ST5", "Backlog", null),
                        new MoveIssues.Ask("ST2", "Rejected", null));

        assertThat(judged.items())
                .as("the one with a rejected issue, the one with none, the other")
                .extracting(MoveIssues.Item::outcome)
                .containsExactly(
                        MoveIssues.Outcome.REFUSED,
                        MoveIssues.Outcome.REFUSED,
                        MoveIssues.Outcome.SAVED);
        assertThat(judged.planned().stories())
                .as("what is written")
                .isEqualTo(java.util.Map.of("ST2", "Rejected"));
    }

    @Test
    void aStoryWithNoIssueLeftIsNotMovedIntoOrPastBuilding() {
        for (final String to : List.of("Building", "Review")) {
            final MoveIssues.Item item =
                    judge(new MoveIssues.Ask("ST5", to, null)).items().getFirst();
            assertThat(item.outcome())
                    .as("the move to %s", to)
                    .isEqualTo(MoveIssues.Outcome.REFUSED);
            assertThat(refusalName(item))
                    .as("its refusal for %s", to)
                    .isEqualTo(to.equals("Building") ? "EnteredOnlyByWork" : "MoveNotAllowed");
        }
    }

    @Test
    void anOpenStoryMovedToTheStateItStandsInIsUnchangedNeverRefused() {
        // Harm: an agent that asks a story into the state it stands in is told it may not, from
        // Review to Review, where an issue in that case is simply unchanged.
        final MoveIssues.Judged judged =
                judge(
                        new MoveIssues.Ask("ST3", "Review", null),
                        new MoveIssues.Ask("ST1", "Backlog", null));

        assertThat(judged.items())
                .as("both stand where they were asked to")
                .extracting(MoveIssues.Item::outcome, MoveIssues.Item::state)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(MoveIssues.Outcome.UNCHANGED, "Review"),
                        org.assertj.core.groups.Tuple.tuple(
                                MoveIssues.Outcome.UNCHANGED, "Backlog"));
        assertThat(judged.planned().none()).as("nothing is written").isTrue();
    }

    @Test
    void anOpenStoryMovedToItsOwnStateWithAReasonIsStillRefusedForTheReason() {
        // Harm: a reason sent with a move that closes nothing is dropped unsaid.
        final MoveIssues.Item item =
                judge(new MoveIssues.Ask("ST3", "Review", "Because.")).items().getFirst();

        assertThat(item.outcome()).isEqualTo(MoveIssues.Outcome.REFUSED);
        assertThat(refusalName(item)).isEqualTo("MoveNotAllowed");
    }

    @Test
    void aStoryInItsStateAlreadyIsUnchanged() {
        final MoveIssues.Item item =
                judge(new MoveIssues.Ask("ST5", "Idea", null)).items().getFirst();

        assertThat(item.outcome()).as("the move").isEqualTo(MoveIssues.Outcome.UNCHANGED);
        assertThat(item.state()).as("its state").isEqualTo("Idea");
    }
}
