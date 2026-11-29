package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Warning;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Workflow;
import org.junit.jupiter.api.Test;

/** A story never stands below an open issue after a save through the planner, on every path. */
class PriorityPathsTest {

    /** ST1 is Low and holds AB1 (Low); AB2 is loose and High; AB3 is loose, High and Finished. */
    private static Board board(final boolean held) {
        final Story story = new Story("ST1", "One", "Idea", "Low", null, List.of("AB1"), "", null);
        return new Board(
                new Revision("r1"),
                new Workflow(
                        List.of("Idea", "Backlog", "Finished"), List.of(), List.of("Finished")),
                List.of(held ? story.withWarnings(List.of(Warning.wrongParent())) : story),
                List.of(
                        issue("AB1", "Idea", "Low"),
                        issue("AB2", "Idea", "High"),
                        issue("AB3", "Finished", "High")),
                new Work(Map.of(), List.of()),
                org.fuin.porelo.planner.store.ProjectRepository.named(List.of("a")));
    }

    private static Issue issue(final String id, final String state, final String priority) {
        return new Issue(id, "a", "Issue " + id, state, null, List.of(), null, null, "")
                .withPriority(priority);
    }

    private static NewIdeas.Story story(final String priority) {
        return new NewIdeas.Story("Title", "People find it", "Tag one", priority);
    }

    @Test
    void aStoryMadeOverIssuesIsNeverLowerThanTheirOpenIssues() {
        // Harm: a new Low story saved over a High open issue, breached from its first save.
        final Board board = board(false);
        final WorkRefusal refused =
                catchThrowableOfType(
                        WorkRefusal.class,
                        () ->
                                NewIdeas.checkFromIssues(
                                        board, story("Low"), List.of("AB2"), List.of()));

        assertThat(refused).as("a lower priority refused").isNotNull();
        assertThat(String.valueOf(refused.parameters())).contains("story.priority").contains("AB2");
        assertThat(
                        NewIdeas.checkFromIssues(board, story("Low"), List.of("AB1"), List.of())
                                .priority())
                .as("an issue no higher than the story asks nothing")
                .isEqualTo("Low");
        assertThat(
                        NewIdeas.checkFromIssues(board, story("High"), List.of("AB2"), List.of())
                                .priority())
                .as("the issue's own priority stands")
                .isEqualTo("High");
    }

    @Test
    void aStoryAlreadyBelowAnotherOpenIssueIsRaisedToTheHighestOfItsOpenIssues() {
        // Harm: a story left below an open issue by a save that touched it, since it was raised
        // to the new issue's priority alone.
        final Board base = board(false);
        final Board breached =
                new Board(
                        base.revision(),
                        base.workflow(),
                        List.of(
                                new Story(
                                        "ST1",
                                        "One",
                                        "Idea",
                                        "Low",
                                        null,
                                        List.of("AB1", "AB2"),
                                        "",
                                        null)),
                        base.issues(),
                        base.work(),
                        base.repositories());

        assertThat(Edits.raisedByNewIssue(breached, "ST1", "Medium", null))
                .as("raised to the highest open issue, High, not to the new Medium")
                .containsExactly(Map.entry("ST1", "High"));
        assertThat(Edits.raisedByNewIssue(breached, "ST1", "Highest", null))
                .as("the new issue is the highest")
                .containsExactly(Map.entry("ST1", "Highest"));
    }

    @Test
    void aNewOpenIssueAboveItsStoryRaisesItAndAHeldStoryRefuses() {
        // Harm: an issue made above its story leaves the story below it.
        assertThat(Edits.raisedByNewIssue(board(false), "ST1", "High", null))
                .as("made open in its first state")
                .containsExactly(Map.entry("ST1", "High"));
        assertThat(Edits.raisedByNewIssue(board(false), "ST1", "High", "Finished"))
                .as("made closed")
                .isEmpty();
        assertThat(Edits.raisedByNewIssue(board(false), "ST1", "Lowest", null))
                .as("below its story")
                .isEmpty();
        assertThat(Edits.raisedByNewIssue(board(false), null, "High", null)).isEmpty();
        assertThatThrownBy(() -> Edits.raisedByNewIssue(board(true), "ST1", "High", null))
                .as("a story held back")
                .isInstanceOfSatisfying(
                        Moves.Refused.class, e -> assertThat(e.name()).isEqualTo("MoveNotAllowed"));
    }

    @Test
    void aHeldStoryRefusesAnIssuePriorityAboveItAndAnIssueJoiningIt() {
        // Harm: a story the store could not fully read is raised, building on a hand edit.
        final Fields fields =
                new Fields(java.util.Set.of(Fields.Field.PRIORITY), null, null, "Highest", null);
        assertThatThrownBy(() -> Edits.raisedByFields(board(true), "AB1", fields))
                .isInstanceOfSatisfying(
                        Moves.Refused.class, e -> assertThat(e.name()).isEqualTo("MoveNotAllowed"));
        assertThatThrownBy(
                        () -> Edits.raisedByStoryIssues(board(true), "ST1", List.of("AB1", "AB2")))
                .isInstanceOfSatisfying(
                        Moves.Refused.class, e -> assertThat(e.name()).isEqualTo("MoveNotAllowed"));
        assertThat(Edits.raisedByStoryIssues(board(false), "ST1", List.of("AB1", "AB2")))
                .as("the same list on a story that is not held")
                .containsExactly(Map.entry("ST1", "High"));
    }
}
