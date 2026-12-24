package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.fuin.porelo.issues.api.TrackerException;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.command.Command;
import org.fuin.porelo.issues.api.command.CommandResult;
import org.fuin.porelo.issues.api.command.Expectation;
import org.fuin.porelo.issues.api.command.Members;
import org.fuin.porelo.issues.api.model.BatchId;
import org.fuin.porelo.issues.api.model.ChangeToken;
import org.fuin.porelo.issues.api.model.CommandId;
import org.fuin.porelo.issues.api.model.Issue;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.model.Label;
import org.fuin.porelo.issues.api.model.LabelEdit;
import org.fuin.porelo.issues.api.model.LocalId;
import org.fuin.porelo.issues.api.model.ScopeRef;
import org.fuin.porelo.issues.api.view.BoardContent;
import org.fuin.porelo.issues.api.view.Changes;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.TopicLabels;
import org.fuin.porelo.planner.store.TrackerLimits;
import org.junit.jupiter.api.Test;

/** The app tests' stand-in tracker behind the issues interface, over its seeding API. */
class StandInTrackerTest {

    private static final String REPOSITORY = "example-app";

    private final VirtualClock clock = new VirtualClock();

    private final AtomicBoolean locked = new AtomicBoolean();

    private final StandInTracker tracker =
            new StandInTracker(clock, StandInBoard.WORKFLOW.states(), locked::get);

    private static Batch batch(final Command... commands) {
        return new Batch(new BatchId("b"), List.of(commands));
    }

    private static CommandId id(final String value) {
        return new CommandId(value);
    }

    private Issue byName(final StandInTracker.Held held) {
        final IssueRef ref = new IssueRef(held.reference());
        return tracker.read(new View.Issues(ref)).issue(ref).orElseThrow();
    }

    @Test
    void aWriteChangesWhatTheNextReadAnswers() {
        // Harm: a stand-in whose reads answer the project as seeded, whatever was written, so a
        // test passes over a save that wrote nothing.
        final StandInTracker.Held held = tracker.add(REPOSITORY, null, "Backlog");
        final IssueRef ref = new IssueRef(held.reference());

        final BatchResult result =
                tracker.execute(
                        new Batch(
                                new BatchId("b"),
                                List.of(Expectation.unchanged(ref, byName(held).version())),
                                List.of(
                                        new Command.MoveTo(id("m"), ref, "Building"),
                                        new Command.SetTitle(id("t"), ref, "Written"))),
                        TrackerLimits.WRITE_WITHIN);

        assertThat(result).as("the batch's result").isInstanceOf(BatchResult.Written.class);
        assertThat(((BatchResult.Written) result).whole()).as("every command stands").isTrue();
        assertThat(byName(held).column()).as("the column read next").isEqualTo("Building");
        assertThat(held.at("Building")).as("the column as the test sees it").isTrue();
        assertThat(held.title()).as("the title as the test sees it").isEqualTo("Written");
    }

    @Test
    void eachReadIsNotedByItsViewAndEachExecuteWithItsBatchesAndTheLock() {
        // Harm: the write-path counts cannot tell a read from a write, which view was read, or a
        // write made while the work record was locked, so a costlier path passes unseen.
        final StandInTracker.Held held = tracker.add(REPOSITORY, null, "Backlog");
        tracker.take();

        tracker.read(new View.WholeBoard());
        locked.set(true);
        tracker.execute(
                batch(new Command.SetBody(id("b"), new IssueRef(held.reference()), "A text.")),
                TrackerLimits.WRITE_WITHIN);

        assertThat(tracker.take())
                .as("the requests noted, in their order")
                .extracting(
                        StandInTracker.Request::kind,
                        StandInTracker.Request::write,
                        StandInTracker.Request::locked)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("WholeBoard", false, false),
                        org.assertj.core.groups.Tuple.tuple(StandInTracker.EXECUTE, true, true));
        assertThat(tracker.takeSpent())
                .as("the time each kind took on the clock")
                .containsOnlyKeys("WholeBoard", StandInTracker.EXECUTE)
                .allSatisfy((kind, sum) -> assertThat(sum[0]).as(kind).isEqualTo(1));
    }

    @Test
    void aBatchWithACommandThatCannotBeCarriedOutIsCheckedWholeAndNothingIsWritten() {
        // Harm: a batch whose later command could never be carried out leaves its first written,
        // so a test sees a half save the interface promises never to make.
        final StandInTracker.Held held = tracker.add(REPOSITORY, null, "Backlog");
        final IssueRef ref = new IssueRef(held.reference());

        final BatchResult result =
                tracker.execute(
                        batch(
                                new Command.SetTitle(id("t"), ref, "Half"),
                                new Command.MoveTo(id("m"), ref, "No such column")),
                        TrackerLimits.WRITE_WITHIN);

        assertThat(result)
                .as("the batch's result")
                .isInstanceOfSatisfying(
                        BatchResult.NotWritten.class,
                        none ->
                                assertThat(none.command())
                                        .as("the command at fault")
                                        .isEqualTo(id("m")));
        assertThat(held.title()).as("the title of a batch not written").isEqualTo("An item");
    }

    @Test
    void aFailureFoundWhileWritingLeavesTheCommandsBeforeItStandingAndSendsNoneAfterIt() {
        // Harm: a stand-in that rolls a batch back where a tracker cannot, so a test passes over a
        // save that does not handle the commands that stand before a failure.
        final StandInTracker.Held held = tracker.add(REPOSITORY, null, "Backlog");
        final IssueRef ref = new IssueRef(held.reference());

        final BatchResult result =
                tracker.execute(
                        batch(
                                new Command.SetTitle(id("t"), ref, "Written"),
                                new Command.SetParent(
                                        id("p"),
                                        ref,
                                        new IssueRef(StandInTracker.scope(REPOSITORY) + "#99")),
                                new Command.SetBody(id("b"), ref, "Never sent")),
                        TrackerLimits.WRITE_WITHIN);

        assertThat(result)
                .as("the batch's result")
                .isInstanceOfSatisfying(
                        BatchResult.Written.class,
                        written ->
                                assertThat(written.commands())
                                        .as("the first done, the second failed, the third unsent")
                                        .extracting(Object::getClass)
                                        .containsExactly(
                                                CommandResult.Done.class,
                                                CommandResult.Failed.class,
                                                CommandResult.NotSent.class));
        assertThat(held.title()).as("the first command stands").isEqualTo("Written");
        assertThat(held.body()).as("the third command is not written").isEmpty();
    }

    @Test
    void aCommandIsDoneWhenItChangesWhatIsHeldThoughTheHashesOfBothAreAlike() {
        // Harm: a write told as unchanged since the old and the new text share a hash code, so the
        // store keeps an issue as it was before a save that changed it.
        final StandInTracker.Held held = tracker.add(REPOSITORY, null, "Backlog");
        final IssueRef ref = new IssueRef(held.reference());
        tracker.execute(
                batch(new Command.SetTitle(id("a"), ref, "Aa")), TrackerLimits.WRITE_WITHIN);

        final BatchResult result =
                tracker.execute(
                        batch(new Command.SetTitle(id("b"), ref, "BB")),
                        TrackerLimits.WRITE_WITHIN);

        assertThat(((BatchResult.Written) result).commands())
                .as("\"Aa\" and \"BB\" share a hash code, yet the title changed")
                .containsExactly(new CommandResult.Done(id("b")));
    }

    @Test
    void aLabelDeletedOrRenamedLeavesNoIssueWithItsOldName() {
        // Harm: issues that keep a label their scope no longer holds, so a test of the labels'
        // correction reads a board no tracker would answer.
        final StandInTracker.Held held = tracker.add(REPOSITORY, null, "Backlog");
        final StandInTracker.Held other = tracker.add(REPOSITORY, null, "Backlog");
        final IssueRef ref = new IssueRef(held.reference());
        final IssueRef otherRef = new IssueRef(other.reference());
        final ScopeRef scope = new ScopeRef(StandInTracker.scope(REPOSITORY));
        tracker.execute(
                batch(
                        new Command.SetLabels(
                                id("l"), ref, new Members.Exactly<>(List.of("old", "gone"))),
                        new Command.SetLabels(
                                id("m"), otherRef, new Members.Exactly<>(List.of("old")))),
                TrackerLimits.WRITE_WITHIN);

        tracker.execute(
                batch(
                        new Command.UpdateLabel(
                                id("u"), scope, "old", new LabelEdit("new", null, null)),
                        new Command.DeleteLabel(id("d"), scope, "gone")),
                TrackerLimits.WRITE_WITHIN);

        assertThat(byName(held).labels())
                .as("the renamed label under its new name, the deleted one gone")
                .containsExactly("new");
        assertThat(byName(other).labels())
                .as("every issue that held the renamed label")
                .containsExactly("new");
    }

    @Test
    void aReadOfAScopesLabelsMakesNoListOfThem() {
        // Harm: a read that changes what the tracker holds, so the board's schema names a scope
        // only because a test looked at it.
        final ScopeRef scope = new ScopeRef(StandInTracker.scope("example-nowhere"));

        assertThat(tracker.read(new View.Labels(scope))).as("no labels").isEmpty();
        assertThat(tracker.read(new View.BoardSchema()).scopes())
                .as("the scopes after the read")
                .doesNotContain(scope);
    }

    @Test
    void anExpectationThatNoLongerStandsIsAConflictAndWritesNothing() {
        // Harm: a save judged on an issue a person changed since is written over their change.
        final StandInTracker.Held held = tracker.add(REPOSITORY, null, "Backlog");
        final IssueRef ref = new IssueRef(held.reference());
        final Issue seen = byName(held);
        tracker.personEdits(held.id(), "title", held.id());

        final BatchResult result =
                tracker.execute(
                        new Batch(
                                new BatchId("b"),
                                List.of(Expectation.unchanged(ref, seen.version())),
                                List.of(new Command.SetBody(id("b"), ref, "Mine."))),
                        TrackerLimits.WRITE_WITHIN);

        assertThat(result).as("the batch's result").isInstanceOf(BatchResult.Conflict.class);
        assertThat(held.body()).as("the body of a batch in conflict").isEmpty();
        assertThat(tracker.personKept(held.id(), "title", held.id()))
                .as("the person's change")
                .isTrue();
    }

    @Test
    void changedSinceAnswersWhatChangedAfterItsOwnTokenAndAForeignTokenWhole() {
        // Harm: a poll answered with the whole board each time, or with nothing, so the planner's
        // reads after a change are not what a real tracker makes it do.
        final StandInTracker.Held one = tracker.add(REPOSITORY, null, "Backlog");
        tracker.add(REPOSITORY, null, "Backlog");
        final BoardContent board = tracker.read(new View.WholeBoard());
        tracker.personEdits(one.id(), "priority", one.id());

        final Changes changes = tracker.read(new View.ChangedSince(board.token()));
        final Changes foreign = tracker.read(new View.ChangedSince(new ChangeToken("other")));

        assertThat(changes.whole()).as("an answer to its own token").isFalse();
        assertThat(changes.changed())
                .as("what changed since the token")
                .extracting(issue -> issue.ref().value())
                .containsExactly(one.reference());
        assertThat(tracker.read(new View.ChangedSince(changes.token())).none())
                .as("the next poll once nothing changed")
                .isTrue();
        assertThat(foreign.whole()).as("an answer to a token it did not make").isTrue();
        assertThat(foreign.changed()).as("the whole board").hasSize(2);
    }

    @Test
    void theOpenIssuesOffTheBoardAreUnlistedAndNoItemIs() {
        // Harm: the issues a person made outside the board never reach the planner's list.
        tracker.add(REPOSITORY, null, "Backlog");
        final StandInTracker.Held off = tracker.add(REPOSITORY, null, null);

        assertThat(tracker.read(new View.Unlisted()).issues())
                .as("the unlisted issues")
                .extracting(issue -> issue.ref().value())
                .containsExactly(off.reference());
        assertThat(tracker.unlisted(REPOSITORY)).as("their numbers").containsExactly(2);
    }

    @Test
    void anIssueCreatedByABatchIsNamedByItsLocalIdAndIsTheRepositorysLast() {
        // Harm: a save that adds an issue cannot find it, or the test looks at another one.
        tracker.add(REPOSITORY, null, "Backlog");
        final LocalId made = new LocalId("new");

        final BatchResult result =
                tracker.execute(
                        batch(
                                new Command.CreateIssue(
                                        id("c"),
                                        made,
                                        new ScopeRef(StandInTracker.scope(REPOSITORY)),
                                        "Added",
                                        "Its text.",
                                        null),
                                new Command.MoveTo(id("m"), made, "Idea")),
                        TrackerLimits.WRITE_WITHIN);

        assertThat(((BatchResult.Written) result).created())
                .as("the issue made, by its local id")
                .containsEntry(made, new IssueRef(StandInTracker.scope(REPOSITORY) + "#2"));
        assertThat(tracker.last(REPOSITORY).title()).as("the repository's last").isEqualTo("Added");
        assertThat(tracker.last(REPOSITORY).at("Idea")).as("its column").isTrue();
    }

    @Test
    void aScopesLabelsAreReadAndCorrected() {
        // Harm: the labels' correction cannot be driven through the stand-in, so its counts are
        // never taken.
        tracker.labelsBut(REPOSITORY, 1);
        final ScopeRef scope = new ScopeRef(StandInTracker.scope(REPOSITORY));
        final TopicLabels.Label first = TopicLabels.ALL.getFirst();

        assertThat(tracker.read(new View.Labels(scope)))
                .as("the labels but the first")
                .hasSize(TopicLabels.ALL.size() - 1);
        tracker.execute(
                batch(
                        new Command.CreateLabel(
                                id("c"),
                                scope,
                                new Label(first.name(), first.color(), first.description()))),
                TrackerLimits.WRITE_WITHIN);
        assertThat(tracker.labels(REPOSITORY))
                .as("the labels after the create")
                .hasSize(TopicLabels.ALL.size());
    }

    @Test
    void aRefusedLinkRefusesItsBatchAndARefusedIssueItsRead() {
        // Harm: the tests of a refused save have no tracker that refuses one.
        final StandInTracker.Held held = tracker.add(REPOSITORY, null, "Backlog");
        final StandInTracker.Held blocker = tracker.add(REPOSITORY, null, "Backlog");
        tracker.refuseLinks(link -> link.blockedBy().contains(blocker.id()));

        final BatchResult result =
                tracker.execute(
                        batch(
                                new Command.SetBlockers(
                                        id("l"),
                                        new IssueRef(held.reference()),
                                        Members.add(new IssueRef(blocker.reference())))),
                        TrackerLimits.WRITE_WITHIN);
        tracker.refuseIssue(held.id());

        assertThat(result)
                .as("a batch whose blocker is refused as it is written")
                .isInstanceOfSatisfying(
                        BatchResult.Written.class,
                        written ->
                                assertThat(written.commands())
                                        .as("the link failed")
                                        .singleElement()
                                        .isInstanceOf(CommandResult.Failed.class));
        assertThat(held.blockers()).as("the blockers held").isEmpty();
        assertThatThrownBy(() -> byName(held))
                .as("a read of the refused issue")
                .isInstanceOf(TrackerException.class);
    }

    @Test
    void eachCallTakesItsTimeOnTheClock() {
        // Harm: the measured times of the planner's paths count no time for the tracker.
        final long before = clock.nanos();

        tracker.read(new View.WholeBoard());
        tracker.execute(
                batch(
                        new Command.CreateLabel(
                                id("c"), new ScopeRef("s"), new Label("x", null, null))),
                TrackerLimits.WRITE_WITHIN);

        assertThat(Duration.ofNanos(clock.nanos() - before))
                .as("a read and a write on the clock")
                .isEqualTo(Duration.ofMillis(800));
    }
}
