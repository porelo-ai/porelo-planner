package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandWritten;
import org.fuin.porelo.planner.store.GroupWritten;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.Writes;
import org.junit.jupiter.api.Test;

/**
 * A save through the issues interface is guarded on the versions the window saw, not on the
 * versions the store holds when it writes.
 */
class TrackerStoreSeenTest {

    private final TrackerBoards boards = new TrackerBoards();

    private final TrackerStore store = (TrackerStore) boards.store();

    private static String idOf(final IssueRef ref) {
        return "example-project#" + ref.value().substring(ref.value().lastIndexOf('#') + 1);
    }

    private static Command.Write move(final String id, final String state, final Basis basis) {
        return new Command.Write(
                "move-" + id,
                id,
                new Writes(Map.of(id, state), Map.of(), Map.of(), Map.of()),
                basis,
                Recheck.none());
    }

    private GroupWritten save(final Command... commands) {
        final List<Command> all = List.of(commands);
        return store.write(store.judgment(new CommandGroup("group", all)), all);
    }

    private String column(final IssueRef ref) {
        return boards.memory.read(new View.Issues(ref)).issue(ref).orElseThrow().column();
    }

    private static Basis seenOf(final Board board, final String id) {
        final Version version = Basis.of(board).of(id);
        assertThat(version).as("the version the window saw of " + id).isNotNull();
        return new Basis(Map.of(id, java.util.Objects.requireNonNull(version)));
    }

    @Test
    void aPersonsEditALookLaidOnTheBoardAfterTheWindowSawTheIssueIsNotWrittenOver() {
        // Harm: a person's edit that reached the board after the window saw the issue is written
        // over, since the save is guarded on the version held now instead of the one seen.
        final IssueRef edited = boards.memory.seed("Edited by a person", "Idea");
        final IssueRef other = boards.memory.seed("Other", "Idea");
        final Board seen = store.board();
        boards.memory.asPerson(edited, entry -> entry.column = "Finished");
        store.refresh();

        final GroupWritten written =
                save(
                        move(idOf(edited), "Backlog", seenOf(seen, idOf(edited))),
                        move(idOf(other), "Backlog", seenOf(seen, idOf(other))));

        assertThat(column(edited)).as("the person's edit at the tracker").isEqualTo("Finished");
        assertThat(written.commands().get(0))
                .as("the move of the issue the person edited")
                .isInstanceOf(CommandWritten.Conflict.class);
        assertThat(written.commands().get(1))
                .as("the move of the issue nobody edited")
                .isInstanceOf(CommandWritten.Done.class);
        assertThat(column(other)).as("the other issue at the tracker").isEqualTo("Backlog");
    }

    @Test
    void aConflictAtTheTrackerLaysThePersonsEditOnTheBoard() {
        // Harm: after a save the tracker refused for a person's edit, the board still shows the
        // issue as before the edit, so the window judges the next change on what no longer stands.
        final IssueRef edited = boards.memory.seed("Edited by a person", "Idea");
        final Board seen = store.board();
        boards.memory.asPerson(edited, entry -> entry.column = "Finished");

        final GroupWritten written =
                save(move(idOf(edited), "Backlog", seenOf(seen, idOf(edited))));

        assertThat(written.commands())
                .as("the move of the issue the person edited")
                .singleElement()
                .isInstanceOf(CommandWritten.Conflict.class);
        assertThat(column(edited)).as("the person's edit at the tracker").isEqualTo("Finished");
        assertThat(
                        store.board()
                                .issue(idOf(edited))
                                .map(org.fuin.porelo.planner.store.Issue::state))
                .as("the issue on the board held after the conflict")
                .contains("Finished");
    }

    @Test
    void aSaveOnTheVersionsTheWindowSawIsWritten() {
        // Harm: a save whose issue nobody changed since the window saw it is refused as changed.
        final IssueRef ref = boards.memory.seed("Unchanged", "Idea");
        final Board seen = store.board();
        store.refresh();

        final GroupWritten written = save(move(idOf(ref), "Backlog", seenOf(seen, idOf(ref))));

        assertThat(written.commands())
                .as("what became of the move")
                .singleElement()
                .isInstanceOf(CommandWritten.Done.class);
        assertThat(column(ref)).as("the issue at the tracker").isEqualTo("Backlog");
    }
}
