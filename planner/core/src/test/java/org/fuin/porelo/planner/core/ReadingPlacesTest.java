package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.porelo.OfferTakes;
import org.fuin.porelo.planner.core.work.Answer;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.Order;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.Start;
import org.fuin.porelo.planner.core.work.Started;
import org.fuin.porelo.planner.core.work.Waits;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.StageResult;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Warning;
import org.fuin.porelo.planner.store.Worker;
import org.junit.jupiter.api.Test;

/** Reading the places an issue's work is kept at. */
class ReadingPlacesTest extends WorkRunSupport {

    @Test
    void aStartLeavesBehindAnIssueWhoseWaitReopenedAndOffersItOnceTheWaitIsDone() {
        // Harm: one wait that opened again since the board was read stops the whole story, or the
        // issue left behind is offered while the tracker still says it waits.
        final Fixture f = twoFree();
        f.store.waitsNow = Map.of("AA2", List.of(waitOn(false)));

        assertThat(f.order().tasks())
                .as("the Start offers AA1 alone")
                .flatExtracting(o -> o.task().issues())
                .containsExactly("AA1");
        assertThat(f.run.work("ST1").heldBack())
                .as("the run holds AA2 back")
                .containsExactly("AA2");
        assertThat(f.told)
                .as("what AA2 waits on is told")
                .anySatisfy(
                        line -> assertThat(line).contains("AA2 waits on other-org/elsewhere#7"));

        assertThat(f.run.freed())
                .as("nothing while the tracker says AA2 waits, though the board holds it free")
                .isEmpty();
        f.store.waitsNow = Map.of("AA2", List.of(waitOn(true)));
        assertThat(f.run.freed()).as("AA2 offered once its wait is done").containsExactly("ST1");
        assertThat(WorkRun.placeStarts(f.run.work("ST1"), f.store.board(), f.store.work))
                .as("the building work of AA2 served")
                .extracting(o -> o.task().issues())
                .containsExactly(List.of("AA2"));
    }

    @Test
    void aStartWithThePersonsChoicesLeavesBehindTheIssueWhoseWaitReopened() {
        // Harm: the choices the person sent, which name the waiting issue, refuse the Start, or the
        // reading limit the person chose for it is lost once it is offered.
        final Fixture f = twoFree();
        final Board board = f.store.board();
        final WorkProposal seen = WorkProposal.propose(board, f.store.work, "ST1", "Building");
        f.store.waitsNow = Map.of("AA2", List.of(waitOn(false)));

        final Order order =
                f.run.order(
                        "ST1",
                        "Building",
                        new WorkOrder.Decision(
                                "AGENT",
                                Basis.of(board),
                                seen.repositories(),
                                "",
                                1,
                                List.of(
                                        new WorkOrder.Limit("AA1", 2),
                                        new WorkOrder.Limit("AA2", 3))),
                        Start.NONE);

        assertThat(order.tasks())
                .as("the Start offers AA1 alone")
                .flatExtracting(o -> o.task().issues())
                .containsExactly("AA1");
        assertThat(f.run.work("ST1").heldBack()).as("AA2 held back").containsExactly("AA2");
        assertThat(f.run.work("ST1").issueReadingRounds())
                .as("the person's limit for AA2 kept")
                .contains(new WorkProposal.IssueRounds("AA2", 3));

        f.store.waitsNow = Map.of("AA2", List.of(waitOn(true)));
        assertThat(f.run.freed()).as("AA2 offered once its wait is done").containsExactly("ST1");
        assertThat(f.run.work("ST1").issues().get("AA2").rounds().roundsMost())
                .as("AA2 read at most as often as the person chose")
                .isEqualTo(3);
    }

    @Test
    void aFailedTrackerReadStillTakesBackAFreedOfferNoLongerFree() {
        // Harm: a tracker that cannot be asked keeps an offer whose issue a person took over, so
        // its old id still starts the issue.
        final Fixture f = heldBack();
        f.store.current = withIssue(f.store.current, blocked("AA3", "AA1"));
        f.order();
        f.store.current = moved(f.store.current, "AA1", "Review");
        f.store.waitsNow = Map.of("AA3", List.of(waitOn(false)));
        assertThat(f.run.freed()).as("AA2 offered").containsExactly("ST1");
        assertThat(f.run.work("ST1").heldBack()).as("AA3 waits").containsExactly("AA3");
        f.store.current =
                changed(f.store.current, "AA2", i -> i.withWorkerAndRisk(Worker.MANUAL, i.risk()));
        f.store.waitsFailure = new StoreException.Unreachable("tracker", "timed out");

        assertThat(f.run.freed()).as("the offer taken back").containsExactly("ST1");
        final Run run = f.run.work("ST1");
        assertThat(WorkRun.placeStarts(run, f.store.board(), f.store.work))
                .as("nothing served")
                .isEmpty();
        assertThat(run.heldBack()).as("both held").containsExactlyInAnyOrder("AA2", "AA3");
        assertThat(f.told)
                .as("the failed read told once")
                .filteredOn(line -> line.contains("ST1"))
                .singleElement()
                .satisfies(line -> assertThat(line).contains("timed out"));
    }

    @Test
    void theStartedTasksAreListedWithTheirStartAndWhetherTheyStillWork() {
        // Harm: a task's held items are never read when no place of its run waits, so its card
        // shows none after a restart; or an ended task's record is read again every minute.
        final Fixture f = new Fixture();
        final var offer = f.order().tasks().getFirst();
        assertThat(f.run.started()).as("an offer no task took lists nothing").isEmpty();

        f.run.report("task", new Report(offer.offer(), Event.STARTED, "box", "workstation", null));
        final String since =
                f.record.value.runs().values().iterator().next().offers().getFirst().since();
        assertThat(since).as("the start is known").isNotNull();
        assertThat(f.run.started())
                .as("the task, its start, still at work, and the container Porelo's records name")
                .containsExactly(new Started("task", since, true, "box"));

        f.run.report(
                "task",
                new Report(offer.offer(), Event.ENDED, "box", "workstation", ended("Built")));
        assertThat(f.run.started())
                .as("an ended task stays listed, no longer at work")
                .containsExactly(new Started("task", since, false, "box"));
    }

    @Test
    void aStartedTaskWhoseStartIsNotKnownIsListedFromItsRunsStart() {
        // Harm: a task with no start recorded makes the watch read Porelo's records from the
        // epoch every minute.
        final Fixture f = new Fixture();
        final var offer = f.order().tasks().getFirst();
        final var run =
                f.run.report(
                                "task",
                                new Report(
                                        offer.offer(), Event.STARTED, "box", "workstation", null))
                        .work();
        final var bound = run.offers().getFirst();
        final var unknown =
                new Offer(
                        bound.id(),
                        bound.arguments(),
                        bound.binding(),
                        bound.status(),
                        bound.task(),
                        bound.containerId(),
                        bound.machine(),
                        null,
                        bound.ended(),
                        bound.fingerprint(),
                        bound.following(),
                        bound.deferred(),
                        bound.refusal());
        f.record.value =
                new Snapshot(
                        f.record.value.generation(),
                        Map.of(
                                run.story(),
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
                                        List.of(unknown),
                                        run.issues(),
                                        run.stopped(),
                                        run.halted(),
                                        run.pending())));

        assertThat(f.run.started()).containsExactly(new Started("task", run.since(), true, "box"));
    }

    @Test
    void aBuildersEndLandedOnItsOwnTasksBranchWaitsAtItsOwnPullRequest() {
        // Harm: work the gate forwarded before its end was read, or that landed on the task's
        // branch with no gate at all, waits at a gate push that is gone or never was, is marked
        // unreadable there, and never reaches the task's pull request.
        final Fixture f = new Fixture();
        // Without a reviewer rule, the landed work goes on at the own pull request.
        noReading(f);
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
                                List.of(landing("porelo/task")))));

        assertThat(f.run.work("ST1").places())
                .as("the task's own pull request is the issue's place")
                .containsExactly(
                        Map.entry("AA1", IssuePlace.atGate("task", build.offer()).forwarded()));
        assertThat(f.run.waiting())
                .as("read there")
                .extracting(Waits::issue)
                .containsExactly("AA1");
        assertThat(
                        f.run.placeRead(
                                "ST1",
                                "AA1",
                                new PlaceRead.Opened(
                                        RunPlace.own(),
                                        "task",
                                        answer(ReviewOpen.Decision.OPEN, 0, 0, 0))))
                .as("its answer read at the own pull request")
                .isNotIn(WorkRun.PlaceOutcome.PLACE_CHANGED, WorkRun.PlaceOutcome.NEEDS_YOU);
    }

    @Test
    void aReworkAtTheOwnPullRequestEndsAsItsTasksOwnWorkAndCountsItsAuthorRuns() {
        // Harm: the rework's end is taken for another task's while the forwarded work waits, so
        // the issue never moves on; or its review rounds start counting anew.
        final Fixture f = new Fixture();
        final Offered build = waiting(f);
        assertThat(
                        f.run.placeRead(
                                "ST1",
                                "AA1",
                                forwarded("task", answer(ReviewOpen.Decision.OPEN, 1, 0, 0))))
                .as("the points at the own pull request send the author back")
                .isEqualTo(WorkRun.PlaceOutcome.REWORK);
        final Offer rework = f.run.work("ST1").offers().getLast();
        f.run.report("task", new Report(rework.id(), Event.STARTED, "box", "workstation", null));

        // Its push waits at the gate again.
        f.run.report(
                "task",
                new Report(
                        rework.id(),
                        Event.ENDED,
                        "box",
                        "workstation",
                        new Ended("2026-01-01T00:00:00Z", true, "", "Answered", 0, List.of())));

        assertThat(f.run.work("ST1").issues().get("AA1").reason())
                .as("no place change asked")
                .isNotEqualTo("PLACE_CHANGED");
        assertThat(f.run.work("ST1").places().get("AA1").authorRuns())
                .as("both author runs counted at the task's place")
                .containsExactly(build.offer(), rework.id());
    }

    @Test
    void aForwardWithNoPullRequestYetKeepsTheWorkWaitingAtTheOwnPullRequestUntilOneOpens() {
        // Harm: where the gate's Approve pushes the branch only and the pull request is opened
        // later, the approved gate push is taken for the work's end, and the pull request opened
        // after it is never read.
        final Fixture f = new Fixture();
        noReading(f);
        waiting(f);

        assertThat(f.run.placeRead("ST1", "AA1", forwarded("task", null)))
                .as("the person is told no pull request is there yet")
                .isEqualTo(WorkRun.PlaceOutcome.NEEDS_YOU);
        assertThat(f.run.work("ST1").places().get("AA1").place())
                .as("the work waits at the task's own pull request")
                .isEqualTo(RunPlace.own());
        assertThat(f.run.work("ST1").issues().get("AA1").reason())
                .as("its reason")
                .isEqualTo("PLACE_UNREADABLE");
        assertThat(f.run.waiting())
                .as("still read")
                .extracting(Waits::issue)
                .containsExactly("AA1");

        f.run.placeRead(
                "ST1",
                "AA1",
                new PlaceRead.Opened(
                        RunPlace.own(), "task", answer(ReviewOpen.Decision.OPEN, 0, 0, 0)));
        assertThat(f.run.work("ST1").issues().get("AA1").reason())
                .as("the pull request opened ends the stop")
                .isEqualTo("NONE");
    }

    @Test
    void anAnswerReadAtTheKeptPlaceIsKeptOncePerVersionWithItsTimesAndAnIncompleteOneIsNot() {
        // Harm: the times the people's waits are measured from are lost; every poll of an
        // unchanged place writes the record again; open points cut without their count, so more
        // stand open than the record says; or a partial read stands as what is open.
        final Fixture f = new Fixture();
        final Offered build = waiting(f);
        final ReviewOpen first = opened("v1", 2);

        assertThat(
                        f.run.placeRead(
                                "ST1",
                                "AA1",
                                new PlaceRead.Opened(RunPlace.gate(null, "task"), "task", first)))
                .as("a new answer is kept")
                .isEqualTo(WorkRun.PlaceOutcome.KEPT);
        assertThat(f.run.work("ST1").places().get("AA1"))
                .as("the answer kept with its decision's and each point's time")
                .isEqualTo(IssuePlace.atGate("task", build.offer()).read(first));
        assertThat(f.run.work("ST1").places().get("AA1").last().points().getLast().lastAt())
                .as("the last point's own time")
                .isEqualTo(Instant.parse("2026-01-01T00:00:01Z"));
        final int writes = f.record.writes;
        assertThat(
                        f.run.placeRead(
                                "ST1",
                                "AA1",
                                new PlaceRead.Opened(RunPlace.gate(null, "task"), "task", first)))
                .as("the same version")
                .isEqualTo(WorkRun.PlaceOutcome.UNCHANGED);
        assertThat(f.record.writes).as("the same version writes nothing").isEqualTo(writes);

        // A push naming the task's own repository is the task's own push.
        f.run.placeRead(
                "ST1",
                "AA1",
                new PlaceRead.Opened(
                        RunPlace.gate(build.task().repository(), "task"),
                        "task",
                        opened("v2", 101)));
        final IssuePlace kept = f.run.work("ST1").places().get("AA1");
        assertThat(
                        List.of(
                                kept.last().version(),
                                kept.last().points().size(),
                                kept.last().pointsTotal(),
                                kept.last().points().getLast().thread()))
                .as("a new version kept, its first 100 points and the count of all")
                .containsExactly("v2", 100, 101, "t99");

        assertThat(
                        f.run.placeRead(
                                "ST1",
                                "AA1",
                                new PlaceRead.Opened(
                                        RunPlace.gate(null, "task"),
                                        "task",
                                        new ReviewOpen(
                                                COMMIT,
                                                ReviewOpen.Decision.OPEN,
                                                null,
                                                null,
                                                null,
                                                List.of(),
                                                0,
                                                0,
                                                false,
                                                "the forge did not answer",
                                                "v3"))))
                .as("an incomplete answer keeps nothing and asks the person")
                .isEqualTo(WorkRun.PlaceOutcome.NEEDS_YOU);
        assertThat(f.run.work("ST1").places().get("AA1"))
                .as("an incomplete answer leaves the last complete one")
                .isEqualTo(kept);
    }

    @Test
    void anAnswerReadForAnotherTaskOrPlaceChangesNothingKeptAndAsksThePersonOnce() {
        // Harm: a read of another place overwrites where the issue's work waits, so its author is
        // sent back to work that is not its own; or every poll tells the person again.
        for (final PlaceRead.Opened read :
                List.of(
                        new PlaceRead.Opened(
                                RunPlace.gate(null, "task-2"), "task-2", opened("v1", 1)),
                        new PlaceRead.Opened(
                                RunPlace.gate("beta", "task"), "task", opened("v1", 1)),
                        new PlaceRead.Opened(
                                new RunPlace(null, "https://github.com/owner/shop/pull/7", null),
                                "task",
                                opened("v1", 1)))) {
            final Fixture f = new Fixture();
            final Offered build = waiting(f);
            final int saves = f.store.saves;

            assertThat(f.run.placeRead("ST1", "AA1", read))
                    .as("the read's outcome: " + read)
                    .isEqualTo(WorkRun.PlaceOutcome.PLACE_CHANGED);

            final Run run = f.run.work("ST1");
            assertThat(run.places().get("AA1"))
                    .as("the kept place stands: " + read)
                    .isEqualTo(IssuePlace.atGate("task", build.offer()));
            assertThat(run.issues().get("AA1").reason())
                    .as("the issue asks the person why")
                    .isEqualTo(WorkRun.PLACE_CHANGED);
            assertThat(f.store.saves).as("no issue moves").isEqualTo(saves);
            assertThat(f.told)
                    .as("one line names what was read and what is kept")
                    .anyMatch(line -> line.contains("AA1") && line.contains("task task at"));
            final int writes = f.record.writes;
            final int told = f.told.size();
            f.run.placeRead("ST1", "AA1", read);
            assertThat(List.of(f.record.writes, f.told.size()))
                    .as("asked once: nothing written or told again")
                    .containsExactly(writes, told);
        }
    }

    @Test
    void aTaskRecordOfTheBoundContainerAtItsOwnPushMatchesAndAnyOtherAsksThePerson() {
        // Harm: Porelo's default place, its own push named without or with its repository, taken
        // for another place and stopping the issue; a record naming the repository by Porelo's
        // own name, which may differ from the board's, taken for another task's; or another
        // container's or role's record taken for it.
        final Fixture f = new Fixture();
        final Offered build = waiting(f);
        final String repository = build.task().repository();
        final int writes = f.record.writes;
        for (final TaskRecord same :
                List.of(
                        record("box", Role.Workspace.OWN, repository, null),
                        record("box", null, null, RunPlace.gate(repository, "task")),
                        record("box", Role.Workspace.OWN, "walk", null),
                        record("box", Role.Workspace.OWN, "walk", RunPlace.gate("walk", "task")),
                        // A rework at its own pull request, whose next push waits at the gate.
                        record("box", Role.Workspace.OWN, "walk", RunPlace.own()),
                        record(
                                "box",
                                Role.Workspace.OWN,
                                "walk",
                                new RunPlace(null, "https://forge.example/alpha/pulls/7", null)))) {
            assertThat(f.run.placeRead("ST1", "AA1", new PlaceRead.Recorded(same)))
                    .as("a matching record: " + same)
                    .isEqualTo(WorkRun.PlaceOutcome.UNCHANGED);
        }
        assertThat(f.record.writes).as("a matching record keeps nothing").isEqualTo(writes);
        assertThat(f.run.work("ST1").issues().get("AA1").needsYou())
                .as("a matching record asks nothing")
                .isFalse();

        final Map<TaskRecord, List<String>> others =
                Map.of(
                        record("box-9", Role.Workspace.OWN, repository, null),
                        List.of("container box-9", "in container box"),
                        record(
                                "box",
                                Role.Workspace.OWN,
                                repository,
                                RunPlace.gate(null, "task-2")),
                        List.of("the gate push task-2", "the gate push task"),
                        record("box", Role.Workspace.FOREIGN, repository, null),
                        List.of("in the workspace foreign", "at its own work"),
                        record("box", Role.Workspace.OWN, "walk", RunPlace.gate("other", "task")),
                        List.of("the gate push task of repository other", "the gate push task"),
                        record("box", Role.Workspace.OWN, null, RunPlace.gate("other", "task")),
                        List.of("the gate push task of repository other", "the gate push task"));
        others.forEach(
                (other, named) -> {
                    final Fixture g = new Fixture();
                    waiting(g);
                    g.run.placeRead("ST1", "AA1", new PlaceRead.Recorded(other));
                    assertThat(g.run.work("ST1").issues().get("AA1").reason())
                            .as("another container, place or role asks the person: " + other)
                            .isEqualTo(WorkRun.PLACE_CHANGED);
                    assertThat(g.told)
                            .as("the line names what differs on both sides: " + other)
                            .anyMatch(line -> named.stream().allMatch(line::contains));
                });
    }

    @Test
    void aReadOfNoKeptPlaceIsRefusedAndOneMeetingASaveInFlightIsTriedAgainLater() {
        // Harm: a read kept for an issue whose work waits nowhere; or one judged on a run whose
        // save is still at GitHub, or held waiting for that save, stalling the record's lock.
        final Fixture f = new Fixture();
        final PlaceRead read =
                new PlaceRead.Opened(RunPlace.gate(null, "task"), "task", opened("v1", 0));
        assertThat(catchThrowable(() -> f.run.placeRead("ST9", "AA1", read)))
                .as("a story without a run")
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        e -> assertThat(e.name()).as("its name").isEqualTo("NoSuchStory"));
        f.start(f.order().tasks().getFirst());
        assertThat(catchThrowable(() -> f.run.placeRead("ST1", "AA1", read)))
                .as("an issue whose run keeps no place")
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        e -> assertThat(e.name()).as("its name").isEqualTo("RunChanged"));

        final Fixture g = new Fixture();
        waiting(g);
        final Run unmarked = g.run.work("ST1");
        g.record.value = withRun(g.record.value, marked(unmarked, pendingMark()));
        final Snapshot before = g.record.value;
        final PlaceRead points = atTask(answer(ReviewOpen.Decision.OPEN, 1, 0, 0));
        assertThat(g.run.placeRead("ST1", "AA1", points))
                .as("a run whose save is in flight is read again later")
                .isEqualTo(WorkRun.PlaceOutcome.WAITING);
        assertThat(g.record.value).as("the record unchanged").isEqualTo(before);
        g.record.value = withRun(g.record.value, unmarked);
        assertThat(g.run.placeRead("ST1", "AA1", points))
                .as("the next read once the save settled sends the author back")
                .isEqualTo(WorkRun.PlaceOutcome.REWORK);
    }

    @Test
    void aParentStoppedForItsChangedPlaceIsNotMovedOnWhenItsChildEnds() {
        // Harm: a parent the person was asked about is moved on in the store and offered its next
        // step once its child ends, as if its place had not changed.
        final Fixture f = new Fixture();
        f.store.current = NextStepTest.board("Backlog", "Backlog");
        final var tasks = f.order().tasks();
        final var main =
                tasks.stream()
                        .filter(o -> Roles.duty(o.task()).equals("MAIN"))
                        .findFirst()
                        .orElseThrow();
        final var child =
                tasks.stream()
                        .filter(o -> Roles.duty(o.task()).equals("BUILDER"))
                        .findFirst()
                        .orElseThrow();
        f.start(main);
        f.run.report(
                "child", new Report(child.offer(), Event.STARTED, "box-2", "workstation", null));
        f.run.report(
                "task",
                new Report(main.offer(), Event.ENDED, "box", "workstation", unlanded("Built")));
        f.run.placeRead(
                "ST1",
                "AA1",
                new PlaceRead.Opened(RunPlace.gate(null, "task-2"), "task-2", opened("v1", 1)));
        final String before = f.store.board().issue("AA1").orElseThrow().state();

        final Answer answer =
                f.run.report(
                        "child",
                        new Report(
                                child.offer(),
                                Event.ENDED,
                                "box-2",
                                "workstation",
                                unlanded("Built")));

        final Run run = f.run.work("ST1");
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("the parent stands where it was")
                .isEqualTo(before);
        assertThat(answer.tasks())
                .as("no step is offered for the parent")
                .noneMatch(o -> o.task().issues().contains("AA1"));
        assertThat(run.issues().get("AA1").reason())
                .as("the parent still asks the person")
                .isEqualTo(WorkRun.PLACE_CHANGED);
        assertThat(
                        run.offers().stream()
                                .filter(o -> o.id().equals(main.offer()))
                                .findFirst()
                                .orElseThrow()
                                .deferred())
                .as("the parent still follows its child")
                .containsExactly("AA1");
    }

    @Test
    void aLandingOfAnIssueStoppedForItsChangedPlaceOffersNoReader() {
        // Harm: a reader is offered for work whose place the person was asked about, so a reading
        // goes on beside the question.
        final Fixture f = new Fixture();
        final Offered build = waiting(f);
        f.run.placeRead(
                "ST1",
                "AA1",
                new PlaceRead.Opened(RunPlace.gate(null, "task-2"), "task-2", opened("v1", 1)));

        final Answer answer = f.run.report("task", landed(build, "work/built"));

        assertThat(answer.tasks()).as("no reader is offered").isEmpty();
        assertThat(f.run.work("ST1").issues().get("AA1").reason())
                .as("the issue still asks the person")
                .isEqualTo(WorkRun.PLACE_CHANGED);
    }

    @Test
    void aGatePushLandedByItsForwardingStillWaitsSoItsOwnPullRequestIsRead() {
        // Harm: the gate's forwarding to the task's own pull request, which Porelo reports as a
        // landing, ends the author's wait, so the points there never send the issue back.
        final Fixture f = new Fixture();
        noReading(f);
        final Work noReading = f.store.work;
        final Offered build = waiting(f);
        assertThat(f.run.report("task", landed(build, "porelo/task")).tasks())
                .as("no reader offered")
                .isEmpty();

        assertThat(f.run.waiting())
                .as("the work still waits where it was left, to be read there")
                .extracting(Waits::issue)
                .containsExactly("AA1");

        final Fixture merged = new Fixture();
        merged.store.work = noReading;
        merged.run.report("task", landed(waiting(merged), "main"));
        final ReviewOpen approved =
                ((PlaceRead.Forwarded) forwarded("task", opened("v1", 0))).atGate();
        merged.run.placeRead(
                "ST1", "AA1", new PlaceRead.Opened(RunPlace.gate(null, "task"), "task", approved));
        assertThat(merged.run.waiting())
                .as("a landing with no pull request is read once, then no more")
                .isEmpty();

        f.run.placeRead("ST1", "AA1", forwarded("task", answer(ReviewOpen.Decision.OPEN, 1, 0, 0)));
        assertThat(f.run.work("ST1").places().get("AA1").place())
                .as("the forwarded work is read at the task's own pull request")
                .isEqualTo(RunPlace.own());
    }

    /** A build ended with its work waiting at the gate, as task {@code task} in container box. */
    @Test
    void openPointsAtTheKeptPushSendTheIssueBackToReworkAndOfferItsAuthorThereAgain() {
        // Harm: the owner's open points at a waiting push are never answered, since nothing
        // sends the author back; or the author is sent to a new task beside the push that waits.
        final Fixture f = new Fixture();
        final Offered build = waiting(f);
        final int saves = f.store.saves;

        assertThat(f.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.OPEN, 2, 0, 0))))
                .as("points open with nothing held and no run bound")
                .isEqualTo(WorkRun.PlaceOutcome.REWORK);

        final Offer rework = f.run.work("ST1").offers().getLast();
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("the issue stands where its work waits until the rework starts")
                .isEqualTo("Reading");
        assertThat(f.run.take(rework.id()))
                .as("its start takes the issue")
                .isInstanceOf(OfferTakes.Take.Taken.class);
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("the issue went back to the reading rule's rework")
                .isEqualTo("Reworking");
        assertThat(f.store.saves).as("one save moved it").isEqualTo(saves + 1);
        assertThat(
                        List.of(
                                rework.status(),
                                Roles.duty(rework.arguments()),
                                rework.binding().state(),
                                Roles.runRole(rework.arguments()),
                                String.valueOf(rework.arguments().place())))
                .as("its author offered again at the kept push, under its task's name")
                .containsExactly(
                        "OFFERED",
                        "BUILDER",
                        "Reworking",
                        "AUTHOR",
                        String.valueOf(RunPlace.gate(null, "task")));
        assertThat(rework.arguments().prompt())
                .as("the order names each open point")
                .contains("thread t0", "thread t1", "gate push task");
        assertThat(f.run.work("ST1").places().get("AA1").authorRuns())
                .as("no author run is counted before the rework ends")
                .containsExactly(build.offer());
    }

    @Test
    void aReworkAtItsKeptPlaceRefusedAsNotTheTasksPushSaysThePlaceChanged() {
        // Harm: a refusal that says the kept place is no longer the task's own is shown as a
        // plain refusal, so the person retries a Start that can never go through; or any other
        // refusal, or one of an offer at no kept place, is taken as a changed place.
        for (final String name : List.of("NotTheTasksPush")) {
            final Fixture f = new Fixture();
            waiting(f);
            f.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.OPEN, 1, 0, 0)));
            final Offer rework = f.run.work("ST1").offers().getLast();
            final int saves = f.store.saves;

            f.run.report("task", refused(rework.id(), name, "The push moved."));

            final Run run = f.run.work("ST1");
            assertThat(
                            List.of(
                                    run.issues().get("AA1").needsYou(),
                                    run.issues().get("AA1").reason()))
                    .as("%s on a rework at the kept place stops under PLACE_CHANGED", name)
                    .containsExactly(true, WorkRun.PLACE_CHANGED);
            assertThat(run.offers().getLast().status())
                    .as("the rework stays offered")
                    .isEqualTo("OFFERED");
            assertThat(run.offers().getLast().startRefusal())
                    .as("with the refusal on it")
                    .isNotNull();
            assertThat(f.store.saves).as("nothing is written").isEqualTo(saves);
        }
        final Fixture other = new Fixture();
        waiting(other);
        other.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.OPEN, 1, 0, 0)));
        other.run.report(
                "task", refused(other.run.work("ST1").offers().getLast().id(), "UnknownForge", ""));
        assertThat(other.run.work("ST1").issues().get("AA1").reason())
                .as("another name on the rework is a plain refusal")
                .isEqualTo(WorkRun.START_REFUSED);
        final Fixture plain = new Fixture();
        final Offered first = plain.order().tasks().getFirst();
        plain.run.report("task", refused(first.offer(), "NotTheTasksPush", ""));
        assertThat(plain.run.work("ST1").issues().get("AA1").reason())
                .as("the same name on an offer at no kept place is a plain refusal")
                .isEqualTo(WorkRun.START_REFUSED);
    }

    @Test
    void aLaterStartOfTheSameOfferClearsTheStandingRefusal() {
        // Harm: a Start that went through after a refusal leaves the issue under Needs you with
        // a reason for work that runs.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        f.run.report("task", refused(offer.offer(), "UnknownForge", "first"));

        f.start(offer);

        final Run run = f.run.work("ST1");
        final Offer started =
                run.offers().stream()
                        .filter(o -> o.id().equals(offer.offer()))
                        .findFirst()
                        .orElseThrow();
        assertThat(List.of(started.status(), started.startRefusal() == null))
                .as("the offer is started and holds no refusal")
                .containsExactly("STARTED", true);
        for (final String issue : started.binding().issues()) {
            assertThat(
                            List.of(
                                    run.issues().get(issue).needsYou(),
                                    run.issues().get(issue).reason()))
                    .as("%s asks nothing any more", issue)
                    .containsExactly(false, "NONE");
        }

        final Fixture place = new Fixture();
        waiting(place);
        place.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.OPEN, 1, 0, 0)));
        final Offer rework = place.run.work("ST1").offers().getLast();
        place.run.report("task", refused(rework.id(), "NotTheTasksPush", ""));
        place.run.report(
                "task", new Report(rework.id(), Event.STARTED, "box", "workstation", null));
        assertThat(
                        List.of(
                                place.run.work("ST1").issues().get("AA1").needsYou(),
                                place.run.work("ST1").issues().get("AA1").reason()))
                .as("a changed place the refusal named is cleared by the Start too")
                .containsExactly(false, "NONE");
    }

    @Test
    void aReturnedPushAndUnansweredFindingsSendTheIssueBackToReworkToo() {
        // Harm: the owner's return, or a finding no one answered, is taken as nothing open.
        for (final ReviewOpen read :
                List.of(
                        answer(ReviewOpen.Decision.RETURNED, 1, 0, 0),
                        answer(ReviewOpen.Decision.OPEN, 0, 1, 0))) {
            final Fixture f = new Fixture();
            waiting(f);
            assertThat(f.run.placeRead("ST1", "AA1", atTask(read)))
                    .as("rework for " + read.decision() + " with findings " + read.findings())
                    .isEqualTo(WorkRun.PlaceOutcome.REWORK);
        }
    }

    @Test
    void aCompleteReturnAfterAnIncompleteFirstReadSendsTheIssueBackToRework() {
        // Harm: a first read made as the task ends, before Porelo knows the decision's time,
        // stops the issue for good, so the owner's return never offers the author again.
        final Fixture f = new Fixture();
        waiting(f);
        assertThat(
                        f.run.placeRead(
                                "ST1",
                                "AA1",
                                atTask(incomplete("TimeMissing", ReviewOpen.Decision.OPEN))))
                .as("the first read, incomplete")
                .isEqualTo(WorkRun.PlaceOutcome.NEEDS_YOU);

        assertThat(
                        f.run.placeRead(
                                "ST1",
                                "AA1",
                                atTask(answer(ReviewOpen.Decision.RETURNED, 1, 0, 0))))
                .as("the owner's return, read complete")
                .isEqualTo(WorkRun.PlaceOutcome.REWORK);
        assertThat(f.run.work("ST1").issues().get("AA1").reason())
                .as("the unread stop ended")
                .isNotEqualTo(WorkRun.PLACE_UNREADABLE);
    }

    @Test
    void heldItemsABoundRunOrAHandMoveLeaveTheIssueWhereItStands() {
        // Harm: an author sent back while the owner still holds items; a second run offered at a
        // place one is already bound to; or a move over the person's own.
        final Fixture f = new Fixture();
        waiting(f);
        final int saves = f.store.saves;
        assertThat(f.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.OPEN, 2, 0, 1))))
                .as("an item held keeps the issue waiting")
                .isEqualTo(WorkRun.PlaceOutcome.KEPT);
        assertThat(f.store.saves).as("nothing moved for a held item").isEqualTo(saves);

        f.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.OPEN, 2, 0, 0)));
        final int offers = f.run.work("ST1").offers().size();
        final int moved = f.store.saves;
        final int written = f.record.writes;
        final ReviewOpen again = answer(ReviewOpen.Decision.OPEN, 3, 0, 0);
        assertThat(f.run.placeRead("ST1", "AA1", atTask(again)))
                .as("a rework already offered binds the issue, which takes nothing from a read")
                .isEqualTo(WorkRun.PlaceOutcome.UNCHANGED);
        assertThat(
                        f.run.placeRead(
                                "ST1",
                                "AA1",
                                atTask(incomplete("TimeMissing", ReviewOpen.Decision.OPEN))))
                .as("nor is it marked unreadable")
                .isEqualTo(WorkRun.PlaceOutcome.UNCHANGED);
        assertThat(f.run.waiting()).as("nor read again").isEmpty();
        assertThat(List.of(f.run.work("ST1").offers().size(), f.store.saves, f.record.writes))
                .as("no second rework, no second move, nothing written")
                .containsExactly(offers, moved, written);

        final Fixture h = new Fixture();
        waiting(h);
        final Run run = h.run.work("ST1");
        final List<Offer> waitingOffer = new java.util.ArrayList<>(run.offers());
        waitingOffer.add(offeredLike(run.offers().getLast(), run.offers().getLast().arguments()));
        h.record.value = withRun(h.record.value, withOffers(run, waitingOffer));
        final int bound = h.store.saves;
        assertThat(h.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.OPEN, 2, 0, 0))))
                .as("an offer of the issue waiting for its start binds it where it stands")
                .isEqualTo(WorkRun.PlaceOutcome.UNCHANGED);
        assertThat(h.store.saves).as("nothing moved beside a bound run").isEqualTo(bound);

        final Fixture g = new Fixture();
        waiting(g);
        g.store.current = inState(g.store.current, "AA1", "Review");
        final int handSaves = g.store.saves;
        final int handWrites = g.record.writes;
        assertThat(g.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.OPEN, 2, 0, 0))))
                .as("an issue the person moved on is left there")
                .isEqualTo(WorkRun.PlaceOutcome.UNCHANGED);
        assertThat(
                        g.run.placeRead(
                                "ST1",
                                "AA1",
                                new PlaceRead.Unread(
                                        RunPlace.gate(null, "task"), "task", "NoSuchPush")))
                .as("and never marked unreadable, its push gone or not")
                .isEqualTo(WorkRun.PlaceOutcome.UNCHANGED);
        assertThat(List.of(g.store.saves, g.record.writes))
                .as("nothing moved over the person, nothing written")
                .containsExactly(handSaves, handWrites);
        assertThat(g.run.waiting()).as("nor read again").isEmpty();
    }

    @Test
    void aRejectionWithNothingOpenAsksThePersonOnceAndMovesNothing() {
        // Harm: a rejected push reworked without anything to change; or the person asked again
        // on every read.
        final Fixture f = new Fixture();
        waiting(f);
        final int saves = f.store.saves;
        final ReviewOpen rejected = answer(ReviewOpen.Decision.REJECTED, 0, 0, 0);
        assertThat(f.run.placeRead("ST1", "AA1", atTask(rejected)))
                .as("a rejection with nothing open")
                .isEqualTo(WorkRun.PlaceOutcome.NEEDS_YOU);
        assertThat(f.run.work("ST1").issues().get("AA1").reason())
                .as("its reason")
                .isEqualTo(WorkRun.REJECTED_WITHOUT_POINTS);
        assertThat(f.store.saves).as("nothing moved").isEqualTo(saves);
        assertThat(f.told).as("one line says why").anyMatch(l -> l.contains("rejected"));
        final int writes = f.record.writes;
        final int told = f.told.size();
        assertThat(f.run.placeRead("ST1", "AA1", atTask(rejected)))
                .as("read again")
                .isEqualTo(WorkRun.PlaceOutcome.UNCHANGED);
        assertThat(List.of(f.record.writes, f.told.size()))
                .as("nothing written or told again")
                .containsExactly(writes, told);
    }

    @Test
    void reworksUpToTheIssuesRoundsAndThenAsksThePerson() {
        // Harm: an author sent back again and again, without end, while points stay open; or
        // the rounds the person raised for the issue are not given.
        for (final int most : new int[] {1, 2}) {
            final Fixture f = new Fixture();
            final Offered build = waiting(f);
            f.record.value =
                    withPlace(
                            f.record.value,
                            "AA1",
                            new IssuePlace(
                                    RunPlace.gate(null, "task"),
                                    false,
                                    "task",
                                    List.of(java.util.UUID.randomUUID().toString(), build.offer()),
                                    null));
            final Run run = f.run.work("ST1");
            final Map<String, NextStep.Progress> issues =
                    new java.util.LinkedHashMap<>(run.issues());
            issues.put("AA1", NextStep.Progress.start(most));
            f.record.value = withRun(f.record.value, withIssues(run, issues));
            final int saves = f.store.saves;
            final WorkRun.PlaceOutcome outcome =
                    f.run.placeRead(
                            "ST1", "AA1", atTask(answer(ReviewOpen.Decision.OPEN, 1, 0, 0)));
            if (most == 1) {
                assertThat(outcome)
                        .as("one rework at the place used the one round")
                        .isEqualTo(WorkRun.PlaceOutcome.NEEDS_YOU);
                assertThat(f.run.work("ST1").issues().get("AA1").reason())
                        .as("its reason")
                        .isEqualTo(WorkRun.REVIEW_ROUNDS_USED);
                assertThat(f.store.saves).as("nothing moved").isEqualTo(saves);
            } else {
                assertThat(outcome)
                        .as("one rework used of the two rounds raised")
                        .isEqualTo(WorkRun.PlaceOutcome.REWORK);
            }
        }
    }

    @Test
    void thePlaceWatchWithNoUnreadStopTakesNoLockAndOneWithAStopWaitsForNone() {
        // Harm: the place watch of every project waits for a save at GitHub on each tick, though
        // it has nothing to write, or waits for one when it has.
        final PlaceRead unread =
                new PlaceRead.Unread(RunPlace.gate(null, "task"), "task", "Porelo cannot be run");
        final Fixture f = new Fixture();
        waiting(f);
        final int locks = f.record.locks;

        assertThat(f.run.placesLeft()).as("nothing to end").isEmpty();

        assertThat(f.record.locks).as("no lock taken for the first check").isEqualTo(locks);
        f.run.placeRead("ST1", "AA1", unread);
        f.store.current = inState(f.store.current, "AA1", "Review");
        f.record.busy = true;

        assertThat(f.run.placesLeft()).as("the lock held: left to the next tick").isEmpty();
        assertThat(f.run.work("ST1").issues().get("AA1").needsYou())
                .as("the stop stands meanwhile")
                .isTrue();

        f.record.busy = false;

        assertThat(f.run.placesLeft()).as("the lock free: ended").containsExactly("ST1");
    }

    @Test
    void anUnreadPlaceStopEndsOnceTheIssueNoLongerWaitsThereAndNoOtherStopDoes() {
        // Harm: the person is asked about a place that no longer matters, and every Start of the
        // run is refused for the attention it still needs; or a stop that still matters ends.
        final PlaceRead unread =
                new PlaceRead.Unread(RunPlace.gate(null, "task"), "task", "Porelo cannot be run");
        final Fixture f = new Fixture();
        waiting(f);
        f.run.placeRead("ST1", "AA1", unread);
        assertThat(f.run.placesLeft()).as("its work still waits there").isEmpty();
        assertThat(f.run.work("ST1").issues().get("AA1").reason())
                .as("so the stop stands")
                .isEqualTo(WorkRun.PLACE_UNREADABLE);

        f.store.current = inState(f.store.current, "AA1", "Review");
        assertThat(f.run.placesLeft()).as("moved on by hand").containsExactly("ST1");
        assertThat(
                        List.of(
                                f.run.work("ST1").issues().get("AA1").needsYou(),
                                f.run.work("ST1").issues().get("AA1").reason()))
                .as("the stop ended")
                .containsExactly(false, "NONE");
        assertThat(f.run.placesLeft()).as("nothing more to end").isEmpty();

        final Fixture other = new Fixture();
        waiting(other);
        other.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.REJECTED, 0, 0, 0)));
        final String reason = other.run.work("ST1").issues().get("AA1").reason();
        other.store.current = inState(other.store.current, "AA1", "Review");
        // An unread stop beside it, kept at no place, so the read goes through each issue.
        final Run stopped = other.run.work("ST1");
        final Map<String, NextStep.Progress> issues =
                new java.util.LinkedHashMap<>(stopped.issues());
        issues.put("AA2", NextStep.Progress.start(2).attention(WorkRun.PLACE_UNREADABLE));
        other.record.value = withRun(other.record.value, withIssues(stopped, issues));
        assertThat(other.run.placesLeft()).as("the unread stop ended").containsExactly("ST1");
        assertThat(
                        List.of(
                                other.run.work("ST1").issues().get("AA1").reason(),
                                other.run.work("ST1").issues().get("AA2").reason()))
                .as("the other reason's stop stands, the unread one beside it ended")
                .containsExactly(reason, "NONE");
        assertThat(reason).as("a stop of another reason").isNotIn("NONE", WorkRun.PLACE_UNREADABLE);
    }

    @Test
    void anUnreadPlaceReplacesAnUnavailableNextStepAndNamesPorelosReasonButNoStrongerStop() {
        // Harm: a place Porelo can no longer read hides behind an older note that no rework is
        // named, so the person never learns why the work does not move.
        final PlaceRead unread =
                new PlaceRead.Unread(
                        RunPlace.gate(null, "task"),
                        "task",
                        "Porelo refused the place: NoPullRequest");
        final Fixture f = new Fixture();
        noReading(f);
        waiting(f);
        noRework(f);
        f.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.OPEN, 1, 0, 0)));
        assertThat(f.run.work("ST1").issues().get("AA1").reason())
                .as("no rework could be offered for the place's points")
                .isEqualTo("NEXT_STEP_UNAVAILABLE");
        final int saves = f.store.saves;
        assertThat(f.run.placeRead("ST1", "AA1", unread))
                .as("the place cannot be read")
                .isEqualTo(WorkRun.PlaceOutcome.NEEDS_YOU);
        assertThat(f.run.work("ST1").issues().get("AA1").reason())
                .as("the unreadable place replaces the older reason")
                .isEqualTo(WorkRun.PLACE_UNREADABLE);
        assertThat(f.told)
                .as("one line names Porelo's reason")
                .anyMatch(l -> l.contains("AA1") && l.contains("NoPullRequest"));
        assertThat(f.store.saves).as("nothing moved").isEqualTo(saves);
        final int writes = f.record.writes;
        final int told = f.told.size();
        f.run.placeRead("ST1", "AA1", unread);
        assertThat(List.of(f.record.writes, f.told.size()))
                .as("asked once")
                .containsExactly(writes, told);

        final Fixture g = new Fixture();
        waiting(g);
        g.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.REJECTED, 0, 0, 0)));
        final int rejected = g.record.writes;
        assertThat(g.run.placeRead("ST1", "AA1", unread))
                .as("a rejection asked already")
                .isEqualTo(WorkRun.PlaceOutcome.UNCHANGED);
        assertThat(List.of(g.run.work("ST1").issues().get("AA1").reason(), g.record.writes))
                .as("that reason stands, nothing written")
                .containsExactly(WorkRun.REJECTED_WITHOUT_POINTS, rejected);
    }

    @Test
    void anIncompleteAnswerOrNoneAsksThePersonUntilACompleteOneIsRead() {
        // Harm: a partial read taken as nothing open, so the issue moves on with points open;
        // or every poll tells the person again; or the stop stands after Porelo answers again.
        for (final PlaceRead unread :
                List.of(
                        atTask(incomplete("TimeMissing", ReviewOpen.Decision.OPEN)),
                        atTask(incomplete("RecordMismatch", ReviewOpen.Decision.OPEN)),
                        new PlaceRead.Unread(
                                RunPlace.gate(null, "task"), "task", "Porelo cannot be run"))) {
            final Fixture f = new Fixture();
            waiting(f);
            f.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.OPEN, 0, 0, 0)));
            final IssuePlace kept = f.run.work("ST1").places().get("AA1");
            final int saves = f.store.saves;
            assertThat(f.run.placeRead("ST1", "AA1", unread))
                    .as("nothing to trust: " + unread)
                    .isEqualTo(WorkRun.PlaceOutcome.NEEDS_YOU);
            assertThat(f.run.work("ST1").issues().get("AA1").reason())
                    .as("its reason: " + unread)
                    .isEqualTo(WorkRun.PLACE_UNREADABLE);
            assertThat(f.run.work("ST1").places().get("AA1"))
                    .as("the last complete answer stands: " + unread)
                    .isEqualTo(kept);
            assertThat(f.store.saves).as("nothing moved: " + unread).isEqualTo(saves);
            final int writes = f.record.writes;
            final int told = f.told.size();
            f.run.placeRead("ST1", "AA1", unread);
            assertThat(List.of(f.record.writes, f.told.size()))
                    .as("asked once: " + unread)
                    .containsExactly(writes, told);

            assertThat(
                            f.run.placeRead(
                                    "ST1",
                                    "AA1",
                                    atTask(answer(ReviewOpen.Decision.OPEN, 0, 0, 0))))
                    .as(
                            "the same answer read again changed the record, so windows are told: "
                                    + unread)
                    .isEqualTo(WorkRun.PlaceOutcome.KEPT);
            assertThat(f.run.work("ST1").issues().get("AA1").needsYou())
                    .as("a complete answer read again ends the stop: " + unread)
                    .isFalse();
        }
    }

    @Test
    void aReworkWhoseTakeIsRefusedBeforeWritingWaitsForTheNextTake() {
        // Harm: a refused move starts a rework of an issue that never moved, or ends the offer so
        // no later pass starts it.
        final Fixture f = new Fixture();
        waiting(f);
        f.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.OPEN, 1, 0, 0)));
        final Offer rework = f.run.work("ST1").offers().getLast();
        f.store.failure = new StoreException.Changed(List.of("AA1"));

        assertThat(f.run.take(rework.id()))
                .as("the take waits")
                .isInstanceOf(OfferTakes.Take.Later.class);

        assertThat(f.run.work("ST1").offers().getLast()).as("the offer stands").isEqualTo(rework);
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("the issue did not move")
                .isEqualTo("Reading");
        f.store.failure = null;
        assertThat(f.run.take(rework.id()))
                .as("the next take moves it")
                .isInstanceOf(OfferTakes.Take.Taken.class);
    }

    @Test
    void theAuthorsReworkBindsItsTasksNameAgainAndNothingElseDoes() {
        // Harm: the author cannot resume its own task at the push it must answer; or a name
        // already bound is taken by another offer, so two runs report as one task.
        final Fixture f = new Fixture();
        final Offered build = waiting(f);
        f.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.OPEN, 1, 0, 0)));
        final Offer rework = f.run.work("ST1").offers().getLast();
        f.run.report("task", new Report(rework.id(), Event.STARTED, "box", "workstation", null));
        assertThat(f.run.work("ST1").offers().getLast().status())
                .as("the rework bound the kept task's name")
                .isEqualTo("STARTED");
        f.run.report(
                "task",
                new Report(rework.id(), Event.ENDED, "box", "workstation", unlanded("Answered")));
        assertThat(f.run.work("ST1").places().get("AA1").authorRuns())
                .as("the rework counted at its place")
                .containsExactly(build.offer(), rework.id());
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("its push waits again in Reading")
                .isEqualTo("Reading");
        assertThat(f.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.OPEN, 0, 0, 0))))
                .as("nothing open after the rework: nothing more")
                .isEqualTo(WorkRun.PlaceOutcome.KEPT);
    }

    @Test
    void aNameIsBoundAgainOnlyByTheAuthorsReworkAtItsKeptPlace() {
        // Harm: an offer that is no rework at the place, or one at another place or under
        // another name, binds a task already bound.
        for (final java.util.function.UnaryOperator<WorkOrder.Task> changed :
                List.<java.util.function.UnaryOperator<WorkOrder.Task>>of(
                        t -> t.standing(t.lead(), false, RunPlace.gate(null, "task")),
                        t -> t.again(RunPlace.gate(null, "task-2")),
                        t -> t.again(null),
                        t -> Roles.reviewing(t, RunPlace.gate(null, "task")))) {
            final Fixture f = new Fixture();
            waiting(f);
            f.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.OPEN, 1, 0, 0)));
            final Run run = f.run.work("ST1");
            final Offer rework = run.offers().getLast();
            final List<Offer> offers = new java.util.ArrayList<>(run.offers());
            offers.set(
                    offers.size() - 1,
                    new Offer(
                            rework.id(),
                            changed.apply(rework.arguments()),
                            rework.binding(),
                            rework.status(),
                            null,
                            null,
                            null,
                            null,
                            null,
                            "",
                            List.of(),
                            List.of(),
                            null));
            f.record.value = withRun(f.record.value, withOffers(run, offers));
            assertThat(
                            catchThrowable(
                                    () ->
                                            f.run.report(
                                                    "task",
                                                    new Report(
                                                            rework.id(),
                                                            Event.STARTED,
                                                            "box",
                                                            "workstation",
                                                            null))))
                    .as("refused: " + changed.apply(rework.arguments()).place())
                    .isInstanceOfSatisfying(
                            WorkRefusal.class,
                            e -> assertThat(conflictOf(e)).isEqualTo("TaskEventConflict"));
        }
    }

    @Test
    void anUnreadPlaceNeverReplacesAnotherReasonTheIssueAsksFor() {
        // Harm: the person's question about a changed place or used rounds is lost under an
        // unreadable read, and a later clean read then clears it as if answered.
        final Fixture f = new Fixture();
        waiting(f);
        f.run.placeRead(
                "ST1",
                "AA1",
                new PlaceRead.Opened(
                        RunPlace.gate(null, "task-2"),
                        "task-2",
                        answer(ReviewOpen.Decision.OPEN, 0, 0, 0)));
        assertThat(f.run.work("ST1").issues().get("AA1").reason()).isEqualTo(WorkRun.PLACE_CHANGED);
        final int writes = f.record.writes;
        assertThat(
                        f.run.placeRead(
                                "ST1",
                                "AA1",
                                atTask(incomplete("TimeMissing", ReviewOpen.Decision.OPEN))))
                .as("an unreadable read under another reason")
                .isEqualTo(WorkRun.PlaceOutcome.UNCHANGED);
        f.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.OPEN, 2, 0, 0)));
        assertThat(f.run.work("ST1").issues().get("AA1").reason())
                .as("the other reason stands, and no rework is offered under it")
                .isEqualTo(WorkRun.PLACE_CHANGED);
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("nothing moved")
                .isEqualTo("Reading");
        assertThat(f.record.writes).as("only the new answer is kept").isEqualTo(writes + 1);
    }

    @Test
    void anIssueKeepsNoMoreAuthorRunsAtAPlaceThanAPlaceHolds() {
        // Harm: a rework offered past the runs a place keeps, whose end then cannot be kept and
        // halts the run.
        final Fixture f = new Fixture();
        final Offered build = waiting(f);
        final List<String> runs = new java.util.ArrayList<>();
        for (int i = 1; i < IssuePlace.MOST_RUNS; i++) {
            runs.add(java.util.UUID.randomUUID().toString());
        }
        runs.add(build.offer());
        f.record.value =
                withPlace(
                        f.record.value,
                        "AA1",
                        new IssuePlace(RunPlace.gate(null, "task"), false, "task", runs, null));
        final Run run = f.run.work("ST1");
        final Map<String, NextStep.Progress> issues = new java.util.LinkedHashMap<>(run.issues());
        issues.put(
                "AA1",
                new NextStep.Progress(
                        new ReadingCycle.Rounds(0, 40, false), List.of(), false, "NONE", ""));
        f.record.value = withRun(f.record.value, withIssues(run, issues));
        assertThat(f.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.OPEN, 1, 0, 0))))
                .as("rounds left, but the place holds no more runs")
                .isEqualTo(WorkRun.PlaceOutcome.NEEDS_YOU);
        assertThat(f.run.work("ST1").issues().get("AA1").reason())
                .isEqualTo(WorkRun.REVIEW_ROUNDS_USED);
    }

    @Test
    void aReworkAReadOfferedFollowsNoEndSoAReplayedEventNeverNamesIt() {
        // Harm: a replay of the author's end or start names the rework as its follow-up, beside
        // the start the read's offers get.
        final Fixture f = new Fixture();
        final Offered build = waiting(f);
        f.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.OPEN, 1, 0, 0)));
        final String rework = f.run.work("ST1").offers().getLast().id();
        final Answer ended =
                f.run.report(
                        "task",
                        new Report(
                                build.offer(),
                                Event.ENDED,
                                "box",
                                "workstation",
                                unlanded("Built")));
        final Answer started =
                f.run.report(
                        "task",
                        new Report(build.offer(), Event.STARTED, "box", "workstation", null));
        assertThat(
                        java.util.stream.Stream.concat(
                                        ended.tasks().stream(), started.tasks().stream())
                                .map(Offered::offer))
                .as("no replayed event names the rework")
                .doesNotContain(rework);
        assertThat(WorkRun.placeStarts(f.run.work("ST1")).stream().map(Offered::offer))
                .as("the planner's start of offered work has it")
                .containsExactly(rework);
    }

    @Test
    void aReworkWhoseTakeHaltsTheRunChangesNoOfferThatEnded() {
        // Harm: a halted rework wipes what the author's accepted end follows and puts the
        // rework's refusal on that end, so its replay answers another reply than it had.
        final Fixture f = new Fixture();
        final Offered build = waiting(f);
        final Offer ended =
                f.run.work("ST1").offers().stream()
                        .filter(o -> o.id().equals(build.offer()))
                        .findFirst()
                        .orElseThrow();
        f.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.OPEN, 1, 0, 0)));
        final String rework = f.run.work("ST1").offers().getLast().id();
        f.store.failure = new StoreException.Unreachable("alpha", "timed out");
        assertThatThrownBy(() -> f.run.take(rework))
                .as("the take failed")
                .isInstanceOf(StoreException.Unreachable.class);
        f.store.failure = null;
        final Run run = f.run.work("ST1");
        assertThat(run.halted()).as("the run halted").isTrue();
        assertThat(run.offers().stream().filter(o -> o.id().equals(build.offer())).findFirst())
                .as("the author's end as it was accepted")
                .contains(ended);
    }

    @Test
    void aReworkThatCannotBeOfferedAsksThePersonOnOneReadOfTheBoard() {
        // Harm: a read answers that the author went back to rework when nothing was offered and
        // the issue asks the person; or two reads of the board plan the rework on a state that
        // changed between them.
        final Fixture f = new Fixture();
        waiting(f);
        final Board board = f.store.current;
        f.store.current =
                new Board(
                        board.revision(),
                        board.workflow(),
                        board.stories(),
                        board.issues().stream()
                                .map(
                                        i ->
                                                !i.id().equals("AA1")
                                                        ? i
                                                        : new Issue(
                                                                i.id(),
                                                                i.repository(),
                                                                i.title(),
                                                                i.state(),
                                                                i.size(),
                                                                i.blockedBy(),
                                                                i.parent(),
                                                                i.link(),
                                                                i.text(),
                                                                Worker.MANUAL,
                                                                i.risk()))
                                .toList(),
                        board.repositories());
        final int offers = f.run.work("ST1").offers().size();
        final int reads = f.store.boardReads;
        assertThat(f.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.OPEN, 1, 0, 0))))
                .as("a person works the issue, so no rework is offered")
                .isEqualTo(WorkRun.PlaceOutcome.NEEDS_YOU);
        assertThat(f.store.boardReads - reads).as("judged on one read of the board").isEqualTo(1);
        assertThat(f.run.work("ST1").issues().get("AA1").reason())
                .as("its reason")
                .isEqualTo("NEXT_STEP_UNAVAILABLE");
        assertThat(f.run.work("ST1").offers()).as("nothing offered").hasSize(offers);
    }

    @Test
    void anAuthorsEndThatLandedLeavesNoPlaceOfItsIssueWaiting() {
        // Harm: a push that already landed is read every minute, and its review's state taken
        // for work that waits, or the issue marked unreadable once the push is gone.
        final Fixture f = new Fixture();
        waiting(f);
        f.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.OPEN, 1, 0, 0)));
        final Offer rework = f.run.work("ST1").offers().getLast();
        f.run.report("task", new Report(rework.id(), Event.STARTED, "box", "workstation", null));
        f.run.report(
                "task",
                new Report(rework.id(), Event.ENDED, "box", "workstation", ended("Answered")));
        assertThat(f.run.work("ST1").places()).as("no place kept for the landed work").isEmpty();
        assertThat(f.run.waiting()).as("nothing read").isEmpty();
    }

    @Test
    void anIncompleteAnswerIsToldByPorelosNameForItAlone() {
        // Harm: free text from outside, such as a local path, reaches the person's line and the
        // log as if the planner said it.
        final Fixture f = new Fixture();
        waiting(f);
        f.run.placeRead(
                "ST1",
                "AA1",
                atTask(incomplete("see /home/someone/secret now", ReviewOpen.Decision.OPEN)));
        assertThat(f.told.getLast())
                .as("fixed words")
                .endsWith("Porelo's answer is incomplete")
                .doesNotContain("/home");
        final Fixture g = new Fixture();
        waiting(g);
        g.run.placeRead("ST1", "AA1", atTask(incomplete("TimeMissing", ReviewOpen.Decision.OPEN)));
        assertThat(g.told.getLast()).as("a name").endsWith("incomplete (TimeMissing)");
    }

    @Test
    void aChangedPlaceReplacesOnlyAnUnreadableReadsReasonAndIsAskedOnce() {
        // Harm: the person's question about a rejection is lost under a changed place; or a
        // window is told of a change on every read while nothing was written.
        final Fixture f = new Fixture();
        waiting(f);
        f.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.REJECTED, 0, 0, 0)));
        final int writes = f.record.writes;
        final PlaceRead elsewhere =
                new PlaceRead.Opened(
                        RunPlace.gate(null, "task-2"),
                        "task-2",
                        answer(ReviewOpen.Decision.OPEN, 0, 0, 0));
        assertThat(f.run.placeRead("ST1", "AA1", elsewhere))
                .as("asked already for a rejection")
                .isEqualTo(WorkRun.PlaceOutcome.UNCHANGED);
        assertThat(List.of(f.run.work("ST1").issues().get("AA1").reason(), f.record.writes))
                .as("that reason stands, nothing written")
                .containsExactly(WorkRun.REJECTED_WITHOUT_POINTS, writes);

        final Fixture g = new Fixture();
        waiting(g);
        g.run.placeRead(
                "ST1",
                "AA1",
                new PlaceRead.Unread(RunPlace.gate(null, "task"), "task", "Porelo cannot be run"));
        assertThat(g.run.placeRead("ST1", "AA1", elsewhere))
                .as("an unreadable read's reason gives way")
                .isEqualTo(WorkRun.PlaceOutcome.PLACE_CHANGED);
        assertThat(g.run.work("ST1").issues().get("AA1").reason()).isEqualTo(WorkRun.PLACE_CHANGED);
        final int changed = g.record.writes;
        assertThat(g.run.placeRead("ST1", "AA1", elsewhere))
                .as("the same mismatch again")
                .isEqualTo(WorkRun.PlaceOutcome.UNCHANGED);
        assertThat(g.record.writes).as("nothing written again").isEqualTo(changed);
    }

    @Test
    void aReworkWhoseSaveMetChangedItemsIsJudgedOnceMoreAtOnce() {
        // Harm: any change of another item on the board delays a rework by a whole minute.
        final Fixture f = new Fixture();
        waiting(f);
        f.store.failure = new StoreException.Changed(List.of("AA1"));
        f.store.failsOnce = true;
        assertThat(f.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.OPEN, 1, 0, 0))))
                .as("judged again on the items read anew")
                .isEqualTo(WorkRun.PlaceOutcome.REWORK);
        assertThat(f.run.work("ST1").offers().getLast().status()).isEqualTo("OFFERED");
    }

    @Test
    void aReworkResumesOnlyAnAuthorRunEndedOrCarriedAtItsPlace() {
        // Harm: a rework binds a name a running task still holds, or one an earlier run used
        // elsewhere; or an author carried void into the run by a Start cannot resume.
        for (final String holder : List.of("STARTED", "OTHER_PLACE", "VOID")) {
            final Fixture f = new Fixture();
            final Offered build = waiting(f);
            f.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.OPEN, 1, 0, 0)));
            final Run run = f.run.work("ST1");
            final Offer rework = run.offers().getLast();
            final List<Offer> offers = new java.util.ArrayList<>();
            for (final Offer o : run.offers()) {
                offers.add(
                        !o.id().equals(build.offer()) || holder.equals("OTHER_PLACE")
                                ? o
                                : new Offer(
                                        o.id(),
                                        o.arguments(),
                                        o.binding(),
                                        holder,
                                        o.task(),
                                        o.containerId(),
                                        o.machine(),
                                        o.since(),
                                        holder.equals("VOID") ? o.ended() : null,
                                        o.fingerprint(),
                                        o.following(),
                                        o.deferred(),
                                        o.refusal()));
            }
            f.record.value = withRun(f.record.value, withOffers(run, offers));
            if (holder.equals("OTHER_PLACE")) {
                final IssuePlace kept = run.places().get("AA1");
                f.record.value =
                        withPlace(
                                f.record.value,
                                "AA1",
                                new IssuePlace(
                                        kept.place(),
                                        kept.foreign(),
                                        kept.task(),
                                        List.of(java.util.UUID.randomUUID().toString()),
                                        kept.last()));
            }
            final Throwable thrown =
                    catchThrowable(
                            () ->
                                    f.run.report(
                                            "task",
                                            new Report(
                                                    rework.id(),
                                                    Event.STARTED,
                                                    "box",
                                                    "workstation",
                                                    null)));
            if (holder.equals("VOID")) {
                assertThat(thrown).as("a carried author run resumes").isNull();
            } else {
                assertThat(thrown)
                        .as("refused beside a holder " + holder)
                        .isInstanceOfSatisfying(
                                WorkRefusal.class,
                                e -> assertThat(conflictOf(e)).isEqualTo("TaskEventConflict"));
            }
        }
    }

    @Test
    void aReworkIsOfferedOnceAcrossAPlannersRestart() {
        // Harm: a planner started again offers the author a second rework at the same push.
        final Fixture f = new Fixture();
        waiting(f);
        f.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.OPEN, 1, 0, 0)));
        final List<Offer> offers = f.run.work("ST1").offers();
        final WorkRun restarted =
                new WorkRun(f.store, f.store.rules, f.record, f.clock, f.told::add, f.queue);
        assertThat(
                        restarted.placeRead(
                                "ST1", "AA1", atTask(answer(ReviewOpen.Decision.OPEN, 2, 0, 0))))
                .as("read again after the restart")
                .isEqualTo(WorkRun.PlaceOutcome.UNCHANGED);
        assertThat(restarted.work("ST1").offers()).as("no second rework").isEqualTo(offers);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.MethodSource("aProjectsOwnRoles")
    void aRoleAProjectAddsIsOfferedStartedAndEndedByItsPartsAlone(final Role role) {
        // Harm: a role the planner's code does not name is refused, or runs as another role.
        final Fixture f = new Fixture();
        f.store.work = reviewed(f.store.work, role);
        waiting(f);
        assertThat(
                        f.run.placeRead(
                                "ST1", "AA1", atTask(at(COMMIT, ReviewOpen.Decision.OPEN, 0, 0))))
                .as("a new head at the kept push offers a task of the %s", role.name())
                .isEqualTo(WorkRun.PlaceOutcome.READING_OFFERED);
        final Offer offer = f.run.work("ST1").offers().getLast();
        assertThat(offer.arguments().role())
                .as("the task carries the role as the work rules define it")
                .isEqualTo(role);
        assertThat(List.of(offer.arguments().place(), offer.arguments().readLanded()))
                .as("it reads the waiting push through its place alone, and no landed work")
                .containsExactly(RunPlace.gate(null, "task"), List.of());
        assertThat(offer.arguments().prompt())
                .as("what it finds stands at the place, so its order asks for no findings block")
                .doesNotContain("Findings:");
        endReviewer(f, offer);
        assertThat(f.run.work("ST1").places().get("AA1").reviewed())
                .as("the head read when it started counts as read")
                .isEqualTo(COMMIT);
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("its end moves nothing; the next read of the place decides")
                .isEqualTo("Reading");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.MethodSource("aProjectsOwnRoles")
    void aRoleThatReadsAnothersWorkNeverStartsUnderTheTaskThatBuiltIt(final Role role) {
        // Harm: four eyes: a task reports findings about, or rejects, its own push.
        final Fixture f = new Fixture();
        f.store.work = reviewed(f.store.work, role);
        waiting(f);
        f.run.placeRead("ST1", "AA1", atTask(at(COMMIT, ReviewOpen.Decision.OPEN, 0, 0)));
        final Offer offer = f.run.work("ST1").offers().getLast();
        assertThatThrownBy(
                        () ->
                                f.run.report(
                                        "task",
                                        new Report(
                                                offer.id(),
                                                Event.STARTED,
                                                "box",
                                                "workstation",
                                                null)))
                .as("the task that built the work is refused as its %s", role.name())
                .isInstanceOf(WorkRefusal.class)
                .hasMessageContaining("a task of its own");
    }

    @Test
    void aReviewerRuleOffersAReviewerAtTheKeptPushOncePerHead() {
        // Harm: work waiting at the gate is never reviewed where its rule names a reviewer, a
        // reader is offered instead, or every read offers one more reviewer of the same push.
        final Fixture f = new Fixture();
        final Offer reviewer = reviewerOffered(f);

        assertThat(
                        List.of(
                                reviewer.status(),
                                Roles.duty(reviewer.arguments()),
                                Roles.runRole(reviewer.arguments()),
                                String.valueOf(reviewer.arguments().place()),
                                String.valueOf(reviewer.arguments().readLanded())))
                .as("a reviewer at the kept push, reading it through its place alone")
                .containsExactly(
                        "OFFERED",
                        "READER",
                        "REVIEWER",
                        String.valueOf(RunPlace.gate(null, "task")),
                        "[]");
        assertThat(reviewer.arguments().prompt())
                .as("its order names the work at the place and asks for no findings block")
                .contains("the work of Porelo task task at the gate push task")
                .doesNotContain("Findings:");
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("the issue stays in its reading state")
                .isEqualTo("Reading");
        assertThat(WorkRun.placeStarts(f.run.work("ST1")))
                .as("the planner is given the reviewer to start")
                .extracting(Offered::offer)
                .containsExactly(reviewer.id());
        assertThat(f.run.work("ST1").places().get("AA1").reviewed())
                .as("no head counts as reviewed before the reviewer starts")
                .isNull();
        final int offers = f.run.work("ST1").offers().size();
        assertThat(
                        f.run.placeRead(
                                "ST1", "AA1", atTask(at(COMMIT, ReviewOpen.Decision.OPEN, 1, 0))))
                .as("a read while the reviewer waits keeps the answer and takes no step")
                .isEqualTo(WorkRun.PlaceOutcome.KEPT);
        assertThat(f.run.work("ST1").offers())
                .as("no second reviewer and no rework")
                .hasSize(offers);
    }

    @Test
    void anOpenPlaceWithoutAHeadOffersNoReviewerAndAsksThePerson() {
        // Harm: work waiting at its place under a reviewer rule is silently never reviewed when
        // Porelo names no head there.
        final Fixture f = new Fixture();
        f.store.work = reviewed(f.store.work);
        waiting(f);
        final int offers = f.run.work("ST1").offers().size();

        assertThat(f.run.placeRead("ST1", "AA1", atTask(at(null, ReviewOpen.Decision.OPEN, 0, 0))))
                .as("the person is asked")
                .isEqualTo(WorkRun.PlaceOutcome.NEEDS_YOU);
        assertThat(f.run.work("ST1").offers()).as("no reviewer offered").hasSize(offers);
        final NextStep.Progress progress = f.run.work("ST1").issues().get("AA1");
        assertThat(List.of(progress.needsYou(), progress.reason()))
                .containsExactly(true, "NEXT_STEP_UNAVAILABLE");
        assertThat(f.told)
                .as("one line says why, naming work, not a push no head shows")
                .anyMatch(
                        line ->
                                line.contains("work stands at")
                                        && line.contains("Porelo gave no head there"))
                .noneMatch(line -> line.contains("a new push stands at"));
        final int told = f.told.size();

        assertThat(f.run.placeRead("ST1", "AA1", atTask(at(null, ReviewOpen.Decision.OPEN, 0, 0))))
                .as("the same answer read again takes no step")
                .isEqualTo(WorkRun.PlaceOutcome.UNCHANGED);
        assertThat(f.told).as("the person is asked once, not at every read").hasSize(told);
    }

    @Test
    void afterTheReviewOpenPointsSendTheAuthorBackAndOnlyANewHeadIsReviewedAgain() {
        // Harm: a review's points are never answered, the same push is reviewed over and over, or
        // a push changed by the rework goes on unreviewed.
        final Fixture f = new Fixture();
        final Offer reviewer = reviewerOffered(f);
        endReviewer(f, reviewer);
        assertThat(f.run.work("ST1").places().get("AA1").reviewed())
                .as("the head read when the reviewer started is reviewed")
                .isEqualTo(COMMIT);
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("a reviewer's end moves nothing")
                .isEqualTo("Reading");

        assertThat(
                        f.run.placeRead(
                                "ST1", "AA1", atTask(at(COMMIT, ReviewOpen.Decision.OPEN, 2, 0))))
                .as("its points at the same head send the author back")
                .isEqualTo(WorkRun.PlaceOutcome.REWORK);
        final Offer rework = f.run.work("ST1").offers().getLast();
        assertThat(Roles.runRole(rework.arguments()))
                .as("the author, not a second reviewer")
                .isEqualTo("AUTHOR");

        f.run.report("task", new Report(rework.id(), Event.STARTED, "box", "workstation", null));
        f.run.report(
                "task",
                new Report(rework.id(), Event.ENDED, "box", "workstation", unlanded("Fixed")));
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("the rework's end leaves the issue in its reading state again")
                .isEqualTo("Reading");
        final String next = "89abcdef0123456789abcdef0123456789abcdef";
        assertThat(f.run.placeRead("ST1", "AA1", atTask(at(next, ReviewOpen.Decision.OPEN, 2, 0))))
                .as("the reworked head is reviewed before its open points send anyone back")
                .isEqualTo(WorkRun.PlaceOutcome.READING_OFFERED);
        assertThat(Roles.runRole(f.run.work("ST1").offers().getLast().arguments()))
                .isEqualTo("REVIEWER");
    }

    @Test
    void itemsHeldAfterTheReviewWaitForTheOwnerBeforeAnythingMoves() {
        // Harm: the author is sent back on points the owner has not released yet.
        final Fixture f = new Fixture();
        endReviewer(f, reviewerOffered(f));
        final int offers = f.run.work("ST1").offers().size();

        f.run.placeRead("ST1", "AA1", atTask(at(COMMIT, ReviewOpen.Decision.OPEN, 2, 1)));
        assertThat(f.run.work("ST1").offers()).as("nothing offered while held").hasSize(offers);
        assertThat(f.store.board().issue("AA1").orElseThrow().state()).isEqualTo("Reading");
        assertThat(
                        f.run.placeRead(
                                "ST1", "AA1", atTask(at(COMMIT, ReviewOpen.Decision.OPEN, 2, 0))))
                .as("released, the points send the author back")
                .isEqualTo(WorkRun.PlaceOutcome.REWORK);
    }

    @Test
    void aReviewerThatFailedAsksThePersonAndIsNotTakenAsAReview() {
        // Harm: a failed review taken as one that found nothing.
        final Fixture f = new Fixture();
        final Offer reviewer = reviewerOffered(f);
        f.run.report(
                "reviewer", new Report(reviewer.id(), Event.STARTED, "rbox", "workstation", null));
        f.run.report(
                "reviewer",
                new Report(
                        reviewer.id(),
                        Event.ENDED,
                        "rbox",
                        "workstation",
                        new Ended("2026-01-01T00:00:00Z", false, "crashed", "", 0, List.of())));
        final NextStep.Progress progress = f.run.work("ST1").issues().get("AA1");
        assertThat(List.of(progress.needsYou(), progress.reason()))
                .as("the issue asks the person why")
                .containsExactly(true, "FAILED");
        final int offers = f.run.work("ST1").offers().size();
        f.run.placeRead("ST1", "AA1", atTask(at(COMMIT, ReviewOpen.Decision.OPEN, 2, 0)));
        assertThat(f.run.work("ST1").offers()).as("no step while it asks").hasSize(offers);
        assertThat(f.run.work("ST1").places().get("AA1").reviewed())
                .as("its head counts as unreviewed, so it is offered again once the stop is gone")
                .isNull();
    }

    @Test
    void workMergedLandedOrApprovedWithNothingOpenMovesItsIssueToReviewAndNoFurther() {
        // Harm: work done at its place leaves its issue in Reading forever, an approval with
        // points still open is taken as done, or the planner sets Finished, which is the person's.
        for (final ReviewOpen.Decision done :
                List.of(
                        ReviewOpen.Decision.MERGED,
                        ReviewOpen.Decision.LANDED,
                        ReviewOpen.Decision.APPROVED)) {
            final Fixture f = new Fixture();
            endReviewer(f, reviewerOffered(f));
            final int offers = f.run.work("ST1").offers().size();
            assertThat(f.run.placeRead("ST1", "AA1", atTask(at(COMMIT, done, 0, 0))))
                    .as("%s at the head reviewed is done", done)
                    .isEqualTo(WorkRun.PlaceOutcome.DONE);
            assertThat(f.store.board().issue("AA1").orElseThrow().state())
                    .as("%s moves the issue on to Review", done)
                    .isEqualTo("Review");
            assertThat(f.run.work("ST1").offers()).as("nothing offered").hasSize(offers);
            assertThat(f.run.work("ST1").issues().get("AA1").needsYou())
                    .as("nothing asked")
                    .isFalse();
            assertThat(f.run.work("ST1").places())
                    .as("its place is forgotten once its work is done there")
                    .doesNotContainKey("AA1");
            f.store.current = inState(f.store.current, "AA1", "Reading");
            assertThatThrownBy(() -> f.run.placeRead("ST1", "AA1", atTask(at(COMMIT, done, 0, 0))))
                    .as("a read of a place no longer kept is refused")
                    .isInstanceOf(WorkRefusal.class);
            assertThat(f.store.board().issue("AA1").orElseThrow().state())
                    .as("%s already taken never moves it again once the person moved it back", done)
                    .isEqualTo("Reading");
        }
        for (final ReviewOpen approved :
                List.of(
                        at(COMMIT, ReviewOpen.Decision.APPROVED, 1, 0),
                        at(COMMIT, ReviewOpen.Decision.APPROVED, 0, 1))) {
            final Fixture f = new Fixture();
            f.store.work = reviewed(f.store.work);
            waiting(f);
            f.run.placeRead("ST1", "AA1", atTask(approved));
            assertThat(f.store.board().issue("AA1").orElseThrow().state())
                    .as("an approval with a point open or an item held is not done")
                    .isEqualTo("Reading");
        }
        final Fixture reader = new Fixture();
        waiting(reader);
        reader.run.placeRead("ST1", "AA1", atTask(at(COMMIT, ReviewOpen.Decision.OPEN, 0, 1)));
        reader.run.placeRead("ST1", "AA1", atTask(at(COMMIT, ReviewOpen.Decision.LANDED, 0, 0)));
        assertThat(reader.store.board().issue("AA1").orElseThrow().state())
                .as("under a reader's rule the reader reads the landed work before Review")
                .isEqualTo("Reading");
        assertThat(reader.run.work("ST1").issues().get("AA1").needsYou())
                .as("and nothing is asked of a landing a reader reads")
                .isFalse();
    }

    @Test
    void anApprovalOrACloseUnderAReadersRuleMovesNothingAndAsksNothing() {
        // Harm: a reader's work moved on or stopped by what only a reviewer's rule decides.
        for (final ReviewOpen.Decision ended :
                List.of(ReviewOpen.Decision.APPROVED, ReviewOpen.Decision.CLOSED)) {
            final Fixture read = new Fixture();
            waiting(read);
            read.run.placeRead("ST1", "AA1", atTask(at(COMMIT, ended, 0, 0)));
            assertThat(
                            List.of(
                                    read.store.board().issue("AA1").orElseThrow().state(),
                                    String.valueOf(
                                            read.run.work("ST1").issues().get("AA1").needsYou())))
                    .as("under a reader's rule %s moves nothing and asks nothing", ended)
                    .containsExactly("Reading", "false");
        }
    }

    @Test
    void aMergeWithAnItemHeldWaitsUnaskedUntilNoneIsHeldThenGoesOnToReview() {
        // Harm: merged work moves on to Review while a review item is still held from its run, or
        // the person is asked about a wait that ends by itself.
        final Fixture f = reviewedAtThePlace();

        f.run.placeRead("ST1", "AA1", atTask(at(COMMIT, ReviewOpen.Decision.MERGED, 0, 1)));
        assertThat(
                        List.of(
                                f.store.board().issue("AA1").orElseThrow().state(),
                                String.valueOf(f.run.work("ST1").issues().get("AA1").needsYou()),
                                String.valueOf(f.run.work("ST1").places().containsKey("AA1"))))
                .as("an item held: the issue stays, nothing is asked, its place is kept")
                .containsExactly("Reading", "false", "true");

        f.run.placeRead("ST1", "AA1", atTask(at(COMMIT, ReviewOpen.Decision.MERGED, 0, 0)));
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("none held any more: on to Review")
                .isEqualTo("Review");
    }

    @Test
    void aMergeReadWhileTheIssueAsksThePersonMovesNothing() {
        // Harm: an issue the person is asked about moved on to Review over the open question.
        final Fixture f = reviewedAtThePlace();
        final Run run = f.run.work("ST1");
        final Map<String, NextStep.Progress> asking = new java.util.LinkedHashMap<>(run.issues());
        asking.replaceAll((id, p) -> p.attention("NEXT_STEP_UNAVAILABLE"));
        f.record.value = withRun(f.record.value, withIssues(run, asking));

        assertThat(
                        f.run.placeRead(
                                "ST1", "AA1", atTask(at(COMMIT, ReviewOpen.Decision.MERGED, 0, 0))))
                .as("the answer is kept, no step taken")
                .isEqualTo(WorkRun.PlaceOutcome.KEPT);
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("the issue stays in its state")
                .isEqualTo("Reading");
        assertThat(f.run.work("ST1").issues().get("AA1").reason())
                .as("the reason asked stands")
                .isEqualTo("NEXT_STEP_UNAVAILABLE");
    }

    @Test
    void aMergeOfWorkThatMayNotMoveAsksThePersonWhyAndKeepsItsPlace() {
        // Harm: work held on the board, worked by a person, or now another repository's moved to
        // Review by the planner, or its place forgotten so no later read finds it.
        final Map<String, java.util.function.UnaryOperator<Board>> bars =
                new java.util.LinkedHashMap<>();
        bars.put("held issue", b -> HeldBoards.warned(b, "AA1", Warning.wrongParent()));
        bars.put(
                "held story",
                b ->
                        new Board(
                                b.revision(),
                                b.workflow(),
                                b.stories().stream()
                                        .map(
                                                s ->
                                                        s.withWarnings(
                                                                List.of(
                                                                        HeldBoards.HAND_EDITS
                                                                                .getFirst())))
                                        .toList(),
                                b.issues(),
                                b.repositories()));
        bars.put("a person's", b -> ManualIssues.of(b, "AA1"));
        bars.put("in another repository", b -> WorkRunSupport.inRepository(b, "AA1", "beta"));
        for (final var bar : bars.entrySet()) {
            final Fixture f = reviewedAtThePlace();
            f.store.current = bar.getValue().apply(f.store.current);

            assertThat(
                            f.run.placeRead(
                                    "ST1",
                                    "AA1",
                                    atTask(at(COMMIT, ReviewOpen.Decision.MERGED, 0, 0))))
                    .as("%s: the person is asked", bar.getKey())
                    .isEqualTo(WorkRun.PlaceOutcome.NEEDS_YOU);
            assertThat(f.store.board().issue("AA1").orElseThrow().state())
                    .as("%s: nothing moves", bar.getKey())
                    .isEqualTo("Reading");
            assertThat(f.told)
                    .as("%s: one line says why", bar.getKey())
                    .anyMatch(line -> line.contains("its work is done at its place, but"));
            assertThat(f.run.work("ST1").places())
                    .as("%s: the place is kept", bar.getKey())
                    .containsKey("AA1");
        }
    }

    @Test
    void whatIsReadAtAPlaceStartsNothingOnAnIssueAnotherStorysRunWorksByNow() {
        // Harm: the points of a reading send a second author to an issue that joined another story,
        // whose run works it.
        final Fixture returned = new Fixture();
        noReading(returned);
        waiting(returned);
        returned.record.value =
                withRun(returned.record.value, atWorkUnder(returned.run.work("ST1"), "ST9"));

        assertThat(
                        returned.run.placeRead(
                                "ST1",
                                "AA1",
                                atTask(answer(ReviewOpen.Decision.RETURNED, 1, 0, 0))))
                .as("the person is asked")
                .isEqualTo(WorkRun.PlaceOutcome.NEEDS_YOU);
        assertThat(returned.told)
                .as("one line says why")
                .anyMatch(line -> line.contains("the run of ST9 goes on with AA1"));
    }

    @Test
    void whatIsReadAtAPlaceIsWrittenToAnIssueThatLeftItsStory() {
        // Harm: the points and the merge of work an agent did are lost to the person once its
        // issue is planned in another story.
        final Fixture returned = new Fixture();
        noReading(returned);
        waiting(returned);
        returned.store.current = withoutStoryIssues(returned.store.board());
        final Fixture merged = reviewedAtThePlace();
        merged.store.current = withoutStoryIssues(merged.store.board());

        assertThat(
                        returned.run.placeRead(
                                "ST1",
                                "AA1",
                                atTask(answer(ReviewOpen.Decision.RETURNED, 1, 0, 0))))
                .as("the points send the author back")
                .isEqualTo(WorkRun.PlaceOutcome.REWORK);
        merged.run.placeRead("ST1", "AA1", atTask(at(COMMIT, ReviewOpen.Decision.MERGED, 0, 0)));

        assertThat(merged.store.board().issue("AA1").orElseThrow().state())
                .as("the state the merge writes")
                .isEqualTo("Review");
    }

    @Test
    void aClosedPullRequestOrAMergeOfAnotherHeadStaysStoppedOnTheNextRead() {
        // Harm: the person told again at every read, or the stop replaced by a later read of the
        // same answer.
        final String other = "89abcdef0123456789abcdef0123456789abcdef";
        for (final ReviewOpen ended :
                List.of(
                        at(COMMIT, ReviewOpen.Decision.CLOSED, 0, 0),
                        at(other, ReviewOpen.Decision.MERGED, 0, 0))) {
            final Fixture f = reviewedAtThePlace();
            assertThat(f.run.placeRead("ST1", "AA1", atTask(ended)))
                    .as("%s stops", ended.decision())
                    .isEqualTo(WorkRun.PlaceOutcome.NEEDS_YOU);
            final String reason = f.run.work("ST1").issues().get("AA1").reason();
            final int told = f.told.size();

            assertThat(f.run.placeRead("ST1", "AA1", atTask(ended)))
                    .as("%s read again takes no step", ended.decision())
                    .isEqualTo(WorkRun.PlaceOutcome.UNCHANGED);
            assertThat(f.told).as("%s told once", ended.decision()).hasSize(told);
            assertThat(f.run.work("ST1").issues().get("AA1").reason())
                    .as("%s: the reason stands", ended.decision())
                    .isEqualTo(reason);
        }
    }

    @Test
    void aPullRequestClosedUnmergedOrAMergeOfAnotherHeadAsksThePersonNamingBoth() {
        // Harm: a closed pull request or a merge of work nobody read taken as the issue's done
        // work, or the person not told which commits differ.
        final String other = "89abcdef0123456789abcdef0123456789abcdef";
        final Fixture closed = new Fixture();
        closed.store.work = reviewed(closed.store.work);
        waiting(closed);
        closed.run.placeRead("ST1", "AA1", atTask(at(COMMIT, ReviewOpen.Decision.OPEN, 0, 1)));
        assertThat(
                        closed.run.placeRead(
                                "ST1", "AA1", atTask(at(COMMIT, ReviewOpen.Decision.CLOSED, 0, 0))))
                .isEqualTo(WorkRun.PlaceOutcome.NEEDS_YOU);
        assertThat(closed.run.work("ST1").issues().get("AA1").reason())
                .as("closed unmerged")
                .isEqualTo(WorkRun.PLACE_CLOSED);
        assertThat(closed.store.board().issue("AA1").orElseThrow().state()).isEqualTo("Reading");

        for (final ReviewOpen.Decision done :
                List.of(
                        ReviewOpen.Decision.MERGED,
                        ReviewOpen.Decision.LANDED,
                        ReviewOpen.Decision.APPROVED)) {
            final Fixture merged = new Fixture();
            endReviewer(merged, reviewerOffered(merged));
            assertThat(merged.run.placeRead("ST1", "AA1", atTask(at(other, done, 0, 0))))
                    .isEqualTo(WorkRun.PlaceOutcome.NEEDS_YOU);
            assertThat(merged.run.work("ST1").issues().get("AA1").reason())
                    .as("%s at another head than the one reviewed", done)
                    .isEqualTo(WorkRun.MERGED_OTHER_HEAD);
            assertThat(merged.store.board().issue("AA1").orElseThrow().state())
                    .as("nothing moved: %s", done)
                    .isEqualTo("Reading");
            assertThat(merged.told)
                    .as("the person is told both commits: %s", done)
                    .anySatisfy(line -> assertThat(line).contains(other, COMMIT));
        }

        final Fixture unread = new Fixture();
        unread.store.work = reviewed(unread.store.work);
        waiting(unread);
        unread.run.placeRead("ST1", "AA1", atTask(at(COMMIT, ReviewOpen.Decision.OPEN, 0, 1)));
        unread.run.placeRead("ST1", "AA1", atTask(at(COMMIT, ReviewOpen.Decision.MERGED, 0, 0)));
        assertThat(unread.run.work("ST1").issues().get("AA1").reason())
                .as("a merge of the head last read that no reviewer reviewed asks the person")
                .isEqualTo(WorkRun.MERGED_OTHER_HEAD);
        assertThat(unread.store.board().issue("AA1").orElseThrow().state())
                .as("and does not move it")
                .isEqualTo("Reading");
    }

    @Test
    void aPlacesEndIsTakenWhileItsReviewerWaitsAndVoidsThatReviewer() {
        // Harm: a reviewer started on work already merged or closed, two reviewers of one head,
        // or the end read while a reviewer works there.
        final String newer = "89abcdef0123456789abcdef0123456789abcdef";
        final Fixture merged = new Fixture();
        endReviewer(merged, reviewerOffered(merged));
        assertThat(
                        merged.run.placeRead(
                                "ST1", "AA1", atTask(at(newer, ReviewOpen.Decision.OPEN, 0, 0))))
                .as("a new head offers its reviewer")
                .isEqualTo(WorkRun.PlaceOutcome.READING_OFFERED);
        final Offer waiting = merged.run.work("ST1").offers().getLast();
        assertThat(merged.run.waiting())
                .as("the place is still read while its reviewer waits")
                .extracting(Waits::issue)
                .containsExactly("AA1");
        final int offers = merged.run.work("ST1").offers().size();
        assertThat(
                        merged.run.placeRead(
                                "ST1", "AA1", atTask(at(newer, ReviewOpen.Decision.OPEN, 2, 0))))
                .as("points read while the reviewer waits send nobody back")
                .isEqualTo(WorkRun.PlaceOutcome.KEPT);
        assertThat(merged.run.work("ST1").offers())
                .as("no second reviewer and no rework")
                .hasSize(offers);
        assertThat(
                        merged.run.placeRead(
                                "ST1", "AA1", atTask(at(COMMIT, ReviewOpen.Decision.MERGED, 0, 0))))
                .as("the head reviewed merged")
                .isEqualTo(WorkRun.PlaceOutcome.DONE);
        assertThat(merged.store.board().issue("AA1").orElseThrow().state()).isEqualTo("Review");
        assertThat(merged.run.work("ST1").offers().getLast().status())
                .as("the waiting reviewer is voided")
                .isEqualTo("VOID");
        assertThat(WorkRun.placeStarts(merged.run.work("ST1"))).as("nothing to start").isEmpty();
        assertThatThrownBy(
                        () ->
                                merged.run.report(
                                        "reviewer2",
                                        new Report(
                                                waiting.id(),
                                                Event.STARTED,
                                                "rbox2",
                                                "workstation",
                                                null)))
                .as("a Start of the voided reviewer is refused")
                .isInstanceOf(WorkRefusal.class);

        final Fixture closed = new Fixture();
        reviewerOffered(closed);
        assertThat(
                        closed.run.placeRead(
                                "ST1", "AA1", atTask(at(COMMIT, ReviewOpen.Decision.CLOSED, 0, 0))))
                .isEqualTo(WorkRun.PlaceOutcome.NEEDS_YOU);
        assertThat(
                        List.of(
                                closed.run.work("ST1").issues().get("AA1").reason(),
                                closed.run.work("ST1").offers().getLast().status()))
                .as("closed with its reviewer waiting: asked, the reviewer voided")
                .containsExactly(WorkRun.PLACE_CLOSED, "VOID");

        final Fixture approved = new Fixture();
        reviewerOffered(approved);
        assertThat(
                        approved.run.placeRead(
                                "ST1",
                                "AA1",
                                atTask(at(COMMIT, ReviewOpen.Decision.APPROVED, 0, 0))))
                .isEqualTo(WorkRun.PlaceOutcome.NEEDS_YOU);
        assertThat(
                        List.of(
                                approved.run.work("ST1").issues().get("AA1").reason(),
                                approved.run.work("ST1").offers().getLast().status()))
                .as("approved before any reviewer reviewed it: asked, the reviewer voided")
                .containsExactly(WorkRun.MERGED_OTHER_HEAD, "VOID");

        final Fixture asking = new Fixture();
        reviewerOffered(asking);
        asking.run.placeRead(
                "ST1",
                "AA1",
                new PlaceRead.Opened(
                        RunPlace.gate(null, "other"),
                        "other",
                        at(COMMIT, ReviewOpen.Decision.OPEN, 0, 0)));
        final String reason = asking.run.work("ST1").issues().get("AA1").reason();
        asking.run.placeRead("ST1", "AA1", atTask(at(COMMIT, ReviewOpen.Decision.MERGED, 0, 0)));
        assertThat(
                        List.of(
                                asking.run.work("ST1").issues().get("AA1").reason(),
                                asking.run.work("ST1").offers().getLast().status()))
                .as("an issue asking for another reason keeps it, and its reviewer is voided")
                .containsExactly(reason, "VOID");
        assertThat(reason).as("it asked already").isNotEqualTo("NONE");

        final Fixture working = new Fixture();
        final Offer started = reviewerOffered(working);
        working.run.report(
                "reviewer", new Report(started.id(), Event.STARTED, "rbox", "workstation", null));
        assertThat(
                        working.run.placeRead(
                                "ST1", "AA1", atTask(at(COMMIT, ReviewOpen.Decision.MERGED, 0, 0))))
                .as("a reviewer at work binds the issue until it ends")
                .isEqualTo(WorkRun.PlaceOutcome.UNCHANGED);
        assertThat(working.run.waiting()).as("nor is its place listed").isEmpty();
    }

    @Test
    void aForwardedGatePushMovesTheAuthorsPlaceToItsOwnPullRequestAndReworksThere() {
        // Harm: work forwarded to its pull request is taken as ended at the gate, so the points
        // open on the pull request never send its author back; or the author is sent back to the
        // gate push its work left.
        final Fixture f = new Fixture();
        final Offered build = waiting(f);

        assertThat(
                        f.run.placeRead(
                                "ST1",
                                "AA1",
                                forwarded("task", answer(ReviewOpen.Decision.OPEN, 1, 0, 0))))
                .as("points open on the own pull request")
                .isEqualTo(WorkRun.PlaceOutcome.REWORK);

        final Run run = f.run.work("ST1");
        assertThat(run.places().get("AA1").place())
                .as("the work goes on at the task's own pull request")
                .isEqualTo(RunPlace.own());
        assertThat(run.places().get("AA1").authorRuns())
                .as("the same author runs")
                .containsExactly(build.offer());
        final Offer rework = run.offers().getLast();
        assertThat(List.of(rework.arguments().again(), rework.arguments().place()))
                .as("its author sent back to the own pull request")
                .containsExactly(true, RunPlace.own());
        assertThat(WorkRun.placeStarts(run))
                .as("the planner starts it")
                .extracting(Offered::offer)
                .containsExactly(rework.id());
    }

    @Test
    void aForwardedPushUnderNoReworkRuleSendsItsAuthorBackToItsOwnPullRequest() {
        // Harm: a point on the task's own pull request, which the gate forwarded the push to,
        // asks the person because the state the issue waits in names no rework.
        final Fixture f = new Fixture();
        noReading(f);
        waiting(f);

        assertThat(
                        f.run.placeRead(
                                "ST1",
                                "AA1",
                                forwarded("task", answer(ReviewOpen.Decision.OPEN, 1, 0, 0))))
                .as("a point open on the own pull request")
                .isEqualTo(WorkRun.PlaceOutcome.REWORK);

        final Run run = f.run.work("ST1");
        final Offer rework = run.offers().getLast();
        assertThat(
                        List.of(
                                rework.arguments().again(),
                                rework.arguments().place(),
                                rework.binding().state()))
                .as("its author sent back to the own pull request, by the rule that built it")
                .containsExactly(true, RunPlace.own(), "Building");
        assertThat(f.run.take(rework.id()))
                .as("its start takes the issue")
                .isInstanceOf(OfferTakes.Take.Taken.class);
        assertThat(f.store.board().issue("AA1").orElseThrow().state()).isEqualTo("Building");
    }

    @Test
    void theReviewRoundsStillStopAReworkByTheRuleThatBuiltIt() {
        // Harm: the rework by the building rule sends the author back again and again, past the
        // rounds the issue has.
        final Fixture f = new Fixture();
        noReading(f);
        final Offered build = waiting(f);
        f.record.value =
                withPlace(
                        f.record.value,
                        "AA1",
                        new IssuePlace(
                                RunPlace.gate(null, "task"),
                                false,
                                "task",
                                List.of(java.util.UUID.randomUUID().toString(), build.offer()),
                                null));
        final Run run = f.run.work("ST1");
        final Map<String, NextStep.Progress> issues = new java.util.LinkedHashMap<>(run.issues());
        issues.put("AA1", NextStep.Progress.start(1));
        f.record.value = withRun(f.record.value, withIssues(run, issues));
        final int offers = run.offers().size();

        assertThat(
                        f.run.placeRead(
                                "ST1",
                                "AA1",
                                atTask(answer(ReviewOpen.Decision.RETURNED, 1, 0, 0))))
                .as("the one round is used")
                .isEqualTo(WorkRun.PlaceOutcome.NEEDS_YOU);
        assertThat(f.run.work("ST1").issues().get("AA1").reason())
                .isEqualTo(WorkRun.REVIEW_ROUNDS_USED);
        assertThat(f.run.work("ST1").offers()).as("no rework offered").hasSize(offers);
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("nothing moved")
                .isEqualTo("Review");
    }

    @Test
    void aPointThatNeitherTheStateNorTheRuleThatBuiltItCanReworkAsksThePerson() {
        // Harm: a rework offered by a rule the board no longer has, or the person left without
        // being told that the points find no rework.
        final Fixture f = new Fixture();
        noReading(f);
        waiting(f);
        noRework(f);
        final int offers = f.run.work("ST1").offers().size();

        assertThat(
                        f.run.placeRead(
                                "ST1",
                                "AA1",
                                atTask(answer(ReviewOpen.Decision.RETURNED, 1, 0, 0))))
                .as("returned with a point open")
                .isEqualTo(WorkRun.PlaceOutcome.NEEDS_YOU);
        assertThat(f.run.work("ST1").issues().get("AA1").reason())
                .isEqualTo("NEXT_STEP_UNAVAILABLE");
        assertThat(f.run.work("ST1").offers()).as("no rework offered").hasSize(offers);
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("nothing moved")
                .isEqualTo("Review");
    }

    @Test
    void aRuleThatBuiltTheIssueButNowReviewsOrHandsBackAResultReworksNothing() {
        // Harm: a rework is offered by a rule that is no author's building rule any more, so a
        // reviewer or a stage that saves a result is started as the author of the points.
        for (final WorkRule changed :
                List.of(
                        new WorkRule(
                                List.of("Backlog"),
                                "Review",
                                null,
                                "Reworking",
                                WorkRule.Per.REPOSITORY,
                                List.of("AGENT"),
                                "Work {story}: {issues}; {tasks}",
                                Map.of("codex", "model"),
                                Map.of(),
                                null,
                                Roles.REVIEWER),
                        new WorkRule(
                                List.of("Backlog"),
                                "Review",
                                null,
                                null,
                                WorkRule.Per.REPOSITORY,
                                List.of("AGENT"),
                                "Work {story}: {issues}; {tasks}",
                                Map.of("codex", "model"),
                                Map.of(),
                                StageResult.Kind.ANALYSIS,
                                Roles.forRule(null, StageResult.Kind.ANALYSIS)))) {
            final Fixture f = new Fixture();
            noReading(f);
            waiting(f);
            f.store.work = NextStepTest.withRule(f.store.work, "Building", changed);
            assertThat(WorkRules.check(f.store.board().workflow(), f.store.work).rules())
                    .as("the changed rule is sound")
                    .containsKey("Building");
            final int offers = f.run.work("ST1").offers().size();

            assertThat(
                            f.run.placeRead(
                                    "ST1",
                                    "AA1",
                                    atTask(answer(ReviewOpen.Decision.RETURNED, 1, 0, 0))))
                    .as("returned with a point open")
                    .isEqualTo(WorkRun.PlaceOutcome.NEEDS_YOU);
            assertThat(f.run.work("ST1").issues().get("AA1").reason())
                    .isEqualTo("NEXT_STEP_UNAVAILABLE");
            assertThat(f.run.work("ST1").offers()).as("no rework offered").hasSize(offers);
            assertThat(f.store.board().issue("AA1").orElseThrow().state())
                    .as("nothing moved")
                    .isEqualTo("Review");
        }
    }

    @Test
    void aStateWhoseBlockedRuleTakesNoWorkFromItAsksThePersonPastTheRuleThatBuiltIt() {
        // Harm: points at a state whose blocked work cannot take the issue are reworked by the rule
        // that built it, past the rework the board names for that state.
        final Fixture f = new Fixture();
        noReading(f);
        waiting(f);
        // Review gets a rule, so it is marked working and the rules end in a closed state to stay
        // sound.
        Board board = f.store.board();
        board =
                new Board(
                        board.revision(),
                        board.workflow()
                                .marked(
                                        List.of("Building", "Reading", "Review", "Reworking"),
                                        null),
                        board.stories(),
                        board.issues(),
                        board.repositories());
        for (final String state : List.of("Building", "Review", "Reworking")) {
            f.store.work =
                    NextStepTest.withRule(
                            f.store.work,
                            state,
                            new WorkRule(
                                    List.of(state.equals("Reworking") ? "Reading" : "Backlog"),
                                    "Finished",
                                    null,
                                    state.equals("Review") ? "Reworking" : null,
                                    WorkRule.Per.REPOSITORY,
                                    List.of("AGENT"),
                                    "Work {story}: {issues}; {tasks}",
                                    Map.of("codex", "model"),
                                    Roles.forRule(
                                            state.equals("Review") ? "Reworking" : null, null)));
        }
        f.store.current = board;
        assertThat(WorkRules.check(f.store.board().workflow(), f.store.work).rules())
                .as("Review's blocked work takes from Reading alone; the building rule is sound")
                .containsKeys("Building", "Review", "Reworking");
        assertThat(f.store.work.rules().get("Reworking").from()).doesNotContain("Review");
        final int offers = f.run.work("ST1").offers().size();

        assertThat(
                        f.run.placeRead(
                                "ST1",
                                "AA1",
                                atTask(answer(ReviewOpen.Decision.RETURNED, 1, 0, 0))))
                .as("returned with a point open")
                .isEqualTo(WorkRun.PlaceOutcome.NEEDS_YOU);
        assertThat(f.run.work("ST1").issues().get("AA1").reason())
                .isEqualTo("NEXT_STEP_UNAVAILABLE");
        assertThat(f.run.work("ST1").offers()).as("no rework offered").hasSize(offers);
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("nothing moved")
                .isEqualTo("Review");
    }

    @Test
    void aForwardedPushKeepsTheOwnPullRequestAndTheTasksRecordAtItsGatePushStillMatches() {
        // Harm: the move to the pull request is lost when nothing is open there, so the next read
        // judges the gate again; or Porelo's record of the run at its gate push is taken for
        // another place and stops the issue.
        final Fixture f = new Fixture();
        final Offered build = waiting(f);
        final String repository = build.task().repository();

        assertThat(
                        f.run.placeRead(
                                "ST1",
                                "AA1",
                                forwarded("task", answer(ReviewOpen.Decision.OPEN, 0, 0, 0))))
                .as("nothing open on the own pull request")
                .isEqualTo(WorkRun.PlaceOutcome.KEPT);
        assertThat(f.run.work("ST1").places().get("AA1").place())
                .as("kept at the own pull request")
                .isEqualTo(RunPlace.own());

        assertThat(
                        f.run.placeRead(
                                "ST1",
                                "AA1",
                                new PlaceRead.Recorded(
                                        record("box", Role.Workspace.OWN, repository, null))))
                .as("the run's record at its gate push")
                .isEqualTo(WorkRun.PlaceOutcome.UNCHANGED);
        assertThat(
                        f.run.placeRead(
                                "ST1",
                                "AA1",
                                new PlaceRead.Opened(
                                        RunPlace.own(),
                                        "task",
                                        answer(ReviewOpen.Decision.OPEN, 1, 0, 0))))
                .as("a later read there sends its author back")
                .isEqualTo(WorkRun.PlaceOutcome.REWORK);
    }

    @Test
    void aForwardedPushOfAnotherTaskOrUnderAReviewerRuleStaysAtTheGate() {
        // Harm: a read for another task moves the issue's work to a pull request that is not its
        // own; or a reviewer reviewing at the gate loses the place it reviews.
        final Fixture other = new Fixture();
        waiting(other);
        assertThat(
                        other.run.placeRead(
                                "ST1",
                                "AA1",
                                forwarded("task-2", answer(ReviewOpen.Decision.OPEN, 1, 0, 0))))
                .as("another task's forwarding")
                .isEqualTo(WorkRun.PlaceOutcome.PLACE_CHANGED);
        assertThat(other.run.work("ST1").places().get("AA1").place())
                .as("its place stands")
                .isEqualTo(RunPlace.gate(null, "task"));

        final Fixture reviewed = new Fixture();
        reviewed.store.work = reviewed(reviewed.store.work);
        waiting(reviewed);
        reviewed.run.placeRead(
                "ST1", "AA1", forwarded("task", answer(ReviewOpen.Decision.OPEN, 1, 0, 0)));
        assertThat(reviewed.run.work("ST1").places().get("AA1").place())
                .as("under a reviewer rule the gate push stays the place")
                .isEqualTo(RunPlace.gate(null, "task"));
    }

    @Test
    void theStatesReworkWinsOverTheRuleThatBuiltTheIssueEvenWhenThatRuleChangedSinceTheBuild() {
        // Harm: the person is asked to choose between two reworks, or the author is sent back by
        // the building rule while the state the issue waits in names its own rework.
        final Fixture f = new Fixture();
        waiting(f);
        final WorkRule building = f.store.work.rules().get("Building");
        f.store.work =
                NextStepTest.withRule(
                        f.store.work,
                        "Building",
                        new WorkRule(
                                building.from(),
                                building.done(),
                                building.then(),
                                building.blocked(),
                                building.per(),
                                building.modes(),
                                "Build again {story}: {issues}; {tasks}",
                                building.models(),
                                building.risks(),
                                building.result(),
                                building.role()));
        assertThat(WorkRules.check(f.store.board().workflow(), f.store.work).rules())
                .as("the changed building rule is sound and still pushes work")
                .containsKey("Building");

        assertThat(f.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.OPEN, 1, 0, 0))))
                .as("a point open")
                .isEqualTo(WorkRun.PlaceOutcome.REWORK);

        final Run run = f.run.work("ST1");
        assertThat(run.issues().get("AA1").needsYou()).as("the person is not asked").isFalse();
        assertThat(run.offers().getLast().binding().state())
                .as("the rework the state names is offered")
                .isEqualTo("Reworking");
        assertThat(f.run.take(run.offers().getLast().id()))
                .as("its start takes the issue")
                .isInstanceOf(OfferTakes.Take.Taken.class);
        assertThat(f.store.board().issue("AA1").orElseThrow().state()).isEqualTo("Reworking");
    }

    @Test
    void theFallbackToTheRuleThatBuiltTheIssueAsksThePersonWhenItCannotOfferAndSaysWhy() {
        // Harm: the rework by the building rule is offered for an issue whose sub-issues are
        // not there yet, one a person works, or one its story no longer owns; or the person is
        // asked without being told why.
        final Map<String, java.util.function.UnaryOperator<Board>> cases =
                new java.util.LinkedHashMap<>();
        cases.put(
                "its sub-issues have not reached Building",
                b ->
                        withIssue(
                                b,
                                new Issue(
                                        "AA1.1", "alpha", "Child", "Backlog", null, List.of(),
                                        "AA1", null, "")));
        cases.put(
                "a person works it",
                b -> changed(b, "AA1", i -> i.withWorkerAndRisk(Worker.MANUAL, i.risk())));
        cases.put(
                "it is no longer in repository alpha",
                b -> WorkRunSupport.inRepository(b, "AA1", "beta"));
        for (final Map.Entry<String, java.util.function.UnaryOperator<Board>> each :
                cases.entrySet()) {
            final Fixture f = new Fixture();
            noReading(f);
            waiting(f);
            f.store.current = each.getValue().apply(f.store.board());
            final int offers = f.run.work("ST1").offers().size();

            assertThat(
                            f.run.placeRead(
                                    "ST1",
                                    "AA1",
                                    atTask(answer(ReviewOpen.Decision.RETURNED, 1, 0, 0))))
                    .as("%s: the person is asked", each.getKey())
                    .isEqualTo(WorkRun.PlaceOutcome.NEEDS_YOU);
            assertThat(f.run.work("ST1").offers())
                    .as("%s: no rework offered", each.getKey())
                    .hasSize(offers);
            assertThat(f.told)
                    .as("%s: the person reads why", each.getKey())
                    .anyMatch(line -> line.contains(each.getKey()));
            assertThat(f.store.board().issue("AA1").orElseThrow().state())
                    .as("%s: nothing moved", each.getKey())
                    .isEqualTo("Review");
        }
    }

    @Test
    void pointsAtAKeptPushNeverOfferARoleThatHandsBackAResultAsTheirRework() {
        // Harm: the reading's blocked step leads to an analyst, which is then started under the
        // author's task name at the author's kept place, to work points it cannot push.
        final Fixture f = new Fixture();
        waiting(f);
        final WorkRule reworking = f.store.work.rules().get("Reworking");
        f.store.work =
                NextStepTest.withRule(
                        f.store.work,
                        "Reworking",
                        new WorkRule(
                                reworking.from(),
                                reworking.done(),
                                null,
                                null,
                                reworking.per(),
                                reworking.modes(),
                                reworking.order(),
                                reworking.models(),
                                reworking.risks(),
                                StageResult.Kind.ANALYSIS,
                                Roles.ANALYST));
        final int offers = f.run.work("ST1").offers().size();

        assertThat(f.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.OPEN, 1, 0, 0))))
                .as("the person is asked, since no rule the check kept reworks the points")
                .isEqualTo(WorkRun.PlaceOutcome.NEEDS_YOU);
        assertThat(f.run.work("ST1").offers().stream().skip(offers))
                .as("no analyst is offered at the kept push")
                .noneMatch(o -> o.binding().state().equals("Reworking"))
                .noneMatch(o -> o.binding().rule().role().equals(Roles.ANALYST));
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("the issue is not moved to the analyst's state")
                .isNotEqualTo("Reworking");
    }

    @Test
    void anAskThatNoReworkCouldBeOfferedEndsOnceThePlaceAnswersAnew() {
        // Harm: the issue keeps asking the person after the work at its place was reworked and
        // approved there, because nothing takes back the ask that no rework could be offered.
        final Fixture f = new Fixture();
        noReading(f);
        waiting(f);
        noRework(f);
        assertThat(f.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.OPEN, 1, 0, 0))))
                .as("points stand open, but no rule reworks from Review")
                .isEqualTo(WorkRun.PlaceOutcome.NEEDS_YOU);
        assertThat(f.run.work("ST1").issues().get("AA1").reason())
                .as("the person is asked")
                .isEqualTo("NEXT_STEP_UNAVAILABLE");

        f.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.OPEN, 1, 0, 0)));
        assertThat(f.run.work("ST1").issues().get("AA1").reason())
                .as("the same answer read again keeps the ask")
                .isEqualTo("NEXT_STEP_UNAVAILABLE");

        f.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.APPROVED, 0, 0, 0)));
        assertThat(f.run.work("ST1").issues().get("AA1").needsYou())
                .as("the work there was approved, so nothing asks any more")
                .isFalse();
    }

    @Test
    void anAskThatNoReworkCouldBeOfferedIsMadeAgainWhileTheNewAnswerStillHoldsPoints() {
        // Harm: a new head at the place clears the ask although its points still stand, so the
        // person is no longer told that no rework can be offered.
        final Fixture f = new Fixture();
        noReading(f);
        waiting(f);
        noRework(f);
        f.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.OPEN, 1, 0, 0)));
        assertThat(
                        f.run.placeRead(
                                "ST1",
                                "AA1",
                                atTask(answer(ReviewOpen.Decision.RETURNED, 1, 0, 0))))
                .as("returned with its point still open")
                .isEqualTo(WorkRun.PlaceOutcome.NEEDS_YOU);
        assertThat(f.run.work("ST1").issues().get("AA1").reason())
                .as("still no rework can be offered")
                .isEqualTo("NEXT_STEP_UNAVAILABLE");
    }

    @Test
    void aRunStartedByHandInTheTaskAtItsPlaceIsAtWorkAndItsEndIsTaken() {
        // Harm: the person's own start of the author's task after a Reject reads as nobody at
        // work while its agent reworks, and the end of that run is refused with a bare conflict.
        final Fixture f = new Fixture();
        noReading(f);
        final Offered build = waiting(f);
        noRework(f);
        f.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.RETURNED, 1, 0, 0)));
        assertThat(atWork(f, f.run.work("ST1"), build.offer()))
                .as("nobody works before the person starts the task again")
                .isFalse();

        f.start(build);
        final Run started = f.run.work("ST1");
        assertThat(atWork(f, started, build.offer()))
                .as("the run started by hand works at the place")
                .isTrue();
        assertThat(f.run.started())
                .as("its task is at work")
                .anyMatch(s -> s.task().equals("task") && s.atWork());
        assertThat(started.offers().stream().filter(o -> o.id().equals(build.offer())))
                .as("the author's end stands")
                .allMatch(o -> o.status().equals("ENDED"));

        assertThatCode(
                        () ->
                                f.run.report(
                                        "task",
                                        new Report(
                                                build.offer(),
                                                Event.ENDED,
                                                "box",
                                                "workstation",
                                                unlanded("Reworked"))))
                .as("its end, of another head, is taken")
                .doesNotThrowAnyException();
        assertThat(atWork(f, f.run.work("ST1"), build.offer()))
                .as("nobody works once it ended")
                .isFalse();
        assertThat(
                        f.run.placeRead(
                                "ST1",
                                "AA1",
                                atTask(answer(ReviewOpen.Decision.APPROVED, 0, 0, 0))))
                .as("its place is read as before")
                .isEqualTo(WorkRun.PlaceOutcome.KEPT);
    }

    @Test
    void aRunStartedByHandIsNeverKeptFromBeforeItsAuthorsEnd() {
        // Harm: an end reported by a task whose clock is ahead of the planner's, then a start by
        // hand at the planner's clock, writes a record that is refused as it loads, and the run is
        // lost.
        final Fixture f = new Fixture();
        noReading(f);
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
                                "2026-01-01T00:00:30.1234567890Z",
                                true,
                                "",
                                "Built",
                                0,
                                List.of())));
        noRework(f);
        f.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.RETURNED, 1, 0, 0)));

        f.start(build);
        assertThat(f.run.work("ST1").places().get("AA1").again())
                .as("kept from the author's end, not the planner's earlier clock")
                .isEqualTo("2026-01-01T00:00:30.123456789Z");
    }

    @Test
    void aRunStartedByHandOfAnEndedOfferWhoseWorkNoLongerWaitsIsNotAtWorkAndItsEndIsRefused() {
        // Harm: a task's start after its work was approved is served as at work, or a second end
        // of an offer with no place to go back to overwrites its first.
        final Fixture f = new Fixture();
        noReading(f);
        final Offered build = waiting(f);
        f.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.APPROVED, 0, 0, 0)));

        f.start(build);
        assertThat(atWork(f, f.run.work("ST1"), build.offer()))
                .as("no work waits at the place any more")
                .isFalse();
        assertThatThrownBy(
                        () ->
                                f.run.report(
                                        "task",
                                        new Report(
                                                build.offer(),
                                                Event.ENDED,
                                                "box",
                                                "workstation",
                                                unlanded("Reworked"))))
                .as("an end that contradicts the first is refused in words")
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        r ->
                                assertThat(r.parameters().get("reason"))
                                        .isEqualTo(
                                                "The task has not started or already ended"
                                                        + " differently."));
    }

    @Test
    void aResentFirstEndLeavesARunStartedByHandAtWork() {
        // Harm: the author's first end is reported again while the person's own run works, and
        // the issue reads as nobody at work while its agent still reworks.
        final Fixture f = new Fixture();
        noReading(f);
        final Offered build = waiting(f);
        noRework(f);
        f.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.RETURNED, 1, 0, 0)));
        f.start(build);
        f.run.report(
                "task",
                new Report(build.offer(), Event.ENDED, "box", "workstation", unlanded("Built")));
        assertThat(atWork(f, f.run.work("ST1"), build.offer()))
                .as("the run started by hand still works")
                .isTrue();
    }

    @Test
    void aRunStartedByHandIsNotAtWorkOnceItsIssueWasMovedOnByHand() {
        // Harm: an issue the person moved on is still served as at work in a task whose work no
        // longer waits where its author left it.
        final Fixture f = new Fixture();
        noReading(f);
        final Offered build = waiting(f);
        noRework(f);
        f.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.RETURNED, 1, 0, 0)));
        f.start(build);
        f.store.current = inState(f.store.board(), "AA1", "Backlog");
        assertThat(atWork(f, f.run.work("ST1"), build.offer()))
                .as("its work no longer waits at the place")
                .isFalse();
    }

    @Test
    void aPlaceWhereARunStartedByHandWorksIsNotActedOnUntilThatRunEnds() {
        // Harm: a reviewer is offered, or the person asked, over work the person's own run is
        // still changing at the place.
        final Fixture f = new Fixture();
        noReading(f);
        final Offered build = waiting(f);
        noRework(f);
        f.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.RETURNED, 1, 0, 0)));
        f.start(build);
        final int writes = f.record.writes;
        final int told = f.told.size();
        assertThat(
                        f.run.placeRead(
                                "ST1",
                                "AA1",
                                atTask(answer(ReviewOpen.Decision.APPROVED, 0, 0, 0))))
                .as("the read waits for the run started by hand")
                .isEqualTo(WorkRun.PlaceOutcome.UNCHANGED);
        assertThat(
                        f.run.placeRead(
                                "ST1",
                                "AA1",
                                new PlaceRead.Unread(RunPlace.gate(null, "task"), "task", "None")))
                .as("nor does an unreadable read ask anything")
                .isEqualTo(WorkRun.PlaceOutcome.UNCHANGED);
        assertThat(List.of(f.record.writes, f.told.size()))
                .as("nothing written, nobody told")
                .containsExactly(writes, told);
    }

    @Test
    void anUnreadPlaceKeepsAnUnavailableNextStepThatIsNoReworkAsk() {
        // Harm: an unreadable read replaces an ask that no next step is available which has
        // nothing to do with the place's points, so the person loses the reason that stands.
        final Fixture f = new Fixture();
        waiting(f);
        final Run run = f.run.work("ST1");
        final Map<String, NextStep.Progress> issues = new java.util.LinkedHashMap<>(run.issues());
        issues.put("AA1", issues.get("AA1").attention("NEXT_STEP_UNAVAILABLE"));
        f.record.value = withRun(f.record.value, withIssues(run, issues));
        assertThat(
                        f.run.placeRead(
                                "ST1",
                                "AA1",
                                new PlaceRead.Unread(
                                        RunPlace.gate(null, "task"), "task", "NoPullRequest")))
                .as("the older reason stands")
                .isEqualTo(WorkRun.PlaceOutcome.UNCHANGED);
        assertThat(f.run.work("ST1").issues().get("AA1").reason())
                .isEqualTo("NEXT_STEP_UNAVAILABLE");
    }

    @Test
    void aReworkAtTheGateOfAnOfferOfTwoIssuesReworksOnlyTheIssueRead() {
        // Harm: an issue whose place nobody read is sent back with another's points, or loses
        // its own kept place.
        final Fixture f = new Fixture();
        f.store.current = withSiblingIssue(f.store.board());
        final Offered build = f.order().tasks().getFirst();
        assertThat(f.run.work("ST1").offers().getFirst().binding().issues())
                .as("one offer builds both issues")
                .containsExactly("AA1", "AA2");
        f.start(build);
        f.run.report(
                "task",
                new Report(build.offer(), Event.ENDED, "box", "workstation", unlanded("Built")));
        final IssuePlace second = f.run.work("ST1").places().get("AA2");
        assertThat(second).as("both keep the place").isNotNull();
        final String state = f.store.board().issue("AA2").orElseThrow().state();
        final int offers = f.run.work("ST1").offers().size();

        assertThat(f.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.OPEN, 1, 0, 0))))
                .isEqualTo(WorkRun.PlaceOutcome.REWORK);

        final List<Offer> added =
                f.run.work("ST1").offers().subList(offers, f.run.work("ST1").offers().size());
        assertThat(added).as("one rework offered").hasSize(1);
        assertThat(added.getFirst().binding().issues())
                .as("for the issue read alone")
                .containsExactly("AA1");
        assertThat(f.run.work("ST1").places().get("AA2"))
                .as("the other issue's place stands")
                .isEqualTo(second);
        assertThat(f.store.board().issue("AA2").orElseThrow().state())
                .as("and its state")
                .isEqualTo(state);
    }

    @Test
    void aTaskNameKeptAtAPlaceIsNeverBoundByAnotherStorysRun() {
        // Harm: two stories' reports and ends read as one task's, so one story's work is taken
        // as the other's, or the rework cannot resume at its place.
        final Fixture f = new Fixture();
        waiting(f);
        final Board board = f.store.board();
        final List<Story> stories = new java.util.ArrayList<>(board.stories());
        stories.add(new Story("ST2", "Other", "Backlog", "High", null, List.of("AA2"), "", null));
        final List<Issue> issues = new java.util.ArrayList<>(board.issues());
        issues.add(
                new Issue(
                        "AA2",
                        board.issue("AA1").orElseThrow().repository(),
                        "Other",
                        "Backlog",
                        null,
                        List.of(),
                        null,
                        null,
                        ""));
        f.store.current =
                new Board(
                        board.revision(), board.workflow(), stories, issues, board.repositories());
        final Offered other =
                f.run.order(
                                "ST2",
                                "Building",
                                new WorkOrder.Decision(
                                        "AGENT", Basis.of(f.store.board()), null, "", 1, null),
                                Start.NONE)
                        .tasks()
                        .getFirst();
        assertThatThrownBy(() -> f.start(other))
                .as("another story's task is never started under the name kept at the place")
                .isInstanceOf(WorkRefusal.class)
                .hasMessageContaining("already bound");
        assertThat(f.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.OPEN, 1, 0, 0))))
                .isEqualTo(WorkRun.PlaceOutcome.REWORK);
        final Offer rework = f.run.work("ST1").offers().getLast();
        f.run.report("task", new Report(rework.id(), Event.STARTED, "box2", "workstation", null));
        assertThat(f.run.work("ST1").offers().getLast().status())
                .as("the rework resumes under the kept name")
                .isEqualTo("STARTED");
        assertThat(
                        f.run.work("ST2").offers().stream()
                                .filter(o -> o.id().equals(other.offer()))
                                .findFirst()
                                .orElseThrow()
                                .status())
                .as("the other story's offer still waits, bound to no task")
                .isEqualTo("OFFERED");
        assertThatThrownBy(() -> f.start(other))
                .as("nor while the rework holds the name")
                .isInstanceOf(WorkRefusal.class);
    }

    @Test
    void aStopOfARunStartedByHandEndsThatRun() {
        // Harm: the person's own run in the ended task is stopped, but its stop is answered as the
        // author's end resent, so the issue reads as at work for good.
        final Fixture f = new Fixture();
        noReading(f);
        final Offered build = waiting(f);
        noRework(f);
        f.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.RETURNED, 1, 0, 0)));
        f.start(build);
        assertThat(atWork(f, f.run.work("ST1"), build.offer()))
                .as("the run started by hand works")
                .isTrue();

        f.run.report("task", new Report(build.offer(), Event.STOPPED, "box", "workstation", null));

        assertThat(atWork(f, f.run.work("ST1"), build.offer()))
                .as("nobody works once it was stopped")
                .isFalse();
    }

    @Test
    void anIssueItsStartHeldBackIsOfferedOnceWhenItsBlockerReachesReviewAndItsStartMovesIt() {
        // Harm: an issue held back by a blocker never starts once the blocker is done, so the story
        // stalls; or it is offered twice and built twice.
        final Fixture f = heldBack();
        assertThat(f.order().tasks())
                .as("the Start offers only the free issue")
                .allSatisfy(o -> assertThat(o.task().issues()).doesNotContain("AA2"));
        assertThat(f.run.work("ST1").heldBack())
                .as("the run holds AA2 back")
                .containsExactly("AA2");
        assertThat(f.run.freed()).as("nothing while AA1 is not done").isEmpty();

        f.store.current = moved(f.store.current, "AA1", "Review");
        assertThat(f.run.freed()).as("AA2 offered in its story's run").containsExactly("ST1");

        final Run run = f.run.work("ST1");
        final List<Offered> starts = WorkRun.placeStarts(run, f.store.board(), f.store.work);
        assertThat(starts).as("one start served").hasSize(1);
        final WorkOrder.Task task = starts.getFirst().task();
        assertThat(List.of(task.issues(), Roles.duty(task), task.again()))
                .as("an author building AA2")
                .containsExactly(List.of("AA2"), "BUILDER", true);
        assertThat(task.place()).as("at no place").isNull();
        assertThat(run.heldBack()).as("no longer held").isEmpty();
        assertThat(run.repositories())
                .as("listed in the run's repository, so the window finds it")
                .anySatisfy(
                        r ->
                                assertThat(List.of(r.repository(), r.issues().contains("AA2")))
                                        .containsExactly("alpha", true));
        assertThat(run.issues()).as("its readings counted from the run's").containsKey("AA2");

        final int offers = run.offers().size();
        assertThat(f.run.freed()).as("the next minute offers nothing more").isEmpty();
        assertThat(f.run.work("ST1").offers()).hasSize(offers);

        f.start(starts.getFirst());
        assertThat(f.store.board().issue("AA2").orElseThrow().state())
                .as("its start moves AA2 into the building work")
                .isEqualTo("Building");
    }

    @Test
    void aBlockerNotDoneOrOnlyBackInReworkOffersNothingAndAServedOfferWaitsWhileItHolds() {
        // Harm: work starts on an issue whose blocker is not done, or sent back to rework.
        final Fixture f = heldBack();
        f.order();
        for (final String state : List.of("Building", "Reworking")) {
            f.store.current = moved(f.store.current, "AA1", state);
            assertThat(f.run.freed()).as("nothing while AA1 stands in %s", state).isEmpty();
        }
        f.store.current = moved(f.store.current, "AA1", "Review");
        f.run.freed();
        f.store.current = moved(f.store.current, "AA1", "Reworking");
        assertThat(WorkRun.placeStarts(f.run.work("ST1"), f.store.board(), f.store.work))
                .as("not served once AA1 went back to rework")
                .isEmpty();
        f.store.current = moved(f.store.current, "AA1", "Finished");
        assertThat(WorkRun.placeStarts(f.run.work("ST1"), f.store.board(), f.store.work))
                .as("served again once AA1 is done again")
                .extracting(o -> o.task().issues())
                .containsExactly(List.of("AA2"));
    }

    @Test
    void aServedOfferWaitsOnceItsIssueIsMovedOrAPersonsOrWarned() {
        // Harm: an offer made while the issue was free starts it after it was moved on by hand,
        // became a person's or was warned about.
        final Fixture f = heldBack();
        f.order();
        f.store.current = moved(f.store.current, "AA1", "Review");
        f.run.freed();
        final Board free = f.store.current;
        final Map<String, Board> boards =
                Map.of(
                        "moved",
                        moved(free, "AA2", "Reading"),
                        "a person's",
                        changed(free, "AA2", i -> i.withWorkerAndRisk(Worker.MANUAL, i.risk())),
                        "warned",
                        changed(
                                free,
                                "AA2",
                                i -> i.withWarnings(List.of(Warning.parentOutsideProject()))));
        boards.forEach(
                (why, board) ->
                        assertThat(WorkRun.placeStarts(f.run.work("ST1"), board, f.store.work))
                                .as("not served once %s", why)
                                .isEmpty());
        assertThat(WorkRun.placeStarts(f.run.work("ST1"), free, f.store.work)).hasSize(1);
    }

    @Test
    void aStoppedOrHaltedRunOffersNothingAndANewStartReplacesWhatItHeld() {
        // Harm: work starts without the person in a run the person stopped, or one that halted on
        // a save; or an issue a new Start offered itself is offered a second time.
        final Fixture f = heldBack();
        f.order();
        f.store.current = moved(f.store.current, "AA1", "Review");
        final Snapshot before = f.record.value;
        f.record.value = withRun(before, copied(before.runs().get("ST1"), true, false));
        assertThat(f.run.freed()).as("a stopped run").isEmpty();
        f.record.value = withRun(before, copied(before.runs().get("ST1"), false, true));
        assertThat(f.run.freed()).as("a halted run").isEmpty();
        assertThat(f.record.value.runs().get("ST1").heldBack()).containsExactly("AA2");

        f.record.value = before;
        final Run first = f.run.work("ST1");
        f.order(new Start(first.id(), null));
        final Run second = f.run.work("ST1");
        assertThat(second.heldBack()).as("the new Start held nothing back").isEmpty();
        final long offered =
                second.offers().stream()
                        .filter(o -> o.status().equals("OFFERED"))
                        .filter(o -> o.binding().issues().contains("AA2"))
                        .count();
        assertThat(f.run.freed()).as("nothing more for AA2").isEmpty();
        assertThat(
                        f.run.work("ST1").offers().stream()
                                .filter(o -> o.status().equals("OFFERED"))
                                .filter(o -> o.binding().issues().contains("AA2"))
                                .count())
                .isEqualTo(offered);
    }

    @Test
    void onlyAnIssueTheStartHeldBackIsOfferedNeverOneMovedInByHandOrAPersonsOrWarned() {
        // Harm: a run starts an issue the person never started, one a person works, or one a
        // warning holds.
        final Fixture f = heldBack();
        f.store.current = moved(f.store.current, "AA2", "Review");
        f.order();
        assertThat(f.run.work("ST1").heldBack())
                .as("an issue not where the work takes from is not held back")
                .isEmpty();
        f.store.current = moved(moved(f.store.current, "AA2", "Backlog"), "AA1", "Review");
        assertThat(f.run.freed()).as("moved into Backlog by hand").isEmpty();

        final Fixture person = heldBack();
        person.order();
        person.store.current =
                changed(
                        moved(person.store.current, "AA1", "Review"),
                        "AA2",
                        i -> i.withWorkerAndRisk(Worker.MANUAL, i.risk()));
        assertThat(person.run.freed()).as("a person's issue").isEmpty();
        assertThat(person.run.work("ST1").heldBack()).as("still held").containsExactly("AA2");

        final Fixture warned = heldBack();
        warned.store.current =
                changed(
                        warned.store.current,
                        "AA2",
                        i -> i.withWarnings(List.of(Warning.parentOutsideProject())));
        warned.order();
        assertThat(warned.run.work("ST1").heldBack())
                .as("one a warning holds is the person's to clear")
                .isEmpty();
    }

    @Test
    void aFreedIssueTakesTheModelOfItsOwnRisk() {
        // Harm: a freed issue of another risk is refused as invalid settings, so it never starts,
        // or is built with a model chosen for a lighter risk.
        final Fixture f = heldBack();
        final WorkRule building = NextStepTest.rule("Building");
        f.store.work =
                NextStepTest.withRule(
                        f.store.work,
                        "Building",
                        new WorkRule(
                                building.from(),
                                building.done(),
                                building.then(),
                                building.blocked(),
                                building.per(),
                                building.modes(),
                                building.order(),
                                building.models(),
                                Map.of(
                                        Risk.HARM,
                                        new WorkRule.ForRisk(Map.of("codex", "careful"), "max")),
                                null,
                                Roles.forRule(building.blocked(), null)));
        f.order();
        f.store.current =
                changed(
                        moved(f.store.current, "AA1", "Review"),
                        "AA2",
                        i -> i.withWorkerAndRisk(i.worker(), Risk.HARM));

        assertThat(f.run.freed()).containsExactly("ST1");
        final WorkOrder.Task task =
                WorkRun.placeStarts(f.run.work("ST1"), f.store.board(), f.store.work)
                        .getFirst()
                        .task();
        assertThat(List.of(task.model(), String.valueOf(task.effort())))
                .as("harm's model and effort")
                .containsExactly("careful", "max");
        assertThat(f.told).as("nothing failed").isEmpty();
    }

    @Test
    void onlyTheBuildingRuleHoldsBackOrFreesWhereTheWorkflowTellsNoBacklogState() {
        // Harm: a stage or a reading's rework on a workflow without a backlog state holds issues
        // back and later starts them without the person, as if it were the building work.
        final Fixture f = heldBack();
        f.store.current = unmeasured(f.store.current);
        f.order();
        assertThat(f.run.work("ST1").heldBack())
                .as("the building rule holds AA2 back here too")
                .containsExactly("AA2");
        final WorkRule building = NextStepTest.rule("Building");
        final Map<String, WorkRule> others =
                Map.of(
                        "a stage",
                        new WorkRule(
                                building.from(),
                                building.done(),
                                null,
                                null,
                                building.per(),
                                building.modes(),
                                building.order(),
                                building.models(),
                                Map.of(),
                                StageResult.Kind.ESTIMATE,
                                Roles.forRule(null, StageResult.Kind.ESTIMATE)),
                        "a reading",
                        new WorkRule(
                                building.from(),
                                building.done(),
                                null,
                                "Reworking",
                                building.per(),
                                building.modes(),
                                building.order(),
                                building.models(),
                                Roles.forRule("Reworking", null)));
        final Board free = moved(f.store.current, "AA1", "Finished");
        others.forEach(
                (what, rule) -> {
                    f.store.work = NextStepTest.withRule(f.store.work, "Building", rule);
                    f.store.current = free;
                    assertThat(WorkRules.check(f.store.current.workflow(), f.store.work).rules())
                            .as("%s is a sound rule", what)
                            .containsKey("Building");
                    assertThat(f.run.freed()).as("nothing freed under %s", what).isEmpty();
                });
    }

    @Test
    void aStartNamingIssuesKeepsWhatTheRunItReplacesHeldBack() {
        // Harm: restarting one issue by hand forgets the issues the story's Start held back, so
        // they never start once their blocker is done.
        final Fixture f = heldBack();
        f.store.current = withIssue(f.store.current, blocked("AA3", "AA1"));
        f.order();
        final Run first = f.run.work("ST1");
        assertThat(first.heldBack()).containsExactly("AA2", "AA3");
        f.run.order(
                "ST1",
                "Building",
                new WorkOrder.Decision(
                        "AGENT",
                        Basis.of(f.store.board()),
                        null,
                        "",
                        1,
                        null,
                        List.of("AA1"),
                        null),
                new Start(first.id(), null));
        assertThat(f.run.work("ST1").heldBack())
                .as("kept, the issue named left out")
                .containsExactly("AA2", "AA3");
        f.store.current = moved(f.store.current, "AA1", "Review");
        f.run.freed();
        assertThat(WorkRun.placeStarts(f.run.work("ST1"), f.store.board(), f.store.work))
                .extracting(o -> o.task().issues().getFirst())
                .containsExactlyInAnyOrder("AA2", "AA3");
    }

    @Test
    void oneIssueWhoseWorkCannotBeBuiltLeavesTheOthersOffered() {
        // Harm: one held issue whose task cannot be built keeps every other freed issue of the
        // story from starting.
        final Fixture f = heldBack();
        f.store.current = withIssue(f.store.current, blocked("AA3", "AA1"));
        f.order();
        f.store.current =
                changed(
                        moved(f.store.current, "AA1", "Review"),
                        "AA3",
                        i ->
                                new Issue(
                                        i.id(),
                                        i.repository(),
                                        i.title(),
                                        i.state(),
                                        i.size(),
                                        i.blockedBy(),
                                        i.parent(),
                                        i.link(),
                                        "**What must be true.** " + "x".repeat(70_000)));

        assertThat(f.run.freed()).containsExactly("ST1");
        final Run run = f.run.work("ST1");
        assertThat(WorkRun.placeStarts(run, f.store.board(), f.store.work))
                .extracting(o -> o.task().issues().getFirst())
                .as("AA2 offered")
                .containsExactly("AA2");
        assertThat(run.heldBack()).as("AA3 stays held").containsExactly("AA3");
        assertThat(f.told).as("AA3 told").anySatisfy(line -> assertThat(line).contains("AA3"));
    }

    @Test
    void aFreedOfferNoLongerFreeIsTakenBackSoAStartGoesOnAndItsIdStartsNothing() {
        // Harm: an offer hidden once its blocker went back to rework refuses every later Start of
        // the story, or its old id still starts the issue after the person took it over.
        final Fixture f = heldBack();
        f.order();
        f.store.current = moved(f.store.current, "AA1", "Review");
        f.run.freed();
        final Offered first =
                WorkRun.placeStarts(f.run.work("ST1"), f.store.board(), f.store.work).getFirst();

        f.store.current = moved(f.store.current, "AA1", "Backlog");
        assertThat(f.run.freed()).as("taken back").containsExactly("ST1");
        final Run back = f.run.work("ST1");
        assertThat(back.heldBack()).as("held back again").containsExactly("AA2");
        assertThat(back.offers()).extracting(Offer::id).doesNotContain(first.offer());
        assertThat(back.placeOffers()).doesNotContain(first.offer());
        assertThatCode(() -> f.order(new Start(back.id(), null)))
                .as("a Start of the story goes on")
                .doesNotThrowAnyException();

        final Fixture person = heldBack();
        person.order();
        person.store.current = moved(person.store.current, "AA1", "Review");
        person.run.freed();
        final Offered offered =
                WorkRun.placeStarts(person.run.work("ST1"), person.store.board(), person.store.work)
                        .getFirst();
        person.store.current =
                changed(
                        person.store.current,
                        "AA2",
                        i -> i.withWorkerAndRisk(Worker.MANUAL, i.risk()));
        assertThat(person.run.freed()).as("a person's issue taken back").containsExactly("ST1");
        assertThatThrownBy(() -> person.start(offered))
                .as("its old id starts nothing")
                .isInstanceOf(WorkRefusal.class);
        assertThat(person.store.board().issue("AA2").orElseThrow().state())
                .as("AA2 not moved")
                .isEqualTo("Backlog");

        person.store.current =
                changed(
                        person.store.current,
                        "AA2",
                        i -> i.withWorkerAndRisk(Worker.AGENT, i.risk()));
        person.run.freed();
        assertThat(
                        WorkRun.placeStarts(
                                person.run.work("ST1"), person.store.board(), person.store.work))
                .extracting(Offered::offer)
                .as("offered anew under a new id once free again")
                .hasSize(1)
                .doesNotContain(offered.offer());
    }

    @Test
    void aRunWithASaveInFlightOrAWarnedStoryOffersNothing() {
        // Harm: a freed offer is written over a save in flight, or starts in a story a warning
        // holds.
        final Fixture f = heldBack();
        f.order();
        f.store.current = moved(f.store.current, "AA1", "Review");
        final Snapshot before = f.record.value;
        f.record.value = withRun(before, pending(before.runs().get("ST1"), pendingMark()));
        assertThat(f.run.freed()).as("a save in flight").isEmpty();
        assertThat(f.told).as("left alone, not failed on").isEmpty();

        f.record.value = before;
        final Board free = f.store.current;
        f.store.current = warnedStory(free);
        assertThat(f.store.current.holdsWork("ST1")).as("the story is held").isPresent();
        assertThat(f.run.freed()).as("a warned story").isEmpty();
        assertThat(f.run.work("ST1").heldBack()).containsExactly("AA2");
    }

    @Test
    void aFreedIssueOfAnotherRepositoryIsListedInANewEntryInTheRunsMode() {
        // Harm: the planner drops a freed issue whose repository the run did not list, or builds it
        // in another mode than the run's.
        final Fixture f = heldBack();
        final WorkRule building = NextStepTest.rule("Building");
        final Board alpha = f.store.current;
        final Board both =
                new Board(
                        alpha.revision(),
                        alpha.workflow(),
                        alpha.stories(),
                        alpha.issues(),
                        org.fuin.porelo.planner.store.ProjectRepository.named(
                                List.of("project", "alpha", "beta")));
        f.store.work =
                NextStepTest.withRule(
                        f.store.work,
                        "Building",
                        new WorkRule(
                                building.from(),
                                building.done(),
                                building.then(),
                                building.blocked(),
                                building.per(),
                                List.of("UNATTENDED", "AGENT"),
                                building.order(),
                                building.models(),
                                Roles.forRule(building.blocked(), null)));
        f.store.current =
                changed(
                        both,
                        "AA2",
                        i ->
                                new Issue(
                                        i.id(),
                                        "beta",
                                        i.title(),
                                        i.state(),
                                        i.size(),
                                        i.blockedBy(),
                                        i.parent(),
                                        i.link(),
                                        i.text()));
        f.order();
        assertThat(f.run.work("ST1").repositories())
                .extracting(WorkProposal.Repository::repository)
                .containsExactly("alpha");
        f.store.current = moved(f.store.current, "AA1", "Review");
        f.run.freed();

        final Run run = f.run.work("ST1");
        assertThat(run.repositories())
                .as("a new entry for beta")
                .anySatisfy(
                        r ->
                                assertThat(List.of(r.repository(), r.issues()))
                                        .containsExactly("beta", List.of("AA2")));
        final WorkOrder.Task task =
                WorkRun.placeStarts(run, f.store.board(), f.store.work).getFirst().task();
        assertThat(List.of(task.repository(), task.mode()))
                .as("built in beta in the run's mode, not the rule's first")
                .containsExactly("beta", "AGENT");
    }

    @Test
    void aReworkAtAWaitingPushIsToldOfNoChatThoughItsRunIsInAPlan() {
        // Harm: a task started again is told to agree in a chat its start does not name.
        final Fixture f = new Fixture();
        waiting(f);
        f.record.value = withRun(f.record.value, inPlan(f.run.work("ST1")));

        f.run.placeRead("ST1", "AA1", atTask(answer(ReviewOpen.Decision.OPEN, 1, 0, 0)));

        final Offer rework = f.run.work("ST1").offers().getLast();
        assertThat(rework.status()).isEqualTo("OFFERED");
        assertThat(rework.arguments().prompt()).doesNotContain("chat");
    }

    @Test
    void aReaderAtAWaitingPushIsToldOfNoChatThoughItsRunIsInAPlan() {
        // Harm: a reader of what nobody reviewed is told to write about it into the plan's chat.
        final Fixture f = new Fixture();
        f.store.work = reviewed(f.store.work);
        waiting(f);
        f.record.value = withRun(f.record.value, inPlan(f.run.work("ST1")));

        assertThat(
                        f.run.placeRead(
                                "ST1", "AA1", atTask(at(COMMIT, ReviewOpen.Decision.OPEN, 0, 0))))
                .isEqualTo(WorkRun.PlaceOutcome.READING_OFFERED);

        assertThat(f.run.work("ST1").offers().getLast().arguments().prompt())
                .doesNotContain("chat");
    }

    @Test
    void anIssueFreedInARunOfAPlanIsToldOfThePlansChat() {
        // Harm: the issue that waited for its blocker is built by an agent that misses the chat.
        final Fixture f = heldBack();
        f.order();
        f.record.value = withRun(f.record.value, inPlan(f.run.work("ST1")));
        f.store.current = moved(f.store.current, "AA1", "Review");

        assertThat(f.run.freed()).containsExactly("ST1");

        assertThat(f.run.work("ST1").offers().getLast().arguments().prompt())
                .containsOnlyOnce("chat plan-a1");
    }

    private static Run inPlan(final Run run) {
        return new Run(
                run.id(),
                "a1",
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
                run.stopped(),
                run.halted(),
                run.pending(),
                run.places(),
                run.placeOffers(),
                run.heldBack());
    }
}
