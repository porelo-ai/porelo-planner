package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.command.Command.AddComment;
import org.fuin.porelo.issues.api.command.Command.CreateIssue;
import org.fuin.porelo.issues.api.command.Command.MoveTo;
import org.fuin.porelo.issues.api.command.Command.Reopen;
import org.fuin.porelo.issues.api.command.Command.SetChildren;
import org.fuin.porelo.issues.api.command.Expectation;
import org.fuin.porelo.issues.api.command.Members;
import org.fuin.porelo.issues.api.model.CloseReason;
import org.fuin.porelo.issues.api.model.IssueId;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.model.Part;
import org.fuin.porelo.issues.api.model.ScopeRef;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.StageEntry;
import org.fuin.porelo.planner.store.StageResult;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.StoryFromIssues;
import org.fuin.porelo.planner.store.TrackerLimits;
import org.fuin.porelo.planner.store.Warning;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.issues.IssueMapping;
import org.junit.jupiter.api.Test;

/**
 * The commands keep every refusal and every guard the save path before them made: a command is
 * never lost in a join, a comment is never posted twice, a story's state, a link and an add are
 * refused where the board would show them broken.
 */
class BatchesRefusalsTest {

    private final BatchesRig rig = new BatchesRig();

    private BatchesRig.Plans plans(final IssueRef... refs) {
        return new BatchesRig.Plans(rig, refs);
    }

    private static List<String> planned(final Batches.Plan plan) {
        final List<String> ids = new ArrayList<>();
        plan.batches().forEach(each -> ids.addAll(each.commands()));
        return ids;
    }

    private void link(final IssueRef parent, final IssueRef child) {
        rig.tracker.asPerson(parent, entry -> entry.children.add(child));
        rig.tracker.asPerson(child, entry -> entry.parent = parent);
    }

    /** The board given with the story's issues as the board holds them, its body's included. */
    private static Board withStoryIssues(
            final Board board, final IssueRef story, final List<IssueRef> issues) {
        final List<Story> stories = new ArrayList<>();
        for (final Story each : board.stories()) {
            stories.add(
                    each.id().equals(story.value())
                            ? new Story(
                                    each.id(),
                                    each.title(),
                                    each.state(),
                                    each.priority(),
                                    each.size(),
                                    issues.stream().map(IssueRef::value).toList(),
                                    each.description(),
                                    each.link())
                            : each);
        }
        return new Board(
                board.revision(), board.workflow(), stories, board.issues(), board.repositories());
    }

    private static Command.Write reasoned(final IssueRef ref, final String state) {
        return new Command.Write(
                "move-" + ref.value(),
                ref.value(),
                new Writes(
                        Map.of(ref.value(), state),
                        Map.of(),
                        Map.of(),
                        Map.of(),
                        Map.of(ref.value(), new Writes.Reason(state, "Not needed")),
                        Map.of()),
                Basis.none(),
                Recheck.none());
    }

    private static Command.SetStoryIssues storyIssues(
            final IssueRef story, final IssueRef... issues) {
        final List<String> ids = new ArrayList<>();
        for (final IssueRef ref : issues) {
            ids.add(ref.value());
        }
        return new Command.SetStoryIssues(
                "issues", story.value(), ids, Basis.none(), Recheck.none());
    }

    private static Command.CreateStory createStory(final IssueRef... issues) {
        final List<String> ids = new ArrayList<>();
        for (final IssueRef ref : issues) {
            ids.add(ref.value());
        }
        return new Command.CreateStory(
                "story",
                new StoryFromIssues("A story", "A gain", "A test", "High", ids),
                Basis.none(),
                Recheck.none());
    }

    private static Command.AddUnlisted add(final IssueRef ref) {
        return new Command.AddUnlisted("add", ref.value(), Basis.none(), Recheck.none());
    }

    private static boolean whole(final Batch batch, final IssueRef ref) {
        return batch.expectations().stream()
                .anyMatch(e -> e.issue().equals(ref) && e.parts().isEmpty());
    }

    // ------------------------------------------------------------------ joining

    // Harm: a command joined through a later one into a group under a higher index is never
    // written and never named unchanged, so the window takes it as saved.
    @Test
    void aJoinThroughALaterCommandKeepsEveryCommand() {
        final IssueRef x = rig.tracker.seed("X", "Backlog");
        final IssueRef y = rig.tracker.seed("Y", "Backlog");
        rig.tracker.asPerson(y, entry -> entry.blockedBy.add(x));
        final Command worker = BatchesRig.worker(x.value(), Worker.MANUAL);
        final Command moveY = BatchesRig.moveReading(y.value(), "Doing", y.value());
        final Command moveX = BatchesRig.move(x.value(), "Doing");

        final Batches.Plan plan = plans(x, y).plan(worker, moveY, moveX);

        assertThat(planned(plan))
                .as("every command is written in some batch")
                .containsExactlyInAnyOrder(worker.id(), moveY.id(), moveX.id());
    }

    // ------------------------------------------------------------------ states

    // Harm: a story with no issue left to give it its state never moves, though the board shows
    // the move as saved.
    @Test
    void anOpenStoryWithNoIssueLeftIsMovedIntoItsState() {
        final IssueRef story = rig.story("Empty");
        final Command.Write move =
                new Command.Write(
                        "move-story",
                        story.value(),
                        new Writes(Map.of(), Map.of(story.value(), "Doing")),
                        Basis.none(),
                        Recheck.none());

        final Batches.Plan plan = plans(story).plan(move);

        assertThat(plan.batches()).as("the move is written").hasSize(1);
        assertThat(plan.batches().getFirst().batch().commands())
                .as("the story moves into the state")
                .anySatisfy(c -> assertThat(c).isEqualTo(new MoveTo(c.id(), story, "Doing")));
    }

    // Harm: an issue closed at the tracker without a Status reopened by a move between open states
    // undoes a close nobody on the board saw.
    @Test
    void anIssueClosedWithoutStatusIsNotReopenedByAMoveBetweenOpenStates() {
        final IssueRef x = rig.tracker.seed("X", "Backlog");
        rig.tracker.asPerson(
                x,
                entry -> {
                    entry.column = null;
                    entry.open = false;
                    entry.closeReason = CloseReason.COMPLETED;
                });

        final Batch batch = BatchesRig.only(plans(x).plan(BatchesRig.move(x.value(), "Doing")));

        assertThat(batch.commands())
                .as("moved, never reopened: it stands in the first state on the board")
                .noneMatch(Reopen.class::isInstance)
                .anyMatch(MoveTo.class::isInstance);
    }

    // ------------------------------------------------------------------ comments

    // Harm: a reason sent again for an issue whose reason comment stands already is posted a
    // second time.
    @Test
    void aReasonWhoseCommentStandsAlreadyWritesNothing() {
        final IssueRef x = rig.tracker.seed("X", "Rejected");
        rig.tracker.asPerson(
                x,
                entry -> {
                    entry.open = false;
                    entry.closeReason = CloseReason.NOT_PLANNED;
                    entry.comments.add(
                            ClosingComment.write(new Writes.Reason("Rejected", "Not needed")));
                });

        final Batches.Plan plan = plans(x).plan(reasoned(x, "Rejected"));

        assertThat(plan.batches()).as("no comment is posted").isEmpty();
        assertThat(plan.unchanged()).as("the command is done").containsExactly("move-" + x.value());
    }

    // Harm: a reason resent after an unknown outcome is posted twice.
    @Test
    void aReasonIsGuardedOnTheWholeIssueSoAResendConflicts() {
        final IssueRef x = rig.tracker.seed("X", "Doing");
        final Batch batch = BatchesRig.only(plans(x).plan(reasoned(x, "Rejected")));

        assertThat(whole(batch, x)).as("the whole issue is expected as seen").isTrue();
        rig.tracker.execute(batch, TrackerLimits.WRITE_WITHIN);
        final BatchResult again = rig.tracker.execute(batch, TrackerLimits.WRITE_WITHIN);

        assertThat(again).as("the resend conflicts").isInstanceOf(BatchResult.Conflict.class);
        assertThat(rig.tracker.read(new View.Comments(x))).as("the reason stands once").hasSize(1);
    }

    // Harm: a readiness verdict resent posts why the issue is not ready twice.
    @Test
    void aReadinessVerdictPlannedAgainDoesNotPostTheReasonItsCommentsShow() {
        final IssueRef x = rig.tracker.seed("X", "Doing");
        final StageResult result =
                new StageResult(
                        StageResult.Kind.READINESS,
                        List.of(),
                        List.of(new StageResult.Verdict(x.value(), "Doing", "Doing", "No plan")));
        final Batch batch = BatchesRig.only(plans(x).planResult(result, null));

        rig.tracker.execute(batch, TrackerLimits.WRITE_WITHIN);
        // A comment changes no version, so the comments read for the new plan tell it stands.
        final Batches.Plan again = plans(x).planResult(result, null);

        assertThat(whole(batch, x)).as("the whole issue is expected as seen").isTrue();
        assertThat(again.batches()).as("what the second plan writes").isEmpty();
        assertThat(rig.tracker.read(new View.Comments(x)))
                .as("the verdict's reason stands once")
                .hasSize(1);
    }

    // Harm: a stage measured on one readiness verdict loses its comment and its figures.
    @Test
    void aStageOnASingleVerdictKeepsItsCommentGuardedOnTheWholeIssue() {
        final IssueRef x = rig.tracker.seed("X", "Doing");
        final StageResult result =
                new StageResult(
                        StageResult.Kind.READINESS,
                        List.of(),
                        List.of(new StageResult.Verdict(x.value(), "Doing", "Backlog", null)));
        final StageEntry entry =
                new StageEntry("k1", "plan", "ok", "agent", null, null, 12.5, 0, Map.of());

        final Batch batch = BatchesRig.only(plans(x).planResult(result, entry));

        assertThat(batch.commands())
                .as("the stage's comment is posted")
                .anyMatch(AddComment.class::isInstance);
        assertThat(whole(batch, x)).as("the whole issue is expected as seen").isTrue();
    }

    // ------------------------------------------------------------------ a story's issues

    // Harm: an issue only the story's body lists hung under it as a sub-issue changes what the
    // person wrote in the body.
    @Test
    void anIssueUnderAlsoNeedsStaysOutOfTheSubIssues() {
        final IssueRef story = rig.story("Story");
        final IssueRef a = rig.tracker.seed("A", "Doing");
        final IssueRef b = rig.tracker.seed("B", "Doing");
        final IssueRef c = rig.tracker.seed("C", "Doing");
        link(story, a);
        final BatchesRig.Plans plans = plans(story, a, b, c);
        plans.held = withStoryIssues(plans.board(), story, List.of(a, b));

        final Batch batch = BatchesRig.only(plans.plan(storyIssues(story, a, c, b)));

        assertThat(batch.commands())
                .as("the sub-issues alone, the body's issue left out")
                .singleElement()
                .isEqualTo(
                        new SetChildren(
                                batch.commands().getFirst().id(),
                                story,
                                new Members.Exactly<IssueId>(List.of(a, c))));
    }

    // Harm: a write that reorders or drops the body's issues claims a change the tracker never
    // makes.
    @Test
    void anAlsoNeedsIssueOutOfItsPlaceIsRefused() {
        final IssueRef story = rig.story("Story");
        final IssueRef a = rig.tracker.seed("A", "Doing");
        final IssueRef b = rig.tracker.seed("B", "Doing");
        link(story, a);
        final BatchesRig.Plans plans = plans(story, a, b);
        plans.held = withStoryIssues(plans.board(), story, List.of(a, b));

        assertThatThrownBy(() -> plans.plan(storyIssues(story, b, a)))
                .as("the body's issues stand last")
                .isInstanceOf(StoreException.NotSavable.class)
                .hasMessageContaining("stand after its sub-issues");
        assertThatThrownBy(() -> plans.plan(storyIssues(story, a)))
                .as("the body's issue is not dropped")
                .isInstanceOf(StoreException.NotSavable.class)
                .hasMessageContaining("stands under Also needs in the story's body");
    }

    // Harm: an issue taken from a parent that is no story of the board, or from another story's
    // body, is torn from where a person put it.
    @Test
    void anIssueWithAParentOutsideTheStoriesOrInAnotherBodyIsRefused() {
        final IssueRef story = rig.story("Story");
        final IssueRef other = rig.story("Other");
        final IssueRef parent = rig.tracker.seed("Parent issue", "Doing");
        final IssueRef d = rig.tracker.seed("D", "Doing");
        final IssueRef e = rig.tracker.seed("E", "Doing");
        link(parent, d);
        final BatchesRig.Plans plans = plans(story, other, parent, d, e);
        plans.held = withStoryIssues(plans.board(), other, List.of(e));

        assertThatThrownBy(() -> plans.plan(storyIssues(story, d)))
                .as("a parent on the tracker that is no story")
                .isInstanceOf(StoreException.NotSavable.class)
                .hasMessageContaining("has a parent on the tracker already");
        assertThatThrownBy(() -> plans.plan(storyIssues(story, e)))
                .as("another story's body holds it")
                .isInstanceOf(StoreException.NotSavable.class)
                .hasMessageContaining("stands under Also needs in the body of " + other.value());
    }

    // ------------------------------------------------------------------ a new story

    // Harm: a new story that takes an issue under another parent, in another story's body or
    // outside the workflow tears it from where it stands.
    @Test
    void aNewStoryRefusesAnIssueItCannotTake() {
        final IssueRef parent = rig.tracker.seed("Parent issue", "Doing");
        final IssueRef d = rig.tracker.seed("D", "Doing");
        final IssueRef e = rig.tracker.seed("E", "Doing");
        final IssueRef other = rig.story("Other");
        final IssueRef f = rig.tracker.seed("F", "Doing");
        link(parent, d);
        final BatchesRig.Plans plans = plans(parent, d, e, other, f);
        final Board held = withStoryIssues(plans.board(), other, List.of(e));
        final List<Issue> issues = new ArrayList<>();
        for (final Issue each : held.issues()) {
            issues.add(
                    each.id().equals(f.value())
                            ? new Issue(
                                    each.id(),
                                    each.repository(),
                                    each.title(),
                                    "Elsewhere",
                                    null,
                                    List.of(),
                                    null,
                                    null,
                                    "Text")
                            : each);
        }
        // The board was read under a workflow with one more state than the project's now.
        plans.held =
                new Board(
                        held.revision(),
                        new org.fuin.porelo.planner.store.Workflow(
                                List.of("Backlog", "Elsewhere", "Doing", "Done", "Rejected"),
                                List.of(),
                                List.of("Done", "Rejected")),
                        held.stories(),
                        issues,
                        held.repositories());

        assertThatThrownBy(() -> plans.plan(createStory(d)))
                .as("a parent that is no story")
                .isInstanceOf(StoreException.InStory.class);
        assertThatThrownBy(() -> plans.plan(createStory(e)))
                .as("another story's body holds it")
                .isInstanceOf(StoreException.NotSavable.class)
                .hasMessageContaining("stands under Also needs in the body of " + other.value());
        assertThatThrownBy(() -> plans.plan(createStory(f)))
                .as("a state outside the workflow")
                .isInstanceOf(StoreException.NotSavable.class)
                .hasMessageContaining("stands outside the workflow");
    }

    // Harm: a new story sent again after an unknown outcome is made a second time.
    @Test
    void aNewStoryTakesTheStoryAnEarlierTryMade() {
        final IssueRef x = rig.tracker.seed("X", "Doing");
        final Command.CreateStory create = createStory(x);
        final IssueRef made = rig.story("A story");
        rig.tracker.asPerson(
                made, entry -> entry.body = "Made before.\n\n" + create.story().marker() + "\n");

        final Batch batch = BatchesRig.only(plans(x, made).plan(create));

        assertThat(batch.commands())
                .as("nothing is made again")
                .noneMatch(CreateIssue.class::isInstance);
        assertThat(batch.commands().getLast())
                .as("the issue hangs under the story made before")
                .isEqualTo(
                        new SetChildren(
                                batch.commands().getLast().id(),
                                made,
                                new Members.Exactly<IssueId>(List.of(x))));
    }

    // ------------------------------------------------------------------ an unlisted issue

    // Harm: an unlisted issue added that the board would show only as a warned issue no work
    // starts on.
    @Test
    void anUnlistedIssueTheBoardWouldWarnIsRefused() {
        final IssueRef outside = rig.tracker.seed("Outside parent", null);
        final IssueRef child = rig.tracker.seed("Child", null);
        link(outside, child);
        final IssueRef blockedByStory = rig.tracker.seed("Blocked", null);
        final IssueRef story = rig.story("Story");
        rig.tracker.asPerson(blockedByStory, entry -> entry.blockedBy.add(story));
        final IssueRef closed = rig.tracker.seed("Closed", null);
        rig.tracker.asPerson(
                closed,
                entry -> {
                    entry.open = false;
                    entry.closeReason = CloseReason.COMPLETED;
                });
        final IssueRef foreign = rig.tracker.seed("Foreign story", null);
        rig.tracker.asPerson(foreign, entry -> entry.type = IssueMapping.STORY_TYPE);
        final BatchesRig.Plans plans = plans(child, blockedByStory, story, closed, foreign);

        assertThatThrownBy(() -> plans.plan(add(child)))
                .as("its parent is no item")
                .isInstanceOf(StoreException.NotSavable.class)
                .hasMessageContaining("to the project first");
        assertThatThrownBy(() -> plans.plan(add(blockedByStory)))
                .as("a story blocks it")
                .isInstanceOf(StoreException.NotSavable.class)
                .hasMessageContaining("It is blocked by a story");
        assertThatThrownBy(() -> plans.plan(add(closed)))
                .as("it was closed")
                .isInstanceOf(StoreException.Changed.class);
        final Batches elsewhere =
                new Batches(
                        plans.seen,
                        BatchesRig.WORKFLOW,
                        repository -> rig.tracker.scope(),
                        new ScopeRef("elsewhere"),
                        (s, priority) -> BatchesRig.RANK,
                        MemoryTracker.PRIORITIES);
        assertThatThrownBy(() -> elsewhere.plan(List.of(add(foreign)), plans.board(), Map.of()))
                .as("a story outside the own repository")
                .isInstanceOf(StoreException.NotSavable.class)
                .hasMessageContaining("outside the project's own repository");
    }

    // Harm: an issue cannot be put on the board because of work that is done.
    @Test
    void aClosedBlockerWhoseItemIsArchivedLetsTheIssueBeAdded() {
        final IssueRef blocked = rig.tracker.seed("Blocked", null);
        final IssueRef done = archivedBlocker(blocked, false);
        final BatchesRig.Plans plans = plans(blocked, done);

        assertThat(planned(plans.plan(add(blocked))))
                .as("the add of an issue whose blocker is closed and archived")
                .containsExactly("add");
    }

    // Harm: an issue stands on the board only as a warned issue no work starts on.
    @Test
    void anArchivedBlockerThatIsOpenOrAStoryStillRefusesTheAdd() {
        final IssueRef behindOpen = rig.tracker.seed("Behind open work", null);
        final IssueRef open = archivedBlocker(behindOpen, true);
        final IssueRef behindStory = rig.tracker.seed("Behind a story", null);
        final IssueRef story = archivedBlocker(behindStory, false);
        rig.tracker.asPerson(story, entry -> entry.type = IssueMapping.STORY_TYPE);
        final BatchesRig.Plans plans = plans(behindOpen, open, behindStory, story);

        assertThatThrownBy(() -> plans.plan(add(behindOpen)))
                .as("its archived blocker is open")
                .isInstanceOf(StoreException.NotSavable.class)
                .hasMessageContaining(Warning.DEPENDS_ON_UNPLACED);
        assertThatThrownBy(() -> plans.plan(add(behindStory)))
                .as("its archived blocker is a closed story")
                .isInstanceOf(StoreException.NotSavable.class)
                .hasMessageContaining("It is blocked by a story");
    }

    // Harm: the refusal sends the person to add a parent that is archived, not missing.
    @Test
    void anIssueUnderAnArchivedParentIsRefusedNamingThat() {
        final IssueRef parent = rig.tracker.seed("Archived parent", null);
        final IssueRef child = rig.tracker.seed("Child", null);
        link(parent, child);
        TrackerBoards.archive(rig.tracker, parent);

        assertThatThrownBy(() -> plans(child, parent).plan(add(child)))
                .as("its parent is archived")
                .isInstanceOf(StoreException.NotSavable.class)
                .hasMessageContaining("(" + Warning.PARENT_ARCHIVED + ")");
    }

    /** An archived item that blocks the issue, open or closed as completed. */
    private IssueRef archivedBlocker(final IssueRef blocked, final boolean open) {
        final IssueRef blocker = rig.tracker.seed("Archived blocker", null);
        rig.tracker.asPerson(
                blocker,
                entry -> {
                    entry.archived = true;
                    entry.open = open;
                    entry.closeReason = open ? null : CloseReason.COMPLETED;
                });
        rig.tracker.asPerson(blocked, entry -> entry.blockedBy.add(blocker));
        return blocker;
    }

    // ------------------------------------------------------------------ guards

    // Harm: a field written on an issue a person took off the board puts it back there.
    @Test
    void aFieldWriteGuardsThatTheIssueStaysOnTheBoard() {
        final IssueRef x = rig.tracker.seed("X", "Doing");
        final Command.SetFields rank =
                new Command.SetFields(
                        "rank",
                        x.value(),
                        new Fields(Set.of(Fields.Field.RANK), null, null, null, 3),
                        Basis.none(),
                        Recheck.none());
        final BatchesRig.Plans plans = plans(x);

        final Batch worker =
                BatchesRig.only(plans.plan(BatchesRig.worker(x.value(), Worker.MANUAL)));
        final Batch ranked = BatchesRig.only(plans.plan(rank));

        assertThat(BatchesRig.expected(worker).get(x))
                .as("a worker's write guards the board place")
                .contains(Part.Own.ON_BOARD);
        assertThat(BatchesRig.expected(ranked).get(x))
                .as("a rank's write guards the board place")
                .contains(Part.Own.ON_BOARD);
    }

    // Harm: a move into a working state written over a blocker a person added meanwhile starts
    // work that must wait.
    @Test
    void aMoveGuardsTheItemsOwnBlockersParentAndSubIssues() {
        final IssueRef x = rig.tracker.seed("X", "Backlog");

        final Batch batch = BatchesRig.only(plans(x).plan(BatchesRig.move(x.value(), "Doing")));

        assertThat(BatchesRig.expected(batch).get(x))
                .as("what a move reads of its item")
                .contains(Part.Own.BLOCKED_BY, Part.Own.PARENT, Part.Own.CHILDREN);
        assertThat(batch.expectations())
                .as("never the rank")
                .allSatisfy((Expectation e) -> assertThat(e.parts()).doesNotContain(Part.Own.RANK));
    }

    // ------------------------------------------------------------------ yellow refusals

    private static org.fuin.porelo.planner.store.NewIssue newIssue(
            final String repository, final String text, final String story) {
        return new org.fuin.porelo.planner.store.NewIssue(
                repository,
                "Make it",
                text,
                null,
                Worker.AGENT,
                null,
                "High",
                story,
                null,
                List.of(),
                null);
    }

    // Harm: a stage on an issue without a Status, which the board shows in the first state, is
    // refused as standing elsewhere.
    @Test
    void aStageCompletesAnIssueWithoutStatusFromTheFirstState() {
        final IssueRef x = rig.tracker.seed("X", "Backlog");
        rig.tracker.asPerson(x, entry -> entry.column = null);
        final StageResult result =
                new StageResult(
                        StageResult.Kind.ESTIMATE,
                        List.of(
                                new StageResult.ForIssue(
                                        x.value(),
                                        "Backlog",
                                        "Doing",
                                        null,
                                        "M",
                                        "Two modules.",
                                        60,
                                        List.of(),
                                        List.of())));

        final Batch batch = BatchesRig.only(plans(x).planResult(result, null));

        assertThat(batch.commands())
                .as("the stage moves it out of the first state")
                .anyMatch(MoveTo.class::isInstance);
    }

    // Harm: a new issue in a repository the project does not name, or with a body the tracker
    // does not take, is sent and fails part way; one hung under a story closed meanwhile lands
    // under a closed story.
    @Test
    void aNewIssueOutsideTheProjectOrTooLongIsRefusedAndItsStoryMustStayOpen() {
        final IssueRef story = rig.story("Story");
        final BatchesRig.Plans plans = plans(story);

        assertThatThrownBy(
                        () ->
                                plans.plan(
                                        new Command.CreateIssue(
                                                "new",
                                                newIssue("elsewhere", "It works.", null),
                                                Basis.none(),
                                                Recheck.none())))
                .as("a repository the project does not name")
                .isInstanceOf(StoreException.NotSavable.class)
                .hasMessageContaining("is no repository of the project");
        assertThatThrownBy(
                        () ->
                                plans.plan(
                                        new Command.CreateIssue(
                                                "new",
                                                newIssue(
                                                        "memory",
                                                        "x"
                                                                .repeat(
                                                                        org.fuin.porelo.planner
                                                                                        .store
                                                                                        .issues
                                                                                        .BodySections
                                                                                        .LONGEST
                                                                                + 1),
                                                        null),
                                                Basis.none(),
                                                Recheck.none())))
                .as("a body longer than the tracker takes")
                .isInstanceOf(StoreException.NotSavable.class)
                .hasMessageContaining("longer than");
        final Batch batch =
                BatchesRig.only(
                        plans.plan(
                                new Command.CreateIssue(
                                        "new",
                                        newIssue("memory", "It works.", story.value()),
                                        Basis.none(),
                                        Recheck.none())));
        assertThat(BatchesRig.expected(batch).get(story))
                .as("the story stays open")
                .contains(Part.Own.OPEN, Part.Own.CHILDREN);
    }

    // Harm: a new issue sent again after an unknown outcome is made a second time.
    @Test
    void aNewIssueSentAgainTakesTheIssueAnEarlierTryLeft() {
        final org.fuin.porelo.planner.store.NewIssue asked = newIssue("memory", "It works.", null);
        final IssueRef left = rig.tracker.seed("Make it", null);
        rig.tracker.asPerson(
                left,
                entry ->
                        entry.body =
                                org.fuin.porelo.planner.store.issues.NewItemTexts.issueBody(asked));
        final Command.CreateIssue create =
                new Command.CreateIssue("new", asked, Basis.none(), Recheck.none(), SINCE);

        final Batch batch = BatchesRig.only(plans(left).plan(create));

        assertThat(batch.commands())
                .as("nothing is made again")
                .noneMatch(CreateIssue.class::isInstance);
        assertThat(batch.commands())
                .as("the issue left is put on the board")
                .anySatisfy(
                        c ->
                                assertThat(c)
                                        .isEqualTo(
                                                new org.fuin.porelo.issues.api.command.Command
                                                        .PutOnBoard(c.id(), left)));
        final IssueRef twin = rig.tracker.seed("Make it", null);
        rig.tracker.asPerson(
                twin,
                entry ->
                        entry.body =
                                org.fuin.porelo.planner.store.issues.NewItemTexts.issueBody(asked));
        assertThatThrownBy(() -> plans(left, twin).plan(create))
                .as("two alike: neither is taken")
                .isInstanceOf(StoreException.NotSavable.class)
                .hasMessageContaining("so none of them is taken");
    }

    // ------------------------------------------------------------------ resumed tries

    /** Before anything the tracker in memory dates. */
    private static final java.time.Instant SINCE = java.time.Instant.EPOCH.plusMillis(1);

    // Harm: an item whose making the tracker does not place after an earlier try of unknown begin
    // is taken as that try's, and a person's own issue is written over.
    @Test
    void anIssueAlikeIsNeverTakenWhenTheBeginOfTheEarlierTryIsNotKnown() {
        final org.fuin.porelo.planner.store.NewIssue asked = newIssue("memory", "It works.", null);
        final IssueRef left = rig.tracker.seed("Make it", null);
        rig.tracker.asPerson(
                left,
                entry ->
                        entry.body =
                                org.fuin.porelo.planner.store.issues.NewItemTexts.issueBody(asked));

        assertThatThrownBy(
                        () ->
                                plans(left)
                                        .plan(
                                                new Command.CreateIssue(
                                                        "new",
                                                        asked,
                                                        Basis.none(),
                                                        Recheck.none(),
                                                        Command.Create.UNKNOWN)))
                .isInstanceOf(StoreException.NotSavable.class)
                .hasMessageContaining("none of them is taken");
    }

    // Harm: a story a person gave another priority is set back when the resend completes it.
    @Test
    void aMarkedStoryKeepsThePriorityAPersonGaveIt() {
        final IssueRef x = rig.tracker.seed("X", "Doing");
        final Command.CreateStory create = createStory(x);
        final IssueRef made = rig.story("A story");
        rig.tracker.asPerson(
                made,
                entry -> {
                    entry.body = "Made before.\n\n" + create.story().marker() + "\n";
                    entry.fields.put(
                            new org.fuin.porelo.issues.api.model.FieldName("Priority"),
                            new org.fuin.porelo.issues.api.model.FieldValue.Option("Low"));
                });

        final Batch batch = BatchesRig.only(plans(x, made).plan(create));

        assertThat(batch.commands())
                .filteredOn(org.fuin.porelo.issues.api.command.Command.SetField.class::isInstance)
                .extracting(
                        c ->
                                ((org.fuin.porelo.issues.api.command.Command.SetField) c)
                                        .field()
                                        .value())
                .as("the rank alone")
                .containsExactly("Rank");
    }

    // Harm: an idea whose story a person ranked Low is made a second time, or set back to High.
    @Test
    void anIdeaSentAgainTakesItsStoryAndIssueAsAPersonLeftThem() {
        final org.fuin.porelo.planner.store.NewIssue part = newIssue("memory", "It works.", null);
        final org.fuin.porelo.planner.store.NewIdea idea =
                new org.fuin.porelo.planner.store.NewIdea(
                        "An idea", "A gain", "A test", "High", List.of(part));
        final IssueRef story = rig.story("An idea");
        final IssueRef child = rig.tracker.seed("Make it", "Doing");
        rig.tracker.asPerson(
                story,
                entry -> {
                    entry.body =
                            org.fuin.porelo.planner.store.issues.NewItemTexts.storyBody(idea, "");
                    entry.fields.put(
                            new org.fuin.porelo.issues.api.model.FieldName("Priority"),
                            new org.fuin.porelo.issues.api.model.FieldValue.Option("Low"));
                });
        rig.tracker.asPerson(
                child,
                entry -> {
                    entry.body = org.fuin.porelo.planner.store.issues.NewItemTexts.issueBody(part);
                    entry.fields.put(
                            new org.fuin.porelo.issues.api.model.FieldName("Priority"),
                            new org.fuin.porelo.issues.api.model.FieldValue.Option("Low"));
                });
        link(story, child);

        final Batch batch =
                BatchesRig.only(
                        plans(story, child)
                                .plan(
                                        new Command.CreateIdea(
                                                "idea",
                                                idea,
                                                Basis.none(),
                                                Recheck.none(),
                                                SINCE)));

        assertThat(batch.commands())
                .as("only the ranks and the worker the try left out")
                .allSatisfy(
                        c ->
                                assertThat(c)
                                        .isInstanceOf(
                                                org.fuin.porelo.issues.api.command.Command.SetField
                                                        .class))
                .extracting(
                        c ->
                                ((org.fuin.porelo.issues.api.command.Command.SetField) c).issue()
                                        + " "
                                        + ((org.fuin.porelo.issues.api.command.Command.SetField) c)
                                                .field())
                .containsExactlyInAnyOrder(
                        story.value() + " Rank",
                        child.value() + " Worker",
                        child.value() + " Rank");
    }

    private static final org.fuin.porelo.issues.api.model.FieldName RANK =
            new org.fuin.porelo.issues.api.model.FieldName("Rank");

    // Harm: an earlier try that made the issue and placed it but lost its fields is not taken,
    // and the resend makes a second issue.
    @Test
    void anIssueLeftWithoutItsFieldsIsTakenAndItsFieldsWritten() {
        final org.fuin.porelo.planner.store.NewIssue asked = newIssue("memory", "It works.", null);
        final IssueRef left = rig.tracker.seed("Make it", "Backlog");
        rig.tracker.asPerson(
                left,
                entry ->
                        entry.body =
                                org.fuin.porelo.planner.store.issues.NewItemTexts.issueBody(asked));

        final Batch batch =
                BatchesRig.only(
                        plans(left)
                                .plan(
                                        new Command.CreateIssue(
                                                "new",
                                                asked,
                                                Basis.none(),
                                                Recheck.none(),
                                                SINCE)));

        assertThat(batch.commands())
                .as("nothing is made again")
                .noneMatch(CreateIssue.class::isInstance);
        assertThat(batch.commands())
                .as("its worker, priority and rank are written on it")
                .filteredOn(org.fuin.porelo.issues.api.command.Command.SetField.class::isInstance)
                .extracting(
                        c ->
                                ((org.fuin.porelo.issues.api.command.Command.SetField) c).issue()
                                        + " "
                                        + ((org.fuin.porelo.issues.api.command.Command.SetField) c)
                                                .field())
                .containsExactly(
                        left.value() + " Worker",
                        left.value() + " Priority",
                        left.value() + " Rank");
    }

    // Harm: a person's second issue alike a written one taken for an earlier try is never made.
    @Test
    void anIssueWrittenWholeIsADeliberateRepeatAndANewOneIsMade() {
        final org.fuin.porelo.planner.store.NewIssue asked = newIssue("memory", "It works.", null);
        final IssueRef whole = rig.tracker.seed("Make it", "Backlog");
        rig.tracker.asPerson(
                whole,
                entry -> {
                    entry.body = org.fuin.porelo.planner.store.issues.NewItemTexts.issueBody(asked);
                    entry.fields.put(
                            new org.fuin.porelo.issues.api.model.FieldName("Worker"),
                            new org.fuin.porelo.issues.api.model.FieldValue.Option("Agent"));
                    entry.fields.put(
                            new org.fuin.porelo.issues.api.model.FieldName("Priority"),
                            new org.fuin.porelo.issues.api.model.FieldValue.Option("High"));
                    entry.fields.put(
                            RANK,
                            new org.fuin.porelo.issues.api.model.FieldValue.Number(
                                    java.math.BigDecimal.ONE));
                });

        final Batch batch =
                BatchesRig.only(
                        plans(whole)
                                .plan(
                                        new Command.CreateIssue(
                                                "new", asked, Basis.none(), Recheck.none())));

        assertThat(batch.commands()).as("a new issue").anyMatch(CreateIssue.class::isInstance);
    }

    // Harm: a story an earlier try placed without its rank is not taken, and the idea is made
    // twice.
    @Test
    void aStoryLeftWithoutItsRankIsTakenForANewIdea() {
        final org.fuin.porelo.planner.store.NewIdea idea =
                new org.fuin.porelo.planner.store.NewIdea(
                        "An idea", "A gain", "A test", "High", List.of());
        final IssueRef left = rig.story("An idea");
        rig.tracker.asPerson(
                left,
                entry -> {
                    entry.body =
                            org.fuin.porelo.planner.store.issues.NewItemTexts.storyBody(idea, "");
                    entry.fields.put(
                            new org.fuin.porelo.issues.api.model.FieldName("Priority"),
                            new org.fuin.porelo.issues.api.model.FieldValue.Option("High"));
                });

        final Batch batch =
                BatchesRig.only(
                        plans(left)
                                .plan(
                                        new Command.CreateIdea(
                                                "idea",
                                                idea,
                                                Basis.none(),
                                                Recheck.none(),
                                                SINCE)));

        assertThat(batch.commands())
                .as("the story left is taken and given its rank")
                .singleElement()
                .isEqualTo(
                        new org.fuin.porelo.issues.api.command.Command.SetField(
                                batch.commands().getFirst().id(),
                                left,
                                RANK,
                                new org.fuin.porelo.issues.api.model.FieldValue.Number(
                                        java.math.BigDecimal.valueOf(BatchesRig.RANK))));
    }

    // Harm: a story an earlier try made over issues keeps no rank when the resend takes it.
    @Test
    void aMarkedStoryLeftWithoutItsRankIsGivenIt() {
        final IssueRef x = rig.tracker.seed("X", "Doing");
        final Command.CreateStory create = createStory(x);
        final IssueRef made = rig.story("A story");
        rig.tracker.asPerson(
                made, entry -> entry.body = "Made before.\n\n" + create.story().marker() + "\n");

        final Batch batch = BatchesRig.only(plans(x, made).plan(create));

        assertThat(batch.commands())
                .as("the rank is written on the story taken")
                .anyMatch(
                        c ->
                                c instanceof org.fuin.porelo.issues.api.command.Command.SetField set
                                        && set.issue().equals(made)
                                        && set.field().equals(RANK));
    }

    // Harm: a close whose reason comment failed after the close leaves the issue closed without
    // the reason, and a resend never writes it.
    @Test
    void anIssueClosedWithoutItsReasonCommentGetsTheReason() {
        final IssueRef x = rig.tracker.seed("X", "Rejected");
        rig.tracker.asPerson(
                x,
                entry -> {
                    entry.open = false;
                    entry.closeReason = CloseReason.NOT_PLANNED;
                });

        final Batch batch = BatchesRig.only(plans(x).plan(reasoned(x, "Rejected")));

        assertThat(batch.commands())
                .as("the reason alone")
                .singleElement()
                .isInstanceOf(AddComment.class);
    }

    // Harm: a stage whose move went through before its comment failed can never be finished.
    @Test
    void aStageWhoseMoveIsDoneAlreadyResumesWithItsComment() {
        final IssueRef x = rig.tracker.seed("X", "Backlog");
        final StageResult result =
                new StageResult(
                        StageResult.Kind.READINESS,
                        List.of(),
                        List.of(new StageResult.Verdict(x.value(), "Doing", "Backlog", "No plan")));

        final Batch batch = BatchesRig.only(plans(x).planResult(result, null));

        assertThat(batch.commands())
                .as("the readiness comment alone")
                .singleElement()
                .isInstanceOf(AddComment.class);
    }

    // Harm: a readiness verdict or a stage resent after its comment stands posts it twice and adds
    // its figures twice.
    @Test
    void aReadinessOrStageCommentThatStandsIsNotWrittenAgain() {
        final IssueRef x = rig.tracker.seed("X", "Backlog");
        final StageEntry entry =
                new StageEntry("k1", "plan", "ok", "agent", null, null, 12.5, 0, Map.of());
        final org.fuin.porelo.planner.store.issues.StageComment.Base base =
                new org.fuin.porelo.planner.store.issues.StageComment.Base(0, 0, 0, 0);
        rig.tracker.asPerson(
                x,
                each -> {
                    each.comments.add(
                            ReadinessComment.write(new Writes.Reason("Backlog", "No plan")));
                    each.comments.add(
                            org.fuin.porelo.planner.store.issues.StageComment.write(entry, base));
                    each.fields.put(
                            new org.fuin.porelo.issues.api.model.FieldName("Minutes"),
                            new org.fuin.porelo.issues.api.model.FieldValue.Number(
                                    java.math.BigDecimal.valueOf(12.5)));
                    each.fields.put(
                            new org.fuin.porelo.issues.api.model.FieldName("Stages"),
                            new org.fuin.porelo.issues.api.model.FieldValue.Number(
                                    java.math.BigDecimal.valueOf(1.0)));
                });
        final StageResult result =
                new StageResult(
                        StageResult.Kind.READINESS,
                        List.of(),
                        List.of(new StageResult.Verdict(x.value(), "Doing", "Backlog", "No plan")));

        final Batches.Plan plan = plans(x).planResult(result, entry);

        assertThat(plan.batches()).as("nothing is written again").isEmpty();
    }

    // Harm: a text edit or a story's close written on an issue a person took off the board
    // changes an issue that is no longer an item of the project.
    @Test
    void aTextEditAndAStoryCloseGuardThatTheIssueStaysOnTheBoard() {
        final IssueRef x = rig.tracker.seed("X", "Doing");
        final IssueRef story = rig.story("Story");
        final Command.SetText text =
                new Command.SetText(
                        "text",
                        x.value(),
                        new org.fuin.porelo.planner.store.TextEdit(
                                org.fuin.porelo.planner.store.TextEdit.Kind.ISSUE,
                                "Y",
                                Map.of(),
                                Set.of(),
                                null,
                                List.of(),
                                List.of()),
                        Basis.none(),
                        Recheck.none());
        final Command.Write close =
                new Command.Write(
                        "close",
                        story.value(),
                        new Writes(Map.of(), Map.of(story.value(), "Done")),
                        Basis.none(),
                        Recheck.none());
        final BatchesRig.Plans plans = plans(x, story);

        assertThat(BatchesRig.expected(BatchesRig.only(plans.plan(text))).get(x))
                .as("the text edit")
                .contains(Part.Own.ON_BOARD);
        assertThat(BatchesRig.expected(BatchesRig.only(plans.plan(close))).get(story))
                .as("the story's close")
                .contains(Part.Own.ON_BOARD);
    }
}
