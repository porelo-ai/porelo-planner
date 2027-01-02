package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.fuin.porelo.planner.core.WorkRunSupport.COMMIT;
import static org.fuin.porelo.planner.core.WorkRunSupport.at;
import static org.fuin.porelo.planner.core.WorkRunSupport.forwarded;
import static org.fuin.porelo.planner.core.WorkRunSupport.landing;
import static org.fuin.porelo.planner.core.WorkRunSupport.reviewed;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.fuin.porelo.planner.core.plan.Done;
import org.fuin.porelo.planner.core.plan.EventKind;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.plan.PlanFold;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.PendingSave;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Start;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.StoreException;
import org.junit.jupiter.api.Test;

/** The landed work a running plan keeps, with the time its task built it. */
class PlanDoneWorkTest {

    private static final Instant STARTED = Instant.parse("2026-01-01T00:10:00Z");
    private static final Instant ENDED = Instant.parse("2026-01-01T01:00:00Z");

    private final PlanTest.Planned p = new PlanTest.Planned();

    private void started(final String task, final String offer, final Instant at) {
        p.run.report(
                task,
                new Report(offer, Event.STARTED, "box", "workstation", null, List.of(), null, at));
    }

    private void ended(final String task, final String offer, final Instant at, final String on) {
        p.run.report(
                task,
                new Report(
                        offer,
                        Event.ENDED,
                        "box",
                        "workstation",
                        new Ended(
                                at.toString(),
                                true,
                                "",
                                "Built\nFindings: none",
                                0,
                                on.isEmpty() ? List.of() : List.of(landing(on)))));
    }

    @Test
    void anIssueWhoseWorkLandedStaysInThePlanOverTheTimeItsTaskWorked() {
        // Harm: an issue that is done vanishes from its plan, and nobody sees who built it when.
        final String offer = p.order("ST1").getFirst().offer();
        p.clock.now = STARTED.plusSeconds(20);
        started("task", offer, STARTED);
        assertThat(p.plan().done()).as("nothing done while it is built").isEmpty();
        p.clock.now = ENDED.plus(Duration.ofMinutes(5));
        ended("task", offer, ENDED, "main");

        assertThat(p.plan().done())
                .as("the issue over its task's own time, not the time it was noticed")
                .containsExactly(new Done("ST1:AA1", "AA1", offer, "alpha", STARTED, ENDED));
    }

    @Test
    void workThatWaitsAtItsGateIsNotDoneUntilItLanded() {
        // Harm: work the person has not let through yet looks done.
        final String offer = p.order("ST1").getFirst().offer();
        started("task", offer, STARTED);
        ended("task", offer, ENDED, "");
        assertThat(p.plan().done()).as("it waits at its gate").isEmpty();

        p.run.report(
                "task",
                new Report(
                        offer, Event.LANDED, "box", "workstation", null, List.of(landing("main"))));

        assertThat(p.plan().done())
                .as("landed, over the time it was built")
                .extracting(Done::issue, Done::start, Done::end)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("AA1", STARTED, ENDED));
    }

    @Test
    void workForwardedToItsPullRequestIsDoneOnceWhenThatMergedThoughItsPlaceIsForgottenThen() {
        // Harm: work looks done while its pull request is still open, or never does, as the move
        // to Review forgets where it waited.
        final String offer = p.order("ST1").getFirst().offer();
        started("task", offer, STARTED);
        ended("task", offer, ENDED, "");
        p.run.placeRead(
                "ST1", "AA1", forwarded("task", at(COMMIT, ReviewOpen.Decision.OPEN, 0, 0)));
        // The project lets a reviewer read there from now on, whose word moves the issue on.
        p.f.store.work = reviewed(p.f.store.work);
        final WorkRun.PlaceOutcome read =
                p.run.placeRead(
                        "ST1",
                        "AA1",
                        new PlaceRead.Opened(
                                RunPlace.own(),
                                "task",
                                at(COMMIT, ReviewOpen.Decision.OPEN, 0, 0)));
        assertThat(read).as("read there").isEqualTo(WorkRun.PlaceOutcome.READING_OFFERED);
        final Offer reviewer = p.run.work("ST1").offers().getLast();
        started("reviewer", reviewer.id(), ENDED);
        ended("reviewer", reviewer.id(), ENDED.plusSeconds(600), "");
        assertThat(p.plan().done()).as("its pull request is open").isEmpty();

        final WorkRun.PlaceOutcome outcome =
                p.run.placeRead(
                        "ST1",
                        "AA1",
                        new PlaceRead.Opened(
                                RunPlace.own(),
                                "task",
                                at(COMMIT, ReviewOpen.Decision.MERGED, 0, 0)));

        assertThat(outcome).as("the merge moves the issue on").isEqualTo(WorkRun.PlaceOutcome.DONE);
        assertThat(p.run.work("ST1").places()).as("its place is forgotten").isEmpty();
        assertThat(p.plan().done())
                .as("the build once, and not its reading")
                .containsExactly(new Done("ST1:AA1", "AA1", offer, "alpha", STARTED, ENDED));
        final PlanEvent told = p.events(EventKind.WORK_LANDED).getLast();
        assertThat(told.subject()).as("the merge is told of the build").isEqualTo(offer);
    }

    @Test
    void aBuildAndItsReworkInOnePullRequestAreBothDoneWhenItMerged() {
        // Harm: only the last task that worked on an issue is seen, or a merge read twice is told
        // twice.
        WorkRunSupport.noReading(p.f);
        final String offer = p.order("ST1").getFirst().offer();
        started("task", offer, STARTED);
        ended("task", offer, ENDED, "porelo/task");
        p.run.placeRead(
                "ST1",
                "AA1",
                new PlaceRead.Opened(
                        RunPlace.own(), "task", at(COMMIT, ReviewOpen.Decision.RETURNED, 1, 0)));
        final Offer rework = p.run.work("ST1").offers().getLast();
        assertThat(rework.arguments().again()).as("its author sent back").isTrue();
        p.clock.now = ENDED.plusSeconds(600);
        started("task", rework.id(), STARTED);
        ended("task", rework.id(), ENDED.plusSeconds(1200), "porelo/task");
        assertThat(p.plan().done()).as("its pull request is open").isEmpty();

        for (final int held : new int[] {1, 0}) {
            p.run.placeRead(
                    "ST1",
                    "AA1",
                    new PlaceRead.Opened(
                            RunPlace.own(),
                            "task",
                            at(COMMIT, ReviewOpen.Decision.MERGED, 0, held)));
        }

        assertThat(p.plan().done())
                .as(
                        "each over its own time, the rework from when the planner noticed it, as the"
                                + " task's record names its first start alone")
                .extracting(Done::offer, Done::start, Done::end)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(offer, STARTED, ENDED),
                        org.assertj.core.groups.Tuple.tuple(
                                rework.id(), ENDED.plusSeconds(600), ENDED.plusSeconds(1200)));
        assertThat(
                        p.events(EventKind.WORK_LANDED).stream()
                                .filter(event -> event.change().containsKey(PlanFold.MORE)))
                .as("the merge told once of each")
                .hasSize(2);
    }

    @Test
    void workWhosePullRequestNobodyWaitsForIsDoneOnceItsPushLandedThere() {
        // Harm: the plan takes the work as landed and the issue leaves the chart with no bar, as
        // a reader reads it on its branch and nobody looks at its pull request again.
        final String offer = p.order("ST1").getFirst().offer();
        started("task", offer, STARTED);
        ended("task", offer, ENDED, "porelo/task");

        assertThat(p.run.work("ST1").places()).as("no place waits there").isEmpty();
        assertThat(p.plan().done())
                .as("done with the landing of its push")
                .containsExactly(new Done("ST1:AA1", "AA1", offer, "alpha", STARTED, ENDED));
    }

    @Test
    void aPullRequestClosedUnmergedLeavesNoDoneWork() {
        // Harm: rejected work looks done.
        WorkRunSupport.noReading(p.f);
        final String offer = p.order("ST1").getFirst().offer();
        started("task", offer, STARTED);
        ended("task", offer, ENDED, "porelo/task");

        assertThat(p.plan().done()).as("pushed to its pull request alone").isEmpty();
        assertThat(p.events(EventKind.WORK_LANDED))
                .as("its push is told without the time it was built")
                .singleElement()
                .satisfies(event -> assertThat(event.change()).doesNotContainKey(PlanFold.LANDED));
        assertThat(p.run.work("ST1").places()).as("it waits there").containsKey("AA1");

        p.run.placeRead(
                "ST1",
                "AA1",
                new PlaceRead.Opened(
                        RunPlace.own(), "task", at(COMMIT, ReviewOpen.Decision.CLOSED, 0, 0)));

        assertThat(p.plan().done()).as("closed unmerged").isEmpty();
    }

    @Test
    void aTaskWhoseEndIsNotAfterItsStartLeavesNoDoneWork() {
        // Harm: a clock set back draws a bar of no or negative length.
        final String offer = p.order("ST1").getFirst().offer();
        started("task", offer, ENDED);
        ended("task", offer, ENDED, "main");

        assertThat(p.plan().done()).as("no time to draw").isEmpty();
    }

    @Test
    void anIssueFinishedByHandAfterItsTaskStoppedLeavesNoDoneWork() {
        // Harm: a bar of work that never landed.
        final String offer = p.order("ST1").getFirst().offer();
        started("task", offer, STARTED);
        p.f.store.current = WorkRunSupport.inState(p.f.store.current, "AA1", "Finished");
        p.report(offer, Event.STOPPED);

        assertThat(p.plan().done()).as("no task's work landed").isEmpty();
    }

    /** Forwards the build of AA1 to its own pull request, where a reviewer finds nothing. */
    private String reviewedAtItsPullRequest() {
        final String offer = p.order("ST1").getFirst().offer();
        started("task", offer, STARTED);
        ended("task", offer, ENDED, "");
        p.run.placeRead(
                "ST1", "AA1", forwarded("task", at(COMMIT, ReviewOpen.Decision.OPEN, 0, 0)));
        p.f.store.work = reviewed(p.f.store.work);
        read(ReviewOpen.Decision.OPEN);
        final Offer reviewer = p.run.work("ST1").offers().getLast();
        started("reviewer", reviewer.id(), ENDED);
        ended("reviewer", reviewer.id(), ENDED.plusSeconds(600), "");
        return offer;
    }

    /**
     * Has a new Start of BB1, which the person moved back, replace the run while AA1's build of the
     * time given waits at its own pull request, and then that pull request merge.
     */
    private String mergedOnceItsRunWasReplaced(final Instant since) {
        WorkRunSupport.noReading(p.f);
        p.f.store.current = WorkRunSupport.withSecondIssue(p.f.store.current, "Backlog");
        final List<Offered> offers = p.order("ST1");
        final String offer = offers.getFirst().offer();
        started("task", offer, since);
        started("other", offers.getLast().offer(), STARTED);
        ended("other", offers.getLast().offer(), ENDED, "");
        p.f.store.current = WorkRunSupport.inState(p.f.store.current, "BB1", "Backlog");
        ended("task", offer, ENDED, "porelo/task");
        final String run = p.run.work("ST1").id();
        p.run.order(
                "ST1",
                "Building",
                new WorkOrder.Decision(
                        "AGENT",
                        Basis.of(p.f.store.board()),
                        null,
                        "",
                        null,
                        null,
                        List.of("BB1"),
                        null),
                new Start(run, null));
        assertThat(p.run.work("ST1").id()).as("a new run").isNotEqualTo(run);
        assertThat(p.run.work("ST1").plan()).as("of the same plan").isEqualTo("plan-1");
        assertThat(p.run.work("ST1").places()).as("the place carried").containsKey("AA1");
        assertThat(read(ReviewOpen.Decision.MERGED))
                .as("the merge is kept")
                .isEqualTo(WorkRun.PlaceOutcome.KEPT);
        return offer;
    }

    private WorkRun.PlaceOutcome read(final ReviewOpen.Decision decision) {
        return p.run.placeRead(
                "ST1",
                "AA1",
                new PlaceRead.Opened(RunPlace.own(), "task", at(COMMIT, decision, 0, 0)));
    }

    private long toldMerges() {
        return p.events(EventKind.WORK_LANDED).stream()
                .filter(event -> event.change().containsKey(PlanFold.MORE))
                .count();
    }

    @Test
    void aMergeWhoseMoveTheTrackerRefusesIsReadAgainAndItsWorkIsDoneOnce() {
        // Harm: the merge is kept without its move, so nobody looks there again and the issue
        // never moves on; or its work is drawn twice.
        final String offer = reviewedAtItsPullRequest();
        final int writes = p.f.record.writes;
        p.f.store.failure = new StoreException.NoForgeAccess("https://github.com", null);

        assertThatThrownBy(() -> read(ReviewOpen.Decision.MERGED))
                .as("the tracker refuses the move")
                .isInstanceOf(StoreException.class);

        p.f.store.failure = null;
        assertThat(p.f.record.writes - writes)
                .as("the move's mark and its end, and no write beside them")
                .isEqualTo(2);
        assertThat(p.run.work("ST1").places().get("AA1").last().decision())
                .as("the place as it was, so it is read again")
                .isEqualTo(ReviewOpen.Decision.OPEN);

        assertThat(read(ReviewOpen.Decision.MERGED))
                .as("read again, it moves the issue on")
                .isEqualTo(WorkRun.PlaceOutcome.DONE);
        assertThat(p.plan().done())
                .as("the build once")
                .containsExactly(new Done("ST1:AA1", "AA1", offer, "alpha", STARTED, ENDED));
        assertThat(toldMerges()).as("the merge told once").isEqualTo(1);
    }

    @Test
    void aStopRightAfterTheFirstWriteOfAMergeLosesNeitherItsMoveNorItsDoneWork() {
        // Harm: a planner stopped between two writes leaves an issue nobody moves on, or work
        // that is done without its bar.
        final String offer = reviewedAtItsPullRequest();
        final int writes = p.f.record.writes;
        final Error stop = new AssertionError("the planner stops");
        p.f.record.refuseOutcome = stop;

        assertThatThrownBy(() -> read(ReviewOpen.Decision.MERGED))
                .as("stopped before the save's end is written")
                .isSameAs(stop);

        p.f.record.refuseOutcome = null;
        assertThat(p.f.record.writes - writes).as("one write so far").isEqualTo(1);
        final PendingSave pending = p.f.record.value.runs().get("ST1@plan-1").pending();
        assertThat(pending).as("the move is marked in it").isNotNull();
        assertThat(p.plan().done())
                .as("the build is done with it")
                .containsExactly(new Done("ST1:AA1", "AA1", offer, "alpha", STARTED, ENDED));

        p.f.queue.known.put(pending.id(), new CommandQueue.Known.Written(List.of("AA1")));
        p.run.repair();

        assertThat(p.run.work("ST1").pending()).as("settled at the next start").isNull();
        assertThat(p.run.work("ST1").halted()).as("its run goes on").isFalse();
        assertThat(p.plan().done()).as("still once").hasSize(1);
        assertThat(toldMerges()).as("the merge told once").isEqualTo(1);
    }

    @Test
    void aBuildOfThisPlanIsDoneWhenItMergedAlsoOnceAnotherStartReplacedItsRun() {
        // Harm: a new start of one issue takes the bar of another issue that merges later.
        final String offer = mergedOnceItsRunWasReplaced(STARTED);

        assertThat(p.plan().done())
                .as("the build over its own time")
                .containsExactly(new Done("ST1:AA1", "AA1", offer, "alpha", STARTED, ENDED));
    }

    @Test
    void aBuildFromBeforeThePlanStartedIsNotItsDoneWork() {
        // Harm: a plan claims what was built before it.
        mergedOnceItsRunWasReplaced(Instant.parse("2025-12-31T23:00:00Z"));

        assertThat(p.plan().done()).as("none of its own work").isEmpty();
    }
}
