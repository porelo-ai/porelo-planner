package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.work.BoardStart;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.MissingOption;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** The move of a story without issues into its pre-analysis, and the state its issues get. */
class PreAnalysisTest {

    private static final Workflow PLAIN =
            new Workflow(
                            List.of(
                                    "New",
                                    "Talking",
                                    "Accepted",
                                    "Building",
                                    "Review",
                                    "Finished",
                                    "Rejected"),
                            List.of(),
                            List.of("Finished", "Rejected"),
                            List.of("Building", "Review"))
                    .marked(List.of("Talking", "Building"), "Review");

    private static final Workflow WORKFLOW = PLAIN.withPreAnalysis("Talking");

    private static Board board(
            final Workflow workflow, final String state, final List<String> issues) {
        return new Board(
                new Revision("r1"),
                workflow,
                List.of(new Story("ST1", "A story", state, "High", null, issues, "", null)),
                List.of(issue("AA1", "New"), issue("AA2", "Rejected")),
                ProjectRepository.named(List.of("alpha")));
    }

    private static Issue issue(final String id, final String state) {
        return new Issue(id, "alpha", id, state, null, List.of(), null, null, "");
    }

    private static Moves.Refused refused(final Board board) {
        final Moves.Refused refused =
                catchThrowableOfType(
                        Moves.Refused.class,
                        () -> PreAnalysis.enter(board, "ST1", Basis.of(board)));
        assertThat(refused).as("the move is refused").isNotNull();
        return refused;
    }

    @Test
    void aStoryWithoutIssuesIsMovedIntoThePreAnalysisAndNothingElseIs() {
        // Harm: an accepted idea stands in Accepted with nothing in it that could be worked.
        final Board board = board(WORKFLOW, "New", List.of());

        final Moves.Planned planned = PreAnalysis.enter(board, "ST1", Basis.of(board));

        assertThat(planned.stories()).as("the story").isEqualTo(Map.of("ST1", "Talking"));
        assertThat(planned.issues()).as("no issue").isEmpty();
    }

    @Test
    void aStoryThatHasIssuesOrStandsElsewhereIsRefusedInWords() {
        // Harm: an assistant talks of first issues for a story that is planned, built or closed.
        for (final Board board :
                List.of(
                        board(WORKFLOW, "New", List.of("AA1")),
                        board(WORKFLOW, "Talking", List.of()),
                        board(WORKFLOW, "Accepted", List.of()),
                        board(WORKFLOW, "Finished", List.of()))) {
            final Moves.Refused refused = refused(board);
            assertThat(refused.name())
                    .as("in %s", board.stories().getFirst().state())
                    .isEqualTo("MoveNotAllowed");
            assertThat(refused.parameters())
                    .as("what a refused move answers too")
                    .containsEntry("item", "ST1")
                    .containsEntry("to", "Talking")
                    .containsKey("reason");
        }
    }

    @Test
    void aStoryWithOnlyRejectedIssuesCountsAsOneWithoutIssues() {
        // Harm: such a story can be accepted by no way at all once Accepted is refused to it.
        final Board waiting = board(WORKFLOW, "New", List.of("AA2"));
        final Board talking = board(WORKFLOW, "Talking", List.of("AA2"));

        assertThat(catchThrowable(() -> PreAnalysis.enter(waiting, "ST1", Basis.of(waiting))))
                .as("what keeps it out of the pre-analysis")
                .isNull();
        assertThat(PreAnalysis.stateOfNew(talking, "ST1", "New", false))
                .as("a new issue under it")
                .isEqualTo("Accepted");
        assertThat(refused(board(WORKFLOW, "New", List.of("AA2", "AA1"))).name())
                .as("one open issue beside it")
                .isEqualTo("MoveNotAllowed");
    }

    @Test
    void aProjectThatCannotHoldTheStateRefusesTheStoryAndSaysWhatItLacks() {
        // Harm: the assistant starts while the tracker can never show that the story is talked of.
        assertThat(refused(board(PLAIN, "New", List.of())))
                .as("no such state")
                .hasMessageContaining("no state marked pre-analysis");

        final Board sound = board(WORKFLOW, "New", List.of());
        final Board unset =
                new Board(
                        sound.revision(),
                        WORKFLOW,
                        sound.stories(),
                        sound.issues(),
                        sound.repositories(),
                        List.of("Another fault", MissingOption.ofState("Talking")));
        assertThat(refused(unset))
                .as("no such option")
                .hasMessageContaining("The project's field Status has no option Talking");
    }

    @Test
    void aStoryChangedSinceThePersonSawItIsRefused() {
        // Harm: a story somebody rewrote or planned meanwhile is talked of as the person saw it.
        final Board board = board(WORKFLOW, "New", List.of());
        final Basis old = Basis.of(board).with("ST1", new Version("old"));

        assertThat(catchThrowable(() -> PreAnalysis.enter(board, "ST1", old)))
                .as("the change")
                .isInstanceOf(StoreException.Changed.class);
    }

    @Test
    void anUnknownStoryIsToldAsNone() {
        // Harm: a story deleted meanwhile is answered as a move that is not allowed.
        final Board board = board(WORKFLOW, "New", List.of());

        final Moves.Refused refused =
                catchThrowableOfType(
                        Moves.Refused.class,
                        () -> PreAnalysis.enter(board, "ST9", Basis.of(board)));

        assertThat(refused.name()).as("the refusal").isEqualTo("NoSuchStory");
    }

    @Test
    void anIssueOfAPreAnalysisIsMadeInTheStateAfterItWhateverOpenStateWasAsked() {
        // Harm: an issue made in New takes the story back to New, as though nobody accepted it.
        final Board talking = board(WORKFLOW, "Talking", List.of());
        for (final @Nullable String asked : Arrays.asList(null, "New", "Talking")) {
            assertThat(PreAnalysis.stateOfNew(talking, "ST1", asked, false))
                    .as("asked %s", asked)
                    .isEqualTo("Accepted");
        }
        for (final String wrong : List.of("Finished", "Nowhere")) {
            assertThat(PreAnalysis.stateOfNew(talking, "ST1", wrong, false))
                    .as("%s is refused later, not replaced unsaid", wrong)
                    .isEqualTo(wrong);
        }
    }

    @Test
    void anIssueMadeAnywhereElseKeepsTheStateAsked() {
        // Harm: every new issue counts as accepted.
        final Board board = board(WORKFLOW, "New", List.of());

        assertThat(PreAnalysis.stateOfNew(board, "ST1", null, false)).as("in New").isNull();
        assertThat(PreAnalysis.stateOfNew(board, null, "New", false))
                .as("no story")
                .isEqualTo("New");
        assertThat(PreAnalysis.stateOfNew(board(PLAIN, "Talking", List.of()), "ST1", "New", false))
                .as("a workflow without a pre-analysis")
                .isEqualTo("New");
    }

    @Test
    void anEmptyStoryIsMovedBackByHandAndNeverInByHand() {
        // Harm: a broken-off story cannot leave, or stands there with no assistant ever asked.
        final Board talking = board(WORKFLOW, "Talking", List.of());
        final Board waiting = board(WORKFLOW, "New", List.of());

        assertThat(Moves.check(talking, List.of(new Moves.Move(true, "ST1", "New"))).stories())
                .as("back")
                .isEqualTo(Map.of("ST1", "New"));
        final Moves.Refused in =
                catchThrowableOfType(
                        Moves.Refused.class,
                        () ->
                                Moves.check(
                                        waiting, List.of(new Moves.Move(true, "ST1", "Talking"))));
        assertThat(in.name()).as("in by hand").isEqualTo("EnteredOnlyByWork");
    }

    @Test
    void noMoveByHandTakesAStoryWithNoIssueLeftPastThePreAnalysis() {
        // Harm: a story nobody can build waits in Backlog or Accepted as though its work were
        // known.
        final Workflow boxed =
                new Workflow(
                                PLAIN.states(),
                                List.of(),
                                PLAIN.closed(),
                                PLAIN.measured(),
                                Map.of("Accepted", "Straight to Accepted"))
                        .marked(PLAIN.working(), "Review")
                        .withPreAnalysis("Talking");
        for (final Board board :
                List.of(
                        board(WORKFLOW, "New", List.of()),
                        board(WORKFLOW, "New", List.of("AA2")),
                        board(WORKFLOW, "Talking", List.of()),
                        board(boxed, "New", List.of()))) {
            final Moves.Refused refused = moved(board, "Accepted");
            assertThat(refused.name()).as("the refusal").isEqualTo("MoveNotAllowed");
            assertThat(refused.parameters())
                    .as("the story and its target")
                    .containsEntry("item", "ST1")
                    .containsEntry("to", "Accepted");
            assertThat(refused).as("the way there is").hasMessageContaining("its pre-analysis");
        }
        final Board planned = board(boxed, "New", List.of("AA2", "AA1"));
        assertThat(Moves.check(planned, List.of(new Moves.Move(true, "ST1", "Accepted"))).issues())
                .as("one issue left to build goes along")
                .isEqualTo(Map.of("AA1", "Accepted"));
    }

    @Test
    void withoutAPreAnalysisAStoryWithNoIssueLeftIsMovedBackOnly() {
        // Harm: a project whose workflow has no pre-analysis accepts stories nobody can build, or
        // keeps one accepted at its tracker from going back.
        assertThat(moved(board(PLAIN, "New", List.of()), "Accepted"))
                .as("on")
                .hasMessageContaining("no state marked pre-analysis");

        assertThat(
                        Moves.check(
                                        board(PLAIN, "Accepted", List.of()),
                                        List.of(new Moves.Move(true, "ST1", "New")))
                                .stories())
                .as("back")
                .isEqualTo(Map.of("ST1", "New"));
    }

    private static Moves.Refused moved(final Board board, final String to) {
        final Moves.Refused refused =
                catchThrowableOfType(
                        Moves.Refused.class,
                        () -> Moves.check(board, List.of(new Moves.Move(true, "ST1", to))));
        assertThat(refused).as("the move from %s is refused", board.stories()).isNotNull();
        return refused;
    }

    @Test
    void theNewestStartOfAStoryStandsForItsPreAnalysis() {
        // Harm: the card leads to the terminal of a talk broken off before.
        final Instant at = Instant.parse("2026-11-25T08:00:00Z");

        assertThat(
                        BoardAssistants.ofStories(
                                Map.of(
                                        "new", new BoardStart(at.plusSeconds(9), "ST1"),
                                        "old", new BoardStart(at, "ST1"),
                                        "none", new BoardStart(at, null))))
                .as("by story")
                .isEqualTo(Map.of("ST1", "new"));
    }
}
