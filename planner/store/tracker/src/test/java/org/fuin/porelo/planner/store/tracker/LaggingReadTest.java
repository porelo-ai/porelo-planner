package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandWritten;
import org.fuin.porelo.planner.store.GroupWritten;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.Writes;
import org.junit.jupiter.api.Test;

/**
 * A read that answers an item as the tracker held it before a version the planner holds already
 * lags, as a tracker's replica does a moment after a write: it never lays that older state over the
 * newer one, while a change the planner has not seen is laid as it comes.
 */
class LaggingReadTest {

    private final TrackerBoards boards = new TrackerBoards();

    private final TrackerStore store = (TrackerStore) boards.store();

    private static Command.Write move(final String id, final String state, final Basis basis) {
        return new Command.Write(
                "move-" + id + "-" + state,
                id,
                new Writes(Map.of(id, state), Map.of(), Map.of(), Map.of()),
                basis,
                Recheck.none());
    }

    private GroupWritten save(final Command command) {
        final List<Command> all = List.of(command);
        return store.write(store.judgment(new CommandGroup("group", all)), all);
    }

    private static Issue issue(final Board board) {
        return board.issue(TrackerBoards.ISSUE_ID).orElseThrow();
    }

    /** Makes the next read by id answer the issue as it stands now, once. */
    private MemoryTracker.Entry now() {
        return boards.memory.copyOf(boards.issue);
    }

    private void lagNextReadById(final MemoryTracker.Entry earlier) {
        boards.memory.lagNextRead(earlier, View.Issues.class);
    }

    @Test
    void aReadByIdThatAnswersTheVersionBeforeASaveKeepsTheSavedOneAndAWriteOnItIsTaken() {
        // Harm: the board falls back to the state before the person's own save, and the next
        // write sent with the version the planner answered last is refused as changed.
        store.board();
        final MemoryTracker.Entry before = now();
        final Version saved =
                issue(save(move(TrackerBoards.ISSUE_ID, "Backlog", Basis.none())).board())
                        .version();
        lagNextReadById(before);

        final Board refreshed = store.refreshItem(TrackerBoards.ISSUE_ID);

        assertThat(issue(refreshed).state()).as("the state answered").isEqualTo("Backlog");
        assertThat(issue(refreshed).version()).as("the version answered").isEqualTo(saved);
        assertThat(issue(store.board()).state()).as("the state held").isEqualTo("Backlog");
        final GroupWritten next =
                save(
                        move(
                                TrackerBoards.ISSUE_ID,
                                "Finished",
                                Basis.none().with(TrackerBoards.ISSUE_ID, saved)));
        assertThat(next.commands())
                .as("a write sent with the version answered")
                .singleElement()
                .isInstanceOf(CommandWritten.Done.class);
    }

    @Test
    void aReadByIdOfAChangeThePlannerHasNotSeenIsLaid() {
        // Harm: another writer's change is taken for a lagging answer and hidden.
        store.board();
        save(move(TrackerBoards.ISSUE_ID, "Backlog", Basis.none()));
        boards.memory.asPerson(boards.issue, entry -> entry.title = "Renamed at the tracker");

        final Board refreshed = store.refreshItem(TrackerBoards.ISSUE_ID);

        assertThat(issue(refreshed).title()).as("the title").isEqualTo("Renamed at the tracker");
        assertThat(issue(refreshed).state()).as("the state").isEqualTo("Backlog");
    }

    @Test
    void aPersonsRevertToAnEarlierStateIsLaid() {
        // Harm: a person moves an issue back at the tracker, and the board keeps the planner's
        // move because the state read was one it held before.
        store.board();
        save(move(TrackerBoards.ISSUE_ID, "Backlog", Basis.none()));
        boards.memory.asPerson(boards.issue, entry -> entry.column = "Idea");

        final Board refreshed = store.refreshItem(TrackerBoards.ISSUE_ID);

        assertThat(issue(refreshed).state()).as("the state the person set").isEqualTo("Idea");
    }

    @Test
    void aRevertByTwoSavesIsLaidByAReadBegunAfterIt() {
        // Harm: the planner's own move back is taken for a lagging answer and hidden.
        store.board();
        save(move(TrackerBoards.ISSUE_ID, "Backlog", Basis.none()));
        save(move(TrackerBoards.ISSUE_ID, "Idea", Basis.none()));

        final Board refreshed = store.refreshItem(TrackerBoards.ISSUE_ID);

        assertThat(issue(refreshed).state()).as("the state moved back").isEqualTo("Idea");
        assertThat(issue(store.board()).state()).as("the state held").isEqualTo("Idea");
    }

    @Test
    void aLaggingReadOfAChangeTheBoardDoesNotShowKeepsTheNewerVersion() {
        // Harm: a change no field of the board shows, a body edit, leaves no mark, so a lagging
        // read lays the older version back and a write sent with the newer one is refused.
        store.board();
        final MemoryTracker.Entry before = now();
        boards.memory.asPerson(boards.issue, entry -> entry.body = "Edited at the tracker");
        final Version edited = issue(store.refreshItem(TrackerBoards.ISSUE_ID)).version();
        lagNextReadById(before);

        final Board refreshed = store.refreshItem(TrackerBoards.ISSUE_ID);

        assertThat(issue(refreshed).version()).as("the version answered").isEqualTo(edited);
    }

    @Test
    void aLaggingReadAfterAWholeReadWithNoEntryKeepsTheVersionTheWholeReadShowed() {
        // Harm: right after a start, with nothing saved or read by id yet, a lagging read lays an
        // older state over the board just read.
        final MemoryTracker.Entry before = now();
        boards.memory.asPerson(boards.issue, entry -> entry.column = "Backlog");
        final Version read = issue(store.refresh()).version();
        lagNextReadById(before);

        final Board refreshed = store.refreshItem(TrackerBoards.ISSUE_ID);

        assertThat(issue(refreshed).state()).as("the state answered").isEqualTo("Backlog");
        assertThat(issue(refreshed).version()).as("the version answered").isEqualTo(read);
    }

    @Test
    void aLaggingWholeListKeepsTheSavedVersionAndANewOneWins() {
        // Harm: a whole list that has not caught up lays the state before a save back, or one
        // that shows another writer's change is kept out.
        store.board();
        final MemoryTracker.Entry before = now();
        save(move(TrackerBoards.ISSUE_ID, "Backlog", Basis.none()));
        boards.memory.lagNextRead(before, View.WholeBoard.class);

        assertThat(issue(store.refresh()).state())
                .as("the state after a lagging whole list")
                .isEqualTo("Backlog");

        boards.memory.asPerson(boards.issue, entry -> entry.column = "Finished");
        assertThat(issue(store.refresh()).state())
                .as("the state after a whole list with another writer's change")
                .isEqualTo("Finished");
    }

    @Test
    void anOlderReadEndingAfterANewerOneLeavesTheNewerOne() {
        // Harm: two reads of one item end in the other order, and the older answer replaces the
        // newer one.
        store.board();
        final MemoryTracker.Entry before = now();
        boards.beforeIssuesRead.set(
                () -> {
                    boards.memory.asPerson(boards.issue, entry -> entry.column = "Backlog");
                    store.refreshItem(TrackerBoards.ISSUE_ID);
                    // The first read, begun before, is answered as it stood then.
                    lagNextReadById(before);
                });

        final Board refreshed = store.refreshItem(TrackerBoards.ISSUE_ID);

        assertThat(issue(refreshed).state()).as("the state answered").isEqualTo("Backlog");
        assertThat(issue(store.board()).state()).as("the state held").isEqualTo("Backlog");
    }

    @Test
    void anItemFoundGoneStaysGoneAgainstALaggingReadThatStillShowsIt() {
        // Harm: an issue taken off the board comes back from a read that has not caught up, and
        // the person or the plan works on an issue the project no longer holds.
        store.board();
        final MemoryTracker.Entry onBoard = now();
        boards.memory.asPerson(boards.issue, entry -> entry.onBoard = false);
        assertThat(store.refreshItem(TrackerBoards.STORY_ID).issue(TrackerBoards.ISSUE_ID))
                .as("the issue after a read found it off the board")
                .isEmpty();
        lagNextReadById(onBoard);

        final Board refreshed = store.refreshItem(TrackerBoards.STORY_ID);

        assertThat(refreshed.issue(TrackerBoards.ISSUE_ID))
                .as("the issue after a read that still shows it")
                .isEmpty();
    }
}
