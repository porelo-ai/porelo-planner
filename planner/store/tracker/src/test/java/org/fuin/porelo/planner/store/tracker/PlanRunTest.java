package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.fuin.porelo.issues.api.Failure;
import org.fuin.porelo.issues.api.IssueTracker;
import org.fuin.porelo.issues.api.Progress;
import org.fuin.porelo.issues.api.TrackerException;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.command.Command.MoveTo;
import org.fuin.porelo.issues.api.command.Members;
import org.fuin.porelo.issues.api.model.BatchId;
import org.fuin.porelo.issues.api.model.CommandId;
import org.fuin.porelo.issues.api.model.FieldName;
import org.fuin.porelo.issues.api.model.Issue;
import org.fuin.porelo.issues.api.model.IssueId;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.model.LocalId;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandWritten;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.TrackerLimits;
import org.fuin.porelo.planner.store.Worker;
import org.junit.jupiter.api.Test;

/** A plan's batches go to the tracker in one call, and each planner command is answered alone. */
class PlanRunTest {

    private final BatchesRig rig = new BatchesRig();

    private final CountingTracker counting = new CountingTracker(rig.tracker);

    private final PlanRun run = new PlanRun(counting, TrackerLimits.WRITE_WITHIN);

    // Harm: a move that reads before it writes, or answers no issue to lay on the board, costs a
    // request the target of a move forbids and leaves the board showing the move unsaved.
    @Test
    void oneMoveIsOneCallOfOneBatchWithNoReadAndAnswersTheMovedIssue() {
        final IssueRef ref = rig.tracker.seed("Plan", "Backlog");
        final Batches.Plan plan =
                new BatchesRig.Plans(rig, ref).plan(BatchesRig.move(ref.value(), "Doing"));
        counting.reset();

        final PlanRun.Ran ran = run.run(plan);

        assertThat(counting.reads()).as("a move reads nothing").isEmpty();
        assertThat(counting.executes()).as("one call").hasSize(1);
        assertThat(counting.executes().getFirst()).as("of one batch").hasSize(1);
        assertThat(ran.commands())
                .as("the move is written")
                .containsExactly(new CommandWritten.Done("move-" + ref.value(), null));
        assertThat(ran.issues())
                .as("the moved issue is answered as it stands, in its new column")
                .extracting(Issue::ref, Issue::column)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(ref, "Doing"));
    }

    // Harm: forty moves sent as forty calls, one after the other, take the minutes the target of
    // a story with forty issues forbids.
    @Test
    void fortyMovesGoInOneCallAsFortyBatches() {
        final List<IssueRef> refs = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            refs.add(rig.tracker.seed("Issue " + i, "Backlog"));
        }
        final BatchesRig.Plans plans = new BatchesRig.Plans(rig, refs.toArray(IssueRef[]::new));
        final Batches.Plan plan =
                plans.plan(
                        refs.stream()
                                .map(ref -> BatchesRig.move(ref.value(), "Doing"))
                                .toArray(Command[]::new));
        counting.reset();

        final PlanRun.Ran ran = run.run(plan);

        assertThat(counting.executes()).as("one call carries every move").hasSize(1);
        assertThat(counting.executes().getFirst())
                .as("each move a batch of its own, so one stale issue stops no other")
                .hasSize(40);
        assertThat(counting.reads()).as("no read").isEmpty();
        assertThat(ran.commands())
                .as("every move is written")
                .hasSize(40)
                .allMatch(CommandWritten.Done.class::isInstance);
        assertThat(ran.issues()).as("every moved issue is answered").hasSize(40);
    }

    // Harm: a write over a person's change at the tracker loses that change without a word, and
    // half a batch written breaks the rule its judgment stood on.
    @Test
    void aChangeByAPersonIsAConflictWithItsPlacesAndNothingOfTheBatchIsWritten() {
        final IssueRef ref = rig.tracker.seed("Plan", "Backlog");
        final BatchesRig.Plans plans = new BatchesRig.Plans(rig, ref);
        final Batches.Plan plan =
                plans.plan(
                        BatchesRig.move(ref.value(), "Doing"),
                        BatchesRig.worker(ref.value(), Worker.MANUAL));
        assertThat(plan.batches()).as("one issue's commands share a batch").hasSize(1);
        rig.tracker.asPerson(ref, entry -> entry.column = "Done");

        final PlanRun.Ran ran = run.run(plan);

        assertThat(ran.commands())
                .as("both commands are a conflict at the state, naming the issue that moved")
                .containsExactly(
                        new CommandWritten.Conflict(
                                "move-" + ref.value(), List.of("STATE"), List.of(ref.value())),
                        new CommandWritten.Conflict(
                                "worker-" + ref.value(), List.of("STATE"), List.of(ref.value())));
        final Issue now = BatchesRig.issue(rig.tracker, ref);
        assertThat(now.column()).as("the person's change stands").isEqualTo("Done");
        assertThat(now.fields())
                .as("the worker of the same batch is not written")
                .doesNotContainKey(new FieldName("Worker"));
        assertThat(ran.issues())
                .as("the issue is answered as the person left it")
                .extracting(Issue::column)
                .containsExactly("Done");
    }

    // Harm: a save refused as changed by the tracker leaves no word of which issue and which part
    // changed, so the cause of a refusal nobody expected cannot be found.
    @Test
    void aConflictTheTrackerAnswersIsLoggedWithTheIssuesAndPartsItNames() {
        final ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(PlanRun.class);
        final ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>
                lines = new ch.qos.logback.core.read.ListAppender<>();
        lines.start();
        logger.addAppender(lines);
        try {
            final IssueRef ref = rig.tracker.seed("Plan", "Backlog");
            final Batches.Plan plan =
                    new BatchesRig.Plans(rig, ref).plan(BatchesRig.move(ref.value(), "Doing"));
            rig.tracker.asPerson(ref, entry -> entry.column = "Done");

            run.run(plan);

            assertThat(lines.list)
                    .extracting(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                    .as("the line of the conflict")
                    .anySatisfy(
                            line ->
                                    assertThat(line)
                                            .startsWith("The tracker refused batch ")
                                            .contains(ref.value() + " [")
                                            .contains("COLUMN"));
        } finally {
            logger.detachAppender(lines);
        }
    }

    // Harm: a batch the tracker refused before writing, shown as failed or written, tells the
    // person a write happened or was judged that never reached the tracker.
    @Test
    void aBatchRefusedBeforeWritingIsNotSentWithItsFailureKept() {
        final IssueRef ref = rig.tracker.seed("Plan", "Backlog");
        final Batches.Plan plan =
                new BatchesRig.Plans(rig, ref).plan(BatchesRig.move(ref.value(), "Doing"));
        final Failure refused = new Failure.Refused(null, "No permission.");
        rig.tracker.failNextExecute(refused);

        final PlanRun.Ran ran = run.run(plan);

        final String id = "move-" + ref.value();
        assertThat(ran.commands()).as("not sent").containsExactly(new CommandWritten.NotSent(id));
        assertThat(ran.failures()).as("why is kept").containsEntry(id, refused);
        assertThat(BatchesRig.issue(rig.tracker, ref).column())
                .as("nothing written")
                .isEqualTo("Backlog");
    }

    // Harm: a command the tracker failed, shown as written or unsent, is never shown to the
    // person as failed and is lost or sent again blindly.
    @Test
    void aCommandThatFailsAndKeepsNothingIsFailedWithTheFailure() {
        final IssueRef ref = rig.tracker.seed("Plan", "Backlog");
        final Batches.Plan plan =
                new Batches.Plan(
                        List.of(
                                new Batches.Planned(
                                        new Batch(
                                                new BatchId("bad"),
                                                List.of(
                                                        new MoveTo(
                                                                new CommandId("bad/move"),
                                                                ref,
                                                                "Nowhere"))),
                                        List.of("bad"))),
                        List.of());

        final PlanRun.Ran ran = run.run(plan);

        assertThat(ran.commands()).as("one outcome").hasSize(1);
        assertThat(ran.commands().getFirst())
                .as("failed, for certain")
                .isInstanceOf(CommandWritten.Failed.class);
        final CommandWritten.Failed failed = (CommandWritten.Failed) ran.commands().getFirst();
        assertThat(((TrackerException) failed.why()).failure())
                .as("with the tracker's failure")
                .isInstanceOf(Failure.Invalid.class);
    }

    // Harm: a rate limit lost in the answer makes the store ask again at once, into the hold, or
    // keep a clock of its own the adapter alone owns.
    @Test
    void aRateLimitLeavesEveryCommandNotSentAndTellsHowLongToWait() {
        final IssueRef one = rig.tracker.seed("One", "Backlog");
        final IssueRef two = rig.tracker.seed("Two", "Backlog");
        final Batches.Plan plan =
                new BatchesRig.Plans(rig, one, two)
                        .plan(
                                BatchesRig.move(one.value(), "Doing"),
                                BatchesRig.move(two.value(), "Doing"));
        rig.tracker.failNextExecute(
                new Failure.RateLimited(Duration.ofSeconds(42), "Rate limit reached."));

        final PlanRun.Ran ran = run.run(plan);

        assertThat(ran.commands())
                .as("every command is unsent")
                .containsExactly(
                        new CommandWritten.NotSent("move-" + one.value()),
                        new CommandWritten.NotSent("move-" + two.value()));
        assertThat(ran.retryAfter()).as("the wait is readable").contains(Duration.ofSeconds(42));
        assertThat(ran.issues()).as("no issue answered").isEmpty();
    }

    // Harm: a rate limit thrown by the call instead of answered per batch is taken as a write of
    // unknown outcome, held for the owner account although nothing was sent.
    @Test
    void aRateLimitThrownByTheCallLeavesEveryCommandNotSentWithItsWait() {
        final IssueRef ref = rig.tracker.seed("Plan", "Backlog");
        final Batches.Plan plan =
                new BatchesRig.Plans(rig, ref).plan(BatchesRig.move(ref.value(), "Doing"));
        final PlanRun throwing =
                new PlanRun(
                        throwing(
                                new TrackerException(
                                        new Failure.RateLimited(
                                                Duration.ofSeconds(7), "Rate limit reached."))),
                        TrackerLimits.WRITE_WITHIN);

        final PlanRun.Ran ran = throwing.run(plan);

        assertThat(ran.commands())
                .as("not sent")
                .containsExactly(new CommandWritten.NotSent("move-" + ref.value()));
        assertThat(ran.retryAfter()).as("the wait is kept").contains(Duration.ofSeconds(7));
    }

    // Harm: a write given no time, or another than the planner was set to, is given up by the
    // tracker before its lookup of a lost answer ended, and stays unknown for a person.
    @Test
    void theTrackerIsGivenTheTimeOfTheRunForItsWrite() {
        final IssueRef ref = rig.tracker.seed("Plan", "Backlog");
        final Batches.Plan plan =
                new BatchesRig.Plans(rig, ref).plan(BatchesRig.move(ref.value(), "Doing"));

        new PlanRun(counting, Duration.ofSeconds(180)).run(plan);

        assertThat(counting.times()).as("the run's own time").containsOnly(Duration.ofSeconds(180));
    }

    // Harm: a call that broke after it may have been sent, answered as not sent, is sent again
    // blindly and may write twice.
    @Test
    void aCallThatBrokeWithoutATrackersAnswerIsUnknown() {
        final IssueRef ref = rig.tracker.seed("Plan", "Backlog");
        final Batches.Plan plan =
                new BatchesRig.Plans(rig, ref).plan(BatchesRig.move(ref.value(), "Doing"));
        final PlanRun throwing =
                new PlanRun(
                        throwing(new IllegalStateException("The connection broke.")),
                        TrackerLimits.WRITE_WITHIN);

        final PlanRun.Ran ran = throwing.run(plan);

        assertThat(ran.commands())
                .as("the outcome is unknown")
                .singleElement()
                .isInstanceOf(CommandWritten.Unknown.class);
    }

    // Harm: a command spread over batches answered by one batch alone shows a write as whole
    // that failed in part, or as not written although half of it stands, so the written half is
    // sent again.
    @Test
    void aCommandSpreadOverTwoBatchesWrittenInOneAndFailedInTheOtherIsPartly() {
        final IssueRef one = rig.tracker.seed("One", "Backlog");
        final IssueRef two = rig.tracker.seed("Two", "Backlog");
        final Batches.Plan plan =
                new Batches.Plan(
                        List.of(
                                new Batches.Planned(
                                        new Batch(
                                                new BatchId("spread-1"),
                                                List.of(
                                                        new MoveTo(
                                                                new CommandId("spread/one"),
                                                                one,
                                                                "Doing"))),
                                        List.of("spread")),
                                new Batches.Planned(
                                        new Batch(
                                                new BatchId("spread-2"),
                                                List.of(
                                                        new MoveTo(
                                                                new CommandId("spread/two"),
                                                                two,
                                                                "Nowhere"))),
                                        List.of("spread"))),
                        List.of());

        final PlanRun.Ran ran = run.run(plan);

        assertThat(counting.executes()).as("both batches in one call").hasSize(1);
        assertThat(ran.commands())
                .as("one outcome: written in part")
                .singleElement()
                .isInstanceOf(CommandWritten.Partly.class);
    }

    // Harm: an issue closed whose closing comment never left is told as saved, and the person's
    // reason is lost without a word.
    @Test
    void aCommandWhoseLastStepWasNotSentIsWrittenInPartWithWhatStoppedIt() {
        final IssueRef ref = rig.tracker.seed("Plan", "Backlog");
        final Failure limit = new Failure.RateLimited(Duration.ofSeconds(42), "Too many.");
        final CommandId other = new CommandId("other/move");
        final CommandId move = new CommandId("close/move");
        final CommandId comment = new CommandId("close/reason");
        final Batches.Plan plan =
                new Batches.Plan(
                        List.of(
                                new Batches.Planned(
                                        new Batch(
                                                new BatchId("close+other"),
                                                List.of(
                                                        new MoveTo(move, ref, "Doing"),
                                                        new MoveTo(other, ref, "Doing"),
                                                        new org.fuin.porelo.issues.api.command
                                                                .Command.AddComment(
                                                                comment, ref, "Why."))),
                                        List.of("close", "other"))),
                        List.of());
        final PlanRun cut =
                new PlanRun(
                        answering(
                                batch ->
                                        new BatchResult.Written(
                                                batch.id(),
                                                List.of(
                                                        new org.fuin.porelo.issues.api.command
                                                                .CommandResult.Done(move),
                                                        new org.fuin.porelo.issues.api.command
                                                                .CommandResult.Failed(other, limit),
                                                        new org.fuin.porelo.issues.api.command
                                                                .CommandResult.NotSent(comment)),
                                                java.util.Map.of(),
                                                java.util.Map.of(),
                                                List.of())),
                        TrackerLimits.WRITE_WITHIN);

        final PlanRun.Ran ran = cut.run(plan);

        assertThat(ran.commands().getFirst())
                .as("the move with its comment")
                .isInstanceOfSatisfying(
                        CommandWritten.Partly.class,
                        partly ->
                                assertThat(((TrackerException) partly.why()).failure())
                                        .as("what stopped it")
                                        .isEqualTo(limit));
    }

    // Harm: a call that may have left before it failed, answered as not sent, is sent again and
    // makes its new issue twice.
    @Test
    void aCreateOverACallThatThrewUnreachableIsUnknownWithTheFailureKept() {
        final Batches.Plan plan =
                new BatchesRig.Plans(rig)
                        .plan(
                                new Command.CreateIssue(
                                        "new",
                                        new NewIssue(
                                                "memory",
                                                "A new thing",
                                                "It works.",
                                                "S",
                                                Worker.AGENT,
                                                null),
                                        Basis.none(),
                                        Recheck.none()));
        final Failure unreachable = new Failure.Unreachable("The answer timed out.");
        final PlanRun throwing =
                new PlanRun(
                        throwing(new TrackerException(unreachable)), TrackerLimits.WRITE_WITHIN);

        final PlanRun.Ran ran = throwing.run(plan);

        assertThat(ran.commands())
                .as("the create may stand: its outcome is unknown")
                .singleElement()
                .isInstanceOf(CommandWritten.Unknown.class);
        final CommandWritten.Unknown unknown = (CommandWritten.Unknown) ran.commands().getFirst();
        assertThat(((TrackerException) unknown.why()).failure())
                .as("the failure is kept")
                .isEqualTo(unreachable);
    }

    // Harm: a move over a call that may have left before it failed, answered as not sent, is
    // sent again over whatever the tracker holds by then.
    @Test
    void aMoveOverACallThatThrewInternalIsUnknown() {
        final IssueRef ref = rig.tracker.seed("Plan", "Backlog");
        final Batches.Plan plan =
                new BatchesRig.Plans(rig, ref).plan(BatchesRig.move(ref.value(), "Doing"));
        final PlanRun throwing =
                new PlanRun(
                        throwing(new TrackerException(new Failure.Internal("The adapter failed."))),
                        TrackerLimits.WRITE_WITHIN);

        final PlanRun.Ran ran = throwing.run(plan);

        assertThat(ran.commands())
                .as("the move may stand: its outcome is unknown")
                .singleElement()
                .isInstanceOf(CommandWritten.Unknown.class);
    }

    // Harm: a written batch whose answer leaves out a command's result shows that command as
    // unsent or as written, when the tracker never said what became of it.
    @Test
    void aWrittenBatchThatAnswersNoResultForItsCommandsIsUnknown() {
        final IssueRef ref = rig.tracker.seed("Plan", "Backlog");
        final Batches.Plan plan =
                new BatchesRig.Plans(rig, ref)
                        .plan(
                                BatchesRig.move(ref.value(), "Doing"),
                                BatchesRig.worker(ref.value(), Worker.MANUAL));
        assertThat(plan.batches()).as("one batch of both commands").hasSize(1);
        assertThat(plan.batches().getFirst().batch().commands()).as("of two commands").hasSize(2);
        final PlanRun silent =
                new PlanRun(
                        answering(
                                batch ->
                                        new BatchResult.Written(
                                                batch.id(),
                                                List.of(),
                                                java.util.Map.of(),
                                                java.util.Map.of(),
                                                List.of())),
                        TrackerLimits.WRITE_WITHIN);

        final PlanRun.Ran ran = silent.run(plan);

        assertThat(ran.commands())
                .as("neither command's outcome is known")
                .hasSize(2)
                .allMatch(CommandWritten.Unknown.class::isInstance);
    }

    // Harm: a new issue answered without the reference the tracker gave it cannot be shown or
    // named by the window.
    @Test
    void aCreateIsDoneNamingTheNewIssue() {
        final Batches.Plan plan =
                new BatchesRig.Plans(rig)
                        .plan(
                                new Command.CreateIssue(
                                        "new",
                                        new NewIssue(
                                                "memory",
                                                "A new thing",
                                                "It works.",
                                                "S",
                                                Worker.AGENT,
                                                null),
                                        Basis.none(),
                                        Recheck.none()));

        final PlanRun.Ran ran = run.run(plan);

        assertThat(ran.commands()).as("one outcome").hasSize(1);
        final CommandWritten.Done done = (CommandWritten.Done) ran.commands().getFirst();
        assertThat(done.created()).as("the create is named").isNotNull();
        assertThat(ran.issues())
                .as("the new issue is answered under that name")
                .extracting(issue -> issue.ref().value())
                .contains(java.util.Objects.requireNonNull(done.created()).item());
    }

    // Harm: an issue a batch hung under a new story and took out again is laid back under it, and
    // one that moved on to a second new story is shown under both.
    @Test
    void aMadeIssueIsToldWithTheLinksTheLastCommandOfItsBatchLeft() {
        final IssueRef one = rig.tracker.seed("One", "Backlog");
        final IssueRef two = rig.tracker.seed("Two", "Backlog");
        final IssueRef three = rig.tracker.seed("Three", "Backlog");
        final LocalId story = new LocalId("story");
        final LocalId other = new LocalId("other");
        final LocalId child = new LocalId("child");
        final Batch batch =
                new Batch(
                        new BatchId("links"),
                        List.of(
                                create("c1", story),
                                create("c2", other),
                                create("c3", child),
                                children("c4", story, new Members.Exactly<>(List.of(one, two))),
                                children("c5", story, new Members.Exactly<>(List.of(two, child))),
                                children(
                                        "c6",
                                        story,
                                        new Members.Changed<>(List.of(three), List.of(two))),
                                children("c7", other, Members.<IssueId>add(child))));

        final PlanRun.Ran ran =
                run.run(
                        new Batches.Plan(
                                List.of(new Batches.Planned(batch, List.of("links"))), List.of()));

        assertThat(made(ran, "c1").children()).as("the first story's").containsExactly(three);
        assertThat(made(ran, "c2").children())
                .as("the second story's")
                .containsExactlyElementsOf(refsTitled("c3"));
        assertThat(made(ran, "c3").parent())
                .as("the story the issue ended under")
                .isEqualTo(refsTitled("c2").getFirst());
    }

    private org.fuin.porelo.issues.api.command.Command create(final String id, final LocalId as) {
        return new org.fuin.porelo.issues.api.command.Command.CreateIssue(
                new CommandId(id), as, rig.tracker.scope(), id, "", null);
    }

    private static org.fuin.porelo.issues.api.command.Command children(
            final String id, final IssueId parent, final Members<IssueId> members) {
        return new org.fuin.porelo.issues.api.command.Command.SetChildren(
                new CommandId(id), parent, members);
    }

    private List<IssueRef> refsTitled(final String title) {
        return rig.tracker.refs().stream()
                .filter(ref -> rig.tracker.copyOf(ref).title.equals(title))
                .toList();
    }

    private PlanRun.Made made(final PlanRun.Ran ran, final String title) {
        return java.util.Objects.requireNonNull(ran.made().get(refsTitled(title).getFirst()));
    }

    // Harm: a command that writes nothing sent to the tracker costs a call for nothing.
    @Test
    void aPlanOfUnchangedCommandsCallsNothing() {
        final Batches.Plan plan = new Batches.Plan(List.of(), List.of("same"));

        final PlanRun.Ran ran = run.run(plan);

        assertThat(counting.executes()).as("no call").isEmpty();
        assertThat(ran.commands())
                .as("unchanged")
                .containsExactly(new CommandWritten.Unchanged("same"));
    }

    private static IssueTracker answering(
            final java.util.function.Function<Batch, BatchResult> answer) {
        return new IssueTracker() {
            @Override
            public <R> R read(final View<R> view, final Progress progress) {
                throw new AssertionError("No read is made.");
            }

            @Override
            public List<BatchResult> execute(final List<Batch> batches, final Duration within) {
                return batches.stream().map(answer).toList();
            }
        };
    }

    private static IssueTracker throwing(final RuntimeException thrown) {
        return new IssueTracker() {
            @Override
            public <R> R read(final View<R> view, final Progress progress) {
                throw new AssertionError("No read is made.");
            }

            @Override
            public List<BatchResult> execute(final List<Batch> batches, final Duration within) {
                throw thrown;
            }
        };
    }
}
