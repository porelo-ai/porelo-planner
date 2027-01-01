package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.fuin.porelo.issues.api.Failure;
import org.fuin.porelo.issues.api.TrackerException;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.command.CommandResult;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandWritten;
import org.fuin.porelo.planner.store.GroupWritten;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.StageResult;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.Warning;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.issues.IssueMapping;
import org.junit.jupiter.api.Test;

/**
 * The store's saves through the issues interface: one execute for all the commands of a save, the
 * rules' one read before it and nothing read after it, each command answered on its own.
 */
class TrackerStoreWritesTest {

    private final TrackerBoards boards = new TrackerBoards();

    private final TrackerStore store = (TrackerStore) boards.store();

    private static Command.Write move(final String id, final String state) {
        return new Command.Write(
                "move-" + id,
                id,
                new Writes(Map.of(id, state), Map.of(), Map.of(), Map.of()),
                Basis.none(),
                Recheck.none());
    }

    private static Command.Write moveReadingBlockers(final String id, final String state) {
        return new Command.Write(
                "move-" + id,
                id,
                new Writes(Map.of(id, state), Map.of(), Map.of(), Map.of()),
                Basis.none(),
                new Recheck(Set.of(Recheck.Need.BLOCKERS), Set.of(id), dependencies -> {}));
    }

    private GroupWritten save(final Command... commands) {
        final List<Command> all = List.of(commands);
        return store.write(store.judgment(new CommandGroup("group", all)), all);
    }

    /** The planner's id of an issue seeded in the project's repository. */
    private static String idOf(final IssueRef ref) {
        return "example-project#" + ref.value().substring(ref.value().lastIndexOf('#') + 1);
    }

    private String column(final IssueRef ref) {
        return boards.memory.read(new View.Issues(ref)).issue(ref).orElseThrow().column();
    }

    @Test
    void aSaveOfOneMoveIsOneExecuteOfOneBatchAndTheBoardShowsItWithoutARead() {
        // Harm: a move costs reads before or after its write, or more than one call, so a save
        // is slow and spends the person's rate; or the board answered lacks the move.
        store.board();
        boards.counting.reset();

        final GroupWritten written = save(move(TrackerBoards.ISSUE_ID, "Backlog"));

        assertThat(boards.counting.reads()).as("reads of a plain move").isEmpty();
        assertThat(boards.counting.executes()).as("executes of the save").hasSize(1);
        assertThat(boards.counting.executes().getFirst()).as("batches sent").hasSize(1);
        assertThat(written.commands())
                .as("what became of the move")
                .singleElement()
                .isInstanceOf(CommandWritten.Done.class);
        final Board board = written.board();
        assertThat(board).as("the board answered").isNotNull();
        assertThat(board.issue(TrackerBoards.ISSUE_ID).map(Issue::state))
                .as("the issue on the board answered")
                .contains("Backlog");
        assertThat(store.board().issue(TrackerBoards.ISSUE_ID).map(Issue::state))
                .as("the issue on the board held after")
                .contains("Backlog");
    }

    @Test
    void aMoveOfAnIssueBlockedByAClosedIssueOffTheBoardIsWritten() {
        // Harm: a save refused as an unreachable tracker, so no story moves, because an issue the
        // tracker answered off the board is named by its reference instead of the planner's id.
        final IssueRef done = boards.memory.seed("Done long ago", null);
        boards.memory.asPerson(
                done,
                entry -> {
                    entry.open = false;
                    entry.closeReason = org.fuin.porelo.issues.api.model.CloseReason.COMPLETED;
                });
        boards.memory.asPerson(boards.issue, entry -> entry.blockedBy.add(done));
        store.board();

        final GroupWritten written =
                save(
                        moveReadingBlockers(TrackerBoards.ISSUE_ID, "Backlog"),
                        move(TrackerBoards.STORY_ID, "Backlog"));

        assertThat(written.commands())
                .as("what became of the moves")
                .allSatisfy(
                        each ->
                                assertThat(each)
                                        .isInstanceOfAny(
                                                CommandWritten.Done.class,
                                                CommandWritten.Unchanged.class));
        assertThat(column(boards.issue)).as("the issue at the tracker").isEqualTo("Backlog");
    }

    @Test
    void anIssueLeftOpenUnderAnArchivedParentIsClosedByAMove() {
        // Harm: an issue set back under a finished story can never be closed once the tracker
        // archived the story, since the board holds every change of it.
        for (final boolean underStory : List.of(true, false)) {
            for (final String to : List.of("Finished", "Rejected")) {
                final TrackerBoards own = new TrackerBoards();
                final IssueRef parent =
                        underStory ? own.story : own.memory.seed("A parent", "Finished");
                if (!underStory) {
                    own.memory.asPerson(own.story, entry -> entry.children.clear());
                    own.memory.asPerson(parent, entry -> entry.children.add(own.issue));
                    own.memory.asPerson(own.issue, entry -> entry.parent = parent);
                }
                TrackerBoards.archive(own.memory, parent);
                final TrackerStore kept = (TrackerStore) own.store();
                final String where = to + " under an archived " + (underStory ? "story" : "issue");
                assertThat(kept.board().issue(TrackerBoards.ISSUE_ID).orElseThrow().warnings())
                        .as("the warning before the move to " + where)
                        .containsExactly(Warning.parentArchived(parent.value()));
                assertThat(kept.board().holdsMove(TrackerBoards.ISSUE_ID))
                        .as("what holds the move to " + where)
                        .isEmpty();

                final List<Command> all = List.of(moveReadingBlockers(TrackerBoards.ISSUE_ID, to));
                final GroupWritten written =
                        kept.write(kept.judgment(new CommandGroup("group", all)), all);

                assertThat(written.commands())
                        .as("what became of the move to " + where)
                        .singleElement()
                        .isInstanceOf(CommandWritten.Done.class);
                final MemoryTracker.Entry now = own.memory.copyOf(own.issue);
                assertThat(now.open).as("open on the tracker after " + where).isFalse();
                assertThat(now.column).as("its column after " + where).isEqualTo(to);
                assertThat(kept.board().issue(TrackerBoards.ISSUE_ID).orElseThrow())
                        .as("the board after " + where)
                        .extracting(Issue::state, Issue::warnings)
                        .containsExactly(to, List.of(Warning.parentArchived(parent.value())));
            }
        }
    }

    /** Closes the issue at the tracker as not planned, its column left as given. */
    private void closedAsNotPlanned(final @org.jspecify.annotations.Nullable String column) {
        boards.memory.asPerson(
                boards.issue,
                entry -> {
                    entry.open = false;
                    entry.closeReason = org.fuin.porelo.issues.api.model.CloseReason.NOT_PLANNED;
                    entry.column = column;
                });
    }

    /** Sets the issue's column back at the tracker, which no look tells. */
    private void setBack() {
        boards.memory.asPersonKeepingTime(boards.issue, entry -> entry.column = "Idea");
    }

    /** The next execute writes, answers as given, and leaves the issue's column set back. */
    private void answersAndSetsBack(
            final java.util.function.Function<BatchResult.Written, BatchResult.Written> answer) {
        boards.executeAnswered.set(
                results -> {
                    setBack();
                    return results.stream()
                            .map(
                                    result ->
                                            result instanceof BatchResult.Written written
                                                    ? (BatchResult) answer.apply(written)
                                                    : result)
                            .toList();
                });
    }

    private static BatchResult.Written unchanged(final BatchResult.Written written) {
        return new BatchResult.Written(
                written.batch(),
                written.commands().stream()
                        .map(each -> (CommandResult) new CommandResult.Unchanged(each.command()))
                        .toList(),
                written.created(),
                written.comments(),
                written.issues());
    }

    private static void isUnknown(final GroupWritten written) {
        assertThat(written.commands())
                .as("what became of the move")
                .singleElement()
                .isInstanceOf(CommandWritten.Unknown.class);
    }

    @Test
    void aMoveSentAgainOverAnIssueClosedWithoutItsStateIsNotToldSaved() {
        // Harm: a person believes an issue rejected that stays in its old state, closed.
        closedAsNotPlanned("Rejected");
        store.board();
        setBack();

        final GroupWritten written = save(move(TrackerBoards.ISSUE_ID, "Rejected"));

        isUnknown(written);
        final Board board = written.board();
        assertThat(board).as("the board answered").isNotNull();
        assertThat(board.issue(TrackerBoards.ISSUE_ID).map(Issue::state))
                .as("the issue on the board answered, as the tracker shows it")
                .contains("Idea");
    }

    @Test
    void aMoveAnsweredUnchangedThatTheTrackerDoesNotShowIsNotToldSaved() {
        // Harm: a tracker that answers from a copy of its own has a move told saved that stands
        // nowhere.
        store.board();
        answersAndSetsBack(TrackerStoreWritesTest::unchanged);

        isUnknown(save(move(TrackerBoards.ISSUE_ID, "Rejected")));
    }

    @Test
    void aMoveWhoseIssueTheAnswerLeavesOutIsReadBeforeItIsToldSaved() {
        // Harm: a move told saved on the tracker's word alone, though its issue stands elsewhere.
        store.board();
        answersAndSetsBack(
                written ->
                        new BatchResult.Written(
                                written.batch(),
                                written.commands(),
                                written.created(),
                                written.comments(),
                                List.of()));

        isUnknown(save(move(TrackerBoards.ISSUE_ID, "Rejected")));
    }

    @Test
    void aMoveAnsweredUnchangedThatCannotBeReadIsNotToldSaved() {
        // Harm: a move told saved because the read that would show it failed.
        store.board();
        answersAndSetsBack(TrackerStoreWritesTest::unchanged);
        boards.memory.unreadable(boards.issue);

        isUnknown(save(move(TrackerBoards.ISSUE_ID, "Rejected")));
    }

    @Test
    void aMoveSentAgainThatStandsIsToldUnchangedAfterOneRead() {
        // Harm: a move that stands is held as unknown for good, or each one is read by itself.
        closedAsNotPlanned("Rejected");
        store.board();
        boards.counting.reset();

        assertThat(save(move(TrackerBoards.ISSUE_ID, "Rejected")).commands())
                .as("what became of the move")
                .singleElement()
                .isInstanceOf(CommandWritten.Unchanged.class);
        assertThat(boards.counting.reads())
                .as("reads of the save")
                .singleElement()
                .isInstanceOf(View.Issues.class);
    }

    @Test
    void aMoveIntoAClosedStateItsAnswerShowsIsNotReadAgain() {
        // Harm: every move into a closed state pays a read.
        store.board();
        boards.counting.reset();

        assertThat(save(move(TrackerBoards.ISSUE_ID, "Rejected")).commands())
                .as("what became of the move")
                .singleElement()
                .isInstanceOf(CommandWritten.Done.class);
        assertThat(boards.counting.reads()).as("reads of the save").isEmpty();
    }

    @Test
    void aSecondTryOfAHalfDoneMoveWritesTheStateThatIsMissing() {
        // Harm: an issue closed by the first try can never be moved, since its own half refuses it.
        closedAsNotPlanned("Idea");
        store.board();

        assertThat(save(move(TrackerBoards.ISSUE_ID, "Rejected")).commands())
                .as("what became of the second try")
                .singleElement()
                .isInstanceOf(CommandWritten.Done.class);
        assertThat(column(boards.issue)).as("the issue at the tracker").isEqualTo("Rejected");
    }

    @Test
    void aSaveWhoseRuleReadsBlockersReadsOnceBeforeItsOneExecute() {
        // Harm: the rules of a save read once for each item, or not at all, so a save is slow or
        // judged on what the window saw instead of what stands.
        store.board();
        boards.counting.reset();

        save(moveReadingBlockers(TrackerBoards.ISSUE_ID, "Backlog"));

        assertThat(boards.counting.reads())
                .as("reads of the save: the rules' one read")
                .singleElement()
                .isInstanceOf(View.Issues.class);
        assertThat(boards.counting.executes()).as("executes of the save").hasSize(1);
    }

    @Test
    void aSaveOfFortyMovesIsOneExecute() {
        // Harm: a large save sends one call for each item, so forty moves take forty round trips.
        final List<IssueRef> refs = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            refs.add(boards.memory.seed("Issue " + i, "Idea"));
        }
        store.board();
        boards.counting.reset();

        final GroupWritten written =
                save(refs.stream().map(ref -> move(idOf(ref), "Backlog")).toArray(Command[]::new));

        assertThat(boards.counting.executes()).as("executes of the save").hasSize(1);
        assertThat(boards.counting.reads()).as("reads of the save").isEmpty();
        assertThat(written.commands())
                .as("what became of each move")
                .hasSize(40)
                .allMatch(CommandWritten.Done.class::isInstance);
        assertThat(refs.stream().map(this::column).distinct().toList())
                .as("the columns at the tracker")
                .containsExactly("Backlog");
    }

    @Test
    void aConflictAnswersConflictForItsCommandAndTheOthersAreWritten() {
        // Harm: one item a person changed stops the whole save, or the person's change is written
        // over.
        final IssueRef changed = boards.memory.seed("Changed by a person", "Idea");
        final IssueRef other = boards.memory.seed("Other", "Idea");
        store.board();
        boards.memory.asPerson(changed, entry -> entry.column = "Finished");

        final GroupWritten written =
                save(move(idOf(changed), "Backlog"), move(idOf(other), "Backlog"));

        assertThat(written.commands().get(0))
                .as("the move of the issue a person changed")
                .isInstanceOf(CommandWritten.Conflict.class);
        assertThat(written.commands().get(1))
                .as("the move of the other issue")
                .isInstanceOf(CommandWritten.Done.class);
        assertThat(column(changed)).as("the person's change at the tracker").isEqualTo("Finished");
        assertThat(column(other)).as("the other issue at the tracker").isEqualTo("Backlog");
    }

    @Test
    void aMoveWhoseStateTheTrackerHoldsAlreadyIsSavedThoughTheBoardHeldLacksIt() {
        // Harm: a save nothing is left to write of is held as changed elsewhere, and the person is
        // asked about a state that stands.
        final IssueRef moved = boards.memory.seed("Moved already", "Idea");
        store.board();
        boards.memory.asPerson(moved, entry -> entry.column = "Backlog");

        final GroupWritten written = save(move(idOf(moved), "Backlog"));

        assertThat(written.commands())
                .as("what became of the move")
                .singleElement()
                .isInstanceOf(CommandWritten.Unchanged.class);
        assertThat(store.board().issue(idOf(moved)).map(Issue::state))
                .as("the issue on the board held after")
                .contains("Backlog");
    }

    @Test
    void aSaveOnlyPartOfWhichStandsAtTheTrackerStaysRefused() {
        // Harm: a save is told saved though a part of it does not stand, or that part is written
        // over what a person set.
        final IssueRef part = boards.memory.seed("Its state stands alone", "Idea");
        final IssueRef stands = boards.memory.seed("Moved already", "Idea");
        final IssueRef other = boards.memory.seed("Moved elsewhere", "Idea");
        store.board();
        boards.memory.asPerson(part, entry -> entry.column = "Backlog");

        final GroupWritten one =
                save(
                        new Command.Write(
                                "both",
                                idOf(part),
                                new Writes(
                                        Map.of(idOf(part), "Backlog"),
                                        Map.of(),
                                        Map.of(idOf(part), Worker.MANUAL),
                                        Map.of()),
                                Basis.none(),
                                Recheck.none()));

        assertThat(one.commands())
                .as("the save whose worker does not stand")
                .singleElement()
                .isInstanceOf(CommandWritten.Conflict.class);

        boards.memory.asPerson(stands, entry -> entry.column = "Backlog");
        boards.memory.asPerson(other, entry -> entry.column = "Finished");

        final GroupWritten two = save(move(idOf(stands), "Backlog"), move(idOf(other), "Backlog"));

        assertThat(two.commands())
                .as("the save one issue of which a person moved elsewhere")
                .hasSize(2)
                .allMatch(CommandWritten.Conflict.class::isInstance);
        assertThat(column(other)).as("the person's change at the tracker").isEqualTo("Finished");
    }

    @Test
    void anExecuteThatThrowsUnreachableLeavesItsCommandsUnknownAndTheBoardAsHeld() {
        // Harm: a call whose outcome nobody knows is answered as not written, so the window sends
        // it again and a create is made twice, or the board shows a move nobody confirmed.
        final Board before = store.board();
        boards.executeThrows.set(new TrackerException(new Failure.Unreachable("Cut off.")));

        final GroupWritten written = save(move(TrackerBoards.ISSUE_ID, "Backlog"));

        assertThat(written.commands())
                .as("what became of the move")
                .singleElement()
                .isInstanceOf(CommandWritten.Unknown.class);
        assertThat(store.board().issue(TrackerBoards.ISSUE_ID))
                .as("the issue on the board held")
                .isEqualTo(before.issue(TrackerBoards.ISSUE_ID));
    }

    @Test
    void aStorysOwnMoveTheTrackerTookAndDoesNotShowIsUnknown() {
        // Harm: an assistant starts for a story that never moved, since its move is told as saved.
        final IssueRef story = boards.memory.seed("Story", "Idea");
        boards.memory.asPerson(story, entry -> entry.type = IssueMapping.STORY_TYPE);
        store.board();
        final MemoryTracker.Entry before = boards.memory.copyOf(story);
        final org.fuin.porelo.issues.api.model.Issue still =
                boards.memory.read(new View.Issues(story)).issue(story).orElseThrow();
        boards.executeAnswered.set(
                results ->
                        results.stream()
                                .map(
                                        result ->
                                                result instanceof BatchResult.Written written
                                                        ? (BatchResult)
                                                                new BatchResult.Written(
                                                                        written.batch(),
                                                                        written.commands(),
                                                                        written.created(),
                                                                        written.comments(),
                                                                        List.of(still))
                                                        : result)
                                .toList());
        boards.memory.lagNextRead(before, View.Issues.class);
        final Command.Write move =
                new Command.Write(
                        "move-story",
                        idOf(story),
                        new Writes(Map.of(), Map.of(idOf(story), "Backlog"), Map.of(), Map.of()),
                        Basis.none(),
                        Recheck.none());

        final GroupWritten written = save(move);

        assertThat(written.commands())
                .as("what became of the move")
                .singleElement()
                .isInstanceOf(CommandWritten.Unknown.class);
    }

    @Test
    void aPlannerFaultBeforeTheBatchesAreSentRefusesTheSaveAsAFaultAndSendsNothing() {
        // Harm: a fault of the planner's own told as an unreachable tracker, so it reads as a
        // network fault and the place it was thrown is lost; or the save held as possibly written.
        store.board();
        boards.counting.reset();
        final IllegalStateException fault = new IllegalStateException("A rule broke.");
        final Command.Write breaking =
                new Command.Write(
                        "move-" + TrackerBoards.ISSUE_ID,
                        TrackerBoards.ISSUE_ID,
                        new Writes(
                                Map.of(TrackerBoards.ISSUE_ID, "Backlog"),
                                Map.of(),
                                Map.of(),
                                Map.of()),
                        Basis.none(),
                        new Recheck(
                                Set.of(Recheck.Need.BLOCKERS),
                                Set.of(TrackerBoards.ISSUE_ID),
                                dependencies -> {
                                    throw fault;
                                }));

        assertThatThrownBy(() -> save(breaking))
                .as("the save's refusal")
                .isInstanceOf(StoreException.Fault.class)
                .hasCause(fault)
                .satisfies(
                        refused ->
                                assertThat(StoreException.refusedBeforeWriting(refused))
                                        .as("told as refused before writing")
                                        .isTrue());
        assertThat(boards.counting.executes()).as("executes of the save").isEmpty();
    }

    @Test
    void whateverARuleThrowsRefusesTheSaveAsNotWritten() {
        // Harm: a save of which nothing was sent held as possibly written, and the person asked
        // what became of it.
        for (final RuntimeException thrown :
                List.of(
                        new IllegalArgumentException("A rule broke."),
                        new UnsupportedOperationException("A rule changed a fixed list."),
                        new TextEdit.Refused(TrackerBoards.ISSUE_ID, "a rule refused its text"))) {
            store.board();
            boards.counting.reset();
            final Command.Write breaking =
                    new Command.Write(
                            "move-" + TrackerBoards.ISSUE_ID,
                            TrackerBoards.ISSUE_ID,
                            new Writes(
                                    Map.of(TrackerBoards.ISSUE_ID, "Backlog"),
                                    Map.of(),
                                    Map.of(),
                                    Map.of()),
                            Basis.none(),
                            new Recheck(
                                    Set.of(Recheck.Need.BLOCKERS),
                                    Set.of(TrackerBoards.ISSUE_ID),
                                    dependencies -> {
                                        throw thrown;
                                    }));

            assertThatThrownBy(() -> save(breaking))
                    .as("the save's refusal of %s", thrown.getClass().getSimpleName())
                    .satisfies(
                            refused -> {
                                assertThat(StoreException.refusedBeforeWriting(refused))
                                        .as("told as refused before writing")
                                        .isTrue();
                                assertThat(refused == thrown || refused.getCause() == thrown)
                                        .as("what was thrown is told")
                                        .isTrue();
                            });
            assertThat(boards.counting.executes()).as("executes of the save").isEmpty();
        }
    }

    @Test
    void aPlannerFaultWhileTheBatchesAreOutIsPartlySavedWithTheFaultAsItsCause() {
        // Harm: a fault while the call was out told as an unreachable tracker without its cause,
        // so the log never shows where it was thrown; or told as refused before writing, so the
        // window sends again what the tracker may have written.
        store.board();
        final IllegalStateException fault = new IllegalStateException("A result broke.");
        boards.executeThrows.set(fault);

        final GroupWritten written = save(move(TrackerBoards.ISSUE_ID, "Backlog"));

        final CommandWritten told = written.commands().getFirst();
        assertThat(told).as("what became of the move").isInstanceOf(CommandWritten.Unknown.class);
        final RuntimeException why = ((CommandWritten.Unknown) told).why();
        assertThat(why).as("what the store tells").isInstanceOf(StoreException.PartlySaved.class);
        assertThat(why).as("its cause").hasCause(fault);
        assertThat(StoreException.refusedBeforeWriting(why))
                .as("told as refused before writing")
                .isFalse();
    }

    @Test
    void anAnswerTheRunCannotPlaceLeavesItsCommandAsMayHaveWritten() {
        // Harm: an answer of the tracker the planner cannot place told as refused before writing,
        // so the window sends again a move the tracker wrote.
        store.board();
        boards.executeAnswered.set(
                results ->
                        results.stream()
                                .map(
                                        result ->
                                                result instanceof BatchResult.Written written
                                                        ? (BatchResult)
                                                                new BatchResult.Written(
                                                                        written.batch(),
                                                                        List.of(
                                                                                new CommandResult
                                                                                        .Done(
                                                                                        new org.fuin
                                                                                                .porelo
                                                                                                .issues
                                                                                                .api
                                                                                                .model
                                                                                                .CommandId(
                                                                                                "named-by-no-plan"))),
                                                                        written.created(),
                                                                        written.comments(),
                                                                        written.issues())
                                                        : result)
                                .toList());

        final GroupWritten written = save(move(TrackerBoards.ISSUE_ID, "Backlog"));

        final CommandWritten told = written.commands().getFirst();
        assertThat(told).as("what became of the move").isInstanceOf(CommandWritten.Unknown.class);
        final RuntimeException why = ((CommandWritten.Unknown) told).why();
        assertThat(why).as("what the store tells").isInstanceOf(StoreException.PartlySaved.class);
        assertThat(why.getCause()).as("its cause").isInstanceOf(IllegalStateException.class);
        assertThat(StoreException.refusedBeforeWriting(why))
                .as("told as refused before writing")
                .isFalse();
    }

    @Test
    void aCommandTheTrackerWroteInPartIsNeverToldAsRefusedBeforeWriting() {
        // Harm: a command the tracker wrote in part is told as refused with nothing written, so
        // the window shows the issue as it was and the person sends it again over a half-made one.
        store.board();
        boards.executeAnswered.set(
                results ->
                        results.stream()
                                .map(
                                        result ->
                                                result instanceof BatchResult.Written written
                                                        ? (BatchResult)
                                                                new BatchResult.Written(
                                                                        written.batch(),
                                                                        written.commands().stream()
                                                                                .map(
                                                                                        one ->
                                                                                                (CommandResult)
                                                                                                        new CommandResult
                                                                                                                .Partly(
                                                                                                                one
                                                                                                                        .command(),
                                                                                                                new Failure
                                                                                                                        .Refused(
                                                                                                                        null,
                                                                                                                        "The close was refused.")))
                                                                                .toList(),
                                                                        written.created(),
                                                                        written.comments(),
                                                                        written.issues())
                                                        : result)
                                .toList());

        final GroupWritten written = save(move(TrackerBoards.ISSUE_ID, "Backlog"));

        final CommandWritten told = written.commands().getFirst();
        assertThat(told).as("what became of the move").isInstanceOf(CommandWritten.Partly.class);
        final RuntimeException why = ((CommandWritten.Partly) told).why();
        assertThat(StoreException.refusedBeforeWriting(why))
                .as("a move written in part, told as refused before writing: " + why)
                .isFalse();
        assertThat(why).as("what the store tells").isInstanceOf(StoreException.PartlySaved.class);
    }

    @Test
    void anIssueTakenOutOfItsStoryCanBeHungIntoAnotherAtOnce() {
        // Harm: the board held keeps the parent a write of the planner's own took away, so the
        // next save refuses to hang the issue into another story until a look happens to come.
        final IssueRef other = boards.memory.seed("The other story", "Backlog");
        boards.memory.asPerson(other, entry -> entry.type = IssueMapping.STORY_TYPE);
        store.board();
        final String issue = idOf(boards.issue);

        save(
                new Command.SetStoryIssues(
                        "out", idOf(boards.story), List.of(), Basis.none(), Recheck.none()));
        save(
                new Command.SetStoryIssues(
                        "in", idOf(other), List.of(issue), Basis.none(), Recheck.none()));

        assertThat(boards.memory.read(new View.Issues(boards.issue)).issue(boards.issue))
                .as("the issue at the tracker after it was hung into the other story")
                .hasValueSatisfying(
                        held -> assertThat(held.parent()).as("its parent").isEqualTo(other));
    }

    @Test
    void aRateLimitRefusesTheSaveWithItsWait() {
        // Harm: the tracker's wait is lost, so the window sends the save again at once and the
        // limit lasts longer.
        store.board();
        boards.memory.failNextExecute(
                new Failure.RateLimited(Duration.ofSeconds(30), "Too many calls."));

        assertThatThrownBy(() -> save(move(TrackerBoards.ISSUE_ID, "Backlog")))
                .as("the save the tracker limited")
                .isInstanceOfSatisfying(
                        StoreException.RateLimited.class,
                        refused -> {
                            assertThat(refused.retryAfter())
                                    .as("the tracker's wait")
                                    .isEqualTo(Duration.ofSeconds(30));
                            assertThat(StoreException.refusedBeforeWriting(refused))
                                    .as("told as nothing written, so the planner may send it again")
                                    .isTrue();
                        });
        assertThat(column(boards.issue)).as("the issue at the tracker").isEqualTo("Idea");
    }

    /** The time of a store whose tracker's wait a test lets pass. */
    private final java.util.concurrent.atomic.AtomicReference<java.time.Instant> now =
            new java.util.concurrent.atomic.AtomicReference<>(
                    java.time.Instant.parse("2026-01-01T00:00:00Z"));

    private void pass(final Duration time) {
        now.updateAndGet(at -> at.plus(time));
    }

    private void isRefusedFor(final Duration left, final Runnable call) {
        boards.counting.reset();
        assertThatThrownBy(call::run)
                .as("the call inside the wait")
                .isInstanceOfSatisfying(
                        StoreException.RateLimited.class,
                        refused -> {
                            assertThat(refused.retryAfter()).as("the time left").isEqualTo(left);
                            assertThat(StoreException.refusedBeforeWriting(refused))
                                    .as("told as nothing written")
                                    .isTrue();
                        });
        assertThat(boards.counting.executes()).as("writes inside the wait").isEmpty();
        assertThat(boards.counting.reads()).as("reads inside the wait").isEmpty();
    }

    @Test
    void aSaveInsideTheWaitAnotherSaveWasToldAsksNothingUntilItPassed() {
        // Harm: each queued save meets the limit by itself and lengthens it.
        boards.clock = now::get;
        final IssueRef other = boards.memory.seed("The other issue", "Idea");
        store.board();
        boards.memory.failNextExecute(new Failure.RateLimited(Duration.ofSeconds(30), "Too many."));
        assertThatThrownBy(() -> save(move(TrackerBoards.ISSUE_ID, "Backlog")))
                .as("the save the tracker limited")
                .isInstanceOf(StoreException.RateLimited.class);
        pass(Duration.ofSeconds(10));

        isRefusedFor(
                Duration.ofSeconds(20), () -> save(moveReadingBlockers(idOf(other), "Backlog")));
        isRefusedFor(
                Duration.ofSeconds(20), () -> store.comment(TrackerBoards.ISSUE_ID, "A note."));

        pass(Duration.ofSeconds(20));
        assertThat(save(move(idOf(other), "Backlog")).commands())
                .as("the save once the wait passed")
                .singleElement()
                .isInstanceOf(CommandWritten.Done.class);
    }

    @Test
    void aWaitToldBesideAWrittenPartHoldsTheNextSave() {
        // Harm: only a save turned away whole holds the next one, so a save cut short by the limit
        // is followed by one more into it.
        boards.clock = now::get;
        final IssueRef other = boards.memory.seed("The other issue", "Idea");
        store.board();
        secondBatchAnswers(
                unsent ->
                        new BatchResult.NotWritten(
                                unsent.batch(),
                                null,
                                new Failure.RateLimited(Duration.ofSeconds(30), "Too many.")));
        save(move(TrackerBoards.ISSUE_ID, "Backlog"), move(idOf(other), "Backlog"));

        isRefusedFor(Duration.ofSeconds(30), () -> save(move(idOf(other), "Finished")));
    }

    @Test
    void aWaitToldToASavesOwnReadHoldsTheNextSave() {
        // Harm: a limit met by the rules' read is forgotten, and the next save meets it again.
        boards.clock = now::get;
        store.board();
        boards.memory.asPerson(boards.issue, entry -> entry.blockedBy.add(boards.story));
        boards.memory.failNextRead(new Failure.RateLimited(Duration.ofSeconds(30), "Too many."));
        assertThatThrownBy(() -> save(moveReadingBlockers(TrackerBoards.ISSUE_ID, "Backlog")))
                .as("the save whose rules could not be read")
                .isInstanceOf(StoreException.RateLimited.class);

        isRefusedFor(Duration.ofSeconds(30), () -> save(move(TrackerBoards.ISSUE_ID, "Backlog")));
    }

    @Test
    void aSaveInsideTheWaitReadsNoBoardForFilesThatChanged() {
        // Harm: a save meets the limit again with a read of the whole board it can never use.
        boards.clock = now::get;
        final AtomicReference<org.fuin.porelo.planner.store.TrackedProject> files =
                new AtomicReference<>();
        final PlanningStore opened = boards.store(files);
        opened.board();
        boards.memory.failNextRead(new Failure.RateLimited(Duration.ofSeconds(30), "Too many."));
        assertThatThrownBy(opened::poll).isInstanceOf(StoreException.Unreachable.class);
        final org.fuin.porelo.planner.store.TrackedProject held = files.get();
        final List<String> states = new java.util.ArrayList<>(held.workflow().states());
        states.add(1, "Ready");
        files.set(
                new org.fuin.porelo.planner.store.TrackedProject(
                        held.forge(),
                        held.owner(),
                        held.kind(),
                        held.repositories(),
                        new org.fuin.porelo.planner.store.Workflow(
                                states,
                                List.of(
                                        new org.fuin.porelo.planner.store.Workflow.Phase(
                                                "All", states)),
                                held.workflow().closed()),
                        "d00d1e5",
                        held.storyStates(),
                        held.adapter(),
                        held.board()));

        // What is held of the project's files is too old, so the save asks for them and sees these.
        boards.nanos = () -> System.nanoTime() + TrackerStore.HOLD_BOUND.toNanos();

        isRefusedFor(
                Duration.ofSeconds(30), () -> opened.comment(TrackerBoards.ISSUE_ID, "A note."));
    }

    @Test
    void aWaitToldInsideACommentsAnswerHoldsTheNextSave() {
        // Harm: a limit told beside a command, not for the whole batch, is forgotten.
        boards.clock = now::get;
        store.board();
        boards.executeAnswered.set(
                results ->
                        List.of(
                                new BatchResult.Written(
                                        results.getFirst().batch(),
                                        List.of(
                                                new CommandResult.Failed(
                                                        new org.fuin.porelo.issues.api.model
                                                                .CommandId("comment"),
                                                        new Failure.RateLimited(
                                                                Duration.ofSeconds(30),
                                                                "Too many."))),
                                        java.util.Map.of(),
                                        java.util.Map.of(),
                                        List.of())));
        assertThatThrownBy(() -> store.comment(TrackerBoards.ISSUE_ID, "A note."))
                .as("the comment the limit kept back")
                .isInstanceOf(StoreException.Unreadable.class);

        isRefusedFor(Duration.ofSeconds(30), () -> save(move(TrackerBoards.ISSUE_ID, "Backlog")));
    }

    @Test
    void aWaitToldToALookHoldsASaveAndOneToldToASaveHoldsTheLook() {
        // Harm: a save is sent into the wait the tracker told a look, or a look into a save's.
        boards.clock = now::get;
        store.board();
        boards.memory.failNextRead(new Failure.RateLimited(Duration.ofSeconds(90), "Too many."));
        assertThatThrownBy(store::poll).isInstanceOf(StoreException.Unreachable.class);
        isRefusedFor(Duration.ofSeconds(90), () -> save(move(TrackerBoards.ISSUE_ID, "Backlog")));
        pass(Duration.ofSeconds(90));

        boards.memory.failNextExecute(new Failure.RateLimited(Duration.ofSeconds(30), "Too many."));
        assertThatThrownBy(() -> save(move(TrackerBoards.ISSUE_ID, "Backlog")))
                .isInstanceOf(StoreException.RateLimited.class);
        boards.counting.reset();
        store.poll();
        assertThat(boards.counting.reads()).as("looks inside the save's wait").isEmpty();
    }

    @Test
    void theLongerOfTwoWaitsHoldsASave() {
        // Harm: a shorter wait told later lets a save into the longer one that still stands.
        boards.clock = now::get;
        store.board();
        boards.memory.failNextRead(new Failure.RateLimited(Duration.ofSeconds(90), "Too many."));
        assertThatThrownBy(() -> store.refreshItem(TrackerBoards.ISSUE_ID))
                .isInstanceOf(StoreException.Unreachable.class);
        boards.memory.failNextRead(new Failure.RateLimited(Duration.ofSeconds(10), "Too many."));
        assertThatThrownBy(() -> store.refreshItem(TrackerBoards.ISSUE_ID))
                .isInstanceOf(StoreException.Unreachable.class);

        isRefusedFor(Duration.ofSeconds(90), () -> save(move(TrackerBoards.ISSUE_ID, "Backlog")));
    }

    @Test
    void aFileIsNotUploadedInsideTheWait() {
        // Harm: a file goes up into the limit and lengthens it for every save that waits.
        boards.clock = now::get;
        store.board();
        boards.memory.failNextExecute(new Failure.RateLimited(Duration.ofSeconds(30), "Too many."));
        assertThatThrownBy(() -> save(move(TrackerBoards.ISSUE_ID, "Backlog")))
                .isInstanceOf(StoreException.RateLimited.class);

        isRefusedFor(
                Duration.ofSeconds(30),
                () ->
                        store.upload(
                                TrackerBoards.ISSUE_ID,
                                java.nio.file.Path.of("no-such-file.png"),
                                "plan.png",
                                "image/png"));
        assertThat(boards.memory.attached).as("files at the tracker").isEmpty();
    }

    @Test
    void aMoveTheLimitLeftUnsentBesideAWrittenOneKeepsTheTrackersWait() {
        // Harm: the rest of a save partly written loses the wait, so nobody knows when it may be
        // sent and it is given up.
        final IssueRef other = boards.memory.seed("The other issue", "Idea");
        store.board();
        secondBatchAnswers(
                unsent ->
                        new BatchResult.NotWritten(
                                unsent.batch(),
                                null,
                                new Failure.RateLimited(Duration.ofSeconds(30), "Too many.")));

        final GroupWritten written =
                save(move(TrackerBoards.ISSUE_ID, "Backlog"), move(idOf(other), "Backlog"));

        assertThat(written.commands().get(0))
                .as("the move sent")
                .isInstanceOf(CommandWritten.Done.class);
        assertThat(written.commands().get(1))
                .as("the move not sent")
                .isInstanceOfSatisfying(
                        CommandWritten.NotSent.class,
                        unsent ->
                                assertThat(unsent.why())
                                        .as("why it was not sent")
                                        .isInstanceOfSatisfying(
                                                StoreException.RateLimited.class,
                                                limit ->
                                                        assertThat(limit.retryAfter())
                                                                .as("the tracker's wait")
                                                                .isEqualTo(
                                                                        Duration.ofSeconds(30))));
    }

    @Test
    void aRateLimitMetByTheRulesReadKeepsTheTrackersWait() {
        // Harm: the wait is lost when the limit meets the read before the write, so the save is
        // given up or sent into the limit again.
        final IssueRef blocker = boards.memory.seed("The blocker", "Idea");
        boards.memory.asPerson(
                boards.issue, entry -> entry.blockedBy = new ArrayList<>(List.of(blocker)));
        store.board();
        boards.memory.failNextRead(
                new Failure.RateLimited(Duration.ofSeconds(30), "Too many calls."));

        assertThatThrownBy(() -> save(moveReadingBlockers(TrackerBoards.ISSUE_ID, "Backlog")))
                .as("the save whose rules could not be read")
                .isInstanceOfSatisfying(
                        StoreException.RateLimited.class,
                        refused ->
                                assertThat(refused.retryAfter())
                                        .as("the tracker's wait")
                                        .isEqualTo(Duration.ofSeconds(30)));
        assertThat(column(boards.issue)).as("the issue at the tracker").isEqualTo("Idea");
    }

    @Test
    void aRateLimitMetByTheCommentsReadKeepsTheTrackersWait() {
        // Harm: a closing reason costs a read of the comments, and the limit met there loses its
        // wait.
        store.board();
        boards.memory.failNextRead(
                new Failure.RateLimited(Duration.ofSeconds(30), "Too many calls."));
        final Command.Write reject =
                new Command.Write(
                        "reject",
                        TrackerBoards.ISSUE_ID,
                        new Writes(
                                Map.of(TrackerBoards.ISSUE_ID, "Rejected"),
                                Map.of(),
                                Map.of(),
                                Map.of(),
                                Map.of(
                                        TrackerBoards.ISSUE_ID,
                                        new Writes.Reason("Rejected", "Not needed")),
                                Map.of()),
                        Basis.none(),
                        Recheck.none());

        assertThatThrownBy(() -> save(reject))
                .as("the save whose comments could not be read")
                .isInstanceOfSatisfying(
                        StoreException.RateLimited.class,
                        refused ->
                                assertThat(refused.retryAfter())
                                        .as("the tracker's wait")
                                        .isEqualTo(Duration.ofSeconds(30)));
    }

    @Test
    void aWrittenMoveWhoseAnswerCannotBeLaidOnTheBoardIsStillToldWritten() {
        // Harm: the tracker wrote the move, but a fault of the planner's own after it tells the
        // save as refused, and the caller sends it, or a new issue, a second time.
        store.board();
        boards.executeAnswered.set(
                results -> {
                    store.retire();
                    return results;
                });

        final GroupWritten written = save(move(TrackerBoards.ISSUE_ID, "Backlog"));

        assertThat(written.commands())
                .as("what became of the move")
                .singleElement()
                .isInstanceOf(CommandWritten.Done.class);
        assertThat(written.board()).as("no board is answered").isNull();
    }

    @Test
    void aSaveDuringAWholeReadShowsAsSavedWhenTheReadLands() {
        // Harm: a whole read that began before a save lays the older issue over the saved one.
        store.board();
        final GroupWritten[] during = new GroupWritten[1];
        boards.afterWholeRead.set(() -> during[0] = save(move(TrackerBoards.ISSUE_ID, "Backlog")));

        final Board reloaded = store.refresh();

        assertThat(during[0]).as("the save during the read").isNotNull();
        for (final Board board : List.of(reloaded, store.board())) {
            assertThat(board.issue(TrackerBoards.ISSUE_ID).map(Issue::state))
                    .as("the saved move on the board")
                    .contains("Backlog");
            assertThat(board.faults())
                    .as("faults of the board")
                    .noneMatch(fault -> fault.startsWith(TrackerStore.UNREAD_SAVED));
        }
    }

    @Test
    void aCommentIsOneAddCommentInOneExecute() {
        // Harm: a comment costs reads, or goes through another path than the tracker's interface.
        store.board();
        boards.counting.reset();

        store.comment(TrackerBoards.ISSUE_ID, "A note.");

        assertThat(boards.counting.reads()).as("reads of the comment").isEmpty();
        assertThat(boards.counting.executes()).as("executes of the comment").hasSize(1);
        final List<Batch> batches = boards.counting.executes().getFirst();
        assertThat(batches).as("batches of the comment").hasSize(1);
        assertThat(batches.getFirst().commands())
                .as("commands of the batch")
                .singleElement()
                .isInstanceOf(org.fuin.porelo.issues.api.command.Command.AddComment.class);
        assertThat(boards.memory.read(new View.Comments(boards.issue)))
                .as("the comments at the tracker")
                .singleElement()
                .satisfies(
                        comment -> assertThat(comment.text()).as("its text").isEqualTo("A note."));
    }

    @Test
    void aStageResultIsOneExecuteAndItsMoveLandsOnTheBoardWithoutARead() {
        // Harm: a stage's result is written through another path than the tracker's interface,
        // or read back after its write.
        store.board();
        boards.counting.reset();

        final Board board =
                java.util.Objects.requireNonNull(save(ready(TrackerBoards.ISSUE_ID)).board());

        assertThat(boards.counting.reads()).as("reads of the result").isEmpty();
        assertThat(boards.counting.executes()).as("executes of the result").hasSize(1);
        assertThat(board.issue(TrackerBoards.ISSUE_ID).map(Issue::state))
                .as("the issue on the board answered")
                .contains("Backlog");
        assertThat(column(boards.issue)).as("the issue at the tracker").isEqualTo("Backlog");
    }

    /** A readiness check's result that the issue named is ready. */
    private static Command ready(final String id) {
        return result(id, null, null);
    }

    private static Command result(
            final String id,
            final @org.jspecify.annotations.Nullable String reason,
            final org.fuin.porelo.planner.store.@org.jspecify.annotations.Nullable StageEntry
                    stage) {
        return new Command.SaveResult(
                "result-" + id,
                id,
                new StageResult(
                        StageResult.Kind.READINESS,
                        List.of(),
                        List.of(new StageResult.Verdict(id, "Idea", "Backlog", reason))),
                stage,
                Basis.none(),
                Recheck.none());
    }

    @Test
    void aResultSentAgainWritesItsCommentsOnce() {
        // Harm: a result sent again after its answer was lost posts its stage twice and says
        // twice why the issue is not ready.
        store.board();
        final Command result =
                result(
                        TrackerBoards.ISSUE_ID,
                        "It names no plan",
                        new org.fuin.porelo.planner.store.StageEntry(
                                "k1", "plan", "ok", "agent", null, null, 12.5, 0, Map.of()));
        boards.executeAnswered.set(
                results -> {
                    throw new TrackerException(new Failure.Unreachable("The answer was lost."));
                });
        assertThat(save(result).commands())
                .as("the try whose answer is lost")
                .singleElement()
                .isInstanceOf(CommandWritten.Unknown.class);
        final var comments = boards.memory.read(new View.Comments(boards.issue));
        assertThat(comments).as("the comments the tracker wrote").isNotEmpty();
        final var fields =
                boards.memory
                        .read(new View.Issues(boards.issue))
                        .issue(boards.issue)
                        .orElseThrow()
                        .fields();
        store.refreshItem(TrackerBoards.ISSUE_ID);

        assertThat(save(result).commands())
                .as("the result sent again")
                .singleElement()
                .isInstanceOf(CommandWritten.Unchanged.class);

        assertThat(boards.memory.read(new View.Comments(boards.issue)))
                .as("the comments, each once")
                .isEqualTo(comments);
        assertThat(
                        boards.memory
                                .read(new View.Issues(boards.issue))
                                .issue(boards.issue)
                                .orElseThrow()
                                .fields())
                .as("the fields, as the first try left them")
                .isEqualTo(fields);
    }

    /** Answers the second batch of the next execute, which is not sent, as given. */
    private void secondBatchAnswers(
            final java.util.function.Function<BatchResult, BatchResult> answer) {
        boards.executeSends.set(1);
        boards.executeAnswered.set(
                results -> List.of(results.getFirst(), answer.apply(results.get(1))));
    }

    @Test
    void aStageResultJudgedBeforeAPersonsEditIsRefusedAsChangedAndWritesNothing() {
        // Harm: a result worked out on the issue before an edit is written over what the person
        // made of it, and nobody is told.
        final Basis judged = Basis.of(store.board());
        boards.memory.asPerson(boards.issue, entry -> entry.title = "A title a person gave");
        store.refreshItem(TrackerBoards.ISSUE_ID);
        boards.counting.reset();
        final Command.SaveResult now = (Command.SaveResult) ready(TrackerBoards.ISSUE_ID);

        final GroupWritten written =
                save(
                        new Command.SaveResult(
                                now.id(), now.issue(), now.result(), null, judged, now.recheck()));

        assertThat(written.commands())
                .as("the result judged on the older issue")
                .singleElement()
                .satisfies(each -> assertThat(each.stands()).as("written").isFalse())
                .satisfiesAnyOf(
                        each -> assertThat(each).isInstanceOf(CommandWritten.Conflict.class),
                        each ->
                                assertThat(((CommandWritten.Failed) each).why())
                                        .isInstanceOf(StoreException.Changed.class));
        assertThat(boards.counting.executes()).as("writes sent").isEmpty();
        assertThat(column(boards.issue)).as("the issue at the tracker").isEqualTo("Idea");
        assertThat(boards.memory.copyOf(boards.issue).title)
                .as("the person's title")
                .isEqualTo("A title a person gave");
    }

    @Test
    void aStageResultWhoseAnswerIsLostMayStandAndIsResumedWithoutAWrite() {
        // Harm: a result the tracker wrote is told as surely unsent, or the next hand-in of it
        // writes it a second time.
        store.board();
        boards.executeAnswered.set(
                results -> {
                    throw new TrackerException(new Failure.Unreachable("The answer was lost."));
                });
        assertThat(save(ready(TrackerBoards.ISSUE_ID)).commands())
                .as("the result whose answer is lost")
                .singleElement()
                .isInstanceOfSatisfying(
                        CommandWritten.Unknown.class,
                        unknown ->
                                assertThat(unknown.why())
                                        .as("why")
                                        .isInstanceOf(StoreException.PartlySaved.class)
                                        .hasCauseInstanceOf(StoreException.Unreachable.class));
        store.refreshItem(TrackerBoards.ISSUE_ID);
        boards.counting.reset();

        assertThat(save(ready(TrackerBoards.ISSUE_ID)).commands())
                .as("the result sent again")
                .singleElement()
                .isInstanceOf(CommandWritten.Unchanged.class);

        assertThat(boards.counting.executes()).as("executes of the resumed result").isEmpty();
        assertThat(store.board().issue(TrackerBoards.ISSUE_ID).map(Issue::state))
                .as("the issue on the board")
                .contains("Backlog");
    }

    @Test
    void aStageResultARateLimitCutShortTellsWhichIssueStandsAndItsRestIsWrittenLater() {
        // Harm: a result of two issues of which one is written is told as wholly refused, which
        // refuses it for good, or as wholly unsent, so the written issue refuses the next try.
        final IssueRef other = boards.memory.seed("The other issue", "Idea");
        boards.clock = now::get;
        store.board();
        final Command[] result = {ready(TrackerBoards.ISSUE_ID), ready(idOf(other))};
        secondBatchAnswers(
                unsent ->
                        new BatchResult.NotWritten(
                                unsent.batch(),
                                null,
                                new Failure.RateLimited(Duration.ofSeconds(30), "Too many.")));

        assertThat(save(result).commands())
                .as("one issue written, the other not sent")
                .satisfiesExactly(
                        first -> assertThat(first).isInstanceOf(CommandWritten.Done.class),
                        second -> assertThat(second).isInstanceOf(CommandWritten.NotSent.class));
        assertThat(column(boards.issue)).as("the issue written").isEqualTo("Backlog");
        assertThat(column(other)).as("the issue not sent").isEqualTo("Idea");

        now.set(now.get().plusSeconds(30));
        save(result);

        assertThat(column(other)).as("the rest, written later").isEqualTo("Backlog");
    }

    @Test
    void aStageResultWhoseAccessEndsAfterOneIssueTellsItAndItsRestIsWrittenLater() {
        // Harm: told as refused before writing, or as unreadable once the board is dropped, so the
        // issue written makes the next hand-in be refused for good.
        for (final boolean namesTheCommand : List.of(true, false)) {
            final TrackerBoards own = new TrackerBoards();
            final PlanningStore opened = own.store();
            final IssueRef other = own.memory.seed("The other issue", "Idea");
            opened.board();
            final List<Command> result = List.of(ready(TrackerBoards.ISSUE_ID), ready(idOf(other)));
            own.executeSends.set(1);
            own.executeAnswered.set(
                    results ->
                            List.of(
                                    results.getFirst(),
                                    new BatchResult.NotWritten(
                                            results.get(1).batch(),
                                            namesTheCommand
                                                    ? new org.fuin.porelo.issues.api.model
                                                            .CommandId("stage-move")
                                                    : null,
                                            new Failure.CredentialRefused("No access."))));

            assertThat(
                            opened.write(opened.judgment(new CommandGroup("group", result)), result)
                                    .commands())
                    .as("one issue written, the refusal names a command: %s", namesTheCommand)
                    .satisfiesExactly(
                            first -> assertThat(first).isInstanceOf(CommandWritten.Done.class),
                            second -> {
                                if (namesTheCommand) {
                                    assertThat(second)
                                            .isInstanceOfSatisfying(
                                                    CommandWritten.Failed.class,
                                                    failed ->
                                                            assertThat(failed.why())
                                                                    .isInstanceOf(
                                                                            StoreException
                                                                                    .NoForgeAccess
                                                                                    .class));
                                } else {
                                    assertThat(second).isInstanceOf(CommandWritten.NotSent.class);
                                }
                            });

            opened.board();
            opened.write(opened.judgment(new CommandGroup("group", result)), result);

            assertThat(opened.board().issue(idOf(other)).map(Issue::state))
                    .as("the rest, written once the access is back")
                    .contains("Backlog");
        }
    }

    @Test
    void aStageResultThatMeetsAChangedIssueBesideAWrittenOneTellsBoth() {
        // Harm: told as changed alone, which says nothing was written, though one issue moved.
        final IssueRef other = boards.memory.seed("The other issue", "Idea");
        store.board();
        secondBatchAnswers(unsent -> new BatchResult.Conflict(unsent.batch(), Map.of(), List.of()));

        assertThat(save(ready(TrackerBoards.ISSUE_ID), ready(idOf(other))).commands())
                .as("one issue written, the other changed")
                .satisfiesExactly(
                        first -> assertThat(first).isInstanceOf(CommandWritten.Done.class),
                        second -> assertThat(second).isNotInstanceOf(CommandWritten.Done.class));
    }

    @Test
    void aStoreTheInterfaceOpenerOpensWritesAMoveInOneExecute() {
        // Harm: the opener's store still needs an issues service to write, so a store opened on
        // the interface alone refuses every save.
        final PlanningStore opened = boards.storeThroughInterface();
        opened.board();
        boards.counting.reset();
        final List<Command> commands = List.of(move(TrackerBoards.ISSUE_ID, "Backlog"));

        final GroupWritten written =
                opened.write(opened.judgment(new CommandGroup("group", commands)), commands);

        assertThat(written.commands())
                .as("what became of the move")
                .singleElement()
                .isInstanceOf(CommandWritten.Done.class);
        assertThat(boards.counting.executes()).as("executes of the save").hasSize(1);
        assertThat(column(boards.issue)).as("the issue at the tracker").isEqualTo("Backlog");
    }
}
