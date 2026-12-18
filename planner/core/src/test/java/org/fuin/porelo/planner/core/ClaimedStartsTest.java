package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.fuin.porelo.planner.core.work.Claim;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Start;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.StoreException;
import org.junit.jupiter.api.Test;

/** A task's start and its run's later moves keep to the issues the run itself took. */
class ClaimedStartsTest extends WorkRunSupport {

    /** A second planner over the same store, with a record of its own. */
    private static final class Other {
        final Memory record = new Memory();
        final List<String> told = new java.util.concurrent.CopyOnWriteArrayList<>();
        final WorkRun run;

        Other(final Fixture f) {
            run =
                    new WorkRun(
                            f.store,
                            f.store.rules,
                            record,
                            f.clock,
                            told::add,
                            new HeldQueue(f.store));
        }

        Offered order(final Fixture f) {
            return run.order(
                            "ST1",
                            "Building",
                            new WorkOrder.Decision(
                                    "AGENT", Basis.of(f.store.board()), null, "", 1, null),
                            Start.NONE)
                    .tasks()
                    .getFirst();
        }
    }

    /**
     * The planner's take of its offer's AA1 out of the state it stood in, as the take writes it.
     */
    private static void took(final Fixture f, final Offered offer) {
        final String from = f.store.board().issue("AA1").orElseThrow().state();
        final Run run = Objects.requireNonNull(f.run.work("ST1"));
        f.record.value =
                withRun(
                        f.record.value,
                        withOffers(
                                run,
                                run.offers().stream()
                                        .map(
                                                o ->
                                                        o.id().equals(offer.offer())
                                                                ? o.withClaim(
                                                                        Claim.taken(
                                                                                        Map.of(
                                                                                                "AA1",
                                                                                                from))
                                                                                .sent())
                                                                : o)
                                        .toList()));
        f.store.current = moved(f.store.current, "AA1", "Building");
    }

    private static Offer offer(final Run run, final Offered offered) {
        return offerOf(run, offered.offer());
    }

    @Test
    void aTaskStartedByHandOnAnIssueAnotherPlannerTookMovesNothingAndAsksThePerson() {
        // Harm: two persons' planners both work one issue, and the second's hand-started task
        // moves it on under the first's running task.
        final Fixture a = new Fixture();
        final Other b = new Other(a);
        final Offered mine = a.order().tasks().getFirst();
        final Offered theirs = b.order(a);
        took(a, mine);

        final int beforeStart = a.store.saves;
        a.start(mine);
        assertThat(a.store.saves)
                .as("the start of a taken offer writes nothing more")
                .isEqualTo(beforeStart);
        assertThat(offer(Objects.requireNonNull(a.run.work("ST1")), mine).claim())
                .as("the started offer keeps its take")
                .isEqualTo(Claim.taken(Map.of("AA1", "Backlog")).sent());

        final int beforeHand = a.store.saves;
        b.run.report("hand", new Report(theirs.offer(), Event.STARTED, "box", "workstation", null));

        final Run handRun = Objects.requireNonNull(b.run.work("ST1"));
        assertThat(offer(handRun, theirs).status())
                .as("a task started by hand is never refused")
                .isEqualTo("STARTED");
        assertThat(offer(handRun, theirs).claim())
                .as("the hand-started task took nothing")
                .isNull();
        assertThat(a.store.saves).as("the hand-started task writes nothing").isEqualTo(beforeHand);
        assertThat(a.store.board().issue("AA1").orElseThrow().state())
                .as("the issue stays where the first planner's take put it")
                .isEqualTo("Building");
        assertThat(handRun.issues().get("AA1").needsYou()).as("the issue asks the person").isTrue();
        assertThat(b.told)
                .as("the line names that another planner holds the issue")
                .anyMatch(line -> line.contains("AA1") && line.contains("another planner"));

        b.run.report(
                "hand",
                new Report(theirs.offer(), Event.ENDED, "box", "workstation", ended("Built")));

        assertThat(a.store.saves)
                .as("the hand-started task's end writes nothing")
                .isEqualTo(beforeHand);
        assertThat(a.store.board().issue("AA1").orElseThrow().state())
                .as("its end leaves the issue where the first planner's take put it")
                .isEqualTo("Building");
        assertThat(Objects.requireNonNull(b.run.work("ST1")).issues().get("AA1").needsYou())
                .as("after the end the issue still asks the person")
                .isTrue();
    }

    @Test
    void aTaskStartedByHandOnAFreeIssueMovesItAndKeepsThatMoveAsItsTake() {
        // Harm: a hand-started task's move is no take of the run, so its own end could not move the
        // issue on, or another planner's start could not tell it is taken.
        final Fixture f = new Fixture();
        final Offered offered = f.order().tasks().getFirst();
        final int before = f.store.saves;

        f.start(offered);

        assertThat(f.store.saves).as("the start moves its issue once").isEqualTo(before + 1);
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("the issue stands in the working state")
                .isEqualTo("Building");
        assertThat(offer(Objects.requireNonNull(f.run.work("ST1")), offered).claim())
                .as("the move stands as the offer's take, its Start sent")
                .isEqualTo(Claim.taken(Map.of("AA1", "Backlog")).sent());
    }

    @Test
    void aStartResentAfterItsSaveWasRefusedKeepsTheTakeAndWritesItOnce() {
        // Harm: a resent start drops the take its first judgment recorded, or writes the move a
        // second time.
        final Fixture f = new Fixture();
        final Offered offered = f.order().tasks().getFirst();
        final int before = f.store.saves;
        f.store.failure = new StoreException.Busy("alpha");
        f.store.failsOnce = true;
        assertThatThrownBy(() -> f.start(offered))
                .as("the first save is refused before writing")
                .isInstanceOf(StoreException.Busy.class);
        f.store.failure = null;

        f.start(offered);
        f.start(offered);

        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("the resent start moved the issue")
                .isEqualTo("Building");
        assertThat(f.store.saves)
                .as("the move is written once over both resends")
                .isEqualTo(before + 1);
        assertThat(offer(Objects.requireNonNull(f.run.work("ST1")), offered).claim())
                .as("the resent start keeps the take")
                .isEqualTo(Claim.taken(Map.of("AA1", "Backlog")).sent());
    }

    @Test
    void anEndMovesOnlyTheIssuesItsRunTookAndAsksForAnotherPlannersIssue() {
        // Harm: a run's end moves an issue in the working state that another planner took, under
        // that planner's running task.
        final Fixture f = new Fixture();
        final Offered offered = f.order().tasks().getFirst();
        f.start(offered);
        final Run started = Objects.requireNonNull(f.run.work("ST1"));
        // The take is gone from the record, as of a run that never took the issue.
        f.record.value =
                withRun(
                        f.record.value,
                        withOffers(
                                started,
                                started.offers().stream().map(o -> o.withClaim(null)).toList()));
        final int before = f.store.saves;

        f.run.report(
                "task",
                new Report(offered.offer(), Event.ENDED, "box", "workstation", ended("Built")));

        final Run ended = Objects.requireNonNull(f.run.work("ST1"));
        assertThat(f.store.saves).as("the end writes no move").isEqualTo(before);
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("the issue stays in the working state")
                .isEqualTo("Building");
        assertThat(ended.issues().get("AA1").needsYou()).as("the issue asks the person").isTrue();
        assertThat(f.told)
                .as("the line names that another planner holds the issue")
                .anyMatch(line -> line.contains("AA1") && line.contains("another planner"));
    }

    @Test
    void aReaderAfterTheBuildFollowsItsRunsTakeAndMovesItsIssueOn() {
        // Harm: a reading offered by the run's own end is taken for another planner's and stops
        // the run's work at the first continuation.
        final Fixture f = new Fixture();
        final Offered build = f.order().tasks().getFirst();
        f.start(build);
        final List<Offered> readers =
                f.run.report(
                                "task",
                                new Report(
                                        build.offer(),
                                        Event.ENDED,
                                        "box",
                                        "workstation",
                                        ended("Built")))
                        .tasks();
        assertThat(readers).as("the build's end offers its reader").isNotEmpty();
        final Offered reader = readers.getFirst();
        final String working = f.store.board().issue("AA1").orElseThrow().state();

        f.run.report(
                "reader", new Report(reader.offer(), Event.STARTED, "box", "workstation", null));

        final Run read = Objects.requireNonNull(f.run.work("ST1"));
        assertThat(read.issues().get("AA1").needsYou())
                .as("the reader's start on its run's issue asks nobody")
                .isFalse();
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("the reader works where its run's end put the issue")
                .isEqualTo(working);
        assertThat(f.told).as("no line says another planner holds it").isEmpty();
    }

    @Test
    void aLandingOffersNoReaderForAnIssueItsRunNeverTook() {
        // Harm: a landing offers a reading of an issue another planner took, whose start then works
        // beside that planner's task.
        final Fixture f = new Fixture();
        final Offered build = waiting(f);
        final Run waits = Objects.requireNonNull(f.run.work("ST1"));
        // The take is gone from the record, as of a run that never took the issue.
        f.record.value =
                withRun(
                        f.record.value,
                        withOffers(
                                waits,
                                waits.offers().stream().map(o -> o.withClaim(null)).toList()));

        final List<Offered> readers = f.run.report("task", landed(build, "work/built")).tasks();

        assertThat(readers).as("no reader is offered").isEmpty();
        assertThat(Objects.requireNonNull(f.run.work("ST1")).issues().get("AA1").needsYou())
                .as("the issue asks the person")
                .isTrue();
        assertThat(f.told)
                .as("the line names that another planner holds the issue")
                .anyMatch(line -> line.contains("AA1") && line.contains("another planner"));
    }

    @Test
    void pointsReadAtThePlaceSendNoReworkForAnIssueItsRunNeverTook() {
        // Harm: points read at a run's place move an issue another planner took back to rework,
        // under that planner's work.
        final Fixture f = new Fixture();
        waiting(f);
        final Run waits = Objects.requireNonNull(f.run.work("ST1"));
        // The take is gone from the record, as of a run that never took the issue.
        f.record.value =
                withRun(
                        f.record.value,
                        withOffers(
                                waits,
                                waits.offers().stream().map(o -> o.withClaim(null)).toList()));
        final String before = f.store.board().issue("AA1").orElseThrow().state();
        final int saves = f.store.saves;

        final WorkRun.PlaceOutcome outcome =
                f.run.placeRead(
                        "ST1", "AA1", forwarded("task", answer(ReviewOpen.Decision.OPEN, 1, 0, 0)));

        assertThat(outcome).as("no rework is sent").isNotEqualTo(WorkRun.PlaceOutcome.REWORK);
        assertThat(List.of(f.store.board().issue("AA1").orElseThrow().state(), f.store.saves))
                .as("the issue is not moved")
                .isEqualTo(List.of(before, saves));
        assertThat(Objects.requireNonNull(f.run.work("ST1")).issues().get("AA1").needsYou())
                .as("the issue asks the person")
                .isTrue();
        assertThat(f.told)
                .as("the line names that another planner holds the issue")
                .anyMatch(line -> line.contains("AA1") && line.contains("another planner"));
    }
}
