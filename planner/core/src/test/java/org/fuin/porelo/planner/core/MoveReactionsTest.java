package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.groups.Tuple.tuple;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.IssueBuild;
import org.fuin.porelo.planner.core.work.PendingSave;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Worker;
import org.junit.jupiter.api.Test;

/**
 * What a run does about a move someone else made, read from the saves that ended, so it is done
 * once also when the planner stops right after the save.
 */
class MoveReactionsTest extends WorkRunSupport {

    @Test
    void aMoveOfAHaltedStorysIssueLiftsItsHaltAlsoWhenThePlannerStopsRightAfterTheSave() {
        // Harm: the planner stops between the save and what the run does about it, and the story
        // stays halted for good though the person or an agent answered its refused save.
        final Fixture f = new Fixture();
        f.halted();

        // The planner stops here: nobody looks at the save that ended.
        written(f, "AA1", "Review");
        final WorkRun restarted = restarted(f);

        final Run run = Objects.requireNonNull(restarted.work("ST1"));
        assertThat(run.halted()).as("the halt after the start").isFalse();
        assertThat(run.issues().get("AA1").needsYou()).as("the issue asks nobody").isFalse();
    }

    @Test
    void aMoveReadBeforeAStopIsNotReadAgainAfterIt() {
        // Harm: a move answered long ago lifts a halt or an ask raised since, so the person is
        // never told of it.
        final Fixture f = new Fixture();
        f.halted();
        written(f, "AA1", "Review");
        f.run.savesEnded();
        final Run answered = work(f.run);
        assertThat(answered.halted()).as("answered once").isFalse();
        f.record.value = withRun(f.record.value, copied(answered, false, true));

        final WorkRun restarted = restarted(f);

        assertThat(work(restarted).halted()).as("the later halt after the start").isTrue();
    }

    @Test
    void aWriteOfTheRunsThatAnswersNoMoveStillKeepsWhatWasRead() {
        // Harm: a run raises an ask after a move that concerned nobody, the planner stops, and the
        // move, read again, takes the ask away.
        final Fixture f = new Fixture();
        written(f, "AA1", "Review");
        written(f, "AA1", "Backlog");
        f.run.savesEnded();

        f.halted();
        final WorkRun restarted = restarted(f);

        assertThat(work(restarted).halted()).as("the halt raised after the move").isTrue();
    }

    @Test
    void anAskWrittenUnderTheLockAloneStandsAfterAStartThoughAMoveCameBeforeIt() {
        // Harm: the count goes forward with a run's saves alone, so a move older than the run is
        // read again at the next start and takes away that the person stopped it.
        final Fixture f = new Fixture();
        written(f, "AA1", "Review");
        written(f, "AA1", "Backlog");
        f.order();
        f.run.stop("ST1");

        final WorkRun restarted = restarted(f);

        assertThat(work(restarted).issues().get("AA1").reason())
                .as("what the stop asks")
                .isEqualTo("STOPPED");
    }

    @Test
    void aSaveOfTheRunItselfAnswersNothing() {
        // Harm: a run's own save clears the ask the same save raised.
        final Fixture f = new Fixture();
        f.halted();

        // A run's save ends without a place among the saves read.
        f.store.current = RunSaves.staged(f.store.current, Map.of("AA1", "Review"));
        f.run.savesEnded();

        assertThat(work(f.run).halted()).as("the halt").isTrue();
    }

    @Test
    void aMoveThroughStagesIsAnsweredOnce() {
        // Harm: each stage of one move writes the record and tells the windows again.
        final Fixture f = new Fixture();
        f.halted();
        final int writes = f.record.writes;

        written(f, "AA1", "Building");
        written(f, "AA1", "Reading");
        written(f, "AA1", "Review");
        f.run.savesEnded();

        assertThat(work(f.run).halted()).as("the halt").isFalse();
        assertThat(f.record.writes - writes).as("the writes for the one move").isEqualTo(1);
    }

    @Test
    void aMoveThatConcernsNoRunNeverAsksForTheLock() {
        // Harm: every move of the project waits for, or holds up, the runs' work.
        final Fixture f = new Fixture();
        f.order();
        withSecondIssueAndOtherStory(f);
        final int locks = f.record.locks;

        moved(
                f,
                List.of(new Moves.Move(false, "AA2", "Review")),
                () -> f.store.current = RunSaves.staged(f.store.current, Map.of("AA2", "Review")));

        assertThat(f.record.locks).as("the lock taken").isEqualTo(locks);
    }

    @Test
    void aMoveEndedWhileAnotherHoldsTheLockIsAnsweredOnceThatOneLetsGo() {
        // Harm: a save waits for a run's work, or its answer is lost because the lock was held.
        final Fixture f = new Fixture();
        f.halted();
        f.record.busy = true;
        written(f, "AA1", "Review");

        f.run.savesEnded();

        assertThat(work(f.run).halted()).as("while another holds the lock").isTrue();
        f.record.busy = false;
        // Any next caller of the lock is the one that answers it.
        f.run.repair();
        assertThat(work(f.run).halted()).as("once it let go").isFalse();
    }

    @Test
    void aMoveMadeWhileARunsSaveIsUnderWayIsAnsweredOnceThatSaveEnded() {
        // Harm: the answer is written over by the run's own save, or is lost behind it.
        final Fixture f = new Fixture();
        f.start(f.order().tasks().getFirst());
        final Run asking =
                withIssues(
                        work(f.run),
                        Map.of("AA1", work(f.run).issues().get("AA1").attention("FAILED")));
        final PendingSave mark =
                new PendingSave(java.util.UUID.randomUUID().toString(), List.of("AA1"));
        f.record.value = withRun(f.record.value, pending(asking, mark));
        written(f, "AA1", "Review");

        f.run.savesEnded();
        assertThat(work(f.run).issues().get("AA1").reason())
                .as("while the save is under way")
                .isEqualTo("FAILED");
        f.record.value = withRun(f.record.value, asking);
        f.run.savesEnded();

        assertThat(work(f.run).issues().get("AA1").reason())
                .as("the old ask is answered, and the task still at work asks")
                .isEqualTo("NEXT_STEP_UNAVAILABLE");
    }

    @Test
    void anAskRaisedAfterTheMoveWasReadStands() {
        // Harm: the run's save is refused because of the move, and the move then takes away what
        // the run asks about it.
        final Fixture f = new Fixture();
        f.start(f.order().tasks().getFirst());
        final Run run = work(f.run);
        final PendingSave mark =
                new PendingSave(java.util.UUID.randomUUID().toString(), List.of("AA1"));
        f.record.value = withRun(f.record.value, pending(run, mark));
        written(f, "AA1", "Review");
        f.run.savesEnded();

        f.record.value =
                withRun(
                        f.record.value,
                        withIssues(
                                run,
                                Map.of("AA1", run.issues().get("AA1").attention("SAVE_REFUSED"))));
        f.run.savesEnded();

        assertThat(work(f.run).issues().get("AA1").reason())
                .as("the ask raised since")
                .isEqualTo("SAVE_REFUSED");
    }

    @Test
    void aMoveOverTheFirstRunOfAnOlderRecordIsAnswered() {
        // Harm: the first move over a run passes as one from before the record kept its count, so
        // the story stays halted though the move answered it.
        final Fixture f = new Fixture();
        f.halted();
        final org.fuin.porelo.planner.core.work.Snapshot halted = f.record.value;
        f.record.value =
                new org.fuin.porelo.planner.core.work.Snapshot(1, Map.of())
                        .withMoves(org.fuin.porelo.planner.core.work.MovesRead.UNKNOWN);
        final MoveReactions reactions =
                new MoveReactions(
                        f.record, () -> f.queue.saves, () -> f.store.current, f.told::add);
        reactions.opened();

        final WorkRun.Mark mark = reactions.mark("first", now -> now.withRuns(2, halted.runs()));
        written(f, "AA1", "Review");
        reactions.outcome(mark, now -> now.withGeneration(now.generation() + 1));

        assertThat(Objects.requireNonNull(reactions.latest().runs().get("ST1")).halted())
                .as("the halt after the move")
                .isFalse();
    }

    @Test
    void aMoveAmongSavesKeptNoMoreAsksThePersonAboutTheIssueItsTaskWorksOn() {
        // Harm: a move nobody told the run of passes as none, so its task works on an issue that
        // was moved away and no one is told.
        final Fixture f = new Fixture();
        f.start(f.order().tasks().getFirst());
        written(f, "AA1", "Backlog");
        f.queue.saves.dropped();

        f.run.savesEnded();

        assertThat(work(f.run).issues().get("AA1").reason()).isEqualTo("NEXT_STEP_UNAVAILABLE");
        assertThat(f.told).as("the lines told").anyMatch(line -> line.contains("kept no more"));
    }

    @Test
    void aMoveMadeBeforeTheQueueLostItsCountAsksThePersonAfterTheStart() {
        // Harm: a queue that forgets its saves in a restart hides every move nobody had read.
        final Fixture f = new Fixture();
        written(f, "AA1", "Review");
        written(f, "AA1", "Backlog");
        f.start(f.order().tasks().getFirst());
        written(f, "AA1", "Backlog");

        final WorkRun restarted =
                new WorkRun(
                        f.store,
                        f.store.rules,
                        f.record,
                        f.clock,
                        f.told::add,
                        new HeldQueue(f.store));
        restarted.opened();

        assertThat(work(restarted).issues().get("AA1").reason()).isEqualTo("NEXT_STEP_UNAVAILABLE");
    }

    @Test
    void savesKeptNoMoreChangeNothingOfARunWhoseIssuesStandWhereItsTasksLeftThem() {
        // Harm: the person is asked about issues nobody moved, or a halt nobody answered goes.
        final Fixture f = new Fixture();
        f.start(f.order().tasks().getFirst());
        f.queue.saves.moved("AA9", "Backlog", "Review");
        f.queue.saves.dropped();
        final Run before = work(f.run);

        f.run.savesEnded();

        assertThat(work(f.run)).isEqualTo(before);

        f.record.value = withRun(f.record.value, copied(before, false, true));
        f.queue.saves.moved("AA9", "Backlog", "Review");
        f.queue.saves.dropped();
        f.run.savesEnded();
        assertThat(work(f.run).halted()).as("the halt").isTrue();
    }

    @Test
    void aMoveOfAStoryATaskWorksForAsksThePersonAboutTheTasksIssue() {
        // Harm: another window or an agent moves the story away from under its task, and neither
        // the person nor the run hears of it, though the person's own window asks first.
        final Fixture f = new Fixture();
        f.start(f.order().tasks().getFirst());

        f.queue.saves.moved("ST1", "Building", "Rejected");
        f.run.savesEnded();

        assertThat(work(f.run).issues().get("AA1").reason()).isEqualTo("NEXT_STEP_UNAVAILABLE");
        assertThat(work(f.run).issues().get("AA1").needsYou()).as("the person is asked").isTrue();
    }

    @Test
    void aMoveOfAStoryAnswersNothingItsIssuesAsk() {
        // Harm: the story's move alone lifts a halt or takes back an ask that is about an issue.
        final Fixture f = new Fixture();
        f.halted();

        f.queue.saves.moved("ST1", "Building", "Rejected");
        f.run.savesEnded();

        assertThat(work(f.run).halted()).as("the halt").isTrue();
    }

    @Test
    void aMoveOfATasksIssueTheRunKeepsNoProgressOfAsksThePerson() {
        // Harm: the issue is moved from under its task and the run tells nobody.
        final Fixture f = new Fixture();
        f.start(f.order().tasks().getFirst());
        f.record.value = withRun(f.record.value, withIssues(work(f.run), Map.of()));

        written(f, "AA1", "Backlog");
        f.run.savesEnded();

        assertThat(work(f.run).issues()).containsKey("AA1");
        assertThat(work(f.run).issues().get("AA1").needsYou()).as("the person is asked").isTrue();
    }

    @Test
    void aMoveOfAnIssueATaskWorksOnIsWrittenAndAsksThePerson() {
        // Harm: the move is refused though nobody holds the issue, or the task's end surprises the
        // person because nobody told them it was moved.
        final Fixture f = new Fixture();
        f.start(f.order().tasks().getFirst());
        final var saved = new java.util.concurrent.atomic.AtomicBoolean();

        moved(
                f,
                List.of(new Moves.Move(false, "AA1", "Backlog")),
                () -> {
                    f.store.current = RunSaves.staged(f.store.current, Map.of("AA1", "Backlog"));
                    return saved.getAndSet(true);
                });

        assertThat(saved).as("the move is saved").isTrue();
        final Run run = work(f.run);
        assertThat(run.stopped()).as("the run goes on").isFalse();
        assertThat(f.active("ST1")).as("its task is still at work").hasSize(1);
        assertThat(run.issues().get("AA1").reason()).isEqualTo("NEXT_STEP_UNAVAILABLE");
        assertThat(run.issues().get("AA1").needsYou()).as("the person is asked").isTrue();
    }

    @Test
    void theQuestionBeforeAMoveNamesTheRunItsTasksAndItsOffers() {
        // Harm: agents left working on a story that moved on, with nobody asked.
        final Fixture f = new Fixture();
        final var tasks = f.order().tasks();
        f.start(role(tasks, "MAIN"));
        withSecondIssueAndOtherStory(f);

        assertThat(f.run.over(List.of(new Moves.Move(false, "AA2", "Review")), LaidBoard.NONE))
                .as("a move of an issue of its story")
                .extracting(
                        RunOverMoves::story,
                        RunOverMoves::to,
                        RunOverMoves::run,
                        RunOverMoves::tasks)
                .containsExactly(tuple("ST1", "", work(f.run).id(), List.of("task")));
    }

    @Test
    void aStopRefusedForWorkNotShownEndsNothing() {
        // Harm: the stop ends a task the person was never shown, started while the question stood
        // open.
        final Fixture f = new Fixture();
        f.store.current = NextStepTest.board("Backlog", "Backlog");
        final var tasks = f.orderApart().tasks();
        f.start(role(tasks, "MAIN"));
        final RunOverMoves shown = shown(f);
        startChild(f, role(tasks, "BUILDER"));

        assertThatThrownBy(
                        () ->
                                f.run.stop(
                                        "ST1",
                                        new ShownRun(shown.run(), shown.tasks(), shown.offers()),
                                        Set::of))
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refused -> assertThat(refused.name()).isEqualTo("RunChanged"));
        assertThat(work(f.run).stopped()).as("the run goes on").isFalse();
    }

    @Test
    void aStopAfterAShownTaskEndedStillStopsTheRun() {
        // Harm: the person is asked again and again while a run's tasks end one after another.
        final Fixture f = new Fixture();
        f.store.current = NextStepTest.board("Backlog", "Backlog");
        final var tasks = f.orderApart().tasks();
        f.start(role(tasks, "MAIN"));
        startChild(f, role(tasks, "BUILDER"));
        final RunOverMoves shown = shown(f);
        endMain(f, role(tasks, "MAIN"));

        f.run.stop(
                "ST1",
                new ShownRun(
                        shown.run(),
                        shown.tasks(),
                        work(f.run).offers().stream()
                                .filter(o -> o.status().equals("OFFERED"))
                                .map(org.fuin.porelo.planner.core.work.Offer::id)
                                .toList()),
                Set::of);

        assertThat(work(f.run).stopped()).isTrue();
    }

    @Test
    void aStopMadeForAMoveThatWouldBeRefusedEndsNothing() {
        // Harm: the run is stopped and its tasks ended for a move that is then refused.
        final Fixture f = new Fixture();
        f.start(role(f.order().tasks(), "MAIN"));
        final var moves = List.of(new Moves.Move(false, "AA1", "Backlog"));
        final MovePreview preview = f.run.itemSaves().batches().preview(moves, LaidBoard.NONE);
        final String run = work(f.run).id();

        assertThatThrownBy(
                        () ->
                                f.run.stop(
                                        "ST1",
                                        new ShownRun(run, null, null),
                                        () ->
                                                f.run.itemSaves()
                                                        .batches()
                                                        .judged(
                                                                moves,
                                                                preview.basis(),
                                                                preview.digest(
                                                                        "https://example.org/old.git",
                                                                        null),
                                                                "https://example.org/new.git",
                                                                null,
                                                                LaidBoard.NONE)))
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refused -> assertThat(refused.name()).isEqualTo("PreviewChanged"));
        assertThat(work(f.run).stopped()).as("the run goes on").isFalse();
    }

    /** What the person is shown before a move of the story's issue. */
    private static RunOverMoves shown(final Fixture f) {
        return f.run.over(List.of(new Moves.Move(false, "AA1", "Backlog")), LaidBoard.NONE)
                .getFirst();
    }

    private static Run work(final WorkRun run) {
        return Objects.requireNonNull(run.work("ST1"));
    }

    /** The planner started again over the same store, record and queue. */
    private static WorkRun restarted(final Fixture f) {
        final WorkRun run =
                new WorkRun(f.store, f.store.rules, f.record, f.clock, f.told::add, f.queue);
        run.opened();
        return run;
    }

    /** Another's save writes an issue's move and ends. */
    @Test
    void theIssuesThatStillAskGoOnWhenTheLeftWorkLandedAndOneMovedByHandStays() {
        // Harm: one issue moved by hand strands the others of its task, though all its work
        // landed; or the landing takes the moved one from where the person put it.
        final Fixture f = WorkRunSupport.twoFree();
        final var build = f.order().tasks().getFirst();
        f.start(build);
        f.run.report(
                "task",
                new Report(
                        build.offer(),
                        Event.ENDED,
                        "box",
                        "workstation",
                        new Ended("2026-01-01T00:00:00Z", true, "", "Built", 1)));
        assertThat(work(f.run).issues().values().stream().map(NextStep.Progress::reason).toList())
                .as("both issues of the one task ask")
                .containsExactly("UNPUSHED", "UNPUSHED");
        written(f, "AA1", "Review");
        f.run.savesEnded();
        assertThat(work(f.run).issues().get("AA1").needsYou()).as("the move answers").isFalse();

        final Report arrived =
                new Report(
                        build.offer(),
                        Event.ENDED,
                        "box",
                        "workstation",
                        new Ended(
                                "2026-01-01T00:00:00Z",
                                true,
                                "",
                                "Built",
                                0,
                                List.of(WorkRunSupport.landing("work/built"))));
        assertThatCode(() -> f.run.landedAfterAll("task", arrived))
                .as("the landing is taken")
                .doesNotThrowAnyException();

        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("where the person put it")
                .isEqualTo("Review");
        assertThat(f.store.board().issue("AA2").orElseThrow().state())
                .as("the other goes on")
                .isEqualTo("Reading");
        assertThat(work(f.run).issues().values())
                .as("nobody is asked")
                .noneMatch(NextStep.Progress::needsYou);
        assertThat(
                        work(f.run).offers().stream()
                                .filter(o -> o.binding().reading())
                                .flatMap(o -> o.binding().issues().stream())
                                .toList())
                .as("read next")
                .containsExactly("AA2");
        assertThat(WorkRun.asksForLeftWork(work(f.run), work(f.run).offers().getFirst()))
                .as("the landing is waited for no more")
                .isFalse();
    }

    @Test
    void theLeftWorkThatLandedIsSavedWhileTheStorysStateIsWrittenBetween() {
        // Harm: the landing is refused for the story's own state, which another task's save wrote,
        // or its judgment anew takes the issue a person moved from where they put it.
        final Fixture f = WorkRunSupport.twoFree();
        final var build = f.order().tasks().getFirst();
        f.start(build);
        f.run.report(
                "task",
                new Report(
                        build.offer(),
                        Event.ENDED,
                        "box",
                        "workstation",
                        new Ended("2026-01-01T00:00:00Z", true, "", "Built", 1)));
        assertThat(work(f.run).issues().values().stream().map(NextStep.Progress::reason).toList())
                .as("both issues of the one task ask")
                .containsExactly("UNPUSHED", "UNPUSHED");
        written(f, "AA1", "Review");
        f.run.savesEnded();
        assertThat(work(f.run).issues().get("AA1").needsYou()).as("the move answers").isFalse();

        final Report arrived =
                new Report(
                        build.offer(),
                        Event.ENDED,
                        "box",
                        "workstation",
                        new Ended(
                                "2026-01-01T00:00:00Z",
                                true,
                                "",
                                "Built",
                                0,
                                List.of(WorkRunSupport.landing("work/built"))));
        WorkRunSupport.itemsChecked(f);
        f.store.moves.add(board -> WorkRunSupport.statusWritten(board, "Reading"));
        f.store.moves.add(board -> WorkRunSupport.statusWritten(board, "Review"));
        assertThatCode(() -> f.run.landedAfterAll("task", arrived))
                .as("the landing is taken")
                .doesNotThrowAnyException();

        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("where the person put it")
                .isEqualTo("Review");
        assertThat(f.store.board().issue("AA2").orElseThrow().state())
                .as("the other goes on")
                .isEqualTo("Reading");
        assertThat(work(f.run).issues().values())
                .as("nobody is asked")
                .noneMatch(NextStep.Progress::needsYou);
    }

    private static void written(final Fixture f, final String issue, final String to) {
        final String from = f.store.current.issue(issue).orElseThrow().state();
        f.store.current = RunSaves.staged(f.store.current, Map.of(issue, to));
        f.queue.saves.moved(issue, from, to);
    }

    @Test
    void anIssueGivenToAPersonWhileATaskWorksOnItIsSavedAndTheRunAsksThePerson() {
        // Harm: a person and an agent's task work on one issue, and neither is told.
        final Fixture f = new Fixture();
        f.store.current = NextStepTest.board("Backlog", "Backlog");
        f.start(f.order().tasks().getFirst());

        final boolean saved =
                f.run.itemSaves()
                        .free(
                                () -> {
                                    f.store.current = byHand(f.store.current, "AA1");
                                    return true;
                                });
        f.run.looked(null);

        assertThat(saved).as("the change is saved").isTrue();
        assertAsksForTheHand(f, f.run);
    }

    @Test
    void anIssueGivenToAPersonIsSeenAfterAStartAndForAChangeMadeOnTheTracker() {
        // Harm: the planner stops right after the save, or the issue is given to the person on
        // GitHub, and the task works on beside them with nobody told.
        final Fixture f = new Fixture();
        f.store.current = NextStepTest.board("Backlog", "Backlog");
        f.start(f.order().tasks().getFirst());
        f.store.current = byHand(f.store.current, "AA1");

        final WorkRun restarted = restarted(f);
        restarted.looked(f.store.current);

        assertAsksForTheHand(f, restarted);
    }

    @Test
    void anAskForAnIssueAPersonWorksIsWrittenOnceHoweverOftenTheBoardIsLookedAt() {
        // Harm: every read of the tracker writes the record and tells every window again.
        final Fixture f = new Fixture();
        f.store.current = NextStepTest.board("Backlog", "Backlog");
        f.start(f.order().tasks().getFirst());
        f.store.current = byHand(f.store.current, "AA1");
        f.run.looked(f.store.current);
        final int writes = f.record.writes;
        final int locks = f.record.locks;

        f.run.looked(f.store.current);
        f.run.looked(null);

        assertThat(work(f.run).issues().get("AA1").needsYou()).as("the person is asked").isTrue();
        assertThat(f.record.writes).as("the writes").isEqualTo(writes);
        assertThat(f.record.locks).as("the locks taken").isEqualTo(locks);
    }

    private static void assertAsksForTheHand(final Fixture f, final WorkRun run) {
        assertThat(work(run).issues().get("AA1").reason()).isEqualTo("NEXT_STEP_UNAVAILABLE");
        assertThat(work(run).issues().get("AA1").needsYou()).as("the person is asked").isTrue();
        assertThat(run.active("ST1")).as("its task is still at work").hasSize(1);
        assertThat(f.told)
                .as("the line that names the issue and who works it")
                .anyMatch(line -> line.contains("AA1") && line.contains("a person works it"));
    }

    @Test
    void theRunOfAGoneStoryIsDroppedOnceTwoReadsInARowLackTheStory() {
        // Harm: a story saved later under the same id takes the gone one's run over; or one bad
        // read of the tracker loses a run.
        final Fixture f = new Fixture();
        f.order();
        final Board whole = f.store.current;
        final Board gone = without(whole, "ST1", List.of());
        f.store.current = gone;

        f.run.looked(gone);
        f.run.looked(null);
        assertThat(f.run.work("ST1")).as("after one read and a save").isNotNull();
        f.run.looked(whole);
        f.run.looked(gone);
        assertThat(f.run.work("ST1")).as("a read between them showed it").isNotNull();

        f.run.looked(gone);

        assertThat(f.run.work("ST1")).as("after two reads in a row").isNull();
    }

    @Test
    void theLastBuildOfAnIssueGoneFromTheBoardGoesOnceTwoReadsInARowLackTheIssue() {
        // Harm: the record keeps the build of every issue that ever was until it is full and takes
        // no save any more; or one bad read forgets where an issue's open work is.
        final Fixture f = new Fixture();
        f.order();
        final Board whole = NextStepTest.board("Finished", "Backlog");
        f.store.current = whole;
        f.record.value = f.record.value.withBuilds(Map.of("AA1", build(), "AA9", build()));
        final Board faulty = without(whole, "ST9", List.of("alpha was not read"));

        f.run.looked(whole);
        f.run.looked(null);
        f.run.looked(faulty);
        f.run.looked(whole);
        assertThat(f.record.value.builds()).as("no two whole reads in a row").containsKey("AA9");

        f.run.looked(whole);
        assertThat(f.record.value.builds())
                .as("the closed issue still on the board keeps its build")
                .containsOnlyKeys("AA1");
        assertThat(f.run.work("ST1")).as("the run stands").isNotNull();
    }

    @Test
    void aBuildGoesWithItsIssueInARecordThatHoldsNoRunAndAnIssueSeenAgainKeepsIts() {
        // Harm: builds are kept for ever in a project whose runs all ended; or an issue that came
        // back since the reads loses its build.
        final Fixture f = new Fixture();
        final Board whole = f.store.current;
        final Board none = withoutIssues(whole);
        f.record.value = f.record.value.withBuilds(Map.of("AA1", build()));
        assertThat(f.record.value.runs()).isEmpty();

        f.run.looked(none);
        f.run.looked(none);
        assertThat(f.record.value.builds()).as("on the board held now").containsKey("AA1");

        f.store.current = none;
        f.run.looked(none);
        assertThat(f.record.value.builds()).isEmpty();
    }

    private static IssueBuild build() {
        return new IssueBuild(
                "00000000-0000-0000-0000-000000000001",
                "task",
                "alpha",
                List.of(landing("feature/cart")),
                null,
                false);
    }

    private static Board withoutIssues(final Board board) {
        return new Board(
                board.revision(),
                board.workflow(),
                List.of(),
                List.of(),
                board.repositories(),
                List.of());
    }

    @Test
    void aReadWithFaultsDropsNoRun() {
        // Harm: a board read in part takes the runs of every story it could not read.
        final Fixture f = new Fixture();
        f.order();
        final Board faulty = without(f.store.current, "ST1", List.of("alpha was not read"));
        final Board gone = without(f.store.current, "ST1", List.of());
        f.store.current = faulty;

        f.run.looked(faulty);
        f.run.looked(faulty);
        assertThat(f.run.work("ST1")).as("after two reads with faults").isNotNull();
        f.store.current = gone;
        f.run.looked(gone);
        f.store.current = faulty;
        f.run.looked(faulty);
        f.store.current = gone;
        f.run.looked(gone);

        assertThat(f.run.work("ST1")).as("a faulty read between two others").isNotNull();
    }

    @Test
    void aGoneStorysRunWithATaskAtWorkStaysAndAsksAndStopsNoOthersDrop() {
        // Harm: the task of a gone story is left with no run that could stop it; or one such run
        // keeps every other gone story's run for good.
        final Fixture f = new Fixture();
        f.store.current = NextStepTest.board("Backlog", "Backlog");
        f.start(f.order().tasks().getFirst());
        final Run atWork = work(f.run);
        f.record.value =
                withRun(
                        withRun(f.record.value, atWorkUnder(atWork, "ST8")),
                        withOffers(otherStory(atWork, "ST9", null), List.of()));
        final Board read = f.store.current;

        f.run.looked(read);
        f.run.looked(read);

        assertThat(f.run.work("ST9")).as("the idle run of a gone story").isNull();
        final Run kept = Objects.requireNonNull(f.run.work("ST8"), "the run with a task at work");
        assertThat(kept.offers()).as("its task").anyMatch(o -> o.status().equals("STARTED"));
        assertThat(kept.issues().values())
                .as("what it asks")
                .anyMatch(p -> p.needsYou() && p.reason().equals("NEXT_STEP_UNAVAILABLE"));
        assertThat(f.run.work("ST1")).as("the run of a story that stands").isEqualTo(atWork);
    }

    @Test
    void aGoneStorysRunWithASaveUnderWayWaitsForTheNextLook() {
        // Harm: a run dropped while its save is at the tracker, so the save's end finds no run.
        final Fixture f = new Fixture();
        f.order();
        final Run flying = withOffers(otherStory(work(f.run), "ST9", pendingMark()), List.of());
        f.record.value = withRun(f.record.value, flying);

        f.run.looked(f.store.current);
        f.run.looked(f.store.current);
        assertThat(f.run.work("ST9")).as("while its save is under way").isEqualTo(flying);
        f.record.value = withRun(f.record.value, marked(flying, null));
        f.run.looked(f.store.current);

        assertThat(f.run.work("ST9")).as("once it ended").isNull();
    }

    @Test
    void aRunOrderedAfterTheReadsThatLackedItsStoryIsKept() {
        // Harm: a run ordered for a story that came back is dropped with the one before it.
        final Fixture f = new Fixture();
        final var none = f.record.value;
        final Board whole = f.store.current;
        f.order();
        final Board gone = without(whole, "ST1", List.of());
        f.run.looked(gone);
        f.record.value = none;
        f.order();
        final String second = work(f.run).id();

        f.run.looked(gone);

        assertThat(work(f.run).id()).as("the run ordered since").isEqualTo(second);
    }

    @Test
    void aHandMoveIntoAWorkingStateIsSavedBesideARunAndTheRunAsksThePerson() {
        // Harm: the tracker refuses a move for a run it must not know of; or the task goes on from
        // where the issue no longer stands with nobody told.
        final Fixture f = new Fixture();
        f.start(f.order().tasks().getFirst());

        moved(
                f,
                List.of(new Moves.Move(false, "AA1", "Reading")),
                () -> {
                    f.store.current = RunSaves.staged(f.store.current, Map.of("AA1", "Reading"));
                    return true;
                });

        assertThat(f.store.current.issue("AA1").orElseThrow().state()).isEqualTo("Reading");
        assertThat(work(f.run).issues().get("AA1").needsYou()).as("the person is asked").isTrue();
    }

    @Test
    void aHandMoveOutOfAWorkingStateIsSavedBesideARunAndTheRunAsksThePerson() {
        // Harm: as above, for a move that takes the issue away from its task.
        final Fixture f = new Fixture();
        f.start(f.order().tasks().getFirst());
        assertThat(f.store.current.issue("AA1").orElseThrow().state()).isEqualTo("Building");

        moved(
                f,
                List.of(new Moves.Move(false, "AA1", "Review")),
                () -> {
                    f.store.current = RunSaves.staged(f.store.current, Map.of("AA1", "Review"));
                    return true;
                });

        assertThat(work(f.run).issues().get("AA1").needsYou()).as("the person is asked").isTrue();
    }

    private static Board byHand(final Board board, final String id) {
        return new Board(
                board.revision(),
                board.workflow(),
                board.stories(),
                board.issues().stream()
                        .map(
                                i ->
                                        i.id().equals(id)
                                                ? i.withWorkerAndRisk(Worker.MANUAL, i.risk())
                                                : i)
                        .toList(),
                board.repositories());
    }

    private static Board without(final Board board, final String story, final List<String> faults) {
        return new Board(
                board.revision(),
                board.workflow(),
                board.stories().stream().filter(s -> !s.id().equals(story)).toList(),
                board.issues(),
                board.repositories(),
                faults);
    }
}
