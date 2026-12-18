package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.fuin.porelo.issues.api.model.Comment;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandWritten;
import org.fuin.porelo.planner.store.GroupWritten;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.Writes;
import org.junit.jupiter.api.Test;

/**
 * A task's save names the task on what it changed: one comment marked as the planner's on each item
 * the save changed, naming the task and the change, written through the issues interface; a comment
 * that fails leaves the save standing.
 */
class TrackerStoreCallerTest {

    private static final String TASK = "task:walk357:coord";

    private final TrackerBoards boards = new TrackerBoards();

    private final PlanningStore store = boards.store();

    /** A move of the issue, judged on its version as the board shows it now. */
    private Command.Write write(final String id, final String state) {
        return new Command.Write(
                id,
                TrackerBoards.ISSUE_ID,
                new Writes(Map.of(TrackerBoards.ISSUE_ID, state), Map.of(), Map.of(), Map.of()),
                Basis.none()
                        .with(
                                TrackerBoards.ISSUE_ID,
                                store.board()
                                        .issue(TrackerBoards.ISSUE_ID)
                                        .orElseThrow()
                                        .version()),
                Recheck.none());
    }

    /**
     * Writes a task's group as the window's queue writes it: one write of the judged group, then
     * the comments naming the task on what it changed, from the states the issue stood in before,
     * as a group of their own.
     */
    private GroupWritten submit(final String caller, final Command... commands) {
        store.board();
        final Map<String, String> from = Map.of(TrackerBoards.ISSUE_ID, state());
        final List<Command> all = List.of(commands);
        final GroupWritten written =
                store.write(store.judgment(new CommandGroup("g1", all).by(caller)), all);
        final List<Command> comments = new java.util.ArrayList<>();
        store.callerComments(caller, from, all, Map.of())
                .forEach(
                        (item, text) ->
                                comments.add(
                                        new Command.Comment("n" + comments.size(), item, text)));
        if (!comments.isEmpty()) {
            store.write(store.judgment(new CommandGroup("g2", comments)), comments);
        }
        return written;
    }

    private List<String> comments() {
        return boards.memory.read(new View.Comments(boards.issue)).stream()
                .map(Comment::text)
                .toList();
    }

    private String state() {
        return store.board().issue(TrackerBoards.ISSUE_ID).map(Issue::state).orElseThrow();
    }

    @Test
    void aTasksMoveWritesOneMarkedCommentNamingTheTaskAndTheMoveOnTheMovedIssue() {
        // Harm: a task's move in the tracker that reads as the person's own.
        final GroupWritten written = submit(TASK, write("c1", "Backlog"));

        assertThat(written.commands())
                .as("the save's outcome")
                .singleElement()
                .isInstanceOf(CommandWritten.Done.class);
        assertThat(state()).as("the move itself").isEqualTo("Backlog");
        assertThat(comments())
                .as("the comment naming the task")
                .containsExactly(
                        "<!-- porelo:caller -->\n" + TASK + " moved this from Idea to Backlog");
    }

    @Test
    void aBatchMovingAnIssueTwiceNamesEachMoveFromWhereTheOneBeforeLeftIt() {
        // Harm: a record that names a state the issue no longer stood in, read before the batch.
        submit(TASK, write("c1", "Backlog"), write("c2", "Finished"));

        assertThat(comments())
                .as("one comment naming each move, each from where the one before left it")
                .containsExactly(
                        "<!-- porelo:caller -->\n"
                                + TASK
                                + " moved this from Idea to Backlog, moved this from Backlog to"
                                + " Finished");
    }

    @Test
    void aMoveIntoTheStateTheIssueStandsInNamesNothing() {
        // Harm: a record of a change that changed nothing, which the person reads as a change.
        submit(TASK, write("c1", "Idea"));

        assertThat(comments()).as("comments of a move that changed nothing").isEmpty();
    }

    @Test
    void theCommentsNamingATaskAreAnsweredAndNotWritten() {
        // Harm: a comment written beside the outbox is lost when the tracker limits its calls.
        store.board();

        assertThat(
                        store.callerComments(
                                TASK,
                                Map.of(TrackerBoards.ISSUE_ID, "Idea"),
                                List.of(write("c1", "Backlog")),
                                Map.of()))
                .containsOnlyKeys(TrackerBoards.ISSUE_ID);

        assertThat(comments()).as("written by the queue alone").isEmpty();
    }
}
