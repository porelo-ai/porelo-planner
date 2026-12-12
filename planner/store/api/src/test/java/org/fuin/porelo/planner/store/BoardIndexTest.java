package org.fuin.porelo.planner.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The board's index belongs to the board it was built for. */
class BoardIndexTest {

    private static final Workflow WORKFLOW =
            new Workflow(
                    List.of("Idea", "Backlog", "Finished"),
                    List.of(new Workflow.Phase("Open", List.of("Idea", "Backlog"))),
                    List.of("Finished"));

    private static Issue issue(final String id, final String parent) {
        return new Issue(
                id, "porelo-planner", "An issue", "Idea", "S", List.of(), parent, null, "Text");
    }

    private static Story story(final String id, final List<String> issues) {
        return new Story(id, "A story", "Idea", "High", null, issues, "Text", null);
    }

    private static Board board(final String revision, final List<Issue> issues) {
        return new Board(
                new Revision(revision),
                WORKFLOW,
                List.of(story("ST1", List.of("AB1")), story("ST2", List.of("AB1"))),
                issues,
                new Work(Map.of(), List.of()),
                ProjectRepository.named(List.of("porelo-planner")));
    }

    @Test
    void twoBoardsAskedInTurnBuildTheirIndexOnce() {
        // Harm: one index held for the board asked last is built again whenever two boards are
        // asked in turn, as a move's preview asks the board before and after it, so each answer
        // walks the whole board again; and it keeps the last board alive after the store dropped
        // it.
        final Board first = board("r1", List.of(issue("AB1", null), issue("AB1.1", "AB1")));
        final Board second = board("r2", List.of(issue("AB1", null), issue("AB1.2", "AB1")));

        final List<Issue> firstChildren = BoardIndex.of(first).children("AB1");
        final List<Issue> secondChildren = BoardIndex.of(second).children("AB1");
        final List<Story> firstHolders = BoardIndex.of(first).stories("AB1");

        assertThat(BoardIndex.of(first).children("AB1"))
                .as("the first board's sub-issues, from the index it built")
                .isSameAs(firstChildren)
                .extracting(Issue::id)
                .containsExactly("AB1.1");
        assertThat(BoardIndex.of(second).children("AB1"))
                .as("the second board's sub-issues, from the index it built")
                .isSameAs(secondChildren)
                .extracting(Issue::id)
                .containsExactly("AB1.2");
        assertThat(BoardIndex.of(first).stories("AB1"))
                .as("the first board's stories, from the index it built")
                .isSameAs(firstHolders);
    }

    @Test
    void aBoardLaidWithOneIssueSetIndexesItsOwnList() {
        // Harm: an index half carried over to a list with one issue set gives the board laid on
        // the sub-issues and the order of the board before, so a change laid on reads a parent
        // the issue no longer has.
        final Board first = board("r1", List.of(issue("AB1", null), issue("AB1.1", "AB1")));
        assertThat(BoardIndex.of(first).children("AB1"))
                .extracting(Issue::id)
                .containsExactly("AB1.1");
        assertThat(first.issues())
                .as("a board holds its issues as an item list")
                .isInstanceOf(ItemList.class);
        final ItemList<Issue> held = ItemList.of(first.issues());
        final Board second =
                new Board(
                        new Revision("r2"),
                        first.workflow(),
                        first.stories(),
                        held.with(1, issue("AB1.1", null)),
                        first.work(),
                        first.repositories());

        final BoardIndex index = BoardIndex.of(second);

        assertThat(index.children("AB1")).as("no sub-issue left under AB1").isEmpty();
        assertThat(
                        List.of(second.issues().get(1), second.issues().get(0)).stream()
                                .sorted(index.issueOrder())
                                .map(Issue::id)
                                .toList())
                .as("the laid board's issues in its own order")
                .containsExactly("AB1", "AB1.1");
        assertThat(BoardIndex.of(second).stories("AB1"))
                .as("the stories' half the laid board shares with the board before")
                .isSameAs(BoardIndex.of(first).stories("AB1"));
    }
}
