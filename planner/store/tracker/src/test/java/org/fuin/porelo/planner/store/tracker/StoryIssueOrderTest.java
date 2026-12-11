package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.Command.SetChildren;
import org.fuin.porelo.issues.api.command.Members;
import org.fuin.porelo.issues.api.model.IssueId;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.Story;
import org.junit.jupiter.api.Test;

/**
 * A story's issues stand in the tracker's own sub-issue order, as read and as written: neither by
 * number nor by the board's rank, since the person and the plan take the first of them to start.
 */
class StoryIssueOrderTest {

    private final TrackerBoards boards = new TrackerBoards();

    private final TrackerStore store = (TrackerStore) boards.store();

    /** Three issues seeded after the fixture's one, so their numbers and ranks rise A, B, C. */
    private final IssueRef a = boards.memory.seed("A", "Backlog");

    private final IssueRef b = boards.memory.seed("B", "Backlog");

    private final IssueRef c = boards.memory.seed("C", "Backlog");

    /** The planner's id of an issue seeded in the project's repository. */
    private static String idOf(final IssueRef ref) {
        return "example-project#" + ref.value().substring(ref.value().lastIndexOf('#') + 1);
    }

    /** Hangs the issues under the fixture's story as its sub-issues, in the order given. */
    private void children(final IssueRef... issues) {
        boards.memory.asPerson(
                boards.story, entry -> entry.children = new ArrayList<>(List.of(issues)));
        for (final IssueRef issue : issues) {
            boards.memory.asPerson(issue, entry -> entry.parent = boards.story);
        }
    }

    private List<String> storyIssues(final Board board) {
        return board.story(idOf(boards.story)).map(Story::issues).orElseThrow();
    }

    @Test
    void aStorysIssuesKeepTheTrackersSubIssueOrderWhenItIsNeitherByNumberNorByRank() {
        // Harm: the board lists a story's issues in another order than the tracker's, so the
        // person and the plan see the wrong issue first and may start it first.
        children(c, boards.issue, a, b);

        final Board board = store.refresh();

        assertThat(storyIssues(board))
                .as("the story's issues, as the tracker orders its sub-issues")
                .containsExactly(idOf(c), idOf(boards.issue), idOf(a), idOf(b));
    }

    @Test
    void aStorysIssuesSetInAnOrderAreWrittenAndReadBackInIt() {
        // Harm: a write reorders the person's list on the tracker, or a read reorders it back.
        children(boards.issue, a, b, c);
        store.board();
        boards.counting.reset();
        final List<Command> set =
                List.of(
                        new Command.SetStoryIssues(
                                "order",
                                idOf(boards.story),
                                List.of(idOf(c), idOf(boards.issue), idOf(a), idOf(b)),
                                Basis.none(),
                                Recheck.none()));

        store.write(store.judgment(new CommandGroup("group", set)), set);

        final List<org.fuin.porelo.issues.api.command.Command> sent =
                boards.counting.executes().stream()
                        .flatMap(List::stream)
                        .map(Batch::commands)
                        .flatMap(List::stream)
                        .toList();
        assertThat(sent)
                .as("what the write sent")
                .singleElement()
                .isEqualTo(
                        new SetChildren(
                                sent.getFirst().id(),
                                boards.story,
                                new Members.Exactly<IssueId>(List.of(c, boards.issue, a, b))));
        assertThat(storyIssues(store.refresh()))
                .as("the story's issues read back after the write")
                .containsExactly(idOf(c), idOf(boards.issue), idOf(a), idOf(b));
    }
}
