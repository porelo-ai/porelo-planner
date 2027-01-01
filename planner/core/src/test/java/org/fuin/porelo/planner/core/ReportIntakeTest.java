package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.fuin.porelo.planner.core.work.Answer;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.Order;
import org.fuin.porelo.planner.core.work.PendingSave;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.SaveFailure;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.Start;
import org.fuin.porelo.planner.core.work.StartRefusal;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Taking what is reported of the planner's tasks. */
class ReportIntakeTest extends WorkRunSupport {

    @Test
    void aStartReadsTheWaitsAgainAndRefusesAWaitOpenSinceTheBoardWasRead() {
        // Harm: a start on an issue whose blocker in another repository opened again after the
        // board was read, so an agent builds on work that is not there.
        final Fixture f = new Fixture();
        final String issue = f.store.board().issues().getFirst().id();
        f.store.waitsNow =
                Map.of(
                        issue,
                        List.of(
                                new org.fuin.porelo.planner.store.Wait(
                                        "other-org/elsewhere#7", false, null)));

        assertThatThrownBy(f::order)
                .as("the start")
                .isInstanceOf(WorkRefusal.class)
                .hasMessageContaining(issue + " waits on other-org/elsewhere#7");
        assertThat(f.run.work("ST1")).as("no run recorded").isNull();

        f.store.waitsNow =
                Map.of(
                        issue,
                        List.of(
                                new org.fuin.porelo.planner.store.Wait(
                                        "other-org/elsewhere#7", true, null)));
        final Offered offer = f.order().tasks().getFirst();
        final String before = f.store.board().issue(issue).orElseThrow().state();
        // The wait opens again on the board and at GitHub while the task is on its way.
        final List<org.fuin.porelo.planner.store.Wait> reopened =
                List.of(org.fuin.porelo.planner.store.Wait.unreadable());
        f.store.waitsNow = Map.of(issue, reopened);
        f.store.current =
                new Board(
                        f.store.current.revision(),
                        f.store.current.workflow(),
                        f.store.current.stories(),
                        f.store.current.issues().stream()
                                .map(i -> i.id().equals(issue) ? i.withWaits(reopened) : i)
                                .toList(),
                        f.store.current.repositories());

        f.start(offer);

        final Run started = f.run.work("ST1");
        assertThat(started).as("the run started while the wait was done").isNotNull();
        assertThat(started.stopped()).as("not stopped by a wait that opened since").isFalse();
        assertThat(f.store.board().issue(issue).orElseThrow().state())
                .as("the task's start lands and moves its issue on")
                .isNotEqualTo(before);
    }

    @Test
    void aStartedTaskKeepsItsMachineAndAnEndCannotRebindIt() {
        // Prevents a later report from directing a bound task to another machine.
        final Fixture f = new Fixture();
        final var offer = f.order().tasks().getFirst();
        assertThat(f.record.value.runs().values().iterator().next().offers().getFirst().machine())
                .as("an offer has no machine before a report binds it")
                .isNull();
        final String machine = "WSL Ubuntu Äpfel";
        final var started =
                f.run.report(
                        "task", new Report(offer.offer(), Event.STARTED, "box", machine, null));
        assertThat(started.work().offers().getFirst().machine())
                .as("STARTED binds the person's machine name verbatim")
                .isEqualTo(machine);
        final var snapshot = f.record.value;
        final var board = f.store.current;
        final int saves = f.store.saves;
        assertThatThrownBy(
                        () ->
                                f.run.report(
                                        "task",
                                        new Report(
                                                offer.offer(),
                                                Event.ENDED,
                                                "box",
                                                "Other machine",
                                                ended("Built"))))
                .as("another machine contradicts the saved task binding")
                .isInstanceOf(WorkRefusal.class)
                .satisfies(
                        refusal ->
                                assertThat(((WorkRefusal) refusal).name())
                                        .as("a machine contradiction is an event conflict")
                                        .isEqualTo("TaskEventConflict"));
        assertThat(f.record.value)
                .as("the refused end changes no work generation or offers")
                .isEqualTo(snapshot);
        assertThat(f.store.current)
                .as("the refused end changes no planning state")
                .isEqualTo(board);
        assertThat(f.store.saves).as("the refused end writes nothing").isEqualTo(saves);
    }

    @Test
    void aTaskFromAnOlderRecordLearnsItsMachineWhenItEnds() {
        // Prevents unknown legacy machines from stranding work or allowing rebinding.
        final Fixture f = new Fixture();
        final var offer = f.order().tasks().getFirst();
        final var started =
                f.run.report(
                        "task",
                        new Report(offer.offer(), Event.STARTED, "box", "workstation", null));
        final var run = started.work();
        final var bound = run.offers().getFirst();
        final var legacyOffer =
                new Offer(
                        bound.id(),
                        bound.arguments(),
                        bound.binding(),
                        bound.status(),
                        bound.task(),
                        bound.containerId(),
                        null,
                        bound.since(),
                        bound.ended(),
                        bound.fingerprint(),
                        bound.following(),
                        bound.deferred(),
                        bound.refusal());
        final var legacyRun =
                new Run(
                        run.id(),
                        run.story(),
                        run.to(),
                        run.mode(),
                        run.comment(),
                        run.coordinator(),
                        run.readingRounds(),
                        run.issueReadingRounds(),
                        run.repositories(),
                        run.since(),
                        List.of(legacyOffer),
                        run.issues(),
                        run.stopped(),
                        run.halted(),
                        run.pending());
        f.record.value = new Snapshot(f.record.value.generation(), Map.of(run.story(), legacyRun));
        final var ended =
                f.run.report(
                        "task",
                        new Report(
                                offer.offer(),
                                Event.ENDED,
                                "box",
                                "WSL Ubuntu Äpfel",
                                ended("Built")));
        assertThat(ended.work().offers().getFirst().machine())
                .as("the first accepted terminal report names an unknown legacy machine")
                .isEqualTo("WSL Ubuntu Äpfel");
        final var snapshot = f.record.value;
        assertThatThrownBy(
                        () ->
                                f.run.report(
                                        "task",
                                        new Report(
                                                offer.offer(),
                                                Event.ENDED,
                                                "box",
                                                "Other machine",
                                                ended("Built"))))
                .as("a replay cannot replace the newly recorded machine")
                .isInstanceOf(WorkRefusal.class);
        assertThat(f.record.value)
                .as("a contradictory replay preserves the complete record")
                .isEqualTo(snapshot);
    }

    @Test
    void reportsCannotForgeScopeOrRebindATask() {
        // Prevents a window report from changing another story or claiming another task's offer.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        assertThatThrownBy(
                        () ->
                                f.run.report(
                                        "wrong",
                                        new Report(
                                                "00000000-0000-0000-0000-000000000000",
                                                Event.STARTED,
                                                "box",
                                                "workstation",
                                                null)))
                .as("an offer never given cannot write")
                .isInstanceOf(WorkRefusal.class);
        f.start(offer);
        assertThatThrownBy(
                        () ->
                                f.run.report(
                                        "other",
                                        new Report(
                                                offer.offer(),
                                                Event.ENDED,
                                                "box",
                                                "workstation",
                                                ended(""))))
                .as("the first binding wins")
                .isInstanceOf(WorkRefusal.class);
        assertThat(f.store.saves).as("forged reports never save").isEqualTo(1);
    }

    @Test
    void repeatedEndsAfterRestartKeepTheSameOfferAndCountOnlyOnce() {
        // Prevents retries and restarts from duplicating readers or reading counts.
        final Fixture f = new Fixture();
        final Offered builder = f.order().tasks().getFirst();
        f.start(builder);
        final Report end =
                new Report(builder.offer(), Event.ENDED, "box", "workstation", ended("Built"));
        final Answer first = f.run.report("task", end);
        final WorkRun restarted = new WorkRun(f.store, f.store.rules, f.record, f.clock);
        assertThat(restarted.report("task", end).tasks())
                .as("the same accepted end replays the same offers")
                .isEqualTo(first.tasks())
                .hasSize(1);
        final Offered reader = first.tasks().getFirst();
        f.run.report(
                "reader", new Report(reader.offer(), Event.STARTED, "box", "workstation", null));
        final Report read =
                new Report(reader.offer(), Event.ENDED, "box", "workstation", ended("Findings:\n"));
        f.run.report("reader", read);
        restarted.report("reader", read);
        assertThat(restarted.work("ST1").issues().get("AA1").rounds().rounds())
                .as("one successful reading counts once")
                .isEqualTo(1);
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("the clean reading reaches review")
                .isEqualTo("Review");
    }

    @Test
    void aStoryMoveCannotChangeIssuesBoundByAnotherStorysRun() {
        // Prevents moving a shared issue or its child out from under another story's active task.
        for (final String role : List.of("MAIN", "BUILDER")) {
            final Fixture f = new Fixture();
            final Board board = NextStepTest.board("Backlog", "Backlog");
            f.store.current =
                    new Board(
                            board.revision(),
                            // Rejected as well, so the other story can be closed over AA1.
                            new org.fuin.porelo.planner.store.Workflow(
                                            java.util.stream.Stream.concat(
                                                            board.workflow().states().stream(),
                                                            java.util.stream.Stream.of("Rejected"))
                                                    .toList(),
                                            board.workflow().phases(),
                                            List.of("Finished", "Rejected"))
                                    .marked(board.workflow().working(), board.workflow().review()),
                            List.of(
                                    board.stories().getFirst(),
                                    new Story(
                                            "ST2",
                                            "Other",
                                            "Backlog",
                                            "High",
                                            null,
                                            List.of("AA1"),
                                            "",
                                            null)),
                            board.issues(),
                            board.repositories());
            final var offer =
                    f.orderApart().tasks().stream()
                            .filter(o -> Roles.duty(o.task()).equals(role))
                            .findFirst()
                            .orElseThrow();
            f.start(offer);
            assertThat(f.run.over(List.of(new Moves.Move(true, "ST2", "Rejected")), LaidBoard.NONE))
                    .as("the question before a story's move names the %s task's run", role)
                    .extracting(RunOverMoves::story, RunOverMoves::tasks)
                    .containsExactly(org.assertj.core.groups.Tuple.tuple("ST1", List.of("task")));
        }
    }

    @Test
    void anUnreadableReadingOfAnIssueMovedByHandMeanwhileAsksThePersonWithoutAStop() {
        // Harm: a stop offered for choices that are all refused, leaving the person no way on.
        final Fixture f = new Fixture();
        final var reader = readerStarted(f);
        f.store.save(f.store.board().revision(), new Writes(Map.of("AA1", "Review"), Map.of()));
        final var ended =
                f.run.report(
                        "reader",
                        new Report(
                                reader.offer(),
                                Event.ENDED,
                                "box",
                                "workstation",
                                ended("Findings:\n1. blocking | a.txt | x | not a line")));
        final var progress = ended.work().issues().get("AA1");
        assertThat(progress.rounds().stopped())
                .as("no stop waits for a choice that its state refuses")
                .isFalse();
        assertThat(progress.needsYou()).as("the person is asked").isTrue();
        assertThat(progress.reason())
                .as("as at any end of an issue moved on")
                .isEqualTo("NEXT_STEP_UNAVAILABLE");
    }

    @Test
    void aBuildEndedBeforeItsWorkLandedOffersItsReaderOnlyWhenItLandsAndOnlyOnce() {
        // A reader offered before the work left the gate starts on nothing and polls; one offered
        // twice reads the same work twice.
        final Fixture f = new Fixture();
        final Offered build = f.order().tasks().getFirst();
        f.start(build);
        final var ended =
                f.run.report(
                        "task",
                        new Report(
                                build.offer(),
                                Event.ENDED,
                                "box",
                                "workstation",
                                unlanded("Built")));
        assertThat(ended.tasks()).as("no reader while the work waits at the gate").isEmpty();
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("the end still moves the issue to reading")
                .isEqualTo("Reading");
        assertThat(ended.work().issues().get("AA1").needsYou())
                .as("waiting for the landing asks nobody")
                .isFalse();
        final var landed = f.run.report("task", landed(build, "feature/landed"));
        assertThat(landed.tasks()).as("the landing offers exactly one reader").hasSize(1);
        final WorkOrder.Task reader = landed.tasks().getFirst().task();
        assertThat(Roles.duty(reader)).as("the offer is the build's reading").isEqualTo("READER");
        assertThat(reader.readLanded())
                .as("the reader is started naming the landed task")
                .containsExactly("task");
        assertThat(reader.prompt())
                .as("its order names the task and the commit Porelo reported")
                .contains(readsWork("feature/landed"));
        assertThat(
                        landed.work().offers().stream()
                                .filter(o -> o.id().equals(build.offer()))
                                .findFirst()
                                .orElseThrow()
                                .ended()
                                .landed())
                .as("the build's end keeps where its work landed")
                .containsExactly(landing("feature/landed"));
        final var snapshot = f.record.value;
        final int saves = f.store.saves;
        assertThatThrownBy(() -> f.run.report("task", landed(build, "feature/landed")))
                .as("a second landing of the same build is refused")
                .isInstanceOf(WorkRefusal.class)
                .satisfies(
                        refused ->
                                assertThat(conflictOf(refused))
                                        .as("a resend is a conflict, which the window may ignore")
                                        .isEqualTo("TaskEventConflict"));
        assertThat(f.record.value)
                .as("the refused landing offers no second reader")
                .isEqualTo(snapshot);
        assertThat(f.store.saves).as("the refused landing writes nothing").isEqualTo(saves);
    }

    @Test
    void aBuildersEndLandedOnItsOwnTasksBranchKeepsNoPlaceWhereAReaderReadsTheLandedWork() {
        // Harm: work a reader is offered to read where it landed is also read at the task's own
        // pull request every minute, and judged there once the reader stops.
        final Fixture f = new Fixture();
        final Offered build = f.order().tasks().getFirst();
        f.start(build);

        final Answer answer =
                f.run.report(
                        "task",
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
                                        List.of(landing("porelo/task")))));

        assertThat(answer.tasks()).as("a reader offered for the landed work").isNotEmpty();
        assertThat(f.run.work("ST1").places()).as("no place kept").isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"porelo/other", "work/built"})
    void aBuildersEndLandedOnAnotherBranchThanItsOwnTasksKeepsNoGatePlace(final String branch) {
        // Harm: work that landed elsewhere is read at a gate push it never had, every minute,
        // and the issue marked unreadable once that push is gone.
        final Fixture f = new Fixture();
        final Offered build = f.order().tasks().getFirst();
        f.start(build);

        f.run.report(
                "task",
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
                                List.of(landing(branch)))));

        assertThat(f.run.work("ST1").places())
                .as("no gate place for work landed on %s", branch)
                .isEmpty();
    }

    @Test
    void aBuildersEndWhoseWorkWaitsAtTheGateKeepsItsOwnPushAsTheIssuesPlaceOnce() {
        // Harm: with no place kept, the issue's open review points cannot send its author back to
        // the push it left; a resent end counting the run again would spend the author's rounds.
        final Fixture f = new Fixture();
        final Offered build = waiting(f);

        assertThat(f.run.work("ST1").places())
                .as("the task's own push at the gate, by the name Start took, its author's")
                .containsExactly(Map.entry("AA1", IssuePlace.atGate("task", build.offer())));
        final int writes = f.record.writes;
        f.run.report(
                "task",
                new Report(build.offer(), Event.ENDED, "box", "workstation", unlanded("Built")));
        assertThat(f.run.work("ST1").places().get("AA1").authorRuns())
                .as("a resent end counts its run once")
                .containsExactly(build.offer());
        assertThat(f.record.writes).as("a resent end saves nothing").isEqualTo(writes);
    }

    @Test
    void aBuildersEndWhoseWorkLandedOrDidNotFinishAndAReadersEndKeepNoPlace() {
        // Harm: work that left the gate, or never reached it, taken for work waiting there, so an
        // author would be sent back to a push that is not there.
        for (final Ended end :
                List.of(
                        new Ended(
                                "2026-01-01T00:00:00Z",
                                true,
                                "it is blocked",
                                "",
                                0,
                                List.of(),
                                WorkEnds.Declared.BLOCKED),
                        new Ended("2026-01-01T00:00:00Z", true, "left unpushed", "", 1, List.of()),
                        ended("Built"),
                        new Ended("2026-01-01T00:00:00Z", false, "it broke", "", 0, List.of()))) {
            final Fixture f = new Fixture();
            final Offered build = f.order().tasks().getFirst();
            f.start(build);
            f.run.report("task", new Report(build.offer(), Event.ENDED, "box", "workstation", end));
            assertThat(f.run.work("ST1").places())
                    .as("no place for an end whose work is not waiting: " + end.why())
                    .isEmpty();
        }
        final Fixture staged = new Fixture();
        final WorkRule building = staged.store.work.rules().get("Building");
        staged.store.work =
                NextStepTest.withRule(
                        staged.store.work,
                        "Building",
                        new WorkRule(
                                building.from(),
                                building.done(),
                                null,
                                null,
                                building.per(),
                                building.modes(),
                                building.order(),
                                building.models(),
                                building.risks(),
                                WorkRule.Result.READINESS,
                                Roles.forRule(null, WorkRule.Result.READINESS)));
        final Offered stage = staged.order().tasks().getFirst();
        staged.start(stage);
        staged.run.report(
                "task",
                new Report(stage.offer(), Event.ENDED, "box", "workstation", unlanded("Checked")));
        assertThat(staged.run.work("ST1").places())
                .as("a stage hands back its result and pushes no work, so it keeps no place")
                .isEmpty();
        final Fixture f = new Fixture();
        final Offered build = waiting(f);
        final Offered reader = f.run.report("task", landed(build, "work/built")).tasks().getFirst();
        f.run.report(
                "reader", new Report(reader.offer(), Event.STARTED, "box", "workstation", null));
        f.run.report(
                "reader",
                new Report(
                        reader.offer(),
                        Event.ENDED,
                        "box",
                        "workstation",
                        unlanded("Findings:\n")));
        assertThat(f.run.work("ST1").places())
                .as("a reader's end keeps no place of its own")
                .containsExactly(Map.entry("AA1", IssuePlace.atGate("task", build.offer())));
    }

    /**
     * Follows the record of a task Porelo cannot bring back after a restart of the host, as the
     * planner does, and takes the one end it gives into the run.
     */
    private static Answer notBack(
            final Fixture f, final String task, final Offered offer, final String why) {
        final TaskFollow follow =
                new TaskFollow(
                        offer.offer()::equals,
                        key -> new TaskFollow.Standing("STARTED", false, "workstation"),
                        "workstation",
                        f.clock);
        final Answer[] answered = new Answer[1];
        final Instant began = Instant.parse("2025-12-31T23:00:00Z");
        follow.take(
                new TaskFollow.Seen(
                        List.of(
                                new TaskRecord(
                                                "box",
                                                "box",
                                                "example",
                                                null,
                                                List.of(),
                                                began,
                                                null,
                                                null,
                                                List.of(),
                                                offer.offer())
                                        .withRestart(TaskRecord.AfterRestart.NOT_BACK, why))),
                followed -> answered[0] = f.run.report(task, followed.report()));
        assertThat(answered[0]).as("the one end was taken into the run").isNotNull();
        return answered[0];
    }

    @Test
    void aBuildPorelosHostCouldNotBringBackAsksThePersonWithPorelosReasonAndOffersNoRework() {
        // Harm: a task the restart took offered for rework by itself, its lane held, or its
        // reason lost to the person.
        final Fixture f = new Fixture();
        final Offered build = f.order().tasks().getFirst();
        f.start(build);
        final String before = f.store.board().issue("AA1").orElseThrow().state();

        final Answer answer = notBack(f, "task", build, "its certificate has ended");

        final NextStep.Progress progress = answer.work().issues().get("AA1");
        assertThat(progress.needsYou()).as("the person is asked").isTrue();
        assertThat(progress.reason()).as("as a task that did not finish").isEqualTo("FAILED");
        assertThat(answer.tasks()).as("no rework is offered by itself").isEmpty();
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("the issue stays where it stands")
                .isEqualTo(before);
        final Ended ended =
                answer.work().offers().stream()
                        .filter(o -> o.id().equals(build.offer()))
                        .findFirst()
                        .orElseThrow()
                        .ended();
        assertThat(ended).as("the offer ended").isNotNull();
        assertThat(ended.why()).as("Porelo's reason").isEqualTo("its certificate has ended");
        assertThat(f.run.active("ST1")).as("its lane is free").isEmpty();
    }

    @Test
    void aReasonPorelosHostGivesTooLongOrWithControlCharactersStillFreesTheLaneAndAsks() {
        // Harm: a refused end is tried again at every pass, so the lane stays taken for ever and
        // the person is never asked.
        final Fixture f = new Fixture();
        final Offered build = f.order().tasks().getFirst();
        f.start(build);
        final String why = "echo marker\u0007\u001b[2J" + "a".repeat(WorkEnds.MOST_TEXT + 100);

        final Answer answer = notBack(f, "task", build, why);

        assertThat(answer.work().issues().get("AA1").needsYou())
                .as("the person is asked all the same")
                .isTrue();
        final String kept =
                answer.work().offers().stream()
                        .filter(o -> o.id().equals(build.offer()))
                        .findFirst()
                        .orElseThrow()
                        .ended()
                        .why();
        assertThat(kept.codePointCount(0, kept.length()))
                .as("kept within the most an end may say")
                .isLessThanOrEqualTo(WorkEnds.MOST_TEXT);
        assertThat(kept).as("the reason's start is kept").startsWith("echo marker");
        assertThat(kept.codePoints().anyMatch(Character::isISOControl))
                .as("no control character reaches a screen")
                .isFalse();
        assertThat(f.run.active("ST1")).as("its lane is free").isEmpty();
    }

    @Test
    void aReaderPorelosHostCouldNotBringBackStopsItsReadingWithoutAnotherRound() {
        // Harm: a reader the restart took read as a clean reading passes an issue nobody read, or
        // is sent for another round by itself.
        final Fixture f = new Fixture();
        final Offered build = waiting(f);
        final Offered reader = f.run.report("task", landed(build, "work/built")).tasks().getFirst();
        f.run.report(
                "reader", new Report(reader.offer(), Event.STARTED, "box", "workstation", null));

        final Answer answer = notBack(f, "reader", reader, "its container is gone");

        final NextStep.Progress progress = answer.work().issues().get("AA1");
        assertThat(progress.needsYou()).as("the person is asked").isTrue();
        assertThat(progress.reason()).as("as a reading that did not finish").isEqualTo("FAILED");
        assertThat(answer.tasks()).as("no further round is offered by itself").isEmpty();
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("the issue does not reach review")
                .isEqualTo("Reading");
    }

    @Test
    void aBuildersEndAtAnotherTaskWhileTheKeptPushStillWaitsKeepsThePlaceMovesNothingAndAsks() {
        // Harm: a second author's end takes the issue's place, or moves the issue on, while the
        // first one's push still waits at the gate, so the points open on that push are never
        // answered.
        for (final Ended end : List.of(unlanded("Built"), ended("Built"))) {
            final Fixture f = new Fixture();
            final Offered build = f.order().tasks().getFirst();
            f.start(build);
            final IssuePlace earlier = earlierPlace(f, null);
            final String before = f.store.board().issue("AA1").orElseThrow().state();
            final int saves = f.store.saves;

            final Answer answer =
                    f.run.report(
                            "task",
                            new Report(build.offer(), Event.ENDED, "box", "workstation", end));

            final String which = end.landed().isEmpty() ? "waiting" : "landed";
            final Run run = f.run.work("ST1");
            assertThat(run.places().get("AA1"))
                    .as("the kept place stands, " + which)
                    .isEqualTo(earlier);
            assertThat(List.of(f.store.board().issue("AA1").orElseThrow().state(), f.store.saves))
                    .as("the issue takes no step from the other task's end, " + which)
                    .containsExactly(before, saves);
            assertThat(answer.tasks()).as("no reader is offered, " + which).isEmpty();
            assertThat(
                            run.offers().stream()
                                    .filter(o -> o.id().equals(build.offer()))
                                    .findFirst()
                                    .orElseThrow()
                                    .deferred())
                    .as("nothing follows for it, " + which)
                    .isEmpty();
            final NextStep.Progress progress = run.issues().get("AA1");
            assertThat(List.of(progress.needsYou(), progress.reason()))
                    .as("the issue asks the person why, " + which)
                    .containsExactly(true, WorkRun.PLACE_CHANGED);
            assertThat(f.told)
                    .as("one line names both tasks, " + which)
                    .anyMatch(
                            line ->
                                    line.contains("AA1")
                                            && line.contains("task earlier")
                                            && line.contains("task task"));
        }
    }

    @Test
    void aBuildersEndAtAnotherTaskTakesThePlaceOnceAnAnswerSaysTheKeptPushIsGone() {
        // Harm: an issue held at a push the gate already forwarded, so its next author's push is
        // never where its review points are read.
        final Fixture f = new Fixture();
        final Offered build = f.order().tasks().getFirst();
        f.start(build);
        final ReviewOpen approved =
                new ReviewOpen(
                        COMMIT,
                        ReviewOpen.Decision.APPROVED,
                        null,
                        null,
                        Instant.parse("2026-01-01T00:00:00Z"),
                        List.of(),
                        0,
                        0,
                        true,
                        null,
                        "v9");
        earlierPlace(f, approved);

        f.run.report(
                "task",
                new Report(build.offer(), Event.ENDED, "box", "workstation", unlanded("Built")));

        assertThat(f.run.work("ST1").places().get("AA1"))
                .as("the new task's own push is the issue's place now")
                .isEqualTo(IssuePlace.atGate("task", build.offer()));
        assertThat(f.run.work("ST1").issues().get("AA1").needsYou()).as("nothing asked").isFalse();
    }

    @Test
    void aParentsEndWaitingForItsChildKeepsItsOwnPushAsItsPlace() {
        // Harm: a parent whose push waits at the gate while its child still works keeps no place,
        // so its review points can never send it back.
        final Fixture f = new Fixture();
        f.store.current = NextStepTest.board("Backlog", "Backlog");
        final var tasks = f.orderApart().tasks();
        final var main =
                tasks.stream()
                        .filter(o -> Roles.duty(o.task()).equals("MAIN"))
                        .findFirst()
                        .orElseThrow();
        f.start(main);

        f.run.report(
                "task",
                new Report(main.offer(), Event.ENDED, "box", "workstation", unlanded("Built")));

        final Run run = f.run.work("ST1");
        assertThat(
                        run.offers().stream()
                                .filter(o -> o.id().equals(main.offer()))
                                .findFirst()
                                .orElseThrow()
                                .deferred())
                .as("the parent follows its child")
                .containsExactly("AA1");
        assertThat(run.places().get("AA1"))
                .as("its own push is kept as it waits")
                .isEqualTo(IssuePlace.atGate("task", main.offer()));
    }

    @Test
    void aReadingStartedAgainAfterARunCarryingAnOlderPlaceReadsTheLastBuild() {
        // Harm: an author run carried only to keep an older place is taken for the issue's last
        // build, so a reading started again reads older work, or is refused as having none.
        final Fixture f = new Fixture();
        final Offered build = waiting(f);
        final Offered reader = f.run.report("task", landed(build, "work/built")).tasks().getFirst();
        f.run.report(
                "reader", new Report(reader.offer(), Event.STARTED, "box", "workstation", null));
        f.run.report(
                "reader",
                new Report(
                        reader.offer(), Event.ENDED, "box", "workstation", ended("Findings:\n")));
        final IssuePlace older = earlierPlace(f, null);
        f.store.work = handReadable(f.store.work);
        final Offered second = f.handReading().tasks().getFirst();
        assertThat(f.run.work("ST1").offers().getFirst().id())
                .as("the carried author run stands before the new run's offers")
                .isEqualTo(older.authorRuns().getFirst());
        f.run.report(
                "reader-2", new Report(second.offer(), Event.STARTED, "box", "workstation", null));
        f.run.report(
                "reader-2",
                new Report(
                        second.offer(), Event.ENDED, "box", "workstation", ended("Findings:\n")));

        final Order again = f.handReading();

        assertThat(again.tasks().getFirst().task().prompt())
                .as("the reading reads the last build")
                .contains("the work of Porelo task task:")
                .doesNotContain("Porelo task earlier");
    }

    @Test
    void aStoryStartedAgainAfterItsIssueWasMovedBackByHandBuildsWhereTheNewTaskPushes() {
        // Harm: a story started again after its issue was moved back to Backlog by hand keeps the
        // old run's place, so the new author's work is taken for another place than the one kept,
        // and the issue stops instead of going on.
        final Fixture f = new Fixture();
        waiting(f);
        final Board moved = inState(f.store.board(), "AA1", "Backlog");
        f.store.current =
                new Board(
                        moved.revision(),
                        moved.workflow(),
                        moved.stories().stream()
                                .map(
                                        s ->
                                                new Story(
                                                        s.id(),
                                                        s.title(),
                                                        "Backlog",
                                                        s.priority(),
                                                        s.size(),
                                                        s.issues(),
                                                        s.description(),
                                                        s.link()))
                                .toList(),
                        moved.issues(),
                        moved.repositories());

        final Offered again = f.order().tasks().getFirst();
        assertThat(f.run.work("ST1").places())
                .as("no place carried for a fresh build")
                .doesNotContainKey("AA1");

        f.run.report(
                "task-2", new Report(again.offer(), Event.STARTED, "box-2", "workstation", null));
        f.run.report(
                "task-2",
                new Report(again.offer(), Event.ENDED, "box-2", "workstation", unlanded("Built")));
        assertThat(f.run.work("ST1").places().get("AA1"))
                .as("the work waits at the new task's push")
                .isEqualTo(IssuePlace.atGate("task-2", again.offer()));
    }

    @Test
    void aStartThatReplacesTheRunCarriesItsPlacesWithTheirAuthorRunsVoid() {
        // Harm: a new start forgets where an issue's work waits, or keeps a place whose author
        // run it dropped, so the record no longer opens.
        final Fixture f = new Fixture();
        final Offered build = waiting(f);
        final Offered reader = f.run.report("task", landed(build, "work/built")).tasks().getFirst();
        f.run.report(
                "reader", new Report(reader.offer(), Event.STARTED, "box", "workstation", null));
        f.run.report(
                "reader",
                new Report(
                        reader.offer(), Event.ENDED, "box", "workstation", ended("Findings:\n")));
        final Run old = f.run.work("ST1");
        f.store.work = handReadable(f.store.work);

        // A reading started by hand replaces the run.
        f.handReading();

        final Run run = f.run.work("ST1");
        assertThat(run.id()).as("a new run").isNotEqualTo(old.id());
        assertThat(run.places())
                .as("the place carried")
                .containsExactly(Map.entry("AA1", IssuePlace.atGate("task", build.offer())));
        final Offer carried =
                run.offers().stream()
                        .filter(o -> o.id().equals(build.offer()))
                        .findFirst()
                        .orElseThrow();
        assertThat(List.of(carried.status(), String.valueOf(carried.task())))
                .as("its author run carried void, bound to its task")
                .containsExactly("VOID", "task");
    }

    @Test
    void aStartRefusedForABrokenRuleReachesThePersonWithTheRuleAndItsDetail() {
        // Harm: a task's start refused for a rule its role breaks, or for parts other than the
        // task was first started with, is shown without saying which rule, so the person cannot
        // correct the role.
        final StartRefusal changed = new StartRefusal("RightsChanged", Map.of(), "");
        final StartRefusal broken =
                new StartRefusal(
                        "StartRuleBroken",
                        Map.of("rule", "pushWithoutOwnWork", "detail", "rights names push"),
                        "");
        for (final StartRefusal refusal : List.of(changed, broken)) {
            // A second refusal of one offer is a resend, so each refusal meets an offer of its own.
            final Fixture f = new Fixture();
            final Offered offer = f.order().tasks().getFirst();
            f.run.report("task", Report.refused(offer.offer(), "workstation", refusal));
            final Run run = java.util.Objects.requireNonNull(f.run.work("ST1"));
            assertThat(
                            run.offers().stream()
                                    .filter(o -> o.id().equals(offer.offer()))
                                    .findFirst()
                                    .orElseThrow()
                                    .startRefusal())
                    .as("the refusal %s stands with every parameter Porelo gave", refusal.name())
                    .isEqualTo(refusal);
            assertThat(run.issues().get("AA1").reason())
                    .as("the issue asks the person with the refusal")
                    .isEqualTo(WorkRun.START_REFUSED);
        }
    }

    @Test
    void aUsedKeyEndsTheOfferAndItsRefusalMayBeSentAgain() {
        // Harm: the person starts the same offer again, whose key is used for ever; or a refusal
        // whose answer was lost is sent again without end.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        final Report refused =
                Report.refused(
                        offer.offer(),
                        "workstation",
                        new StartRefusal("CallerKeyUsed", Map.of(), "its key is used"));

        f.run.report("task", refused);
        final Run first = java.util.Objects.requireNonNull(f.run.work("ST1"));
        f.run.report("task", refused);
        final Run again = java.util.Objects.requireNonNull(f.run.work("ST1"));

        assertThat(first.offers().getFirst().status()).as("the offer ended").isEqualTo("VOID");
        assertThat(first.issues().get("AA1").needsYou()).as("the person is asked").isTrue();
        assertThat(WorkRun.PASSABLE)
                .as("for a reason a new start passes over")
                .contains(first.issues().get("AA1").reason());
        assertThat(again).as("sent again, it changes nothing").isEqualTo(first);
    }

    @Test
    void everyWellShapedRefusalNameStandsOnItsIssueAndTheOfferStaysOffered() {
        // Harm: a Start Porelo refused is lost, so the person never learns why nothing runs; or
        // the planner judges a name it does not know and drops it; or the refusal moves the issue.
        for (final String name :
                List.of(
                        "UnknownForge",
                        "AdapterNotInstalled",
                        "NoPullRequest",
                        "PlaceUnreadable",
                        "NotTheTasksPush",
                        "StartRuleBroken",
                        "RightsChanged",
                        "NameNoOneKnowsYet",
                        "A")) {
            final Fixture f = new Fixture();
            final Offered offer = f.order().tasks().getFirst();
            final String state = f.store.board().issue("AA1").orElseThrow().state();
            final int saves = f.store.saves;

            f.run.report("task", refused(offer.offer(), name, "Porelo's words.\nSecond line."));

            final Run run = java.util.Objects.requireNonNull(f.run.work("ST1"));
            final Offer kept =
                    run.offers().stream()
                            .filter(o -> o.id().equals(offer.offer()))
                            .findFirst()
                            .orElseThrow();
            assertThat(kept.startRefusal())
                    .as("the name %s stands as given, with its parameters and words", name)
                    .isEqualTo(
                            new StartRefusal(
                                    name,
                                    Map.of("forge", "github.com"),
                                    "Porelo's words.\nSecond line."));
            assertThat(List.of(kept.status(), String.valueOf(kept.task())))
                    .as("the offer stays offered, bound to no task")
                    .containsExactly("OFFERED", "null");
            for (final String issue : kept.binding().issues()) {
                assertThat(
                                List.of(
                                        run.issues().get(issue).needsYou(),
                                        run.issues().get(issue).reason()))
                        .as("%s asks the person with the refusal's reason", issue)
                        .containsExactly(true, WorkRun.START_REFUSED);
            }
            assertThat(f.store.board().issue("AA1").orElseThrow().state())
                    .as("the issue's workflow state does not change")
                    .isEqualTo(state);
            assertThat(f.store.saves).as("nothing is written to the store").isEqualTo(saves);
        }
    }

    @Test
    void aRefusalOverItsBoundsOrOfAnotherShapeIsAShapeFaultAndRecordsNothing() {
        // Harm: an unbounded or control-laden refusal reaches the record and the window's screen,
        // or a refusal rides on an event that never carries one.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        final String id = offer.offer();
        final Map<String, String> seventeen = new java.util.LinkedHashMap<>();
        for (int i = 0; i < 17; i++) {
            seventeen.put("k" + i, "v");
        }
        final List<Report> faults =
                List.of(
                        refused(id, "", ""),
                        refused(id, "A".repeat(65), ""),
                        refused(id, "Not Allowed", ""),
                        refused(id, "Not-Allowed", ""),
                        refused(id, "Name\n", ""),
                        refused(id, "Name", "x".repeat(1001)),
                        refused(id, "Name", "tab\there"),
                        refused(id, "Name", "nul\u0000here"),
                        refused(id, "Name", "separator\u2028here"),
                        Report.refused(id, "workstation", new StartRefusal("Name", seventeen, "")),
                        Report.refused(
                                id, "workstation", new StartRefusal("Name", Map.of("", "v"), "")),
                        Report.refused(
                                id,
                                "workstation",
                                new StartRefusal("Name", Map.of("k".repeat(65), "v"), "")),
                        Report.refused(
                                id,
                                "workstation",
                                new StartRefusal("Name", Map.of("k", "v".repeat(501)), "")),
                        Report.refused(
                                id,
                                "workstation",
                                new StartRefusal("Name", Map.of("k", "a\nb"), "")),
                        Report.refused(
                                id,
                                "workstation",
                                new StartRefusal("Name", Map.of("k\u0007", "v"), "")),
                        new Report(
                                id,
                                Event.REFUSED,
                                "box",
                                "workstation",
                                null,
                                List.of(),
                                new StartRefusal("Name", Map.of(), "")),
                        new Report(id, Event.REFUSED, "", "workstation", null, List.of(), null),
                        new Report(
                                id,
                                Event.REFUSED,
                                "",
                                "workstation",
                                ended("Built"),
                                List.of(),
                                new StartRefusal("Name", Map.of(), "")),
                        new Report(
                                id,
                                Event.STARTED,
                                "box",
                                "workstation",
                                null,
                                List.of(),
                                new StartRefusal("Name", Map.of(), "")));
        final int writes = f.record.writes;
        for (final Report fault : faults) {
            assertThatThrownBy(() -> f.run.report("task", fault))
                    .as("%s is a shape fault", fault)
                    .isInstanceOf(WorkRefusal.class);
        }
        assertThat(f.record.writes).as("no fault is recorded").isEqualTo(writes);
        assertThatCode(
                        () ->
                                f.run.report(
                                        "task",
                                        Report.refused(
                                                id,
                                                "workstation",
                                                new StartRefusal(
                                                        "A".repeat(64),
                                                        Map.of("k".repeat(64), "v".repeat(500)),
                                                        "line\r\nbreak " + "x".repeat(900)))))
                .as("the bounds themselves, and line breaks in the words, are well shaped")
                .doesNotThrowAnyException();
    }

    @Test
    void aRefusalResentForARefusedOrEndedOfferIsAReplayAndNeverASecondRecord() {
        // Harm: the window resends each refusal at its sweep until answered, so a resend that
        // saves again counts twice, or one of another content overwrites the standing refusal.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        f.run.report("task", refused(offer.offer(), "UnknownForge", "first"));
        final int writes = f.record.writes;
        final Run before = f.run.work("ST1");

        final Answer same = f.run.report("task", refused(offer.offer(), "UnknownForge", "first"));
        f.run.report("task", refused(offer.offer(), "NoPullRequest", "other"));

        assertThat(f.record.writes).as("a resend saves nothing").isEqualTo(writes);
        assertThat(f.run.work("ST1")).as("the first refusal stands").isEqualTo(before);
        assertThat(same.tasks())
                .as("the offer still stands for a later Start")
                .isEqualTo(
                        f.run.report("task", refused(offer.offer(), "UnknownForge", "first"))
                                .tasks());

        final Fixture ended = new Fixture();
        final Offered done = ended.order().tasks().getFirst();
        ended.start(done);
        ended.run.report(
                "task",
                new Report(done.offer(), Event.ENDED, "box", "workstation", ended("Built")));
        final Run endedRun = ended.run.work("ST1");
        final int endedWrites = ended.record.writes;
        assertThatCode(
                        () ->
                                ended.run.report(
                                        "task", refused(done.offer(), "UnknownForge", "late")))
                .as("a refusal after the offer ended is answered as a resend")
                .doesNotThrowAnyException();
        assertThat(
                        List.of(
                                ended.record.writes == endedWrites,
                                endedRun.equals(ended.run.work("ST1"))))
                .as("and changes nothing")
                .containsExactly(true, true);
    }

    @Test
    void aRefusalForAnOfferPoreloStartedIsAnEventConflict() {
        // Harm: a refusal reported for a task that runs marks its issues as refused, so the
        // person sees a reason for work that is at hand.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        f.start(offer);
        final Run before = f.run.work("ST1");

        assertThatThrownBy(() -> f.run.report("task", refused(offer.offer(), "UnknownForge", "")))
                .isInstanceOf(WorkRefusal.class)
                .satisfies(e -> assertThat(conflictOf(e)).isEqualTo("TaskEventConflict"));

        assertThat(f.run.work("ST1")).as("nothing is recorded").isEqualTo(before);
    }

    @Test
    void aRefusalForAnOfferWhoseIssueWasMovedAwayRaisesAndWritesNothing() {
        // Harm: an issue moved out of the story by hand asks the person for a refusal no Start of
        // this run can ever clear.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        f.store.current = withoutStoryIssues(f.store.board());
        final Snapshot before = f.record.value;
        final int saves = f.store.saves;

        f.run.report("task", refused(offer.offer(), "UnknownForge", ""));

        assertThat(f.record.value).as("nothing is recorded").isEqualTo(before);
        assertThat(f.store.saves).as("nothing is written").isEqualTo(saves);
        assertThat(f.run.work("ST1").issues().get("AA1").reason())
                .isNotEqualTo(WorkRun.START_REFUSED);
    }

    @Test
    void aRefusedReviewerOfferSaysStartRefusedNeverThatThePlaceChanged() {
        // Harm: a reviewer refused at the place it reads is shown as the author's place having
        // changed, so the person looks for a push that never moved.
        final Fixture f = new Fixture();
        final Offer reviewer = reviewerOffered(f);

        f.run.report("reviewer", refused(reviewer.id(), "NotTheTasksPush", ""));

        final NextStep.Progress progress = f.run.work("ST1").issues().get("AA1");
        assertThat(List.of(progress.needsYou(), progress.reason()))
                .containsExactly(true, WorkRun.START_REFUSED);
    }

    @Test
    void aRefusalOnAnIssueThatAsksAlreadyKeepsTheReasonThatStandsAndALaterStartLeavesIt() {
        // Harm: a refusal stands on an offer while its issue asks for another reason, so the
        // refusal shown is not why the issue asks; or a second refusal hides the first that made
        // the issue ask.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        final Run run = f.run.work("ST1");
        final Map<String, NextStep.Progress> asking = new java.util.LinkedHashMap<>(run.issues());
        asking.replaceAll((id, p) -> p.attention("NEXT_STEP_UNAVAILABLE"));
        f.record.value = withRun(f.record.value, withIssues(run, asking));
        final int writes = f.record.writes;

        f.run.report("task", refused(offer.offer(), "UnknownForge", ""));

        assertThat(f.record.writes).as("nothing is recorded").isEqualTo(writes);
        assertThat(f.run.work("ST1").offers().getFirst().startRefusal())
                .as("no refusal stands on the offer")
                .isNull();
        f.start(offer);
        final NextStep.Progress after = f.run.work("ST1").issues().get("AA1");
        assertThat(List.of(after.needsYou(), after.reason()))
                .as("the reason that stood is kept")
                .containsExactly(true, "NEXT_STEP_UNAVAILABLE");

        final Fixture g = new Fixture();
        final Offered first = g.order().tasks().getFirst();
        final Run withFirst = g.run.work("ST1");
        final Offer second =
                offeredLike(
                        withFirst.offers().getFirst(), withFirst.offers().getFirst().arguments());
        final List<Offer> offers = new java.util.ArrayList<>(withFirst.offers());
        offers.add(second);
        g.record.value = withRun(g.record.value, withOffers(withFirst, offers));
        g.run.report("task", refused(first.offer(), "UnknownForge", "first"));

        g.run.report("task-2", refused(second.id(), "AdapterNotInstalled", "second"));

        assertThat(
                        java.util.stream.Stream.of(first.offer(), second.id())
                                .map(
                                        id -> {
                                            final StartRefusal standing =
                                                    g.run.work("ST1").offers().stream()
                                                            .filter(o -> o.id().equals(id))
                                                            .findFirst()
                                                            .orElseThrow()
                                                            .startRefusal();
                                            return standing == null ? "none" : standing.detail();
                                        })
                                .toList())
                .as("only the refusal that made the issue ask stands")
                .containsExactly("first", "none");
    }

    @Test
    void aRefusalAfterTheAskWasClearedByHandAsksAgainWithItsOwnReason() {
        // Harm: once the person cleared a refused Start by a move, the offer keeps the old
        // refusal, so a later refusal of its Start is taken as a resend: the issue never asks
        // again and the work stalls with nobody told why.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        f.run.report("task", refused(offer.offer(), "UnknownForge", "first"));
        moved(
                f,
                List.of(new Moves.Move(false, "AA1", "Review")),
                () -> f.store.save(f.store.board().revision(), writes("AA1", "Review")));
        final Run cleared = f.run.work("ST1");
        assertThat(
                        List.of(
                                cleared.issues().get("AA1").needsYou(),
                                String.valueOf(offerOf(cleared, offer.offer()).startRefusal())))
                .as("the move clears the ask and the refusal that made it")
                .containsExactly(false, "null");

        f.run.report("task", refused(offer.offer(), "AdapterNotInstalled", "second"));

        final Run run = f.run.work("ST1");
        assertThat(List.of(run.issues().get("AA1").needsYou(), run.issues().get("AA1").reason()))
                .as("the new refusal asks the person again")
                .containsExactly(true, WorkRun.START_REFUSED);
        final Offer kept = offerOf(run, offer.offer());
        assertThat(List.of(kept.status(), kept.startRefusal()))
                .as("the same offer stays offered with the new refusal on it")
                .containsExactly(
                        "OFFERED",
                        new StartRefusal(
                                "AdapterNotInstalled", Map.of("forge", "github.com"), "second"));
    }

    @Test
    void aReviewerNeverStartsUnderTheTaskWhoseWorkItReviews() {
        // Harm: the author reviews its own push.
        final Fixture f = new Fixture();
        final Offer reviewer = reviewerOffered(f);

        assertThatThrownBy(
                        () ->
                                f.run.report(
                                        "task",
                                        new Report(
                                                reviewer.id(),
                                                Event.STARTED,
                                                "box",
                                                "workstation",
                                                null)))
                .as("the author's own task is refused as its reviewer")
                .isInstanceOf(WorkRefusal.class)
                .hasMessageContaining("a task of its own");
    }

    @Test
    void aReaderIsNeverOfferedUnderAReviewerRule() {
        // Harm: a reader offered where the rule orders a reviewer at the work's place.
        final Fixture f = new Fixture();
        f.store.work = reviewed(f.store.work);
        final Offered build = f.order().tasks().getFirst();
        f.start(build);
        final var answer =
                f.run.report(
                        "task",
                        new Report(
                                build.offer(), Event.ENDED, "box", "workstation", ended("Built")));
        assertThat(answer.tasks()).as("no reader of landed work").isEmpty();
        final NextStep.Progress progress = f.run.work("ST1").issues().get("AA1");
        assertThat(List.of(progress.needsYou(), progress.reason()))
                .as("work that landed at once left nothing to review: the person is asked")
                .containsExactly(true, "NEXT_STEP_UNAVAILABLE");

        final Fixture hand = readInReview();
        hand.store.work = reviewed(hand.store.work);
        assertThatThrownBy(hand::handReading)
                .as("a reading by hand at a reviewer rule is refused")
                .isInstanceOf(WorkRefusal.class);
    }

    @Test
    void aBuildEndedWithItsLandingOffersItsReaderAtOnceAndALandingAfterIsRefused() {
        // A landing after a reader was already offered would offer a second reader of one build.
        final Fixture f = new Fixture();
        final Offered build = f.order().tasks().getFirst();
        f.start(build);
        final var ended =
                f.run.report(
                        "task",
                        new Report(
                                build.offer(), Event.ENDED, "box", "workstation", ended("Built")));
        assertThat(ended.tasks()).as("the reader comes with the end").hasSize(1);
        assertThat(ended.tasks().getFirst().task().readLanded())
                .as("it reads the ended task")
                .containsExactly("task");
        assertThat(ended.tasks().getFirst().task().prompt())
                .as("where the end said it landed")
                .contains(readsWork("work/built"));
        assertThatThrownBy(() -> f.run.report("task", landed(build, "work/built")))
                .as("the build's landing is already known")
                .isInstanceOf(WorkRefusal.class)
                .satisfies(
                        refused ->
                                assertThat(conflictOf(refused))
                                        .as("a known landing is a conflict")
                                        .isEqualTo("TaskEventConflict"));
    }

    @Test
    void aLandingOfAParentBuildWhoseReaderCameWithItsChildsEndIsRefused() {
        // The parent's reader follows its child's end, not its own; a landing taken then would
        // offer the parent's work a second reader.
        final Fixture f = new Fixture();
        f.store.current = NextStepTest.board("Backlog", "Backlog");
        final List<Offered> readers = f.readers();
        assertThat(readers)
                .as("the child's end offers a reader for the parent and the child")
                .hasSize(2);
        final Offer main =
                f.record.value.runs().get("ST1").offers().stream()
                        .filter(o -> o.binding().lead())
                        .findFirst()
                        .orElseThrow();
        final var snapshot = f.record.value;
        assertThatThrownBy(
                        () ->
                                f.run.report(
                                        "task",
                                        new Report(
                                                main.id(),
                                                Event.LANDED,
                                                "box",
                                                "workstation",
                                                null,
                                                List.of(landing("work/built")))))
                .as("the parent's end already named where it landed")
                .isInstanceOf(WorkRefusal.class)
                .satisfies(
                        refused ->
                                assertThat(conflictOf(refused))
                                        .as("a known landing is a conflict")
                                        .isEqualTo("TaskEventConflict"));
        assertThat(f.record.value)
                .as("the refused landing offers no second reader")
                .isEqualTo(snapshot);
    }

    @Test
    void anUnstartedReaderFromAnOlderRecordIsServedNamingTheBuildItReads() {
        // A reader served without the tasks it reads is refused and never starts,
        // or starts without the build's work.
        final Fixture f = new Fixture();
        final Offered build = f.order().tasks().getFirst();
        f.start(build);
        final Report end =
                new Report(build.offer(), Event.ENDED, "box", "workstation", ended("Built"));
        final Offered reader = f.run.report("task", end).tasks().getFirst();
        f.record.value = withoutReads(withoutLandings(f.record.value));
        final var replayed = f.run.report("task", end);
        assertThat(replayed.tasks())
                .as("the replay answers the same unstarted reader")
                .extracting(Offered::offer)
                .containsExactly(reader.offer());
        assertThat(replayed.tasks().getFirst().task().readLanded())
                .as("the older reader names the build it follows")
                .containsExactly("task");
    }

    @Test
    void aLandingOfAnUnknownUnendedFailedOrReadingTaskIsRefusedAndOffersNothing() {
        // A landing taken for work that is not a finished build would start a reader on nothing.
        final Fixture f = new Fixture();
        final Offered build = f.order().tasks().getFirst();
        assertThatThrownBy(
                        () ->
                                f.run.report(
                                        "task",
                                        new Report(
                                                "00000000-0000-4000-8000-000000000000",
                                                Event.LANDED,
                                                "box",
                                                "workstation",
                                                null,
                                                List.of(landing("work/built")))))
                .as("an unknown offer has no build that landed")
                .isInstanceOf(WorkRefusal.class)
                .satisfies(
                        refused ->
                                assertThat(conflictOf(refused))
                                        .as("an unknown offer is a conflict, not a missing item")
                                        .isEqualTo("TaskEventConflict"));
        f.start(build);
        assertThatThrownBy(() -> f.run.report("task", landed(build, "work/built")))
                .as("a started task that has not ended has not landed")
                .isInstanceOf(WorkRefusal.class)
                .satisfies(
                        refused ->
                                assertThat(conflictOf(refused))
                                        .as("an unended task is a conflict")
                                        .isEqualTo("TaskEventConflict"));
        f.run.report(
                "task",
                new Report(
                        build.offer(),
                        Event.ENDED,
                        "box",
                        "workstation",
                        new Ended("2026-01-01T00:00:00Z", false, "Died", "", 0)));
        final var snapshot = f.record.value;
        assertThatThrownBy(() -> f.run.report("task", landed(build, "work/built")))
                .as("a build that failed did not end done")
                .isInstanceOf(WorkRefusal.class)
                .satisfies(
                        refused ->
                                assertThat(conflictOf(refused))
                                        .as("a failed build is a conflict")
                                        .isEqualTo("TaskEventConflict"));
        assertThat(f.record.value).as("the refused landings record nothing").isEqualTo(snapshot);

        final Fixture reading = new Fixture();
        final Offered builder = reading.order().tasks().getFirst();
        reading.start(builder);
        final var reader =
                reading.run
                        .report(
                                "task",
                                new Report(
                                        builder.offer(),
                                        Event.ENDED,
                                        "box",
                                        "workstation",
                                        ended("Built")))
                        .tasks()
                        .getFirst();
        reading.run.report(
                "reader", new Report(reader.offer(), Event.STARTED, "box", "workstation", null));
        reading.run.report(
                "reader",
                new Report(
                        reader.offer(),
                        Event.ENDED,
                        "box",
                        "workstation",
                        unlanded("Findings:\n")));
        assertThatThrownBy(
                        () ->
                                reading.run.report(
                                        "reader",
                                        new Report(
                                                reader.offer(),
                                                Event.LANDED,
                                                "box",
                                                "workstation",
                                                null,
                                                List.of(landing("work/read")))))
                .as("a reading is no build whose work lands")
                .isInstanceOf(WorkRefusal.class)
                .satisfies(
                        refused ->
                                assertThat(conflictOf(refused))
                                        .as("a reading's landing is a conflict")
                                        .isEqualTo("TaskEventConflict"));
    }

    @Test
    void aHandMoveThatLeavesAnIssueWhereItStandsKeepsItsNeedsYou() {
        // An issue stuck in a working state with its warning cleared is seen by nobody and worked
        // on by nothing.
        final Fixture f = new Fixture();
        final var build = f.order().tasks().getFirst();
        f.start(build);
        f.run.report(
                "task",
                new Report(
                        build.offer(),
                        Event.ENDED,
                        "box",
                        "workstation",
                        new Ended("2026-01-01T00:00:00Z", false, "Died", "", 0)));
        // A second issue of the story behind it, moved by hand while the failed one stays where it
        // stands.
        final Board before = f.store.board();
        f.store.current =
                new Board(
                        before.revision(),
                        before.workflow(),
                        List.of(
                                new Story(
                                        "ST1",
                                        "Story",
                                        "Building",
                                        "High",
                                        null,
                                        List.of("AA1", "AA2"),
                                        "",
                                        null)),
                        List.of(
                                before.issue("AA1").orElseThrow(),
                                new Issue(
                                        "AA2", "alpha", "Other", "Backlog", null, List.of(), null,
                                        null, "")),
                        before.repositories());

        moved(
                f,
                List.of(new Moves.Move(false, "AA2", "Review")),
                () -> f.store.save(f.store.board().revision(), writes("AA2", "Review")));

        final NextStep.Progress progress =
                java.util.Objects.requireNonNull(f.run.work("ST1")).issues().get("AA1");
        assertThat(progress.needsYou()).as("the Needs-you row stays").isTrue();
        assertThat(progress.reason()).as("the warning stays").isEqualTo("FAILED");
    }

    @Test
    void aHandMoveOfAnIssueWhoseTaskFailedRetiresItsNeedsYou() {
        // A Needs-you row nothing can clear would hold the story's work back for good.
        final Fixture f = new Fixture();
        final var build = f.order().tasks().getFirst();
        f.start(build);
        final var failed =
                f.run.report(
                        "task",
                        new Report(
                                build.offer(),
                                Event.ENDED,
                                "box",
                                "workstation",
                                new Ended("2026-01-01T00:00:00Z", false, "Died", "", 0)));
        assertThat(failed.work().issues().get("AA1").reason())
                .as("the failed task raised the issue")
                .isEqualTo("FAILED");

        moved(
                f,
                List.of(new Moves.Move(false, "AA1", "Backlog")),
                () -> f.store.save(f.store.board().revision(), writes("AA1", "Backlog")));

        final NextStep.Progress progress =
                java.util.Objects.requireNonNull(f.run.work("ST1")).issues().get("AA1");
        assertThat(progress.needsYou()).as("no Needs-you row stays").isFalse();
        assertThat(progress.reason()).as("no warning stays").isEqualTo("NONE");
    }

    @Test
    void aHandMoveOfAnIssueWhoseReadingStoppedRetiresTheStop() {
        // A stop nothing can clear would refuse every later start of the story's work.
        final Fixture f = new Fixture();
        f.store.current = NextStepTest.board("Backlog", "Backlog");
        for (final Offered reader : f.readers()) {
            f.run.report(
                    "reader-" + reader.task().issues().getFirst(),
                    new Report(
                            reader.offer(),
                            Event.ENDED,
                            "box",
                            "workstation",
                            ended("Findings:\n1. blocking | - | - | Preserve data")));
        }

        moved(
                f,
                List.of(new Moves.Move(false, "AA1.1", "Review")),
                () -> f.store.save(f.store.board().revision(), writes("AA1.1", "Review")));

        final Run run = java.util.Objects.requireNonNull(f.run.work("ST1"));
        assertThat(run.issues().get("AA1.1").rounds().stopped())
                .as("the moved issue's reading no longer waits")
                .isFalse();
        assertThat(run.issues().get("AA1").rounds().stopped())
                .as("an issue not moved keeps its stop")
                .isTrue();
    }

    @Test
    void everySaveRefusalTheStoreMayHaveWrittenPartOfHaltsAllUnstartedWork() {
        // Prevents continuation after a failed save that may have written part, a partially
        // pushed batch included.
        for (final StoreException refusal :
                List.of(
                        new StoreException.NoSuchStory("ST1"),
                        new StoreException.NoSuchIssue("AA1"),
                        new StoreException.WorkflowMissing("alpha"),
                        new StoreException.CredentialRefused("alpha"),
                        new StoreException.Unreachable("alpha", "failed"),
                        new StoreException.Unreadable("alpha", "failed"),
                        new StoreException.PartlySaved("alpha", List.of("beta"), "failed"))) {
            final Fixture f = new Fixture();
            final Offered offer = f.order().tasks().getFirst();
            f.start(offer);
            f.store.failure = refusal;
            assertThatThrownBy(
                            () ->
                                    f.run.report(
                                            "task",
                                            new Report(
                                                    offer.offer(),
                                                    Event.ENDED,
                                                    "box",
                                                    "workstation",
                                                    ended("Built"))))
                    .as("a save refusal reaches the caller")
                    .isSameAs(refusal);
            assertThat(f.run.work("ST1").halted()).as("every refusal halts the run").isTrue();
            assertThat(f.run.work("ST1").issues().get("AA1").reason())
                    .as("the accepted end needs attention")
                    .isEqualTo("SAVE_REFUSED");
            assertThat(f.run.work("ST1").offers())
                    .as("no unstarted offer survives a refusal")
                    .noneMatch(o -> o.status().equals("OFFERED"));
        }
    }

    @Test
    void aTasksSaveRefusedBeforeWritingKeepsItsEventUnderNeedsYouWithoutHalting() {
        // Harm: a run halted for the owner account to clear by hand though the store wrote
        // nothing, or a task's end lost because its save was refused.
        for (final StoreException refusal : refusedBeforeWriting()) {
            final Fixture f = new Fixture();
            final Offered offer = f.order().tasks().getFirst();
            f.start(offer);
            final int offers = f.run.work("ST1").offers().size();
            final int saves = f.store.saves;
            f.store.failure = refusal;

            assertThatThrownBy(
                            () ->
                                    f.run.report(
                                            "task",
                                            new Report(
                                                    offer.offer(),
                                                    Event.ENDED,
                                                    "box",
                                                    "workstation",
                                                    ended("Built"))))
                    .as("the refusal reaches the caller")
                    .isSameAs(refusal);

            final Run run = java.util.Objects.requireNonNull(f.run.work("ST1"));
            final Offer ended =
                    run.offers().stream()
                            .filter(o -> o.id().equals(offer.offer()))
                            .findFirst()
                            .orElseThrow();
            assertThat(run.halted()).as(refusal + ": not halted").isFalse();
            assertThat(run.pending()).as(refusal + ": no mark left").isNull();
            assertThat(ended.status()).as(refusal + ": the end recorded").isEqualTo("ENDED");
            assertThat(ended.refusal())
                    .as(refusal + ": the refusal kept")
                    .isNotNull()
                    .extracting(SaveFailure::name)
                    .isEqualTo(refusal.getClass().getSimpleName());
            assertThat(run.issues().get("AA1").reason())
                    .as(refusal + ": the issue under Needs you")
                    .isEqualTo("SAVE_REFUSED");
            assertThat(run.offers()).as(refusal + ": no following task offered").hasSize(offers);
            assertThat(f.store.saves).as(refusal + ": nothing saved").isEqualTo(saves);
        }
    }

    @Test
    void aKeptEndIsSavedAgainOnceByTheOwnerAccountAndLeavesNeedsYou() {
        // Harm: a task's end the store refused before writing stays under Needs you for good,
        // since only the task could send it again, or a second resave writes the end twice.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        final String group = keptEnd(f, offer);
        assertThat(group).as("the refusal names its save's group").isNotNull();
        assertThat(f.run.resavable(group)).as("resavable").isTrue();
        final int saves = f.store.saves;

        final Board board = f.run.resave(group);

        assertThat(board).as("the board after the save").isNotNull();
        assertThat(f.store.saves).as("saved once").isEqualTo(saves + 1);
        assertThat(endOf(f, offer).status()).as("the end stands").isEqualTo("ENDED");
        assertThat(endOf(f, offer).refusal()).as("the refusal cleared").isNull();
        assertThat(f.run.work("ST1").issues().get("AA1").reason())
                .as("the issue out of Needs you")
                .isNotEqualTo("SAVE_REFUSED");
        assertThat(f.run.resavable(group)).as("resavable after the save").isFalse();
        assertThatThrownBy(() -> f.run.resave(group))
                .as("a second resave of the group")
                .isInstanceOf(WorkRefusal.class)
                .extracting(e -> ((WorkRefusal) e).name())
                .isEqualTo("SaveOfRun");
        assertThat(f.store.saves).as("the second resave writes nothing").isEqualTo(saves + 1);
    }

    @Test
    void aResaveAfterTheTasksRepeatedReportSavedTheEndWritesNothing() {
        // Harm: the owner account's resave writes an end the task's own repeated report already
        // saved, so its next step is taken twice.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        final String group = keptEnd(f, offer);
        endReport(f, offer);
        final int saves = f.store.saves;

        assertThat(f.run.resavable(group)).as("resavable after the report").isFalse();
        assertThatThrownBy(() -> f.run.resave(group))
                .as("the resave of a saved end")
                .isInstanceOf(WorkRefusal.class);
        assertThat(f.store.saves).as("nothing written").isEqualTo(saves);
    }

    @Test
    void aResaveRacingTheTasksRepeatedReportWritesTheEndOnce() throws Exception {
        // Harm: the end written twice when the owner account and the task send it again at once.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        final String group = keptEnd(f, offer);
        final int groups = f.queue.groups.size();
        final CountDownLatch[] held = f.queue.holdNext();
        final CompletableFuture<Board> resaving =
                CompletableFuture.supplyAsync(() -> f.run.resave(group));
        final CompletableFuture<Answer> reported;
        try {
            assertThat(held[0].await(5, TimeUnit.SECONDS)).as("the resave at the store").isTrue();
            reported = CompletableFuture.supplyAsync(() -> endReport(f, offer));
            assertThat(f.record.awaiting.await(5, TimeUnit.SECONDS))
                    .as("the report waits for the resave")
                    .isTrue();
        } finally {
            held[1].countDown();
        }
        resaving.get(5, TimeUnit.SECONDS);
        reported.get(5, TimeUnit.SECONDS);

        assertThat(f.queue.groups).as("one save of the end").hasSize(groups + 1);
        assertThat(endOf(f, offer).refusal()).as("the refusal cleared").isNull();
    }

    @Test
    void aResaveMeetingTheTasksRepeatedReportInFlightWaitsAndWritesNothing() throws Exception {
        // Harm: the end written twice when the task's repeated report is at the store as the
        // owner account sends it again.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        final String group = keptEnd(f, offer);
        final int groups = f.queue.groups.size();
        // As the record on disk shows it while the report's save flies: as it was last settled.
        f.record.shown = f.record.value;
        final CountDownLatch[] held = f.queue.holdNext();
        final CompletableFuture<Answer> reported =
                CompletableFuture.supplyAsync(() -> endReport(f, offer));
        final CompletableFuture<Board> resaving;
        try {
            assertThat(held[0].await(5, TimeUnit.SECONDS)).as("the report at the store").isTrue();
            resaving = CompletableFuture.supplyAsync(() -> f.run.resave(group));
            assertThat(f.record.awaiting.await(5, TimeUnit.SECONDS))
                    .as("the resave waits for the report's save")
                    .isTrue();
        } finally {
            held[1].countDown();
        }
        reported.get(5, TimeUnit.SECONDS);

        assertThatThrownBy(() -> resaving.get(5, TimeUnit.SECONDS))
                .as("the resave of an end saved meanwhile")
                .hasCauseInstanceOf(WorkRefusal.class);
        assertThat(f.queue.groups).as("one save of the end").hasSize(groups + 1);
    }

    @Test
    void aResaveRefusedBeforeWritingKeepsTheEndUnderNeedsYouUnderItsNewGroup() {
        // Harm: a resave the store refuses before writing halts the run or loses the end, where
        // the owner account only needs to send it again.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        final String group = keptEnd(f, offer);
        final StoreException.Busy busy = new StoreException.Busy("alpha");
        f.store.failure = busy;

        assertThatThrownBy(() -> f.run.resave(group))
                .as("the store's refusal as it gave it")
                .isSameAs(busy);
        f.store.failure = null;

        final Run run = f.run.work("ST1");
        final SaveFailure refusal = endOf(f, offer).refusal();
        assertThat(run.halted()).as("not halted").isFalse();
        assertThat(endOf(f, offer).status()).as("the end kept").isEqualTo("ENDED");
        assertThat(refusal).as("the refusal kept").isNotNull();
        assertThat(refusal.group()).as("under the resave's group").isNotEqualTo(group);
        assertThat(run.issues().get("AA1").reason())
                .as("the issue under Needs you")
                .isEqualTo("SAVE_REFUSED");
        assertThat(f.run.resavable(group)).as("the old group").isFalse();
        assertThat(f.run.resavable(refusal.group())).as("the new group").isTrue();
    }

    @Test
    void aResaveRefusedBeforeWritingWhoseGroupTheOutboxDoesNotKeepNamesTheOldGroupAgain() {
        // Harm: a resave refused at a moment the outbox could not keep its group names a group
        // that stands nowhere, so the end stays under Needs you with nothing left to send it.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        final String group = keptEnd(f, offer);
        final StoreException.Busy busy = new StoreException.Busy("alpha");
        f.store.failure = busy;
        final List<String> asked = new java.util.ArrayList<>();

        assertThatThrownBy(
                        () ->
                                f.run.resave(
                                        group,
                                        id -> {
                                            asked.add(id);
                                            return false;
                                        }))
                .as("the store's refusal as it gave it")
                .isSameAs(busy);
        f.store.failure = null;

        assertThat(asked).as("asked about the resave's own group").hasSize(1).doesNotContain(group);
        assertThat(endOf(f, offer).refusal()).as("the refusal kept").isNotNull();
        assertThat(endOf(f, offer).refusal().group())
                .as("named under the group that stands")
                .isEqualTo(group);
        assertThat(f.run.work("ST1").halted()).as("not halted").isFalse();
        assertThat(f.run.resavable(group)).as("the old group").isTrue();
        assertThat(f.run.resave(group)).as("saved from the old group").isNotNull();
        assertThat(endOf(f, offer).refusal()).as("the refusal cleared").isNull();
    }

    @Test
    void aRefusedEndIsToldAgainWhileTheAccessIsMissingAndSavedByTheNextIdenticalReport() {
        // Harm: a task's end the store refused for a missing forge access answered as another
        // refusal, so the window offers no token for it, or never saved once the token is given.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        f.start(offer);
        final int saves = f.store.saves;
        f.store.failure = new StoreException.NoForgeAccess("https://github.com", "Projects");
        final Report end =
                new Report(offer.offer(), Event.ENDED, "box", "workstation", ended("Built"));
        assertThatThrownBy(() -> f.run.report("task", end))
                .as("the save's refusal")
                .isInstanceOf(StoreException.NoForgeAccess.class);

        assertThatThrownBy(() -> f.run.report("task", end))
                .as("the same end sent again while the access is missing")
                .isInstanceOfSatisfying(
                        StoreException.NoForgeAccess.class,
                        again -> {
                            assertThat(again.subject())
                                    .as("the forge refused")
                                    .isEqualTo("https://github.com");
                            assertThat(again.right()).as("the right named").isEqualTo("Projects");
                        });
        assertThat(f.store.saves).as("nothing saved yet").isEqualTo(saves);
        f.store.failure = null;

        f.run.report("task", end);
        final Run saved = java.util.Objects.requireNonNull(f.run.work("ST1"));
        assertThat(f.store.saves).as("the end saved once").isEqualTo(saves + 1);
        assertThat(saved.offers().stream().filter(o -> o.id().equals(offer.offer())))
                .as("the refusal cleared")
                .allMatch(o -> o.refusal() == null && o.status().equals("ENDED"));
        assertThat(saved.issues().get("AA1").reason())
                .as("the issue no longer refused")
                .isNotEqualTo("SAVE_REFUSED");

        f.run.report("task", end);
        assertThat(f.store.saves).as("a further identical end saves nothing").isEqualTo(saves + 1);
        assertThat(f.run.work("ST1")).as("and changes nothing").isEqualTo(saved);
    }

    @Test
    void aStopOfATaskWhoseEndIsRecordedIsAnsweredWithWhatStands() {
        // Harm: a reported stop of an ended task's container is refused as a conflict although the
        // board is right.
        final Fixture f = new Fixture();
        final Offered build = f.order().tasks().getFirst();
        f.start(build);
        final Report end =
                new Report(build.offer(), Event.ENDED, "box", "workstation", unlanded("Built"));
        f.run.report("task", end);
        final Answer replay = f.run.report("task", end);
        final var snapshot = f.record.value;
        final int writes = f.record.writes;
        final int saves = f.store.saves;

        final Answer stopped =
                f.run.report(
                        "task",
                        new Report(build.offer(), Event.STOPPED, "box", "workstation", null));

        assertThat(stopped).as("the stop is answered as the end's resend").isEqualTo(replay);
        assertThat(f.record.value).as("the record is unchanged").isEqualTo(snapshot);
        assertThat(List.of(f.record.writes, f.store.saves))
                .as("nothing written or saved")
                .containsExactly(writes, saves);
        assertThat(f.run.work("ST1").offers().stream().filter(o -> o.id().equals(build.offer())))
                .as("the end stands")
                .allMatch(o -> o.status().equals("ENDED"));
    }

    @Test
    void aStopOfAnotherContainerTaskOrMachineOfAnEndedTaskIsStillAConflict() {
        // Harm: a stop that is not the ended task's own is taken as a resend, so a report bound
        // to another task is answered as if it were this one's.
        final Fixture f = new Fixture();
        final Offered build = waiting(f);
        final var snapshot = f.record.value;
        for (final Report other :
                List.of(
                        new Report(build.offer(), Event.STOPPED, "other", "workstation", null),
                        new Report(build.offer(), Event.STOPPED, "box", "elsewhere", null))) {
            assertThatThrownBy(() -> f.run.report("task", other))
                    .as("a stop of %s", other)
                    .isInstanceOf(WorkRefusal.class)
                    .satisfies(r -> assertThat(conflictOf(r)).isEqualTo("TaskEventConflict"));
        }
        assertThatThrownBy(
                        () ->
                                f.run.report(
                                        "another",
                                        new Report(
                                                build.offer(),
                                                Event.STOPPED,
                                                "box",
                                                "workstation",
                                                null)))
                .as("a stop of another task")
                .isInstanceOf(WorkRefusal.class)
                .satisfies(r -> assertThat(conflictOf(r)).isEqualTo("TaskEventConflict"));
        assertThat(f.record.value).as("nothing recorded").isEqualTo(snapshot);
    }

    @Test
    void anEndAfterARecordedStopOrAnotherEndAfterAnEndIsStillAConflict() {
        // Harm: an end that contradicts the recorded stop or end is taken as a resend, so the
        // window is told the board took an end it never recorded.
        final Fixture f = new Fixture();
        final Offered build = waiting(f);
        assertThatThrownBy(
                        () ->
                                f.run.report(
                                        "task",
                                        new Report(
                                                build.offer(),
                                                Event.ENDED,
                                                "box",
                                                "workstation",
                                                unlanded("Built otherwise"))))
                .as("an end of another print after the end")
                .isInstanceOf(WorkRefusal.class)
                .satisfies(r -> assertThat(conflictOf(r)).isEqualTo("TaskEventConflict"));

        final Fixture g = new Fixture();
        final Offered stopped = g.order().tasks().getFirst();
        g.start(stopped);
        g.run.report(
                "task", new Report(stopped.offer(), Event.STOPPED, "box", "workstation", null));
        assertThat(g.run.work("ST1").offers().stream().filter(o -> o.id().equals(stopped.offer())))
                .as("a stop of a started task stops it")
                .allMatch(o -> o.status().equals("STOPPED"));
        assertThatThrownBy(
                        () ->
                                g.run.report(
                                        "task",
                                        new Report(
                                                stopped.offer(),
                                                Event.ENDED,
                                                "box",
                                                "workstation",
                                                unlanded("Built"))))
                .as("an end after the recorded stop")
                .isInstanceOf(WorkRefusal.class)
                .satisfies(r -> assertThat(conflictOf(r)).isEqualTo("TaskEventConflict"));
    }

    @Test
    void aStopAfterTheEndsWorkLandedIsAnsweredWithWhatStands() {
        // Harm: once the end's work landed, the task's stop is refused as a conflict again.
        final Fixture f = new Fixture();
        final Offered build = waiting(f);
        final Answer landed = f.run.report("task", landed(build, "feature/landed"));
        assertThat(landed.work().offers().stream().filter(o -> o.id().equals(build.offer())))
                .as("the landing keeps the end")
                .allMatch(o -> o.status().equals("ENDED"));
        final var snapshot = f.record.value;

        final Answer stopped =
                f.run.report(
                        "task",
                        new Report(build.offer(), Event.STOPPED, "box", "workstation", null));

        assertThat(stopped.tasks()).as("the landing's reader still offered").hasSize(1);
        assertThat(f.record.value).as("the record is unchanged").isEqualTo(snapshot);
    }

    @Test
    void aStopWhileTheEndsSaveWasRefusedBeforeWritingDoesNotHideTheRetry() {
        // Harm: the stop is answered as if the end were saved, so nobody reports the
        // end again whose save is still due, and the board never takes it.
        final Fixture f = new Fixture();
        final Offered build = f.order().tasks().getFirst();
        f.start(build);
        final Report end =
                new Report(build.offer(), Event.ENDED, "box", "workstation", unlanded("Built"));
        f.store.failure = new StoreException.NoForgeAccess("https://github.com", "Projects");
        assertThatThrownBy(() -> f.run.report("task", end))
                .as("the end's save is refused before writing")
                .isInstanceOf(StoreException.NoForgeAccess.class);
        f.store.failure = null;

        assertThatThrownBy(
                        () ->
                                f.run.report(
                                        "task",
                                        new Report(
                                                build.offer(),
                                                Event.STOPPED,
                                                "box",
                                                "workstation",
                                                null)))
                .as("the stop is no answer while the end waits for its save")
                .isInstanceOf(WorkRefusal.class)
                .satisfies(r -> assertThat(conflictOf(r)).isEqualTo("TaskEventConflict"));
        final int saves = f.store.saves;
        f.run.report("task", end);
        assertThat(f.store.saves).as("the end's resend saves it").isGreaterThan(saves);
    }

    @Test
    void aStopAfterAnEndRefusedAfterWritingIsAnsweredAsTheEndsResend() {
        // Harm: the stop of a task whose end the store may have written part of is refused as a
        // conflict, so the answer says the stop contradicts the task instead of the end's
        // kept refusal.
        final Fixture f = new Fixture();
        final Offered build = f.order().tasks().getFirst();
        f.start(build);
        final Report end =
                new Report(build.offer(), Event.ENDED, "box", "workstation", ended("Built"));
        f.store.failure = new StoreException.PartlySaved("alpha", List.of("beta"), "failed");
        assertThatThrownBy(() -> f.run.report("task", end))
                .as("the end's save is refused after writing")
                .isInstanceOf(StoreException.PartlySaved.class);
        f.store.failure = null;
        final Throwable resend = catchThrowable(() -> f.run.report("task", end));
        final var snapshot = f.record.value;
        final int saves = f.store.saves;

        final Throwable stopped =
                catchThrowable(
                        () ->
                                f.run.report(
                                        "task",
                                        new Report(
                                                build.offer(),
                                                Event.STOPPED,
                                                "box",
                                                "workstation",
                                                null)));

        assertThat(resend)
                .as("the end's resend replays its refusal")
                .isInstanceOf(StoreException.PartlySaved.class);
        assertThat(stopped)
                .as("the stop answers as the end's resend")
                .isInstanceOf(StoreException.PartlySaved.class)
                .hasMessage(resend.getMessage());
        assertThat(f.record.value).as("the record is unchanged").isEqualTo(snapshot);
        assertThat(f.store.saves).as("nothing saved").isEqualTo(saves);
    }

    @Test
    void aStopAfterAnEndRefusedBeforeWritingOnAHaltedRunIsAnsweredAsTheEndsResend() {
        // Harm: the stop of a halted run's task is refused as a conflict, so the window is not
        // told the end's kept refusal and offers no token for it.
        final Fixture f = new Fixture();
        final Offered build = f.order().tasks().getFirst();
        f.start(build);
        final Report end =
                new Report(build.offer(), Event.ENDED, "box", "workstation", ended("Built"));
        f.store.failure = new StoreException.NoForgeAccess("https://github.com", "Projects");
        assertThatThrownBy(() -> f.run.report("task", end))
                .isInstanceOf(StoreException.NoForgeAccess.class);
        final Run kept = f.run.work("ST1");
        f.record.value =
                withRun(
                        f.record.value,
                        new Run(
                                kept.id(),
                                kept.story(),
                                kept.to(),
                                kept.mode(),
                                kept.comment(),
                                kept.coordinator(),
                                kept.readingRounds(),
                                kept.issueReadingRounds(),
                                kept.repositories(),
                                kept.since(),
                                kept.offers(),
                                kept.issues(),
                                false,
                                true,
                                null));
        f.store.failure = null;
        final var snapshot = f.record.value;
        final int saves = f.store.saves;

        assertThatThrownBy(
                        () ->
                                f.run.report(
                                        "task",
                                        new Report(
                                                build.offer(),
                                                Event.STOPPED,
                                                "box",
                                                "workstation",
                                                null)))
                .as("the stop sent to the halted run answers as the end's resend")
                .isInstanceOfSatisfying(
                        StoreException.NoForgeAccess.class,
                        again ->
                                assertThat(again.right())
                                        .as("the right named")
                                        .isEqualTo("Projects"));
        assertThat(f.record.value).as("the record is unchanged").isEqualTo(snapshot);
        assertThat(f.store.saves).as("nothing saved").isEqualTo(saves);
    }

    @Test
    void aStopOfAnOfferNotStartedYetIsAConflict() {
        // Harm: a stop of a task that never started is answered as an end's resend, so the window
        // is told the board took a stop of work that was never at work.
        final Fixture f = new Fixture();
        final Offered build = f.order().tasks().getFirst();
        final var snapshot = f.record.value;

        assertThatThrownBy(
                        () ->
                                f.run.report(
                                        "task",
                                        new Report(
                                                build.offer(),
                                                Event.STOPPED,
                                                "box",
                                                "workstation",
                                                null)))
                .as("a stop of an offer not started")
                .isInstanceOf(WorkRefusal.class)
                .satisfies(r -> assertThat(conflictOf(r)).isEqualTo("TaskEventConflict"));
        assertThat(f.record.value).as("nothing recorded").isEqualTo(snapshot);
    }

    @Test
    void anEndRefusedForAMissingForgeAccessOnAHaltedRunIsToldAgainAsThatRefusal() {
        // Harm: a halted run's kept refusal told again without the right refused, so the window
        // offers no token for it.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        f.start(offer);
        f.store.failure = new StoreException.NoForgeAccess("https://github.com", "Projects");
        final Report end =
                new Report(offer.offer(), Event.ENDED, "box", "workstation", ended("Built"));
        assertThatThrownBy(() -> f.run.report("task", end))
                .isInstanceOf(StoreException.NoForgeAccess.class);
        final Run kept = f.run.work("ST1");
        f.record.value =
                withRun(
                        f.record.value,
                        new Run(
                                kept.id(),
                                kept.story(),
                                kept.to(),
                                kept.mode(),
                                kept.comment(),
                                kept.coordinator(),
                                kept.readingRounds(),
                                kept.issueReadingRounds(),
                                kept.repositories(),
                                kept.since(),
                                kept.offers(),
                                kept.issues(),
                                false,
                                true,
                                null));
        f.store.failure = null;
        final int saves = f.store.saves;

        assertThatThrownBy(() -> f.run.report("task", end))
                .as("the same end sent to the halted run")
                .isInstanceOfSatisfying(
                        StoreException.NoForgeAccess.class,
                        again ->
                                assertThat(again.right())
                                        .as("the right named")
                                        .isEqualTo("Projects"));
        assertThat(f.store.saves).as("nothing saved").isEqualTo(saves);
    }

    @Test
    void aResentStartWhileItsSaveIsInFlightWaitsAndAnswersWhatWasSaved() throws Exception {
        // Harm: a resent start answered from the tentative run, before GitHub took its save.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        final CountDownLatch[] held = f.queue.holdNext();
        final CompletableFuture<Void> starting = heldStart(f, offer, held);
        final CompletableFuture<Void> resent;
        try {
            resent = CompletableFuture.runAsync(() -> f.start(offer));
            assertThat(f.record.awaiting.await(5, TimeUnit.SECONDS))
                    .as("the resend waits for the save")
                    .isTrue();
            assertThat(resent).as("nothing is answered while the save is at the store").isNotDone();
        } finally {
            held[1].countDown();
        }
        starting.get(5, TimeUnit.SECONDS);
        resent.get(5, TimeUnit.SECONDS);
        assertThat(f.queue.groups).as("one save, the resend judged nothing again").hasSize(1);
        assertThat(f.active("ST1")).as("the task is at work").containsExactly("task");
    }

    @Test
    void aSecondReportWaitingOnTheSameStoryIsRefusedAtOnce() throws Exception {
        // Harm: reports of one story piling up behind a save that does not end.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        final CountDownLatch[] held = f.queue.holdNext();
        final CompletableFuture<Void> starting = heldStart(f, offer, held);
        final CompletableFuture<Void> first;
        try {
            first = CompletableFuture.runAsync(() -> f.start(offer));
            assertThat(f.record.awaiting.await(5, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> f.start(offer))
                    .as("the second waiter")
                    .isInstanceOf(StoreException.Busy.class);
        } finally {
            held[1].countDown();
        }
        starting.get(5, TimeUnit.SECONDS);
        first.get(5, TimeUnit.SECONDS);
    }

    @Test
    void aRefusalAfterAnEarlierCommandWroteHaltsTheRun() {
        // Harm: a save GitHub took in part passed as refused before writing, its run going on
        // over issues written halfway.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        f.queue.answer =
                new CommandOutcome.Refused(
                        new Command.Comment("c1", "AA1", "x"),
                        new StoreException.Changed(List.of("AA1")),
                        List.of(new Command.Comment("c0", "AA1", "x")),
                        List.of());
        assertThatThrownBy(() -> f.start(offer)).isInstanceOf(StoreException.Changed.class);
        final Run run = f.run.work("ST1");
        assertThat(run.halted()).as("halted").isTrue();
        assertThat(run.pending()).as("no mark left").isNull();
        assertThat(f.queue.groups).as("not judged and sent once more").hasSize(1);
        assertThat(f.queue.forgotten).as("the save written in part stays held").isEmpty();
        assertThatThrownBy(() -> f.start(offer))
                .as("a resend is told the same refusal")
                .isInstanceOf(StoreException.Changed.class);
    }

    @Test
    void aFoldedSaveRefusedPartWayHaltsTheRunThoughItNamesNoCommandWritten() {
        // Harm: a save GitHub took in part, refused as a whole by the folded write, passed as
        // refused before writing, so its run goes on over issues written halfway.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        f.store.failure =
                new StoreException.PartlySaved("alpha", List.of("beta"), "A repository failed.");
        assertThatThrownBy(() -> f.start(offer)).isInstanceOf(StoreException.PartlySaved.class);
        final Run run = f.run.work("ST1");
        assertThat(run.halted()).as("halted").isTrue();
        assertThat(run.pending()).as("no mark left").isNull();
        assertThat(f.queue.groups).as("not judged and sent once more").hasSize(1);
    }

    @Test
    void anErrorOrACheckedCauseOfARefusalIsPassedOnAfterTheRunHalts() {
        // Harm: what the store's call threw lost behind another exception, or the run left
        // pending, when it is no runtime exception.
        final Error error = new Error("The store's call broke.");
        final java.io.IOException checked = new java.io.IOException("The line dropped.");
        for (final Throwable cause : List.<Throwable>of(error, checked)) {
            final Fixture f = new Fixture();
            final Offered offer = f.order().tasks().getFirst();
            f.queue.answer =
                    new CommandOutcome.Refused(
                            new Command.Comment("c0", "AA1", "x"), cause, List.of(), List.of());
            final Throwable thrown = catchThrowable(() -> f.start(offer));
            if (cause instanceof Error) {
                assertThat(thrown).as("the error as it is").isSameAs(error);
            } else {
                assertThat(thrown).as("the checked cause wrapped").hasCause(checked);
            }
            assertThat(f.run.work("ST1").halted()).as(cause + ": halted").isTrue();
            assertThat(f.run.work("ST1").pending()).as(cause + ": no mark left").isNull();
        }
    }

    @Test
    void aGroupHeldUnsentKeepsTheTasksEventUnderNeedsYouWithoutHalting() {
        // Harm: a task halted by a group the stand-in queue never sent, which writes nothing.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        f.queue.answer = new CommandOutcome.Held(List.of(), List.of(), "held");
        assertThatThrownBy(() -> f.start(offer)).isInstanceOf(StoreException.Busy.class);
        final Run run = f.run.work("ST1");
        assertThat(run.halted()).as("not halted").isFalse();
        assertThat(run.pending()).as("no mark left").isNull();
        assertThat(run.issues().get("AA1").reason())
                .as("the issue under Needs you")
                .isEqualTo("SAVE_REFUSED");
    }

    @Test
    void aGroupHeldWithNothingDoneThatMayHaveWrittenHaltsTheRun() {
        // Harm: a save that may stand, or that the outbox sends at the next open, settled as
        // unwritten, so the run goes on unhalted behind it.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        f.queue.answer = new CommandOutcome.Held(List.of(), List.of(), "not kept", true);
        assertThatThrownBy(() -> f.start(offer)).isInstanceOf(StoreException.PartlySaved.class);
        final Run run = f.run.work("ST1");
        assertThat(run.halted()).as("halted, as after a save that pushed only part").isTrue();
        assertThat(run.pending()).as("no mark left").isNull();
    }

    @Test
    void aSubmitThatThrowsHaltsTheRunAndEndsItsMark() {
        // Harm: a run left pending and its mark open until a restart, holding up every report of
        // its story.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        f.queue.failure = new IllegalStateException("The queue failed");
        assertThatThrownBy(() -> f.start(offer)).isInstanceOf(IllegalStateException.class);
        assertThat(f.run.work("ST1").halted()).as("halted").isTrue();
        assertThat(f.run.work("ST1").pending()).as("no pending mark").isNull();
        assertThat(f.record.marks).as("no mark left").isEmpty();
    }

    @Test
    void anOutcomeThatCannotBeRecordedEndsTheMarkLeavesTheRunForTheRepairAndIsTold() {
        // Harm: a waiting report held until the bound by a mark nobody ends, and an outcome lost
        // without a word.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        f.record.refuseOutcome = new IllegalStateException("The disk is gone");
        assertThatThrownBy(() -> f.start(offer)).isInstanceOf(IllegalStateException.class);
        f.record.refuseOutcome = null;
        assertThat(f.record.marks).as("the mark ended").isEmpty();
        assertThat(f.run.work("ST1").pending())
                .as("the run left pending for the repair at the next open")
                .isNotNull();
        assertThat(f.told).as("the lost outcome told").anyMatch(line -> line.contains("ST1"));
    }

    @Test
    void anErrorFromTheQueueHaltsTheRunEndsItsMarkAndIsThrownAsItIs() {
        // Harm: a run left pending and its mark open until a restart, holding up every report of
        // its story, because the queue broke with an Error rather than an exception.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        final Error broken = new Error("The queue broke");
        f.queue.failure = broken;

        assertThat(catchThrowable(() -> f.start(offer))).as("the error as it is").isSameAs(broken);
        assertThat(f.run.work("ST1").halted()).as("halted").isTrue();
        assertThat(f.run.work("ST1").pending()).as("no pending mark").isNull();
        assertThat(f.record.marks).as("no mark left").isEmpty();
    }

    @Test
    void anErrorRecordingTheOutcomeEndsTheMarkIsToldAndIsThrownAsItIs() {
        // Harm: a waiting report held until the bound by a mark nobody ends, because the record
        // broke with an Error rather than an exception.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        final Error broken = new Error("The record broke");
        f.record.refuseOutcome = broken;

        final Throwable thrown = catchThrowable(() -> f.start(offer));
        f.record.refuseOutcome = null;

        assertThat(thrown).as("the error as it is").isSameAs(broken);
        assertThat(f.record.marks).as("the mark ended").isEmpty();
        assertThat(f.told).as("the lost outcome told").anyMatch(line -> line.contains("ST1"));
    }

    @Test
    void aRefusedSaveWhoseOutcomeCannotBeRecordedThrowsTheRefusalWithThatFailureKept() {
        // Harm: the store's refusal, which says what to do next, lost behind the record's
        // failure, or the record's failure lost behind the refusal, in the answer and the log.
        for (final StoreException refusal :
                List.of(
                        new StoreException.Unreachable("alpha", "timed out"),
                        new StoreException.NotSavable("AA1", "failed"))) {
            final Fixture f = new Fixture();
            final Offered offer = f.order().tasks().getFirst();
            final IllegalStateException lost = new IllegalStateException("The disk is gone");
            f.store.failure = refusal;
            f.record.refuseOutcome = lost;

            final Throwable thrown = catchThrowable(() -> f.start(offer));
            f.record.refuseOutcome = null;

            assertThat(thrown).as(refusal + ": the refusal thrown").isSameAs(refusal);
            assertThat(thrown.getSuppressed())
                    .as(refusal + ": the record's failure kept with it")
                    .containsExactly(lost);
            assertThat(f.record.marks).as(refusal + ": the mark ended").isEmpty();
        }
    }

    @Test
    void anOutcomeThatNoLongerFitsTheRecordKeepsNoNextStepAndSettles() {
        // Harm: a save GitHub took left pending, and halted at the next open, because the run it
        // leaves no longer fits the record.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        f.record.refuseOutcomeOnce =
                WorkRefusal.recordUnavailable("project", "The work record is full.");
        f.start(offer);
        final Run run = f.run.work("ST1");
        assertThat(run.pending()).as("settled").isNull();
        assertThat(run.halted()).as("not halted: the save stands").isFalse();
        assertThat(f.record.marks).as("no mark left").isEmpty();
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("the start saved")
                .isEqualTo("Building");
    }

    @Test
    void aResaveBesideAStageResultsSaveWaitsForItAndWritesTheEndOnce() throws Exception {
        // Harm: the owner account's resave of a kept end written beside a stage result's save of
        // the same issue.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        final String group = keptEnd(f, offer);
        final String issue = offer.task().issues().getFirst();
        final String save = java.util.UUID.randomUUID().toString();
        final WorkRun.Mark mark =
                f.record.mark(save, s -> withResult(s, offer.offer(), pendingResult(issue, save)));
        final int saves = f.store.saves;

        final CompletableFuture<Board> resaving =
                CompletableFuture.supplyAsync(() -> f.run.resave(group));
        assertThat(f.record.awaiting.await(5, TimeUnit.SECONDS))
                .as("the resave waits for the result's save")
                .isTrue();
        assertThat(f.store.saves).as("nothing written while the save flies").isEqualTo(saves);
        f.record.outcome(mark, s -> withResult(s, offer.offer(), null));

        assertThat(resaving.get(5, TimeUnit.SECONDS)).as("the board after the save").isNotNull();
        assertThat(f.store.saves).as("the end written once").isEqualTo(saves + 1);
    }

    @Test
    void onlyTheSaveThatSetAMarkClearsIt() {
        // Harm: one save clearing, or writing over, another save's mark on the same run.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        final PendingSave another = pendingMark();
        f.store.onSave =
                () -> {
                    f.store.onSave = null;
                    f.record.value = withRun(f.record.value, marked(f.run.work("ST1"), another));
                };

        assertThatThrownBy(() -> f.start(offer))
                .as("the save whose mark was replaced")
                .isInstanceOf(IllegalStateException.class);
        assertThat(f.record.value.runs().get("ST1").pending())
                .as("the other save's mark stands")
                .isEqualTo(another);
    }

    @Test
    void aSavesOutcomeLeavesAnotherRunWrittenMeanwhileAsItStands() {
        // Harm: a save settling its outcome writes back the record it read before GitHub
        // answered, wiping another save's mark or run written meanwhile.
        for (final boolean refused : List.of(false, true)) {
            final Fixture f = new Fixture();
            final Offered offer = f.order().tasks().getFirst();
            final Run other = otherStory(f.run.work("ST1"), "ST9", pendingMark());
            f.store.onSave =
                    () -> {
                        f.store.onSave = null;
                        f.record.value = withRun(f.record.value, other);
                        if (refused) {
                            f.store.failure = new StoreException.Changed(List.of("AA1"));
                        }
                    };

            catchThrowable(() -> f.start(offer));

            assertThat(f.record.value.runs().get("ST9"))
                    .as("refused " + refused + ": the run written meanwhile")
                    .isEqualTo(other);
        }
    }

    @Test
    void aSaveThatFailsInAnyWayLeavesNoMark() {
        // Harm: a run left pending for good by a save that threw what no refusal names.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        f.store.onSave =
                () -> {
                    throw new IllegalArgumentException("broken answer");
                };

        assertThatThrownBy(() -> f.start(offer)).isInstanceOf(IllegalArgumentException.class);
        final Run run = java.util.Objects.requireNonNull(f.run.work("ST1"));
        assertThat(run.pending()).as("no mark left").isNull();
        assertThat(run.halted()).as("halted, since what was written is unknown").isTrue();
    }

    @Test
    void anotherStoryUsesTheRecordedActiveCoordinator() {
        // Prevents a second story from starting a duplicate project coordinator.
        final Fixture f = new Fixture();
        f.start(f.order().tasks().getFirst());
        final Board board = f.store.current;
        final List<Story> stories = new java.util.ArrayList<>(board.stories());
        stories.add(new Story("ST2", "Other", "Backlog", "High", null, List.of("AA2"), "", null));
        final List<Issue> issues = new java.util.ArrayList<>(board.issues());
        issues.add(new Issue("AA2", "alpha", "Other", "Backlog", null, List.of(), null, null, ""));
        f.store.current =
                new Board(
                        board.revision(), board.workflow(), stories, issues, board.repositories());
        assertThat(f.run.propose("ST2", "Building").coordinator())
                .as("the active main supplies coordinator knowledge")
                .isEqualTo("TELL");
    }

    @Test
    void replacingAnUnstartedOrderVoidsItsOffersAndLostWorkCannotRestart() {
        // Prevents a superseded offer or a lost record from silently starting a second run.
        final Fixture f = new Fixture();
        final Offered old = f.order().tasks().getFirst();
        final Offered current = f.order(new Start(f.run.work("ST1").id(), null)).tasks().getFirst();
        assertThat(old.offer())
                .as("a replacement has a fresh identity")
                .isNotEqualTo(current.offer());
        assertThatThrownBy(() -> f.start(old))
                .as("superseded work cannot start")
                .isInstanceOf(WorkRefusal.class);
        f.start(current);
        final WorkRule rule = NextStepTest.rule("Building");
        f.store.work =
                NextStepTest.withRule(
                        f.store.work,
                        "Building",
                        new WorkRule(
                                List.of("Backlog", "Building"),
                                rule.done(),
                                rule.then(),
                                rule.blocked(),
                                rule.per(),
                                rule.modes(),
                                rule.order(),
                                rule.models(),
                                Roles.forRule(rule.blocked(), null)));
        assertThat(
                        WorkProposal.propose(f.store.current, f.store.work, "ST1", "Building")
                                .repositories()
                                .getFirst()
                                .issues())
                .as("the rule itself allows retrying exactly this issue")
                .containsExactly("AA1");
        final WorkRun lost = new WorkRun(f.store, f.store.rules, new Memory(), f.clock);
        assertThatThrownBy(() -> lost.propose("ST1", "Building"))
                .as("a working state without a record needs attention")
                .isInstanceOf(WorkRefusal.class);
        assertThat(lost.work("ST1")).as("missing work does not manufacture counts").isNull();
    }

    @Test
    void anUnfinishedReadingNeverCountsOrBecomesFindings() {
        // Prevents failed work from being accepted as a completed review.
        for (final Ended end :
                List.of(new Ended("2026-01-01T00:00:00Z", false, "Failed", "Findings:\n", 0))) {
            final Fixture f = new Fixture();
            final var build = f.order().tasks().getFirst();
            f.start(build);
            final var reader =
                    f.run.report(
                                    "task",
                                    new Report(
                                            build.offer(),
                                            Event.ENDED,
                                            "box",
                                            "workstation",
                                            ended("Built")))
                            .tasks()
                            .getFirst();
            f.run.report(
                    "reader",
                    new Report(reader.offer(), Event.STARTED, "box", "workstation", null));
            final var answer =
                    f.run.report(
                            "reader",
                            new Report(reader.offer(), Event.ENDED, "box", "workstation", end));
            final var progress = answer.work().issues().get("AA1");
            assertThat(progress.rounds().roundsMost() - progress.rounds().rounds())
                    .as(
                            "a failed or unpushed reading uses up none of the readings granted, one by the order")
                    .isEqualTo(1);
            assertThat(progress.needsYou()).as("failed delivery needs attention").isTrue();
            assertThat(answer.tasks()).as("no continuation follows a failed end").isEmpty();
        }
    }

    @Test
    void aBuildThatDeclaresItsWorkBlockedMovesNothingOffersNoReaderAndKeepsItsWhy() {
        // A task that said its work cannot go on, taken as done, moves its issue on with no work.
        final Fixture f = new Fixture();
        final var build = f.order().tasks().getFirst();
        f.start(build);
        final String before = f.store.board().issue("AA1").orElseThrow().state();
        final int saves = f.store.saves;
        final var answer = f.run.report("task", blocked(build, WorkEnds.Declared.BLOCKED));
        assertThat(answer.tasks()).as("a blocked end offers no reader").isEmpty();
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("a blocked end leaves the issue where it stands")
                .isEqualTo(before);
        assertThat(f.store.saves).as("a blocked end writes no state").isEqualTo(saves);
        final NextStep.Progress progress = answer.work().issues().get("AA1");
        assertThat(progress.needsYou()).as("a blocked end needs the person").isTrue();
        assertThat(progress.reason()).as("the issue is raised as blocked").isEqualTo("BLOCKED");
        assertThat(
                        answer.work().offers().stream()
                                .filter(o -> o.id().equals(build.offer()))
                                .findFirst()
                                .orElseThrow()
                                .ended())
                .as("the end keeps the task's why and its declared outcome")
                .extracting(Ended::why, Ended::outcome)
                .containsExactly("A key is missing", WorkEnds.Declared.BLOCKED);
    }

    @Test
    void aBuildThatPushedNothingMovesNothingCountsAsNoBuildAndAsksThePerson() {
        // Harm: an issue nobody changed stands in Review as if its work were done.
        final Fixture f = new Fixture();
        final var build = f.order().tasks().getFirst();
        f.start(build);
        final String before = f.store.board().issue("AA1").orElseThrow().state();
        final var answer =
                f.run.report(
                        "task",
                        new Report(
                                build.offer(),
                                Event.ENDED,
                                "box",
                                "workstation",
                                unlanded("I made no change.").pushedNothing()));
        assertThat(answer.tasks()).as("nothing follows").isEmpty();
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("the issue stays where its task worked it")
                .isEqualTo(before);
        final NextStep.Progress progress = answer.work().issues().get("AA1");
        assertThat(progress.needsYou()).as("the person is asked").isTrue();
        assertThat(progress.reason()).as("why").isEqualTo("NOTHING_PUSHED");
        assertThat(answer.work().places()).as("no push waits anywhere").isEmpty();
        final var ended =
                answer.work().offers().stream()
                        .filter(o -> o.id().equals(build.offer()))
                        .findFirst()
                        .orElseThrow();
        assertThat(ended.ended().answer())
                .as("the agent's words are kept for the person")
                .isEqualTo("I made no change.");
        assertThat(IssueBuilds.built(ended)).as("no work to go on from").isFalse();
    }

    @Test
    void aBlockedEndReplaysAsItselfAndAnEndWithAnotherOutcomeIsAConflict() {
        // An end replayed with another outcome taken as the same would hide which end counted.
        final Fixture f = new Fixture();
        final var build = f.order().tasks().getFirst();
        f.start(build);
        f.run.report("task", blocked(build, WorkEnds.Declared.BLOCKED));
        final var snapshot = f.record.value;
        assertThat(
                        new WorkRun(f.store, f.store.rules, f.record, f.clock)
                                .report("task", blocked(build, WorkEnds.Declared.BLOCKED))
                                .tasks())
                .as("the same blocked end replays offering nothing")
                .isEmpty();
        assertThat(f.record.value).as("the replay records nothing new").isEqualTo(snapshot);
        for (final WorkEnds.@Nullable Declared other :
                java.util.Arrays.asList(WorkEnds.Declared.DONE, null)) {
            assertThatThrownBy(() -> f.run.report("task", blocked(build, other)))
                    .as("the end resent declaring %s", other)
                    .isInstanceOf(WorkRefusal.class)
                    .satisfies(
                            refused ->
                                    assertThat(conflictOf(refused))
                                            .as("another outcome is another end")
                                            .isEqualTo("TaskEventConflict"));
        }
        assertThat(f.record.value).as("the refused ends record nothing").isEqualTo(snapshot);
    }

    @Test
    void aLandingOfABuildThatDeclaredItsWorkBlockedOrFailedIsRefusedAndOffersNothing() {
        // A reader started on blocked work reads what its builder said is not there.
        for (final WorkEnds.Declared declared :
                List.of(WorkEnds.Declared.BLOCKED, WorkEnds.Declared.FAILED)) {
            final Fixture f = new Fixture();
            final var build = f.order().tasks().getFirst();
            f.start(build);
            f.run.report("task", blocked(build, declared));
            final var snapshot = f.record.value;
            assertThatThrownBy(() -> f.run.report("task", landed(build, "work/built")))
                    .as("the landing of a build that declared %s", declared)
                    .isInstanceOf(WorkRefusal.class)
                    .satisfies(
                            refused ->
                                    assertThat(conflictOf(refused))
                                            .as("it did not end done")
                                            .isEqualTo("TaskEventConflict"));
            assertThat(f.record.value)
                    .as("the refused landing records nothing")
                    .isEqualTo(snapshot);
        }
    }

    @Test
    void aReaderThatDeclaresItsWorkBlockedCountsNoReadingWhateverItsAnswerSays() {
        // A clean block from a reader that could not read would pass an issue nobody read.
        final Fixture f = new Fixture();
        final var build = f.order().tasks().getFirst();
        f.start(build);
        final var reader =
                f.run.report(
                                "task",
                                new Report(
                                        build.offer(),
                                        Event.ENDED,
                                        "box",
                                        "workstation",
                                        ended("Built")))
                        .tasks()
                        .getFirst();
        f.run.report(
                "reader", new Report(reader.offer(), Event.STARTED, "box", "workstation", null));
        final var answer =
                f.run.report(
                        "reader",
                        new Report(
                                reader.offer(),
                                Event.ENDED,
                                "box",
                                "workstation",
                                new Ended(
                                        "2026-01-01T00:00:00Z",
                                        true,
                                        "The work is not there",
                                        "Findings: none",
                                        0,
                                        List.of(),
                                        WorkEnds.Declared.BLOCKED)));
        final NextStep.Progress progress = answer.work().issues().get("AA1");
        assertThat(progress.rounds().roundsMost() - progress.rounds().rounds())
                .as("a blocked reading uses up none of the readings granted, one by the order")
                .isEqualTo(1);
        assertThat(progress.reason()).as("the issue is raised as blocked").isEqualTo("BLOCKED");
        assertThat(answer.tasks()).as("nothing follows a blocked reading").isEmpty();
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("the issue does not reach review")
                .isEqualTo("Reading");
    }

    @Test
    void aReadingStartedByHandReadsTheLastBuildAndCountsOnFromTheRun() {
        // A reader started on nothing, or a reading that counted as a build, passes an issue to
        // Review nobody read.
        final Fixture f = readInReview();
        final var order = f.handReading();
        assertThat(order.tasks()).as("one reader for the issue").hasSize(1);
        final WorkOrder.Task reader = order.tasks().getFirst().task();
        assertThat(Roles.duty(reader)).as("the task reads").isEqualTo("READER");
        assertThat(reader.readLanded())
                .as("it reads the issue's last build")
                .containsExactly("task");
        assertThat(reader.prompt())
                .as("its order names where that build landed")
                .contains(readsWork("work/built"));
        f.run.report(
                "again",
                new Report(
                        order.tasks().getFirst().offer(),
                        Event.STARTED,
                        "box",
                        "workstation",
                        null));
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("the started reading takes the issue to Reading")
                .isEqualTo("Reading");
        final var blocked =
                f.run.report(
                        "again",
                        new Report(
                                order.tasks().getFirst().offer(),
                                Event.ENDED,
                                "box",
                                "workstation",
                                ended("Findings:\n1. blocking | - | - | Preserve data")));
        final NextStep.Progress progress = blocked.work().issues().get("AA1");
        assertThat(progress.rounds().rounds())
                .as("the reading counts on from the run's first")
                .isEqualTo(2);
        assertThat(progress.rounds().stopped()).as("blocking findings ask the person").isTrue();
        assertThat(blocked.tasks()).as("nothing starts by itself").isEmpty();
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("the issue waits in Reading")
                .isEqualTo("Reading");
    }

    @Test
    void aCleanReadingStartedByHandLeadsToReview() {
        // A clean hand reading left in Reading holds an issue back that was found sound.
        final Fixture f = readInReview();
        final var offer = f.handReading().tasks().getFirst();
        f.run.report("again", new Report(offer.offer(), Event.STARTED, "box", "workstation", null));
        f.run.report(
                "again",
                new Report(
                        offer.offer(), Event.ENDED, "box", "workstation", ended("Findings: none")));
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("the clean reading leads to Review")
                .isEqualTo("Review");
    }

    @Test
    void anOrderIsRefusedWhileAnEndsFollowUpWaitsToStart() {
        // An order replacing the run drops a reader an end offered, and the issue is never read.
        final Fixture f = new Fixture();
        final var build = f.order().tasks().getFirst();
        f.start(build);
        final var reader =
                f.run.report(
                                "task",
                                new Report(
                                        build.offer(),
                                        Event.ENDED,
                                        "box",
                                        "workstation",
                                        ended("Built")))
                        .tasks();
        assertThat(reader).as("the end offered a reader").hasSize(1);
        final var before = f.record.value;
        assertThatThrownBy(
                        () ->
                                f.run.order(
                                        "ST1",
                                        "Building",
                                        new WorkOrder.Decision(
                                                "AGENT",
                                                Basis.of(f.store.board()),
                                                null,
                                                "",
                                                1,
                                                null)))
                .as("a new order while the reader waits to start")
                .isInstanceOf(WorkRefusal.class)
                .hasMessageContaining("waits to start");
        assertThat(f.record.value).as("the refused order records nothing").isEqualTo(before);
    }

    @Test
    void capacityForAFollowUpCannotRefuseTheAcceptedEnd() {
        // Prevents a full follow-up record from losing an accepted task end.
        final Fixture f = new Fixture();
        final var build = f.order().tasks().getFirst();
        f.start(build);
        f.record.refuseReaders = true;
        final var answer =
                f.run.report(
                        "task",
                        new Report(
                                build.offer(), Event.ENDED, "box", "workstation", ended("Built")));
        assertThat(answer.tasks()).as("unpublishable readers are not released").isEmpty();
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("the valid transition is still saved")
                .isEqualTo("Reading");
        assertThat(answer.work().issues().get("AA1").needsYou())
                .as("continuation needs attention")
                .isTrue();
    }

    @Test
    void aPendingSaveNeverReplaysAfterRestart() {
        // Prevents an interrupted save from being repeated when its pushed state is ambiguous.
        final Fixture f = new Fixture();
        final var offer = f.order().tasks().getFirst();
        f.start(offer);
        final Run run = f.run.work("ST1");
        f.record.value =
                new Snapshot(
                        1,
                        Map.of(
                                "ST1",
                                new Run(
                                        run.id(),
                                        run.story(),
                                        run.to(),
                                        run.mode(),
                                        run.comment(),
                                        run.coordinator(),
                                        run.readingRounds(),
                                        run.issueReadingRounds(),
                                        run.repositories(),
                                        run.since(),
                                        run.offers(),
                                        run.issues(),
                                        false,
                                        false,
                                        WorkRunTest.pendingMark())));
        final WorkRun restarted = new WorkRun(f.store, f.store.rules, f.record, f.clock);
        restarted.repair();
        assertThat(restarted.work("ST1").halted())
                .as("ambiguous persistence stops for attention")
                .isTrue();
        assertThat(f.store.saves).as("startup never retries the pending save").isEqualTo(1);
    }

    @Test
    void aStartPassingOverAFailedBuildIsAConflictWhileAnotherIssueHoldsAnotherReason() {
        // Harm: one row's Start passes over another row's findings nobody looked at.
        final Fixture f = new Fixture();
        final Run failed = failedBuild(f, 0);
        final Map<String, NextStep.Progress> issues =
                new java.util.LinkedHashMap<>(failed.issues());
        issues.put("AA2", NextStep.Progress.start(1).attention("BLOCKING_FINDINGS"));
        final Run both = withIssues(failed, issues, failed.offers());
        f.record.value = new Snapshot(f.record.value.generation(), Map.of("ST1", both));

        assertThatThrownBy(() -> again(f, f.passOver(both, "AA1", "FAILED")))
                .as("another issue's other reason is not passed over")
                .satisfies(e -> assertThat(conflictOf(e)).as("named").isEqualTo("RunChanged"));
        assertThat(f.run.work("ST1").id()).as("the failed run stands").isEqualTo(failed.id());
    }

    @Test
    void aStartWithoutAPassOverNamingAnIssueWhereItStandsIsRefusedByTheRule() {
        // Harm: a builder starts on an issue a person moved into the working state by hand.
        final Fixture f = new Fixture();
        final Run failed = failedBuild(f, 0);
        f.record.value =
                new Snapshot(
                        f.record.value.generation(),
                        Map.of(
                                "ST1",
                                withIssues(
                                        failed,
                                        Map.of("AA1", NextStep.Progress.start(1)),
                                        failed.offers())));

        assertThatThrownBy(() -> naming(f, null, List.of("AA1")))
                .as("only a raised row's Start works an issue again where it stands")
                .satisfies(e -> assertThat(conflictOf(e)).as("named").isEqualTo("WorkNotAllowed"));
        assertThatThrownBy(() -> f.run.propose("ST1", "Building", List.of("AA1")))
                .as("nor is it proposed")
                .satisfies(e -> assertThat(conflictOf(e)).as("named").isEqualTo("WorkNotAllowed"));
    }

    @Test
    void aStartPassingOverABlockedBuildIsRefused() {
        // Harm: an agent started again over a block the task named, which nothing has lifted.
        final Fixture f = new Fixture();
        final var build = f.order().tasks().getFirst();
        f.start(build);
        final Run blocked = f.run.report("task", blocked(build, WorkEnds.Declared.BLOCKED)).work();
        assertThat(blocked.issues().get("AA1").reason())
                .as("the blocked task raised the issue")
                .isEqualTo("BLOCKED");

        assertThatThrownBy(() -> again(f, f.passOver(blocked, "AA1", "BLOCKED")))
                .as("a block is never passed over")
                .satisfies(e -> assertThat(conflictOf(e)).as("named").isEqualTo("InvalidSettings"));
        assertThat(f.run.work("ST1").id()).as("the blocked run stands").isEqualTo(blocked.id());
    }

    @Test
    void anIssueMoveInAStoryWithoutARunIsSaved() {
        // Harm: a run of one story holding back the issues of every other story.
        final Fixture f = new Fixture();
        f.start(role(f.order().tasks(), "MAIN"));
        withSecondIssueAndOtherStory(f);
        final var saved = new java.util.concurrent.atomic.AtomicBoolean();

        moved(f, List.of(new Moves.Move(false, "AA3", "Review")), () -> saved.getAndSet(true));

        assertThat(saved).as("the move is saved").isTrue();
    }

    @Test
    void anIssueNoTaskWorksOnIsMovedIntoAWorkingStateByHandAndNobodyIsAsked() {
        // Harm: a person's move of one issue is refused, or asks about another, because a task
        // works in the same story.
        final Fixture f = new Fixture();
        f.start(role(f.order().tasks(), "MAIN"));
        withSecondIssueAndOtherStory(f);
        final var saved = new java.util.concurrent.atomic.AtomicBoolean();

        moved(f, List.of(new Moves.Move(false, "AA2", "Building")), () -> saved.getAndSet(true));

        assertThat(saved).as("saved beside the run of its story").isTrue();
        assertThat(f.run.work("ST1").issues().values())
                .as("what the run asks")
                .noneMatch(NextStep.Progress::needsYou);
    }

    @Test
    void aStartSavedOnABoardThatMovedSinceItsReadKeepsTheRunGoing() {
        // Prevents a run halted with its saving refused while its task works on, after another
        // writer committed between the start's read of the board and its save.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        f.store.moves.add(board -> board);
        f.start(offer);
        final Run run = java.util.Objects.requireNonNull(f.run.work("ST1"));
        assertThat(run.halted()).as("the start was saved once more, so the run goes on").isFalse();
        assertThat(run.pending()).as("no save is left pending").isNull();
        assertThat(f.store.saves).as("the start's writes are saved exactly once").isEqualTo(1);
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("the issue stands in the working state")
                .isEqualTo("Building");
        assertThat(f.active("ST1")).as("the task is at work").containsExactly("task");
        assertThat(f.record.wentBack)
                .as("the retried save writes a newer generation, so the change is seen")
                .isFalse();
    }

    @Test
    void anEndSavedOnABoardThatMovedSinceItsReadKeepsTheRunGoing() {
        // Prevents a run halted with its saving refused when another writer committed between an
        // end's read of the board and its save.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        f.start(offer);
        final int before = f.store.saves;
        f.store.moves.add(board -> board);
        f.run.report(
                "task",
                new Report(offer.offer(), Event.ENDED, "box", "workstation", ended("Built")));
        final Run run = java.util.Objects.requireNonNull(f.run.work("ST1"));
        assertThat(run.halted()).as("the end was saved once more, so the run goes on").isFalse();
        assertThat(run.pending()).as("no save is left pending").isNull();
        assertThat(f.store.saves - before)
                .as("the end's writes are saved exactly once")
                .isEqualTo(1);
    }

    @Test
    void aStartWhoseIssueLeavesTheStoryDuringItsSaveIsSavedAndOneOfAnotherRepositoryIsNot() {
        // Harm: a task that runs is lost to the person as its issue was planned elsewhere in the
        // moment its start was saved; or a run halted by a refusal that wrote nothing.
        final Fixture left = new Fixture();
        left.store.moves.add(WorkRunSupport::withoutStoryIssues);
        left.start(left.order().tasks().getFirst());
        assertThat(left.run.active("ST1")).as("the task at work").containsExactly("task");
        assertThat(left.store.board().issue("AA1").orElseThrow().state())
                .as("the started issue")
                .isEqualTo("Building");

        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        f.store.moves.add(board -> WorkRunSupport.inRepository(board, "AA1", "beta"));
        assertThat(catchThrowable(() -> f.start(offer)))
                .as("the refusal names that the issues are no longer the run's")
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refused ->
                                assertThat(refused.parameters().get("reason"))
                                        .as("why")
                                        .isEqualTo("The offered ownership has changed."));
        final Run run = java.util.Objects.requireNonNull(f.run.work("ST1"));
        assertThat(run.halted()).as("not halted: the store wrote nothing").isFalse();
        assertThat(run.issues().get("AA1").reason())
                .as("the issue under Needs you")
                .isEqualTo("SAVE_REFUSED");
        assertThat(run.pending()).as("no save is left pending").isNull();
        assertThat(f.store.saves).as("nothing was saved").isZero();
    }

    @Test
    void aTaskStartStandsThoughAnIssueOutsideItsStoryChangedBeforeItsSave() {
        // Harm: task reports refused as stale whenever anything else on the board moved, and
        // judged once more after a read of the whole project.
        final Fixture f = new Fixture();
        itemsChecked(f, apart("BB1", null));
        final Offered offer = f.order().tasks().getFirst();
        final int before = f.store.attempts;
        f.store.moves.add(board -> edited(board, "BB1", "Moved elsewhere", null));

        f.start(offer);

        assertThat(f.store.attempts - before).as("the start saved at its first try").isEqualTo(1);
        assertThat(f.store.refreshes).as("no whole read").isZero();
        assertThat(f.active("ST1")).as("the task is at work").containsExactly("task");
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("the issue stands in the working state")
                .isEqualTo("Building");
    }

    @Test
    void aTaskEndWhoseOwnIssueChangedIsJudgedOnceMoreOnThatIssueReadAnew() {
        // Harm: a whole read of a large project inside the work record's lock, or a task's end
        // written over an edit made on the tracker since it was judged.
        final Fixture f = new Fixture();
        itemsChecked(f);
        final Offered offer = f.order().tasks().getFirst();
        f.start(offer);
        final int before = f.store.attempts;
        final int saved = f.store.saves;
        f.store.moves.add(board -> edited(board, "AA1", "Renamed on the tracker", null));

        f.run.report(
                "task",
                new Report(offer.offer(), Event.ENDED, "box", "workstation", ended("Built")));

        assertThat(f.store.attempts - before)
                .as("refused once by the issue's version, then saved")
                .isEqualTo(2);
        assertThat(f.store.saves - saved).as("the end saved once").isEqualTo(1);
        assertThat(f.store.refreshes).as("no whole read").isZero();
        assertThat(f.store.board().issue("AA1").orElseThrow().title())
                .as("the edit made on the tracker stands")
                .isEqualTo("Renamed on the tracker");
        final Run run = java.util.Objects.requireNonNull(f.run.work("ST1"));
        assertThat(run.halted()).as("the run goes on").isFalse();
        assertThat(run.pending()).as("no save is left pending").isNull();
    }

    @Test
    void aRefusedSaveIsGivenUpOnceItsEventIsSavedByTheNextJudgment() {
        // Harm: the first try of a move that was saved right after it stays held as changed
        // elsewhere, so the person is asked about a change nobody made.
        final Fixture f = new Fixture();
        itemsChecked(f);
        final Offered offer = f.order().tasks().getFirst();
        f.start(offer);
        final int before = f.queue.groups.size();
        f.store.moves.add(board -> edited(board, "AA1", "Renamed on the tracker", null));

        f.run.report(
                "task",
                new Report(offer.offer(), Event.ENDED, "box", "workstation", ended("Built")));

        assertThat(f.queue.groups).as("refused once, then saved").hasSize(before + 2);
        assertThat(f.queue.forgotten)
                .as("the refused saves given up")
                .containsExactly(f.queue.groups.get(before).id());
    }

    @Test
    void aTaskEndIsSavedWhileTheStorysOtherIssuesEndAndItsStateIsWrittenBetween() {
        // Harm: three tasks of one story end within moments, each save changes the story, and the
        // person is asked about changes the planner made itself.
        final Fixture f = new Fixture();
        f.store.current = withSecondIssue(f.store.board(), "Backlog");
        itemsChecked(f);
        final Offered offer = taskOf(f.order(), "AA1");
        f.start(offer);
        final int before = f.queue.groups.size();
        for (final String state : List.of("Building", "Reading", "Review")) {
            f.store.moves.add(
                    board ->
                            inState(
                                    statusWritten(edited(board, "BB1", state, null), state),
                                    "BB1",
                                    "Reading"));
        }

        f.run.report(
                "task",
                new Report(offer.offer(), Event.ENDED, "box", "workstation", ended("Built")));

        assertThat(f.queue.groups).as("refused three times, then saved").hasSize(before + 4);
        assertThat(f.queue.forgotten)
                .as("no refused save is left for the person")
                .containsExactlyElementsOf(
                        f.queue.groups.subList(before, before + 3).stream()
                                .map(org.fuin.porelo.planner.store.CommandGroup::id)
                                .toList());
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("the issue stands where its work put it")
                .isEqualTo("Reading");
    }

    @Test
    void aRefusedSaveIsGivenUpWhileAnotherTasksSaveOfTheSameRunIsUnderWay() {
        // Harm: the refused first try of a move stays held beside the move GitHub already holds,
        // since another task of the run started right after it, whose save may move the same issue
        // on for its sub-issue.
        final Fixture f = new Fixture();
        f.store.current = withSecondIssue(f.store.board(), "Backlog");
        itemsChecked(f);
        final Offered offer = taskOf(f.order(), "AA1");
        f.start(offer);
        final int before = f.queue.groups.size();
        f.store.moves.add(board -> edited(board, "AA1", "Renamed on the tracker", null));
        final PendingSave other =
                new PendingSave(java.util.UUID.randomUUID().toString(), List.of("BB1", "AA1"));
        f.store.looks =
                () -> {
                    final Run run = f.record.value.runs().get("ST1");
                    if (run != null
                            && run.pending() == null
                            && f.queue.groups.size() == before + 2) {
                        f.record.value = withRun(f.record.value, marked(run, other));
                    }
                };

        f.run.report(
                "task",
                new Report(offer.offer(), Event.ENDED, "box", "workstation", ended("Built")));

        assertThat(java.util.Objects.requireNonNull(f.run.work("ST1")).pending())
                .as("the other task's save is under way")
                .isEqualTo(other);
        assertThat(f.queue.forgotten)
                .as("the refused save given up")
                .containsExactly(f.queue.groups.get(before).id());
    }

    private static Offered taskOf(final Order order, final String issue) {
        return order.tasks().stream()
                .filter(each -> each.task().issues().equals(List.of(issue)))
                .findFirst()
                .orElseThrow();
    }

    @Test
    void aRefusedSaveIsGivenUpOnceTheSameReportSentAgainIsSaved() {
        // Harm: a save refused twice stays held for good though the task's next report saved it.
        final Fixture f = new Fixture();
        itemsChecked(f);
        final Offered offer = f.order().tasks().getFirst();
        f.store.moves.add(board -> edited(board, "AA1", "First edit", null));
        f.store.moves.add(board -> edited(board, "AA1", "Second edit", null));
        assertThatThrownBy(() -> f.start(offer)).isInstanceOf(StoreException.Changed.class);
        final String first = f.queue.groups.get(0).id();
        final String kept = f.queue.groups.get(1).id();
        assertThat(f.queue.forgotten)
                .as("given up while the run keeps its event under the second save")
                .containsExactly(first);

        f.start(offer);

        assertThat(f.queue.forgotten)
                .as("given up once the event is saved")
                .containsExactly(first, kept);
    }

    @Test
    void aRefusedSaveIsGivenUpThoughAnotherCopyOfItsReportSavedTheEventFirst() throws Exception {
        // Harm: of two copies of one report the second saves the event right after the first was
        // refused, and the refused save stays held for good though nobody can send it again.
        final Fixture f = new Fixture();
        itemsChecked(f);
        final Offered offer = f.order().tasks().getFirst();
        final java.util.concurrent.atomic.AtomicReference<CompletableFuture<Void>> second =
                new java.util.concurrent.atomic.AtomicReference<>();
        f.store.moves.add(
                board -> {
                    final Thread first = Thread.currentThread();
                    f.store.onHeld =
                            () -> {
                                if (Thread.currentThread() == first) {
                                    // Refused and settled: the other copy saves before it goes on.
                                    f.store.onHeld = null;
                                    second.get().orTimeout(5, TimeUnit.SECONDS).join();
                                }
                            };
                    return edited(board, "AA1", "Renamed on the tracker", null);
                });
        final CountDownLatch[] held = f.queue.holdNext();
        final CompletableFuture<Void> starting = heldStart(f, offer, held);
        try {
            second.set(CompletableFuture.runAsync(() -> f.start(offer)));
            assertThat(f.record.awaiting.await(5, TimeUnit.SECONDS))
                    .as("the other copy waits for the save")
                    .isTrue();
        } finally {
            held[1].countDown();
        }
        starting.get(10, TimeUnit.SECONDS);

        assertThat(f.queue.groups).as("refused once, then saved by the other copy").hasSize(2);
        assertThat(f.queue.forgotten)
                .as("the saves given up")
                .containsOnly(f.queue.groups.getFirst().id());
    }

    @Test
    void aSubIssueAttachedBeforeATaskEndsSaveIsReadBeforeTheEndIsJudgedOnceMore() {
        // Harm: a task's end judged again without a sub-issue attached on the tracker since,
        // so its parent advances over the open child.
        final Fixture alone = new Fixture();
        itemsChecked(alone, apart("AA1.1", "AA1"));
        final Offered first = alone.orderApart().tasks().getFirst();
        alone.start(first);
        alone.run.report(
                "task",
                new Report(first.offer(), Event.ENDED, "box", "workstation", ended("Built")));
        final String underChild = alone.store.board().issue("AA1").orElseThrow().state();

        final Fixture f = new Fixture();
        itemsChecked(f, apart("AA1.1", null));
        final Offered offer = f.order().tasks().getFirst();
        f.start(offer);
        f.store.moves.add(board -> edited(board, "AA1.1", "Apart", "AA1"));

        f.run.report(
                "task",
                new Report(offer.offer(), Event.ENDED, "box", "workstation", ended("Built")));

        assertThat(f.store.board().issue("AA1.1").orElseThrow().parent())
                .as("the sub-issue read anew under its parent")
                .isEqualTo("AA1");
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("the parent where an end judged with its open child leaves it")
                .isEqualTo(underChild);
        assertThat(f.store.refreshes).as("no whole read").isZero();
    }

    @Test
    void aStartWhoseStoreDroppedItsBoardIsRefusedWithoutAWholeRead() {
        // Harm: the retry of a task's report reading the whole project inside the work record's
        // lock, after the store failed to read the refused items again.
        final Fixture f = new Fixture();
        itemsChecked(f);
        final Offered offer = f.order().tasks().getFirst();
        final int before = f.store.attempts;
        f.store.dropsBoard = true;
        f.store.moves.add(board -> edited(board, "AA1", "Renamed on the tracker", null));

        assertThatThrownBy(() -> f.start(offer))
                .as("the refusal reaches the caller")
                .isInstanceOf(StoreException.Changed.class);

        assertThat(f.store.attempts - before).as("no second judgment is saved").isEqualTo(1);
        assertThat(f.store.refreshes).as("no whole read under the lock").isZero();
    }

    @Test
    void aStartWhoseIssueChangesBeforeEverySaveIsRefusedAfterItsSecondJudgment() {
        // Harm: a run that retries without end, a start saved over an edit made on the tracker,
        // or a refusal before anything was written that halts the run.
        final Fixture f = new Fixture();
        itemsChecked(f);
        final Offered offer = f.order().tasks().getFirst();
        final int before = f.store.attempts;
        f.store.moves.add(board -> edited(board, "AA1", "First edit", null));
        f.store.moves.add(board -> edited(board, "AA1", "Second edit", null));
        f.store.moves.add(board -> edited(board, "AA1", "Third edit", null));

        assertThatThrownBy(() -> f.start(offer))
                .as("the second refusal reaches the caller")
                .isInstanceOf(StoreException.Changed.class);

        assertThat(f.store.attempts - before).as("the save was tried exactly twice").isEqualTo(2);
        assertThat(f.store.saves).as("nothing was saved").isZero();
        assertThat(f.store.refreshes).as("no whole read").isZero();
        final Run run = java.util.Objects.requireNonNull(f.run.work("ST1"));
        assertThat(run.halted()).as("a refusal before the write halts nothing").isFalse();
        assertThat(run.pending()).as("no save is left pending").isNull();
        assertThat(run.issues().get("AA1").reason())
                .as("the issue under Needs you")
                .isEqualTo("SAVE_REFUSED");
    }

    @Test
    void aRunWhoseBuildEndsRemovesTheLinksOfTheIssuesItsIssueBlocksInTheSameGroup() {
        // Harm: an issue blocked by one whose building ended waits for that issue's reading, its
        // rework and the person's review before its own building may start.
        final Fixture f = heldBack();
        final Offered build = f.order().tasks().getFirst();
        assertThat(build.task().issues()).as("the blocker is built").containsExactly("AA1");
        f.start(build);
        assertThat(f.queue.groups)
                .as("a take into work is no move on by a rule")
                .allSatisfy(each -> assertThat(each.rules()).isEmpty());
        f.run.report(
                "task",
                new Report(build.offer(), Event.ENDED, "box", "workstation", unlanded("Built")));

        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("the blocker's building ended")
                .isEqualTo("Reading");
        assertThat(f.store.board().issue("AA2").orElseThrow().blockedBy())
                .as("the issue it blocked is free")
                .isEmpty();
        final org.fuin.porelo.planner.store.CommandGroup group = f.queue.groups.getLast();
        assertThat(group.rules())
                .as("the rule of the task's stage")
                .isEqualTo(java.util.Map.of("AA1", "Building"));
        assertThat(group.commands())
                .as("the move and the link's removal are one group")
                .anyMatch(
                        c ->
                                c instanceof org.fuin.porelo.planner.store.Command.Write w
                                        && w.writes().issues().containsKey("AA1"))
                .anyMatch(
                        c ->
                                c instanceof org.fuin.porelo.planner.store.Command.SetBlockers b
                                        && b.issue().equals("AA2")
                                        && b.blockedBy().isEmpty());
    }
}
