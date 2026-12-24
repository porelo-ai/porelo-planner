package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.issues.api.Failure;
import org.fuin.porelo.issues.api.TrackerException;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.command.Command;
import org.fuin.porelo.issues.api.command.CommandResult;
import org.fuin.porelo.issues.api.command.Expectation;
import org.fuin.porelo.issues.api.command.Members;
import org.fuin.porelo.issues.api.command.Position;
import org.fuin.porelo.issues.api.model.BatchId;
import org.fuin.porelo.issues.api.model.Capability;
import org.fuin.porelo.issues.api.model.ChangeToken;
import org.fuin.porelo.issues.api.model.CommandId;
import org.fuin.porelo.issues.api.model.Issue;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.model.LocalId;
import org.fuin.porelo.issues.api.model.Part;
import org.fuin.porelo.issues.api.model.Version;
import org.fuin.porelo.issues.api.view.Related;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.TrackerLimits;
import org.junit.jupiter.api.Test;

/** The in-memory tracker answers what a real tracker's interface promises, and nothing more. */
class MemoryTrackerTest {

    private final MemoryTracker tracker = new MemoryTracker(List.of("Todo", "Doing", "Done"));

    private static Batch batch(final String id, final Command... commands) {
        return new Batch(new BatchId(id), List.of(commands));
    }

    private static Batch batch(
            final String id, final Expectation expectation, final Command... commands) {
        return new Batch(new BatchId(id), List.of(expectation), List.of(commands));
    }

    private static Command.MoveTo move(final String id, final IssueRef ref, final String column) {
        return new Command.MoveTo(new CommandId(id), ref, column);
    }

    private Issue read(final IssueRef ref) {
        return tracker.read(new View.Issues(ref)).issue(ref).orElseThrow();
    }

    // Harm: a batch whose expectation failed still writes, and overwrites what a person changed.
    @Test
    void aFailedExpectationWritesNothing() {
        final IssueRef ref = tracker.seed("Plan", "Todo");
        final Version seen = read(ref).version();
        tracker.asPerson(ref, entry -> entry.title = "Plan, as a person wrote it");

        final BatchResult result =
                tracker.execute(
                        batch(
                                "b1",
                                Expectation.unchanged(ref, seen),
                                new Command.SetBody(new CommandId("c1"), ref, "new body"),
                                move("c2", ref, "Doing")),
                        TrackerLimits.WRITE_WITHIN);

        assertThat(result).as("the expectation failed").isInstanceOf(BatchResult.Conflict.class);
        final Issue now = read(ref);
        assertThat(now.column()).as("the move of the batch was not written").isEqualTo("Todo");
        assertThat(now.body()).as("the body of the batch was not written").isEmpty();
        assertThat(now.title())
                .as("the person's change stands")
                .isEqualTo("Plan, as a person wrote it");
    }

    // Harm: a conflict does not say which part changed, so the caller cannot tell a harmless
    // change from a harmful one.
    @Test
    void aBatchWhoseExpectationNamesAChangedPartAnswersConflictNamingThatPart() {
        final IssueRef ref = tracker.seed("Plan", "Todo");
        final Version seen = read(ref).version();
        tracker.asPerson(ref, entry -> entry.title = "Renamed");

        final BatchResult result =
                tracker.execute(
                        batch(
                                "b1",
                                Expectation.unchanged(ref, seen, Part.Own.TITLE, Part.Own.COLUMN),
                                move("c1", ref, "Doing")),
                        TrackerLimits.WRITE_WITHIN);

        assertThat(result)
                .as("the named title changed, so the batch conflicts naming it alone")
                .isInstanceOfSatisfying(
                        BatchResult.Conflict.class,
                        conflict -> {
                            assertThat(conflict.batch())
                                    .as("its batch")
                                    .isEqualTo(new BatchId("b1"));
                            assertThat(conflict.changed())
                                    .as("the issue with the title alone")
                                    .isEqualTo(Map.of(ref, Set.of(Part.Own.TITLE)));
                            assertThat(conflict.issues())
                                    .as("the issue as it stands now")
                                    .extracting(Issue::title)
                                    .containsExactly("Renamed");
                        });
        assertThat(read(ref).column()).as("nothing was written").isEqualTo("Todo");
    }

    // Harm: every change by a person blocks the planner's write, though it touched nothing the
    // write depends on.
    @Test
    void aChangeToAPartTheExpectationDoesNotNamePasses() {
        final IssueRef ref = tracker.seed("Plan", "Todo");
        final Version seen = read(ref).version();
        tracker.asPerson(ref, entry -> entry.body = "a person's note");

        final BatchResult result =
                tracker.execute(
                        batch(
                                "b1",
                                Expectation.unchanged(ref, seen, Part.Own.COLUMN),
                                move("c1", ref, "Doing")),
                        TrackerLimits.WRITE_WITHIN);

        assertThat(result)
                .as("the column stood as read")
                .isInstanceOfSatisfying(
                        BatchResult.Written.class,
                        written -> assertThat(written.whole()).as("the move was done").isTrue());
        assertThat(read(ref).column()).as("the move was written").isEqualTo("Doing");
        assertThat(read(ref).body()).as("the person's note stands").isEqualTo("a person's note");
    }

    // Harm: an expectation is compared after the batch's first write, so a batch that moves and
    // then sets a field conflicts with itself.
    @Test
    void anExpectationIsComparedBeforeTheFirstWriteOfItsBatch() {
        final IssueRef ref = tracker.seed("Plan", "Todo");
        final Version seen = read(ref).version();

        final BatchResult result =
                tracker.execute(
                        batch(
                                "b1",
                                Expectation.unchanged(ref, seen),
                                new Command.SetTitle(new CommandId("c1"), ref, "Plan 2"),
                                move("c2", ref, "Doing")),
                        TrackerLimits.WRITE_WITHIN);

        assertThat(result)
                .as("both commands are written")
                .isInstanceOfSatisfying(
                        BatchResult.Written.class,
                        written -> assertThat(written.whole()).as("all done").isTrue());
        assertThat(read(ref).column()).as("the second command was written").isEqualTo("Doing");
    }

    // Harm: one conflicting batch of a call drags the independent batches of that call down.
    @Test
    void batchesOfOneCallAreIndependent() {
        final IssueRef first = tracker.seed("First", "Todo");
        final IssueRef second = tracker.seed("Second", "Todo");
        final Version seen = read(first).version();
        tracker.asPerson(first, entry -> entry.title = "First, renamed");

        final List<BatchResult> results =
                tracker.execute(
                        List.of(
                                batch(
                                        "b1",
                                        Expectation.unchanged(first, seen),
                                        move("c1", first, "Doing")),
                                batch("b2", move("c2", second, "Doing"))),
                        TrackerLimits.WRITE_WITHIN);

        assertThat(results)
                .as("one result per batch, in order")
                .extracting(BatchResult::batch)
                .containsExactly(new BatchId("b1"), new BatchId("b2"));
        assertThat(results.get(0))
                .as("the first conflicts")
                .isInstanceOf(BatchResult.Conflict.class);
        assertThat(results.get(1))
                .as("the second is written")
                .isInstanceOf(BatchResult.Written.class);
        assertThat(read(second).column()).as("the second was moved").isEqualTo("Doing");
    }

    // Harm: a command the memory tracker cannot do throws, so a test that reaches it dies instead
    // of seeing the failure a real tracker would answer.
    @Test
    void aCommandTheMemoryTrackerCannotDoAnswersNotSupportedAndNeverThrows() {
        final IssueRef ref = tracker.seed("Plan", "Todo");

        final BatchResult result =
                tracker.execute(
                        batch(
                                "b1",
                                new Command.Rank(new CommandId("c1"), ref, new Position.First())),
                        TrackerLimits.WRITE_WITHIN);

        assertThat(result)
                .as("the rank is no command of the memory tracker")
                .isInstanceOfSatisfying(
                        BatchResult.NotWritten.class,
                        notWritten ->
                                assertThat(notWritten.why())
                                        .as("not supported")
                                        .isInstanceOf(Failure.NotSupported.class));
    }

    // Harm: a command on an issue the board does not hold writes to nothing and says Done.
    @Test
    void aCommandOnAnUnknownIssueFailsNotFound() {
        final BatchResult result =
                tracker.execute(
                        batch("b1", move("c1", new IssueRef("nowhere#1"), "Doing")),
                        TrackerLimits.WRITE_WITHIN);

        assertThat(result)
                .as("a missing issue is found while writing, so the batch answers Written")
                .isInstanceOfSatisfying(
                        BatchResult.Written.class,
                        written ->
                                assertThat(written.commands())
                                        .as("the command failed, not found")
                                        .singleElement()
                                        .isInstanceOfSatisfying(
                                                CommandResult.Failed.class,
                                                failed ->
                                                        assertThat(failed.why())
                                                                .as("not found")
                                                                .isInstanceOf(
                                                                        Failure.NotFound.class)));
    }

    // Harm: a failure found while writing takes back the commands written before it, or sends
    // those after it, so the tracker answers what no real tracker does and the planner's mapping
    // of a half-written batch is never tested.
    @Test
    void aFailureFoundWhileWritingKeepsTheCommandsBeforeItAndSendsNoneAfterIt() {
        final IssueRef ref = tracker.seed("Plan", "Todo");
        final IssueRef other = tracker.seed("Other", "Todo");

        final BatchResult result =
                tracker.execute(
                        batch(
                                "b1",
                                move("c1", ref, "Doing"),
                                move("c2", new IssueRef("nowhere#1"), "Doing"),
                                move("c3", other, "Doing")),
                        TrackerLimits.WRITE_WITHIN);

        assertThat(read(ref).column())
                .as("the command before the failure stands, never rolled back")
                .isEqualTo("Doing");
        assertThat(read(other).column())
                .as("the command after the failure is never sent")
                .isEqualTo("Todo");
        assertThat(result)
                .as("the batch's answer")
                .isInstanceOfSatisfying(
                        BatchResult.Written.class,
                        written ->
                                assertThat(
                                                written.commands().stream()
                                                        .<Class<?>>map(each -> each.getClass())
                                                        .toList())
                                        .as("Done, Failed, NotSent in the batch's order")
                                        .containsExactly(
                                                CommandResult.Done.class,
                                                CommandResult.Failed.class,
                                                CommandResult.NotSent.class));
    }

    // Harm: the change check reports the whole board again, or misses the person's change.
    @Test
    void changedSinceAfterAPersonsChangeAnswersThatIssueAloneAndTheTokenAfterItNothing() {
        final IssueRef changed = tracker.seed("Changed", "Todo");
        tracker.seed("Untouched", "Todo");
        final ChangeToken token = tracker.read(new View.WholeBoard()).token();
        tracker.asPerson(changed, entry -> entry.title = "Changed by a person");

        final var changes = tracker.read(new View.ChangedSince(token));

        assertThat(changes.changed())
                .as("the changed issue alone")
                .extracting(Issue::ref)
                .containsExactly(changed);
        assertThat(changes.gone()).as("none is gone").isEmpty();
        assertThat(changes.whole()).as("it is no whole answer").isFalse();
        assertThat(tracker.read(new View.ChangedSince(changes.token())).none())
                .as("the token after it answers nothing changed")
                .isTrue();
    }

    // Harm: the planner's own write is missed by the change check, so the screen never shows it.
    @Test
    void aWriteOfTheCallerMovesTheChangeLogOnToo() {
        final IssueRef ref = tracker.seed("Plan", "Todo");
        final ChangeToken token = tracker.read(new View.WholeBoard()).token();

        tracker.execute(batch("b1", move("c1", ref, "Doing")), TrackerLimits.WRITE_WITHIN);

        assertThat(tracker.read(new View.ChangedSince(token)).changed())
                .as("the written issue is reported")
                .extracting(Issue::ref)
                .containsExactly(ref);
    }

    // Harm: a token the tracker cannot judge is answered as "nothing changed", and the screen
    // keeps a stale board.
    @Test
    void anUnknownOrTooOldTokenAnswersWhole() {
        final IssueRef ref = tracker.seed("Plan", "Todo");
        final ChangeToken old = tracker.read(new View.WholeBoard()).token();
        tracker.asPerson(ref, entry -> entry.title = "Later");
        tracker.forgetChangesBefore();

        assertThat(tracker.read(new View.ChangedSince(new ChangeToken("never-given"))).whole())
                .as("an unknown token")
                .isTrue();
        assertThat(tracker.read(new View.ChangedSince(old)).whole())
                .as("a token older than the log")
                .isTrue();
    }

    // Harm: an unknown reference fails the whole read, so one stale name hides every other issue.
    @Test
    void anUnknownReferenceInIssuesLandsInMissing() {
        final IssueRef known = tracker.seed("Plan", "Todo");
        final IssueRef unknown = new IssueRef("nowhere#9");

        final var set = tracker.read(new View.Issues(known, unknown));

        assertThat(set.missing()).as("the unknown one is missing").containsExactly(unknown);
        assertThat(set.issues().keySet()).as("the known one is read").containsExactly(known);
    }

    // Harm: the issues around an issue are not read when asked for, so a rule judges a blocker
    // or a parent it never saw.
    @Test
    void issuesAnswersParentChildrenSiblingsAndBlockersAsRelatedAsks() {
        final IssueRef parent = tracker.seed("Parent", "Todo");
        final IssueRef one = tracker.seed("One", "Todo");
        final IssueRef two = tracker.seed("Two", "Todo");
        final IssueRef blocker = tracker.seed("Blocker", "Todo");
        final IssueRef sub = tracker.seed("Sub", "Todo");
        tracker.execute(
                batch(
                        "b1",
                        new Command.SetParent(new CommandId("c1"), one, parent),
                        new Command.SetParent(new CommandId("c2"), two, parent),
                        new Command.SetParent(new CommandId("c3"), sub, one),
                        new Command.SetBlockers(new CommandId("c4"), one, Members.add(blocker))),
                TrackerLimits.WRITE_WITHIN);

        assertThat(tracker.read(new View.Issues(List.of(one), Set.of())).issues().keySet())
                .as("without Related only the named issue")
                .containsExactly(one);
        assertThat(
                        tracker.read(
                                        new View.Issues(
                                                List.of(one),
                                                Set.of(
                                                        Related.PARENT,
                                                        Related.CHILDREN,
                                                        Related.SIBLINGS,
                                                        Related.BLOCKERS)))
                                .issues()
                                .keySet())
                .as("the issue, its parent, child, sibling and blocker")
                .containsExactlyInAnyOrder(one, parent, sub, two, blocker);
        assertThat(
                        tracker.read(new View.Issues(List.of(one), Set.of(Related.SIBLINGS)))
                                .issues()
                                .keySet())
                .as("siblings alone")
                .containsExactlyInAnyOrder(one, two);
    }

    // Harm: a version that does not differ per part makes every expectation all or nothing, and
    // two views of one issue disagree about what the caller saw.
    @Test
    void theSameIssueHasTheSameVersionWhicheverViewReadItAndAChangeMovesIt() {
        final IssueRef ref = tracker.seed("Plan", "Todo");

        final Issue byName = read(ref);
        final Issue byBoard = tracker.read(new View.WholeBoard()).issues().getFirst();
        tracker.asPerson(ref, entry -> entry.body = "more");

        assertThat(byBoard.version()).as("the board's version").isEqualTo(byName.version());
        assertThat(read(ref).version()).as("a change moves it").isNotEqualTo(byName.version());
    }

    // Harm: a created issue lands on the board without being put there, or its local id is lost.
    @Test
    void anIssueCreatedOnALocalIdIsUnlistedUntilItIsPutOnTheBoard() {
        final LocalId local = new LocalId("new");

        final BatchResult result =
                tracker.execute(
                        batch(
                                "b1",
                                new Command.CreateIssue(
                                        new CommandId("c1"),
                                        local,
                                        tracker.scope(),
                                        "Made",
                                        "text",
                                        null),
                                new Command.AddComment(new CommandId("c2"), local, "first")),
                        TrackerLimits.WRITE_WITHIN);

        final var written = (BatchResult.Written) result;
        final IssueRef made = written.created().get(local);
        assertThat(made).as("the local id names the issue made").isNotNull();
        assertThat(tracker.read(new View.Unlisted()).issues())
                .as("it is unlisted")
                .extracting(Issue::ref)
                .containsExactly(made);
        assertThat(tracker.read(new View.WholeBoard()).issues())
                .as("and not on the board")
                .noneMatch(Issue::onBoard);
        assertThat(tracker.read(new View.Comments(made)))
                .as("its comment is kept")
                .extracting(comment -> comment.text())
                .containsExactly("first");

        tracker.execute(
                batch("b2", new Command.PutOnBoard(new CommandId("c3"), made)),
                TrackerLimits.WRITE_WITHIN);

        assertThat(tracker.read(new View.WholeBoard()).issues())
                .as("put on the board")
                .filteredOn(Issue::onBoard)
                .extracting(Issue::ref)
                .containsExactly(made);
        assertThat(tracker.read(new View.Unlisted()).issues()).as("no longer unlisted").isEmpty();
    }

    // Harm: the tracker answers a close and a reopen alike, so a test of a state change that
    // follows an issue's openness proves nothing.
    @Test
    void closeAndReopenChangeTheIssuesOpenness() {
        final IssueRef ref = tracker.seed("Plan", "Todo");

        tracker.execute(
                batch(
                        "b1",
                        new Command.Close(
                                new CommandId("c1"),
                                ref,
                                org.fuin.porelo.issues.api.model.CloseReason.COMPLETED)),
                TrackerLimits.WRITE_WITHIN);
        final Issue closed = read(ref);
        tracker.execute(
                batch("b2", new Command.Reopen(new CommandId("c2"), ref)),
                TrackerLimits.WRITE_WITHIN);

        assertThat(closed.open()).as("closed").isFalse();
        assertThat(closed.closeReason()).as("with its reason").isNotNull();
        assertThat(read(ref).open()).as("reopened").isTrue();
        assertThat(read(ref).closeReason()).as("with no reason").isNull();
    }

    // Harm: a setup of a failure by a test is spent on the wrong call or never, so a test of the
    // failure path passes over the happy path.
    @Test
    void aFailureSetUpFailsTheNextReadOnceAndTheNextExecuteOnce() {
        final IssueRef ref = tracker.seed("Plan", "Todo");
        final Failure unreachable = new Failure.Unreachable("down");

        tracker.failNextRead(unreachable);
        assertThatThrownBy(() -> tracker.read(new View.BoardSchema()))
                .as("the next read fails")
                .isInstanceOfSatisfying(
                        TrackerException.class,
                        e -> assertThat(e.failure()).as("with the failure").isEqualTo(unreachable));
        assertThat(tracker.read(new View.BoardSchema()).offers(Capability.UNLISTED))
                .as("the read after it is served")
                .isTrue();

        tracker.failNextExecute(unreachable);
        final BatchResult failed =
                tracker.execute(batch("b1", move("c1", ref, "Doing")), TrackerLimits.WRITE_WITHIN);
        assertThat(failed)
                .as("the next execute answers not written, and throws nothing")
                .isEqualTo(new BatchResult.NotWritten(new BatchId("b1"), null, unreachable));
        assertThat(read(ref).column()).as("nothing was written").isEqualTo("Todo");
        assertThat(
                        tracker.execute(
                                batch("b2", move("c2", ref, "Doing")), TrackerLimits.WRITE_WITHIN))
                .as("the execute after it is carried out")
                .isInstanceOf(BatchResult.Written.class);
    }

    @Test
    void twoValuesWhoseShortHashesCollideGiveTwoVersions() {
        // Harm: two titles with the same 32-bit hash give one version, so an expectation passes
        // over a person's change and the planner writes over it.
        final IssueRef ref = tracker.seed("Aa", "Todo");
        final Version before = read(ref).version();

        tracker.asPerson(ref, entry -> entry.title = "BB");

        assertThat(read(ref).version())
                .as("the version after a change to a title of the same short hash")
                .isNotEqualTo(before);
    }

    @Test
    void aBatchWithACommandThatCannotBeCarriedOutWritesNothingOfIt() {
        // Harm: the commands before one the tracker cannot carry out are written, so half a
        // change stands at the tracker though the batch's check should have refused it whole.
        final IssueRef ref = tracker.seed("Plan", "Todo");

        final BatchResult result =
                tracker.execute(
                        batch("b1", move("c1", ref, "Doing"), move("c2", ref, "Nowhere")),
                        TrackerLimits.WRITE_WITHIN);

        assertThat(read(ref).column()).as("the column after the batch").isEqualTo("Todo");
        assertThat(result)
                .as("the batch's answer")
                .isInstanceOfSatisfying(
                        BatchResult.NotWritten.class,
                        notWritten ->
                                assertThat(notWritten.command())
                                        .as("the command at fault")
                                        .isEqualTo(new CommandId("c2")));
    }

    @Test
    void settingChildrenAfterAPersonRemovedAnOldChildDropsItWithoutFailing() {
        // Harm: a story whose old issue a person deleted can never have its issues set again: the
        // write dies with an exception instead of an answer.
        final IssueRef story = tracker.seed("Story", "Todo");
        final IssueRef kept = tracker.seed("Kept", "Todo");
        final IssueRef removed = tracker.seed("Removed", "Todo");
        tracker.execute(
                batch(
                        "b0",
                        new Command.SetChildren(
                                new CommandId("c0"),
                                story,
                                new Members.Exactly<>(List.of(kept, removed)))),
                TrackerLimits.WRITE_WITHIN);
        tracker.asPersonRemoves(removed);

        final Throwable thrown =
                org.assertj.core.api.Assertions.catchThrowable(
                        () ->
                                tracker.execute(
                                        batch(
                                                "b1",
                                                new Command.SetChildren(
                                                        new CommandId("c1"),
                                                        story,
                                                        new Members.Exactly<>(List.of(kept)))),
                                        TrackerLimits.WRITE_WITHIN));

        assertThat(thrown).as("what setting the children threw").isNull();
        assertThat(read(story).children()).as("the story's issues").containsExactly(kept);
    }

    @Test
    void changedSinceAnswersEveryIssueOfTheWholePictureAndOneThatLeftItAsGone() {
        // Harm: the change check leaves out an open issue off the board or one that left the
        // board, so a poll never learns of either, or names a closed issue nothing shows.
        final IssueRef on = tracker.seed("On the board", "Todo");
        final IssueRef off = tracker.seed("Off the board", null);
        final IssueRef leaving = tracker.seed("Leaving the board", "Todo");
        final IssueRef closing = tracker.seed("Closed off the board", null);
        final ChangeToken token = tracker.read(new View.WholeBoard()).token();
        tracker.asPerson(on, entry -> entry.title = "Changed on the board");
        tracker.asPerson(off, entry -> entry.title = "Changed off the board");
        tracker.asPerson(
                leaving,
                entry -> {
                    entry.onBoard = false;
                    entry.column = null;
                    entry.open = false;
                });
        tracker.asPerson(closing, entry -> entry.open = false);

        final var changes = tracker.read(new View.ChangedSince(token));

        assertThat(changes.changed())
                .as("the issues changed that the whole picture names")
                .extracting(Issue::ref)
                .containsExactly(on, off);
        assertThat(changes.gone())
                .as("the issues that left the whole picture")
                .containsExactlyInAnyOrder(leaving, closing);
    }

    @Test
    void theWholeBoardNamesItsItemsTheOpenIssuesOffItAndTheBlockersOffIt() {
        // Harm: a reader over the double never sees an open issue or a blocker off the board in
        // the whole picture, so it reads them by name where the real tracker answers them whole.
        final IssueRef item = tracker.seed("On the board", "Todo");
        final IssueRef open = tracker.seed("Open off the board", null);
        final IssueRef blocker = tracker.seed("Closed blocker off the board", null);
        final IssueRef closed = tracker.seed("Closed off the board", null);
        tracker.asPerson(blocker, entry -> entry.open = false);
        tracker.asPerson(closed, entry -> entry.open = false);
        tracker.asPerson(item, entry -> entry.blockedBy = new ArrayList<>(List.of(blocker)));

        assertThat(tracker.read(new View.WholeBoard()).issues())
                .as("the whole picture")
                .extracting(Issue::ref)
                .containsExactly(item, open, blocker);
    }
}
