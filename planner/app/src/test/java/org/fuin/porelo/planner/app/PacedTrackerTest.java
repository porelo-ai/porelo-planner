package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.Command;
import org.fuin.porelo.issues.api.model.BatchId;
import org.fuin.porelo.issues.api.model.CommandId;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.model.LocalId;
import org.fuin.porelo.issues.api.model.ScopeRef;
import org.fuin.porelo.issues.api.view.View;
import org.junit.jupiter.api.Test;

/** A measurement decides what is built next, so its tracker must take GitHub's times, not fewer. */
class PacedTrackerTest {

    /** A text takes 100 ms, a create 200 ms, the walk 5 s, a read 1 ms and one just made 50 ms. */
    private static final BusiestDay LOAD =
            BusiestDay.read(
                    List.of(
                            "time write-text 1" + " 100".repeat(9),
                            "time write-issue 1" + " 200".repeat(9),
                            "time walk 1" + " 5000".repeat(9),
                            "time read 1" + " 1".repeat(9),
                            "time read-made 1" + " 50".repeat(9)));

    /** The time a write is given. */
    private static final Duration WITHIN = Duration.ofSeconds(90);

    private final VirtualClock clock = new VirtualClock();
    private final StandInTracker held =
            new StandInTracker(new RealClock(0), List.of("Backlog"), () -> false);
    private int commands;

    @Test
    void theWriteAfterACreateWalksTheBoardOnce() {
        final PacedTracker tracker = tracker(true);
        final IssueRef issue = issue();

        tracker.execute(List.of(create()), WITHIN);
        tracker.execute(List.of(title(issue)), WITHIN);
        tracker.execute(List.of(title(issue)), WITHIN);

        assertThat(took(tracker)).containsExactly(200L, 5_100L, 100L);
    }

    @Test
    void noWriteWalksTheBoardWithTheWalkSwitchedOff() {
        final PacedTracker tracker = tracker(false);

        tracker.execute(List.of(create()), WITHIN);
        tracker.execute(List.of(title(issue())), WITHIN);

        assertThat(took(tracker)).containsExactly(200L, 100L);
    }

    @Test
    void writesBeginASecondApart() {
        final PacedTracker tracker = tracker(false);
        final IssueRef issue = issue();

        tracker.execute(List.of(title(issue)), WITHIN);
        tracker.execute(List.of(title(issue)), WITHIN);

        assertThat(tracker.take().stream().map(each -> millis(each.begun())))
                .containsExactly(0L, 1_000L);
    }

    @Test
    void noMoreThanEightyContentsAreMadeInAnyMinute() {
        final PacedTracker tracker = tracker(false);

        for (int at = 0; at < 5; at++) {
            final List<Batch> twenty = new ArrayList<>();
            for (int n = 0; n < 20; n++) {
                twenty.add(create());
            }
            tracker.execute(twenty, WITHIN);
        }

        assertThat(tracker.take().stream().map(each -> millis(each.begun())))
                .containsExactly(0L, 1_000L, 2_000L, 3_000L, 60_000L);
    }

    @Test
    void anIssueJustMadeIsReadSlowlyOnce() {
        final PacedTracker tracker = tracker(false);
        tracker.execute(List.of(create()), WITHIN);
        final IssueRef made = new IssueRef(held.last("example-app").reference());
        tracker.take();

        tracker.read(new View.Issues(List.of(made), Set.of()));
        tracker.read(new View.Issues(List.of(made), Set.of()));

        assertThat(took(tracker)).containsExactly(50L, 1L);
    }

    @Test
    void aCallWaitsForTheOneUnderWayAndItsWaitIsTold() throws Exception {
        final CountDownLatch under = new CountDownLatch(1);
        final CountDownLatch queued = new CountDownLatch(1);
        final PacedTracker tracker =
                new PacedTracker(
                        held,
                        new StandInClock() {
                            @Override
                            public java.time.Instant instant() {
                                return clock.instant();
                            }

                            @Override
                            public long nanos() {
                                return clock.nanos();
                            }

                            @Override
                            public void pass(final Duration time) {
                                under.countDown();
                                try {
                                    assertThat(queued.await(10, TimeUnit.SECONDS)).isTrue();
                                } catch (final InterruptedException e) {
                                    throw new IllegalStateException(e);
                                }
                                clock.pass(time);
                            }
                        },
                        clock::nanos,
                        LOAD,
                        1,
                        false);
        final IssueRef issue = issue();
        final Thread first =
                Thread.ofPlatform().start(() -> tracker.execute(List.of(title(issue)), WITHIN));
        assertThat(under.await(10, TimeUnit.SECONDS)).isTrue();
        final Thread second =
                Thread.ofPlatform()
                        .start(() -> tracker.read(new View.Issues(List.of(issue), Set.of())));
        while (!tracker.awaited(second)) {
            Thread.onSpinWait();
        }
        queued.countDown();
        first.join();
        second.join();

        final List<PacedTracker.Made> made = tracker.take();
        assertThat(made).extracting(PacedTracker.Made::write).containsExactly(true, false);
        assertThat(millis(made.getLast().asked())).isZero();
        assertThat(millis(made.getLast().begun())).isEqualTo(100);
    }

    private PacedTracker tracker(final boolean walks) {
        return new PacedTracker(held, clock, clock::nanos, LOAD, 1, walks);
    }

    private IssueRef issue() {
        return new IssueRef(held.add("example-app", null, "Backlog").reference());
    }

    private Batch create() {
        final CommandId id = new CommandId("c" + ++commands);
        return new Batch(
                new BatchId(id.value()),
                List.of(
                        new Command.CreateIssue(
                                id,
                                new LocalId("l" + commands),
                                new ScopeRef(StandInTracker.scope("example-app")),
                                "Made",
                                "It works.",
                                null)));
    }

    private Batch title(final IssueRef issue) {
        final CommandId id = new CommandId("c" + ++commands);
        return new Batch(
                new BatchId(id.value()),
                List.of(new Command.SetTitle(id, issue, "Title " + commands)));
    }

    private static List<Long> took(final PacedTracker tracker) {
        return tracker.take().stream().map(each -> millis(each.ended() - each.begun())).toList();
    }

    private static long millis(final long nanos) {
        return Duration.ofNanos(nanos).toMillis();
    }
}
