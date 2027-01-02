package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.fuin.porelo.planner.store.tracker.BatchesRig.only;
import static org.fuin.porelo.planner.store.tracker.BatchesRig.parts;

import java.math.BigDecimal;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.command.Command.AddComment;
import org.fuin.porelo.issues.api.command.Command.Close;
import org.fuin.porelo.issues.api.command.Command.CreateIssue;
import org.fuin.porelo.issues.api.command.Command.CreateLabel;
import org.fuin.porelo.issues.api.command.Command.DeleteLabel;
import org.fuin.porelo.issues.api.command.Command.MoveTo;
import org.fuin.porelo.issues.api.command.Command.PutOnBoard;
import org.fuin.porelo.issues.api.command.Command.Reopen;
import org.fuin.porelo.issues.api.command.Command.SetBlockers;
import org.fuin.porelo.issues.api.command.Command.SetBody;
import org.fuin.porelo.issues.api.command.Command.SetChildren;
import org.fuin.porelo.issues.api.command.Command.SetField;
import org.fuin.porelo.issues.api.command.Command.SetLabels;
import org.fuin.porelo.issues.api.command.Command.SetTitle;
import org.fuin.porelo.issues.api.command.Command.UpdateLabel;
import org.fuin.porelo.issues.api.command.Members;
import org.fuin.porelo.issues.api.model.Author;
import org.fuin.porelo.issues.api.model.CloseReason;
import org.fuin.porelo.issues.api.model.FieldName;
import org.fuin.porelo.issues.api.model.FieldValue;
import org.fuin.porelo.issues.api.model.Issue;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.model.LabelEdit;
import org.fuin.porelo.issues.api.model.Part;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.NewIdea;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.RepositoryWarning;
import org.fuin.porelo.planner.store.StageEntry;
import org.fuin.porelo.planner.store.StageResult;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.StoryFromIssues;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.TopicLabels;
import org.fuin.porelo.planner.store.TrackerLimits;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.issues.BodySections;
import org.fuin.porelo.planner.store.issues.NewItemTexts;
import org.fuin.porelo.planner.store.issues.PriorityOptions;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** Each command of the planner becomes the commands and expectations of a batch, kind by kind. */
class BatchesTest {

    private static final FieldName WORKER = new FieldName("Worker");
    private static final FieldName PRIORITY = new FieldName("Priority");
    private static final FieldName SIZE = new FieldName("Size");
    private static final FieldName ESTIMATE = new FieldName("Estimate");
    private static final FieldName RANK = new FieldName("Rank");
    private static final FieldName PLAN = new FieldName("Plan");

    private final BatchesRig rig = new BatchesRig();

    private BatchesRig.Plans plans(final IssueRef... refs) {
        return new BatchesRig.Plans(rig, refs);
    }

    /** The parts given, with what a move reads of its item and that it stays on the board. */
    private static Set<Part> moved(final Part... written) {
        final Set<Part> all = new java.util.LinkedHashSet<>(List.of(written));
        all.addAll(
                List.of(
                        Part.Own.BLOCKED_BY,
                        Part.Own.PARENT,
                        Part.Own.CHILDREN,
                        Part.Own.ON_BOARD));
        return Set.copyOf(all);
    }

    // Harm: a move that closes written without a guard on the column and on whether it is open
    // overwrites what a person did at the tracker since the window saw the issue.
    @Test
    void aMoveThatClosesIsMoveToAndCloseGuardedOnColumnAndOpen() {
        final IssueRef ref = rig.tracker.seed("Plan", "Doing");
        final BatchesRig.Plans plans = plans(ref);

        final Batch batch = only(plans.plan(BatchesRig.move(ref.value(), "Done")));

        assertThat(batch.commands())
                .as("the move into the column, then the close as completed")
                .extracting(c -> c)
                .satisfiesExactly(
                        c -> assertThat(c).isInstanceOf(MoveTo.class),
                        c -> assertThat(c).isInstanceOf(Close.class));
        assertThat(((MoveTo) batch.commands().get(0)).column())
                .as("the column of the closed state")
                .isEqualTo("Done");
        assertThat(((Close) batch.commands().get(1)).reason())
                .as("the first closed state is done")
                .isEqualTo(CloseReason.COMPLETED);
        assertThat(batch.expectations())
                .as(
                        "one expectation, on the version seen, of the column, whether it is open,"
                                + " and what a move reads of its item")
                .containsExactly(
                        new org.fuin.porelo.issues.api.command.Expectation(
                                ref,
                                plans.seen.issue(ref.value()).version(),
                                moved(Part.Own.COLUMN, Part.Own.OPEN)));
    }

    // Harm: a later closed state written as done tells the tracker the work was finished when it
    // was rejected.
    @Test
    void aMoveIntoALaterClosedStateClosesAsNotPlanned() {
        final IssueRef ref = rig.tracker.seed("Plan", "Doing");

        final Batch batch = only(plans(ref).plan(BatchesRig.move(ref.value(), "Rejected")));

        assertThat(((Close) batch.commands().get(1)).reason())
                .as("a state after the first closed one is not planned")
                .isEqualTo(CloseReason.NOT_PLANNED);
    }

    // Harm: a move between two open states that also names the open part guards a change nobody
    // wrote and conflicts for nothing.
    @Test
    void aMoveBetweenOpenStatesIsMoveToAloneGuardedOnColumn() {
        final IssueRef ref = rig.tracker.seed("Plan", "Backlog");

        final Batch batch = only(plans(ref).plan(BatchesRig.move(ref.value(), "Doing")));

        assertThat(batch.commands())
                .as("a column change alone")
                .hasSize(1)
                .first()
                .isInstanceOf(MoveTo.class);
        assertThat(BatchesRig.expected(batch))
                .as("the column and what a move reads of its item, never whether it is open")
                .containsExactly(Map.entry(ref, moved(Part.Own.COLUMN)));
    }

    // Harm: a move out of a done state that leaves the issue closed shows it in a working column
    // that no one works.
    @Test
    void aMoveOutOfAClosedStateReopensBeforeItMoves() {
        final IssueRef ref = rig.tracker.seed("Plan", "Done");
        rig.tracker.asPerson(
                ref,
                entry -> {
                    entry.open = false;
                    entry.closeReason = CloseReason.COMPLETED;
                });

        final Batch batch = only(plans(ref).plan(BatchesRig.move(ref.value(), "Doing")));

        assertThat(batch.commands())
                .as("reopened first, then moved")
                .satisfiesExactly(
                        c -> assertThat(c).isInstanceOf(Reopen.class),
                        c -> assertThat(c).isInstanceOf(MoveTo.class));
        assertThat(BatchesRig.expected(batch))
                .as("the column, whether it is open and what a move reads of its item")
                .containsExactly(Map.entry(ref, moved(Part.Own.COLUMN, Part.Own.OPEN)));
    }

    // Harm: a move into the state an issue stands in already, written again, bumps its version
    // for nothing and conflicts with the next save.
    @Test
    void aMoveIntoTheStateAnIssueHoldsWritesNothing() {
        final IssueRef ref = rig.tracker.seed("Plan", "Doing");

        final Batches.Plan plan = plans(ref).plan(BatchesRig.move(ref.value(), "Doing"));

        assertThat(plan.batches()).as("no batch").isEmpty();
        assertThat(plan.unchanged())
                .as("the command is named as unchanged")
                .containsExactly("move-" + ref);
    }

    // Harm: a reason not kept with the close loses why the issue was rejected.
    @Test
    void aClosingReasonIsKeptAsACommentGuardedOnTheWholeIssue() {
        final IssueRef ref = rig.tracker.seed("Plan", "Doing");
        final Writes.Reason reason = new Writes.Reason("Rejected", "Not needed any more");
        final Command.Write write =
                new Command.Write(
                        "reject",
                        ref.value(),
                        new Writes(
                                Map.of(ref.value(), "Rejected"),
                                Map.of(),
                                Map.of(),
                                Map.of(),
                                Map.of(ref.value(), reason),
                                Map.of()),
                        Basis.none(),
                        Recheck.none());

        final Batch batch = only(plans(ref).plan(write));

        assertThat(batch.commands())
                .as("move, close, comment with the reason")
                .hasSize(3)
                .last()
                .isEqualTo(
                        new AddComment(
                                batch.commands().get(2).id(), ref, ClosingComment.write(reason)));
        assertThat(BatchesRig.expected(batch))
                .as("the whole issue, so a resend never posts the reason twice")
                .containsExactly(Map.entry(ref, parts()));
    }

    // Harm: a person changes why a closed issue was closed, is told it is saved, and the reason is
    // written nowhere.
    @Test
    void aReasonAloneOfAClosedIssueIsWrittenOnceAsItsComment() {
        final IssueRef ref = rig.tracker.seed("Plan", "Rejected");
        rig.tracker.asPerson(
                ref,
                entry -> {
                    entry.open = false;
                    entry.closeReason = org.fuin.porelo.issues.api.model.CloseReason.NOT_PLANNED;
                });
        final Writes.Reason reason = new Writes.Reason("Rejected", "Built elsewhere");
        final Command.Write write =
                new Command.Write(
                        "reason",
                        ref.value(),
                        new Writes(
                                Map.of(),
                                Map.of(),
                                Map.of(),
                                Map.of(),
                                Map.of(ref.value(), reason),
                                Map.of()),
                        Basis.none(),
                        Recheck.none());

        final Batch batch = only(plans(ref).plan(write));

        assertThat(batch.commands())
                .as("the comment with the reason alone")
                .containsExactly(
                        new AddComment(
                                batch.commands().getFirst().id(),
                                ref,
                                ClosingComment.write(reason)));
        rig.tracker.execute(batch, TrackerLimits.WRITE_WITHIN);
        assertThat(plans(ref).plan(write).unchanged())
                .as("sent again, it writes nothing")
                .containsExactly("reason");
    }

    // Harm: a stranger who posts the planner's mark keeps why an issue was closed from being
    // written.
    @Test
    void aStrangersCommentWithTheMarkKeepsNoClosingReasonFromBeingWritten() {
        final IssueRef ref = rig.tracker.seed("Plan", "Rejected");
        final Writes.Reason reason = new Writes.Reason("Rejected", "Built elsewhere");
        rig.tracker.commentOf(ref, Author.Standing.NONE, ClosingComment.write(reason));

        final Batches.Plan plan =
                plans(ref)
                        .plan(
                                new Command.Write(
                                        "reason",
                                        ref.value(),
                                        new Writes(
                                                Map.of(),
                                                Map.of(),
                                                Map.of(),
                                                Map.of(),
                                                Map.of(ref.value(), reason),
                                                Map.of()),
                                        Basis.none(),
                                        Recheck.none()));

        assertThat(commentsIn(plan))
                .as("the planner's own comment")
                .containsExactly(ClosingComment.write(reason));
    }

    // Harm: a stranger who posts the planner's mark keeps why an issue is not ready from being
    // written.
    @Test
    void aStrangersCommentWithTheMarkKeepsNoReadinessReasonFromBeingWritten() {
        final IssueRef ref = rig.tracker.seed("Plan", "Doing");
        final String own = ReadinessComment.write(new Writes.Reason("Backlog", "It names no plan"));
        rig.tracker.commentOf(ref, Author.Standing.NONE, own);

        final Batches.Plan plan =
                plans(ref)
                        .planResult(
                                new StageResult(
                                        StageResult.Kind.READINESS,
                                        List.of(),
                                        List.of(
                                                new StageResult.Verdict(
                                                        ref.value(),
                                                        "Doing",
                                                        "Backlog",
                                                        "It names no plan"))),
                                null);

        assertThat(commentsIn(plan)).as("the planner's own comment").containsExactly(own);
    }

    // Harm: a stranger who posts a stage's mark keeps the stage's comment from being written.
    @Test
    void aStrangersCommentWithTheMarkKeepsNoStageFromBeingWritten() {
        final IssueRef ref = rig.tracker.seed("Plan", "Doing");
        final StageEntry entry =
                new StageEntry("k1", "plan", "ok", "agent", null, null, 12.5, 0, Map.of());
        rig.tracker.commentOf(
                ref,
                Author.Standing.NONE,
                org.fuin.porelo.planner.store.issues.StageComment.write(entry));
        final StageResult.ForIssue given =
                new StageResult.ForIssue(
                        ref.value(),
                        "Doing",
                        "Doing",
                        null,
                        "M",
                        "It touches two modules.",
                        60,
                        List.of(),
                        List.of());

        final Batches.Plan plan =
                plans(ref)
                        .planResult(
                                new StageResult(StageResult.Kind.ESTIMATE, List.of(given)), entry);

        assertThat(commentsIn(plan))
                .as("the planner's own comment")
                .containsExactly(org.fuin.porelo.planner.store.issues.StageComment.write(entry));
    }

    /** The comments a plan writes; none when it finds all written already. */
    private static List<String> commentsIn(final Batches.Plan plan) {
        return plan.batches().stream()
                .flatMap(planned -> planned.batch().commands().stream())
                .filter(AddComment.class::isInstance)
                .map(command -> ((AddComment) command).text())
                .toList();
    }

    // Harm: a worker write guarded on the whole issue conflicts with every unrelated change.
    @Test
    void aWorkerWriteIsOneFieldGuardedOnThatField() {
        final IssueRef ref = rig.tracker.seed("Plan", "Doing");

        final Batch batch = only(plans(ref).plan(BatchesRig.worker(ref.value(), Worker.MANUAL)));

        assertThat(batch.commands())
                .as("the worker's option")
                .singleElement()
                .isEqualTo(
                        new SetField(
                                batch.commands().getFirst().id(),
                                ref,
                                WORKER,
                                new FieldValue.Option("Manual")));
        assertThat(BatchesRig.expected(batch))
                .as("the one field, and that the issue stays on the board")
                .containsExactly(
                        Map.entry(ref, parts(new Part.BoardField(WORKER), Part.Own.ON_BOARD)));
    }

    // Harm: a story's priority written under the wrong option name is refused by the board.
    @Test
    void aStoryPriorityIsWrittenAsTheBoardsOption() {
        final IssueRef story = rig.tracker.seed("Story", null);
        final Command.Write write =
                new Command.Write(
                        "prio",
                        story.value(),
                        new Writes(Map.of(), Map.of(), Map.of(), Map.of(story.value(), "Highest")),
                        Basis.none(),
                        Recheck.none());

        final Batch batch = only(plans(story).plan(write));

        assertThat(batch.commands())
                .as("Highest is the board's Urgent")
                .singleElement()
                .isEqualTo(
                        new SetField(
                                batch.commands().getFirst().id(),
                                story,
                                PRIORITY,
                                new FieldValue.Option("Urgent")));
        assertThat(BatchesRig.expected(batch))
                .as("the priority field, and that the story stays on the board")
                .containsExactly(
                        Map.entry(story, parts(new Part.BoardField(PRIORITY), Part.Own.ON_BOARD)));
    }

    // Harm: a plan's claim on an issue written over a change since the read, or guarded on the
    // whole issue, so two planners both take it or every unrelated edit refuses the release.
    @Test
    void aPlansMarkIsTheTextOfThePlanFieldGuardedOnTheVersionRead() {
        final IssueRef ref = rig.tracker.seed("Plan", "Backlog");
        final BatchesRig.Plans plans = plans(ref);
        final Command.Write write =
                new Command.Write(
                        "mark",
                        ref.value(),
                        Writes.plans(Map.of(ref.value(), "host-1/plan-2")),
                        Basis.none(),
                        Recheck.none());

        final Batch batch = only(plans.plan(write));

        assertThat(batch.commands())
                .as("the plan's text in the Plan field")
                .singleElement()
                .isEqualTo(
                        new SetField(
                                batch.commands().getFirst().id(),
                                ref,
                                PLAN,
                                new FieldValue.Text("host-1/plan-2")));
        assertThat(batch.expectations())
                .as("on the version read, the one field, and that the issue stays on the board")
                .containsExactly(
                        new org.fuin.porelo.issues.api.command.Expectation(
                                ref,
                                plans.seen.issue(ref.value()).version(),
                                parts(new Part.BoardField(PLAN), Part.Own.ON_BOARD)));
    }

    // Harm: a release on a board without the field Plan sends a write the tracker cannot keep,
    // or runs with its issues unclaimed.
    @Test
    void aPlansMarkOnABoardWithoutThePlanFieldIsRefusedNamingTheField() {
        final IssueRef ref = rig.tracker.seed("Plan", "Backlog");
        final Seen seen = rig.seen(ref);
        final Command.Write write =
                new Command.Write(
                        "mark",
                        ref.value(),
                        Writes.plans(Map.of(ref.value(), "host-1/plan-2")),
                        Basis.none(),
                        Recheck.none());

        assertThatThrownBy(
                        () ->
                                rig.batches(seen, false)
                                        .plan(List.of(write), BatchesRig.board(seen), Map.of()))
                .isInstanceOfSatisfying(
                        StoreException.NotSavable.class,
                        refused -> {
                            assertThat(refused.field()).isEqualTo("Plan");
                            assertThat(refused.getMessage()).contains("no text field Plan");
                        });
    }

    // Harm: an ended plan's issue kept held, or a clear sent for a field already empty.
    @Test
    void anEmptyPlanClearsTheFieldAndAnEmptyFieldIsLeftAlone() {
        final IssueRef held = rig.tracker.seed("Held", "Backlog");
        final IssueRef free = rig.tracker.seed("Free", "Backlog");
        rig.tracker.asPerson(
                held, entry -> entry.fields.put(PLAN, new FieldValue.Text("host-1/plan-2")));
        final Command.Write clear =
                new Command.Write(
                        "clear",
                        held.value(),
                        Writes.plans(Map.of(held.value(), "")),
                        Basis.none(),
                        Recheck.none());
        final Command.Write none =
                new Command.Write(
                        "none",
                        free.value(),
                        Writes.plans(Map.of(free.value(), "")),
                        Basis.none(),
                        Recheck.none());

        final Batch batch = only(plans(held).plan(clear));

        assertThat(batch.commands())
                .as("the Plan field set to nothing")
                .singleElement()
                .isEqualTo(new SetField(batch.commands().getFirst().id(), held, PLAN, null));
        final Batches.Plan left = plans(free).plan(none);
        assertThat(left.batches()).as("a field already empty is not written").isEmpty();
        assertThat(left.unchanged()).containsExactly("none");
    }

    // Harm: a story given a column it never has shows on the board in a state its issues, not it,
    // decide.
    @Test
    void aStoryStateIsACloseOrAReopenAlone() {
        final IssueRef open = rig.tracker.seed("Open story", null);
        final IssueRef closed = rig.tracker.seed("Closed story", null);
        rig.tracker.asPerson(closed, entry -> entry.open = false);
        final BatchesRig.Plans plans = plans(open, closed);

        final Batch close =
                only(
                        plans.plan(
                                new Command.Write(
                                        "close",
                                        open.value(),
                                        new Writes(
                                                Map.of(),
                                                Map.of(open.value(), "Done"),
                                                Map.of(),
                                                Map.of()),
                                        Basis.none(),
                                        Recheck.none())));
        final Batch reopen =
                only(
                        plans.plan(
                                new Command.Write(
                                        "reopen",
                                        closed.value(),
                                        new Writes(
                                                Map.of(),
                                                Map.of(closed.value(), "Backlog"),
                                                Map.of(),
                                                Map.of()),
                                        Basis.none(),
                                        Recheck.none())));

        assertThat(close.commands()).as("a close alone").singleElement().isInstanceOf(Close.class);
        assertThat(reopen.commands())
                .as("a reopen alone")
                .singleElement()
                .isInstanceOf(Reopen.class);
        assertThat(BatchesRig.expected(close))
                .as(
                        "whether it is open, what a move reads of its item and its board place, never a column")
                .containsExactly(
                        Map.entry(
                                open,
                                parts(
                                        Part.Own.OPEN,
                                        Part.Own.BLOCKED_BY,
                                        Part.Own.PARENT,
                                        Part.Own.CHILDREN,
                                        Part.Own.ON_BOARD)));
    }

    // Harm: fields written without a guard on each, or guarded on the board's order, make a
    // person's reordering a conflict.
    @Test
    void fieldsAreWrittenOneByOneAndTheRankIsNeverGuarded() {
        final IssueRef ref = rig.tracker.seed("Plan", "Doing");
        final Fields fields = new Fields(EnumSet.allOf(Fields.Field.class), "M", 90, "High", 5);
        final Command.SetFields set =
                new Command.SetFields("fields", ref.value(), fields, Basis.none(), Recheck.none());

        final Batch batch = only(plans(ref).plan(set));

        assertThat(batch.commands())
                .as("size, estimate, priority and rank, each a field")
                .extracting(c -> ((SetField) c).field() + "=" + ((SetField) c).value())
                .containsExactly(
                        "Size=" + new FieldValue.Option("M"),
                        "Estimate=" + new FieldValue.Number(new BigDecimal(90)),
                        "Priority=" + new FieldValue.Option("High"),
                        "Rank=" + new FieldValue.Number(new BigDecimal(5)));
        assertThat(BatchesRig.expected(batch).get(ref))
                .as("the fields but the rank")
                .contains(
                        new Part.BoardField(SIZE),
                        new Part.BoardField(ESTIMATE),
                        new Part.BoardField(PRIORITY));
    }

    // Harm: a clear of a field written as a value leaves the old figure showing.
    @Test
    void aClearedFieldIsASetFieldWithNoValue() {
        final IssueRef ref = rig.tracker.seed("Plan", "Doing");
        rig.tracker.asPerson(ref, entry -> entry.fields.put(SIZE, new FieldValue.Option("S")));
        final Command.SetFields set =
                new Command.SetFields(
                        "clear",
                        ref.value(),
                        new Fields(Set.of(Fields.Field.SIZE), null, null, null, null),
                        Basis.none(),
                        Recheck.none());

        final Batch batch = only(plans(ref).plan(set));

        assertThat(batch.commands())
                .as("the size set to nothing")
                .singleElement()
                .isEqualTo(new SetField(batch.commands().getFirst().id(), ref, SIZE, null));
    }

    // Harm: a rank written alone and guarded on itself conflicts whenever the board is
    // reordered, which is the one thing that must never conflict.
    @Test
    void aRankAloneIsWrittenOverWhateverStands() {
        final IssueRef ref = rig.tracker.seed("Plan", "Doing");
        final Command.SetFields set =
                new Command.SetFields(
                        "rank",
                        ref.value(),
                        new Fields(Set.of(Fields.Field.RANK), null, null, null, 3),
                        Basis.none(),
                        Recheck.none());

        final Batch batch = only(plans(ref).plan(set));

        assertThat(BatchesRig.expected(batch))
                .as("no expectation names the board's order, as a part or as the field")
                .containsExactly(Map.entry(ref, parts(Part.Own.ON_BOARD)));
        assertThat(batch.commands())
                .as("the rank field is written")
                .singleElement()
                .isEqualTo(
                        new SetField(
                                batch.commands().getFirst().id(),
                                ref,
                                RANK,
                                new FieldValue.Number(new BigDecimal(3))));
    }

    // Harm: a section edit guarded on less than the body writes a section over a change a person
    // made to another one of the same body.
    @Test
    void aSectionEditIsGuardedOnTheBody() {
        final IssueRef ref = rig.tracker.seed("Plan", "Doing");
        final TextEdit edit =
                new TextEdit(
                        TextEdit.Kind.ISSUE,
                        null,
                        Map.of(TextEdit.Part.PLAN, "Do it in two steps."),
                        Set.of());
        final Command.SetText set =
                new Command.SetText("text", ref.value(), edit, Basis.none(), Recheck.none());
        final BatchesRig.Plans plans = plans(ref);

        final Batch batch = only(plans.plan(set));

        assertThat(batch.commands())
                .as("the body, built from the body seen")
                .singleElement()
                .isEqualTo(
                        new SetBody(
                                batch.commands().getFirst().id(),
                                ref,
                                BodySections.edited(
                                        ref.value(), plans.seen.issue(ref.value()).body(), edit)));
        assertThat(BatchesRig.expected(batch))
                .as("the body")
                .containsExactly(Map.entry(ref, parts(Part.Own.BODY, Part.Own.ON_BOARD)));
    }

    // Harm: a title and topic labels written with the text but left out of the guard change what a
    // person edited meanwhile.
    @Test
    void aTitleAndTopicLabelsGoWithTheTextAndAreGuarded() {
        final IssueRef ref = rig.tracker.seed("Plan", "Doing");
        final String topic = TopicLabels.NAMES.getFirst();
        rig.tracker.label(topic);
        final TextEdit edit =
                new TextEdit(
                        TextEdit.Kind.ISSUE,
                        "A better title",
                        Map.of(),
                        Set.of(),
                        List.of(topic),
                        List.of(),
                        List.of());
        final Command.SetText set =
                new Command.SetText("text", ref.value(), edit, Basis.none(), Recheck.none());

        final Batch batch = only(plans(ref).plan(set));

        assertThat(batch.commands())
                .as("the title, then the topic label added")
                .satisfiesExactly(
                        c -> assertThat(c).isInstanceOf(SetTitle.class),
                        c ->
                                assertThat(c)
                                        .isEqualTo(
                                                new SetLabels(
                                                        c.id(),
                                                        ref,
                                                        new Members.Changed<>(
                                                                List.of(topic), List.of()))));
        assertThat(BatchesRig.expected(batch))
                .as("title and labels")
                .containsExactly(
                        Map.entry(ref, parts(Part.Own.TITLE, Part.Own.LABELS, Part.Own.ON_BOARD)));
    }

    // Harm: a text that changes nothing still written moves the version and conflicts later.
    @Test
    void aTextThatChangesNothingIsUnchanged() {
        final IssueRef ref = rig.tracker.seed("Plan", "Doing");
        final Command.SetText set =
                new Command.SetText(
                        "same",
                        ref.value(),
                        new TextEdit(TextEdit.Kind.ISSUE, "Plan", Map.of(), Set.of()),
                        Basis.none(),
                        Recheck.none());

        final Batches.Plan plan = plans(ref).plan(set);

        assertThat(plan.batches()).as("nothing to write").isEmpty();
        assertThat(plan.unchanged()).as("named as unchanged").containsExactly("same");
    }

    // Harm: blockers written as a whole list drop a blocker the board does not show, which the
    // person set at the tracker.
    @Test
    void blockersChangeByWhatTheBoardShowsAndKeepWhatItDoesNot() {
        final IssueRef a = rig.tracker.seed("A", "Doing");
        final IssueRef b = rig.tracker.seed("B", "Doing");
        final IssueRef c = rig.tracker.seed("C", "Doing");
        final IssueRef outside = new IssueRef("elsewhere#9");
        rig.tracker.asPerson(a, entry -> entry.blockedBy.addAll(List.of(c, outside)));
        final Command.SetBlockers set =
                new Command.SetBlockers(
                        "block", a.value(), List.of(b.value()), Basis.none(), Recheck.none());

        final Batch batch = only(plans(a, b, c).plan(set));

        assertThat(batch.commands())
                .as("b added, c removed, the blocker outside the board left")
                .singleElement()
                .isEqualTo(
                        new SetBlockers(
                                batch.commands().getFirst().id(),
                                a,
                                new Members.Changed<>(List.of(b), List.of(c))));
        assertThat(BatchesRig.expected(batch))
                .as("the blockers of the issue; the blockers named are no targets")
                .containsExactly(Map.entry(a, parts(Part.Own.BLOCKED_BY, Part.Own.ON_BOARD)));
    }

    // Harm: a story's issues set without guarding the stories they leave and the issues that move
    // hangs an issue under two stories.
    @Test
    void aStoryIssuesListIsTheChildrenGuardedOnEveryItemItMoves() {
        final IssueRef story = rig.story("Story");
        final IssueRef other = rig.story("Other story");
        final IssueRef x = rig.tracker.seed("X", "Doing");
        final IssueRef y = rig.tracker.seed("Y", "Doing");
        final IssueRef z = rig.tracker.seed("Z", "Doing");
        final IssueRef w = rig.tracker.seed("W", "Doing");
        link(story, x);
        link(story, y);
        link(other, w);
        final Command.SetStoryIssues set =
                new Command.SetStoryIssues(
                        "issues",
                        story.value(),
                        List.of(y.value(), z.value(), w.value()),
                        Basis.none(),
                        Recheck.none());

        final Batch batch = only(plans(story, other, x, y, z, w).plan(set));

        assertThat(batch.commands())
                .as(
                        "the issue taken from the other story leaving it first, so the tracker"
                                + " answers that story; then the children as they are to be, in"
                                + " order")
                .containsExactly(
                        new SetChildren(
                                batch.commands().getFirst().id(),
                                other,
                                new Members.Changed<>(List.of(), List.of(w))),
                        new SetChildren(
                                batch.commands().get(1).id(),
                                story,
                                new Members.Exactly<>(List.of(y, z, w))));
        assertThat(BatchesRig.expected(batch))
                .as(
                        "the story's children, the parent of each issue that leaves or joins and the"
                                + " children of the story one leaves")
                .containsOnly(
                        Map.entry(story, parts(Part.Own.CHILDREN, Part.Own.ON_BOARD)),
                        Map.entry(other, parts(Part.Own.CHILDREN, Part.Own.ON_BOARD)),
                        Map.entry(x, parts(Part.Own.PARENT)),
                        Map.entry(z, parts(Part.Own.PARENT)),
                        Map.entry(w, parts(Part.Own.PARENT)));
    }

    // Harm: a new issue that is not put on the board, moved, given its fields and hung under its
    // story last is made half and left for a person to finish.
    @Test
    void aNewIssueIsMadeOnTheBoardWithItsFieldsAndHungUnderItsStory() {
        final IssueRef story = rig.tracker.seed("Story", null);
        final String topic = TopicLabels.NAMES.getFirst();
        rig.tracker.label(topic);
        final NewIssue issue =
                new NewIssue(
                        "memory",
                        "Make it",
                        "It works.",
                        "M",
                        Worker.AGENT,
                        null,
                        "High",
                        story.value(),
                        "Doing",
                        List.of(topic),
                        45);
        final Command.CreateIssue create =
                new Command.CreateIssue("new", issue, Basis.none(), Recheck.none());
        final BatchesRig.Plans plans = plans(story);

        final Batch batch = only(plans.plan(create));

        final var local = Batches.issueLocal("new", 0);
        assertThat(batch.commands())
                .as("create, labels, on the board, state, fields, then under the story")
                .extracting(c -> c.getClass().getSimpleName())
                .containsExactly(
                        "CreateIssue",
                        "SetLabels",
                        "PutOnBoard",
                        "MoveTo",
                        "SetField",
                        "SetField",
                        "SetField",
                        "SetField",
                        "SetField",
                        "SetChildren");
        final CreateIssue made = (CreateIssue) batch.commands().getFirst();
        assertThat(made.as()).as("named for the command").isEqualTo(local);
        assertThat(made.scope()).as("in the repository's scope").isEqualTo(rig.tracker.scope());
        assertThat(made.title()).as("the title").isEqualTo("Make it");
        assertThat(made.body())
                .as("the body of the issue")
                .isEqualTo(NewItemTexts.issueBody(issue));
        assertThat(batch.commands().subList(4, 9))
                .as("size, estimate, worker, priority and the rank the ranker gave")
                .extracting(c -> ((SetField) c).field() + "=" + ((SetField) c).value())
                .containsExactly(
                        "Size=" + new FieldValue.Option("M"),
                        "Estimate=" + new FieldValue.Number(new BigDecimal(45)),
                        "Worker=" + new FieldValue.Option("Agent"),
                        "Priority=" + new FieldValue.Option("High"),
                        "Rank=" + new FieldValue.Number(new BigDecimal(BatchesRig.RANK)));
        assertThat(BatchesRig.expected(batch))
                .as("only the story it is hung under, in its children and still open")
                .containsExactly(
                        Map.entry(
                                story, parts(Part.Own.CHILDREN, Part.Own.OPEN, Part.Own.ON_BOARD)));
        assertThat(batch.commands().getLast())
                .as("last under the story")
                .isEqualTo(
                        new SetChildren(
                                batch.commands().getLast().id(), story, Members.add(local)));
    }

    /** A tracker whose priorities have no option for Medium. */
    private static final PriorityOptions WITHOUT_MEDIUM =
            new PriorityOptions(Map.of("Highest", "Top", "Low", "Bottom"));

    /** The plan of one command on a tracker with the priorities given. */
    private Batches.Plan planned(final PriorityOptions options, final Command command) {
        final Seen seen = rig.seen();
        return rig.batches(seen, options).plan(List.of(command), BatchesRig.board(seen), Map.of());
    }

    private static Command.CreateIssue newIssue(final @Nullable String priority) {
        return new Command.CreateIssue(
                "new",
                new NewIssue(
                        "memory",
                        "Make it",
                        "It works.",
                        null,
                        Worker.AGENT,
                        null,
                        priority,
                        null,
                        null,
                        List.of(),
                        null),
                Basis.none(),
                Recheck.none());
    }

    private static Command.CreateIdea newIdea(final String priority) {
        return new Command.CreateIdea(
                "idea",
                new NewIdea(
                        "An idea",
                        "A gain",
                        "A test",
                        priority,
                        List.of(new NewIssue("memory", "First", "One.", "S", Worker.AGENT))),
                Basis.none(),
                Recheck.none());
    }

    // Harm: nobody can make an issue or an idea on a tracker without a Medium, refused for a
    // priority the person never named.
    @Test
    void aPriorityThePlannerFillsInIsLeftUnwrittenWhereTheTrackerHasNoOptionForIt() {
        for (final Command command : List.of(newIssue(null), newIdea("Medium"))) {
            final Batch batch = only(planned(WITHOUT_MEDIUM, command));

            assertThat(batch.commands())
                    .as("%s is made", command.id())
                    .anyMatch(CreateIssue.class::isInstance);
            assertThat(batch.commands())
                    .as("%s is given a rank and no priority", command.id())
                    .filteredOn(SetField.class::isInstance)
                    .extracting(c -> ((SetField) c).field().value())
                    .contains("Rank")
                    .doesNotContain("Priority");
        }
    }

    // Harm: an open issue cannot be put on the board of a tracker without a Medium.
    @Test
    void anIssueAddedToTheBoardIsGivenNoPriorityTheTrackerHasNoOptionFor() {
        final IssueRef ref = rig.tracker.seed("Off the board", null);
        final Seen seen = rig.seen(ref);

        final Batch batch =
                only(
                        rig.batches(seen, WITHOUT_MEDIUM)
                                .plan(
                                        List.of(
                                                new Command.AddUnlisted(
                                                        "add",
                                                        ref.value(),
                                                        Basis.none(),
                                                        Recheck.none())),
                                        BatchesRig.board(seen),
                                        Map.of()));

        assertThat(batch.commands())
                .as("a rank and no priority")
                .filteredOn(SetField.class::isInstance)
                .extracting(c -> ((SetField) c).field().value())
                .contains("Rank")
                .doesNotContain("Priority");
    }

    // Harm: a priority a person chose is dropped unsaid, or written as a word the tracker lacks.
    @Test
    void aPriorityAPersonChoseIsRefusedWhereTheTrackerHasNoOptionForIt() {
        for (final Command command :
                List.of(newIssue("Medium"), newIssue("High"), newIdea("High"))) {
            assertThatThrownBy(() -> planned(WITHOUT_MEDIUM, command))
                    .as("%s", command)
                    .isInstanceOf(StoreException.NotSavable.class)
                    .hasMessageContaining("A priority on the tracker is Highest or Low");
        }
        assertThat(
                        only(planned(WITHOUT_MEDIUM, newIssue("Highest"))).commands().stream()
                                .filter(SetField.class::isInstance)
                                .map(c -> ((SetField) c).value()))
                .as("one with an option is written as the tracker's own word")
                .contains(new FieldValue.Option("Top"));
    }

    // Harm: an idea made with its issues in separate calls leaves a story without its issues when
    // one call fails.
    @Test
    void aNewIdeaIsOneBatchOfTheStoryItsIssuesAndTheirLinks() {
        final NewIssue first = new NewIssue("memory", "First", "One.", "S", Worker.AGENT);
        final NewIssue second = new NewIssue("other", "Second", "Two.", "S", Worker.MANUAL);
        final NewIdea idea =
                new NewIdea("An idea", "A gain", "A test", "High", List.of(first, second));
        final Command.CreateIdea create =
                new Command.CreateIdea("idea", idea, Basis.none(), Recheck.none());

        final Batch batch = only(plans().plan(create));

        final CreateIssue story = (CreateIssue) batch.commands().getFirst();
        assertThat(story.type()).as("of the issue type Story").isEqualTo("Story");
        assertThat(story.as()).as("named for the command").isEqualTo(Batches.storyLocal("idea"));
        assertThat(story.body()).as("the story's body").isEqualTo(NewItemTexts.storyBody(idea, ""));
        assertThat(batch.commands())
                .as("the story, two issues and the children of the story")
                .filteredOn(c -> c instanceof CreateIssue)
                .hasSize(3);
        assertThat(batch.commands().getLast())
                .as("the story's children are its issues in the idea's order")
                .isEqualTo(
                        new SetChildren(
                                batch.commands().getLast().id(),
                                Batches.storyLocal("idea"),
                                new Members.Exactly<>(
                                        List.of(
                                                Batches.issueLocal("idea", 0),
                                                Batches.issueLocal("idea", 1)))));
        assertThat(batch.expectations()).as("an idea changes no item that stands").isEmpty();
    }

    // Harm: a story over issues that stand, made without guarding each issue, takes one that was
    // closed or given another parent meanwhile.
    @Test
    void aStoryOverIssuesThatStandGuardsEachOfThem() {
        final IssueRef x = rig.tracker.seed("X", "Doing");
        final IssueRef y = rig.tracker.seed("Y", "Doing");
        final StoryFromIssues from =
                new StoryFromIssues(
                        "A story", "A gain", "A test", "High", List.of(x.value(), y.value()));
        final Command.CreateStory create =
                new Command.CreateStory("story", from, Basis.none(), Recheck.none());

        final Batch batch = only(plans(x, y).plan(create));

        final CreateIssue story = (CreateIssue) batch.commands().getFirst();
        assertThat(story.body())
                .as("the body carries the request's marker, so a repeat is known")
                .contains(from.marker());
        assertThat(batch.commands().getLast())
                .as("the issues hang under it in the story's order")
                .isEqualTo(
                        new SetChildren(
                                batch.commands().getLast().id(),
                                Batches.storyLocal("story"),
                                new Members.Exactly<>(List.of(x, y))));
        final Set<Part> guarded =
                parts(Part.Own.PARENT, Part.Own.OPEN, Part.Own.COLUMN, Part.Own.ON_BOARD);
        assertThat(BatchesRig.expected(batch))
                .as("each issue's parent, openness, column and board place")
                .containsOnly(Map.entry(x, guarded), Map.entry(y, guarded));
    }

    // Harm: an unlisted issue added without its values lands on the board with no state, worker
    // or rank; added without a guard it takes one a person changed meanwhile.
    @Test
    void anUnlistedIssueIsPutOnTheBoardWithItsValuesAndGuarded() {
        final IssueRef ref = rig.tracker.seed("Elsewhere", null);
        final Command.AddUnlisted add =
                new Command.AddUnlisted("add", ref.value(), Basis.none(), Recheck.none());

        final Batch batch = only(plans(ref).plan(add));

        assertThat(batch.commands())
                .as("on the board, in the first state, as manual work, with a priority and a rank")
                .extracting(c -> c.getClass().getSimpleName())
                .containsExactly("PutOnBoard", "MoveTo", "SetField", "SetField", "SetField");
        assertThat(((MoveTo) batch.commands().get(1)).column())
                .as("the workflow's first state")
                .isEqualTo("Backlog");
        assertThat(batch.commands().get(0)).isInstanceOf(PutOnBoard.class);
        assertThat(BatchesRig.expected(batch).get(ref))
                .as("what the offer rested on")
                .contains(
                        Part.Own.ON_BOARD,
                        Part.Own.OPEN,
                        Part.Own.TITLE,
                        Part.Own.TYPE,
                        Part.Own.PARENT,
                        Part.Own.BLOCKED_BY);
    }

    // Harm: a comment guarded on the issue conflicts with every change, though a comment
    // overwrites nothing.
    @Test
    void aCommentIsWrittenWithoutAnExpectation() {
        final IssueRef ref = rig.tracker.seed("Plan", "Doing");

        final Batch batch =
                only(plans(ref).plan(new Command.Comment("note", ref.value(), "Seen by Porelo")));

        assertThat(batch.commands())
                .as("one comment")
                .singleElement()
                .isEqualTo(new AddComment(batch.commands().getFirst().id(), ref, "Seen by Porelo"));
        assertThat(batch.expectations()).as("nothing is expected").isEmpty();
    }

    // Harm: a label correction sent as an item's change is refused by a tracker that keeps its
    // label list apart from its issues.
    @Test
    void aLabelCorrectionIsTheScopesLabelCommands() {
        final RepositoryWarning.Call create =
                new RepositoryWarning.Call(
                        RepositoryWarning.Call.Action.CREATE, "security", "b60205", "A guard");
        final RepositoryWarning.Call update =
                new RepositoryWarning.Call(
                        RepositoryWarning.Call.Action.UPDATE, "tests", "fbca04", "Tests");
        final RepositoryWarning.Call delete =
                new RepositoryWarning.Call(RepositoryWarning.Call.Action.DELETE, "bug", null, null);
        final Command.CorrectLabels correct =
                new Command.CorrectLabels("labels", "memory", List.of(delete, create, update));

        final Batch batch = only(plans().plan(correct));

        assertThat(batch.commands())
                .as("delete, create and update, each in the scope")
                .satisfiesExactly(
                        c ->
                                assertThat(c)
                                        .isEqualTo(
                                                new DeleteLabel(
                                                        c.id(), rig.tracker.scope(), "bug")),
                        c ->
                                assertThat(c)
                                        .isEqualTo(
                                                new CreateLabel(
                                                        c.id(),
                                                        rig.tracker.scope(),
                                                        new org.fuin.porelo.issues.api.model.Label(
                                                                "security", "b60205", "A guard"))),
                        c ->
                                assertThat(c)
                                        .isEqualTo(
                                                new UpdateLabel(
                                                        c.id(),
                                                        rig.tracker.scope(),
                                                        "tests",
                                                        new LabelEdit(null, "fbca04", "Tests"))));
        assertThat(batch.expectations()).as("no issue is read").isEmpty();
    }

    // Harm: a stage result that misses its body or its comment leaves the issue looking unworked,
    // and one that adds its own figures counts the work its run adds a second time.
    @Test
    void aStageResultMovesTheIssueAndWritesItsBodyAndCommentButAddsNoFigures() {
        final IssueRef ref = rig.tracker.seed("Plan", "Backlog");
        final StageResult.ForIssue given =
                new StageResult.ForIssue(
                        ref.value(),
                        "Backlog",
                        "Doing",
                        null,
                        "M",
                        "It touches two modules.",
                        60,
                        List.of(),
                        List.of());
        final StageResult result = new StageResult(StageResult.Kind.ESTIMATE, List.of(given));
        final StageEntry entry =
                new StageEntry("k1", "plan", "ok", "agent", null, null, 12.5, 0, Map.of());
        final BatchesRig.Plans plans = plans(ref);

        final Batches.Plan plan = plans.planResult(result, entry);

        final Batch batch = only(plan);
        assertThat(plan.batches().getFirst().commands())
                .as("named for its command")
                .containsExactly("result");
        assertThat(batch.commands())
                .as("the move, the body and the stage's comment")
                .extracting(c -> c.getClass().getSimpleName())
                .contains("MoveTo", "SetBody", "AddComment");
        assertThat(batch.commands())
                .filteredOn(c -> c instanceof SetField)
                .extracting(c -> ((SetField) c).field().value())
                .as("size and estimate alone")
                .containsExactly("Size", "Estimate");
        assertThat(BatchesRig.expected(batch).get(ref))
                .as("the whole issue, since the stage's comment is never posted twice")
                .isEmpty();
    }

    // Harm: a readiness verdict that loses why an issue is not ready sends it back with no reason.
    @Test
    void aReadinessVerdictMovesTheIssueAndKeepsItsReason() {
        final IssueRef ref = rig.tracker.seed("Plan", "Doing");
        final StageResult.Verdict verdict =
                new StageResult.Verdict(ref.value(), "Doing", "Backlog", "It names no plan");
        final StageResult result =
                new StageResult(StageResult.Kind.READINESS, List.of(), List.of(verdict));

        final Batch batch = only(plans(ref).planResult(result, null));

        assertThat(batch.commands())
                .as("the move, then the reason as a comment")
                .satisfiesExactly(
                        c -> assertThat(c).isInstanceOf(MoveTo.class),
                        c ->
                                assertThat(c)
                                        .isEqualTo(
                                                new AddComment(
                                                        c.id(),
                                                        ref,
                                                        ReadinessComment.write(
                                                                new Writes.Reason(
                                                                        "Backlog",
                                                                        "It names no plan")))));
    }

    // Harm: a command naming an issue the window never saw written against a guessed reference.
    @Test
    void aCommandOnAnIssueNotSeenIsRefused() {
        final IssueRef ref = rig.tracker.seed("Plan", "Doing");
        final BatchesRig.Plans plans = plans(ref);

        assertThatThrownBy(() -> plans.plan(BatchesRig.move("memory#99", "Done")))
                .as("no guess")
                .isInstanceOf(StoreException.NoSuchIssue.class);
    }

    // Harm: a batch the tracker accepts but that does not do what the command meant.
    @Test
    void aMoveThatClosesLeavesTheIssueClosedInItsColumnOnTheTracker() {
        final IssueRef ref = rig.tracker.seed("Plan", "Doing");

        final BatchResult result =
                rig.tracker.execute(
                        only(plans(ref).plan(BatchesRig.move(ref.value(), "Done"))),
                        TrackerLimits.WRITE_WITHIN);

        assertThat(result).as("written").isInstanceOf(BatchResult.Written.class);
        final Issue now = BatchesRig.issue(rig.tracker, ref);
        assertThat(now.open()).as("closed").isFalse();
        assertThat(now.closeReason()).as("as completed").isEqualTo(CloseReason.COMPLETED);
        assertThat(now.column()).as("in the column of the state").isEqualTo("Done");
    }

    // Harm: an idea's batch that does not build the story's tree on the tracker.
    @Test
    void aNewIdeaBuildsItsStoryAndIssuesOnTheTracker() {
        final NewIssue first = new NewIssue("memory", "First", "One.", "S", Worker.AGENT);
        final NewIdea idea = new NewIdea("An idea", "A gain", "A test", "High", List.of(first));
        final Batch batch =
                only(
                        plans().plan(
                                        new Command.CreateIdea(
                                                "idea", idea, Basis.none(), Recheck.none())));

        final BatchResult result = rig.tracker.execute(batch, TrackerLimits.WRITE_WITHIN);

        assertThat(result).as("written").isInstanceOf(BatchResult.Written.class);
        final BatchResult.Written written = (BatchResult.Written) result;
        final IssueRef story = written.created().get(Batches.storyLocal("idea"));
        final IssueRef child = written.created().get(Batches.issueLocal("idea", 0));
        final Issue storyNow = BatchesRig.issue(rig.tracker, story);
        assertThat(storyNow.type()).as("a story").isEqualTo("Story");
        assertThat(storyNow.children()).as("its issue under it").containsExactly(child);
        assertThat(BatchesRig.issue(rig.tracker, child).column())
                .as("the issue stands on the board in the first state")
                .isEqualTo("Backlog");
    }

    // Harm: an unlisted issue's add that does not reach the board on the tracker.
    @Test
    void anUnlistedIssueIsOnTheBoardOnceAdded() {
        final IssueRef ref = rig.tracker.seed("Elsewhere", null);

        rig.tracker.execute(
                only(
                        plans(ref)
                                .plan(
                                        new Command.AddUnlisted(
                                                "add", ref.value(), Basis.none(), Recheck.none()))),
                TrackerLimits.WRITE_WITHIN);

        final Issue now = BatchesRig.issue(rig.tracker, ref);
        assertThat(now.onBoard()).as("on the board").isTrue();
        assertThat(now.column()).as("in the first state").isEqualTo("Backlog");
        assertThat(now.fields().get(WORKER))
                .as("manual work")
                .isEqualTo(new FieldValue.Option("Manual"));
    }

    private void link(final IssueRef parent, final IssueRef child) {
        rig.tracker.asPerson(parent, entry -> entry.children.add(child));
        rig.tracker.asPerson(child, entry -> entry.parent = parent);
    }
}
