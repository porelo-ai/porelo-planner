package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.RefusedStarts;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** Each refused start of a plan's issue is counted once, until one of its starts succeeds. */
class RefusedStartsTest extends WorkRunSupport {

    private final Fixture f = new Fixture();

    @Test
    void aRefusalIsCountedOnceHoweverOftenItIsReportedOrTheRunIsWritten() {
        // Harm: one refusal, seen by many passes, is taken as many, and the deputy never retries.
        final Offered build = planned("plan-a");
        f.run.report("task", refused(build.offer(), "UnknownForge", "echo marker"));
        f.run.report("task", refused(build.offer(), "UnknownForge", "echo marker"));
        f.run.stop("ST1");

        assertThat(f.record.value.refusedStarts())
                .isEqualTo(Map.of("AA1", new RefusedStarts("plan-a", 1)));
    }

    @Test
    void aSecondTryRefusedIsTheSecondAndAStartThatSucceedsClearsTheCount() {
        // Harm: a start refused for ever is never told, or an old refusal is held against a task
        // that started.
        final Offered build = planned("plan-a");
        f.run.report("task", refused(build.offer(), "UnknownForge", "echo marker"));
        triedAgain();
        f.run.report("task", refused(build.offer(), "UnknownForge", "echo marker"));
        assertThat(f.record.value.refusedStarts())
                .as("two tries")
                .isEqualTo(Map.of("AA1", new RefusedStarts("plan-a", 2)));

        triedAgain();
        f.start(build);
        assertThat(f.record.value.refusedStarts()).as("started").isEmpty();
    }

    @Test
    void whatPoreloDidNotRefuseIsNotCountedAndARealRefusalAfterItIs() {
        // Harm: a start nobody knows the end of uses up a retry, so the deputy is told the starts
        // are refused at the first real refusal.
        final Offered build = planned("plan-a");
        for (final String none : List.of("StartUnknown", "NotStartedByPlanner")) {
            f.run.report("task", refused(build.offer(), none, "echo marker"));
            assertThat(f.record.value.refusedStarts()).as(none).isEmpty();
            triedAgain();
        }
        f.run.report("task", refused(build.offer(), "UnknownForge", "echo marker"));
        assertThat(f.record.value.refusedStarts())
                .isEqualTo(Map.of("AA1", new RefusedStarts("plan-a", 1)));
    }

    @Test
    void aRefusalInAnotherPlanBeginsAnewAndOneOfNoPlanIsNotCounted() {
        // Harm: a plan's first refusal is told as its last, for what happened in an ended one.
        final Offered build = planned("plan-a");
        f.record.value =
                f.record.value.withRefusedStarts(Map.of("AA1", new RefusedStarts("plan-z", 3)));
        f.run.report("task", refused(build.offer(), "UnknownForge", "echo marker"));
        assertThat(f.record.value.refusedStarts())
                .isEqualTo(Map.of("AA1", new RefusedStarts("plan-a", 1)));

        final Fixture none = new Fixture();
        final Offered alone = none.order().tasks().getFirst();
        none.run.report("task", refused(alone.offer(), "UnknownForge", "echo marker"));
        assertThat(none.record.value.refusedStarts()).as("in no plan").isEmpty();
    }

    /** The first building offer of the fixture's story, its run named the plan's. */
    private Offered planned(final String plan) {
        final Offered build = f.order().tasks().getFirst();
        final Snapshot work = f.record.value;
        final Run run = work.runs().values().iterator().next();
        f.record.value =
                work.withRuns(
                        work.generation(),
                        Map.of("ST1@" + plan, with(run, plan, run.offers(), run.issues())));
        return build;
    }

    /** The refusal and the ask it raised taken away, as a new try of the start leaves them. */
    private void triedAgain() {
        final Snapshot work = f.record.value;
        final Map.Entry<String, Run> entry = work.runs().entrySet().iterator().next();
        final Run run = entry.getValue();
        final List<Offer> offers =
                run.offers().stream().map(o -> o.startRefusal() == null ? o : untried(o)).toList();
        final Run again = with(run, run.plan(), offers, Map.of("AA1", NextStep.Progress.start(1)));
        f.record.value = work.withRuns(work.generation(), Map.of(entry.getKey(), again));
    }

    private static Offer untried(final Offer o) {
        return new Offer(
                o.id(),
                o.arguments(),
                o.binding(),
                o.status(),
                o.task(),
                o.containerId(),
                o.machine(),
                o.since(),
                o.ended(),
                o.fingerprint(),
                o.following(),
                o.deferred(),
                o.refusal(),
                o.reviewAnyway(),
                o.reworkComment(),
                o.rework(),
                null,
                null,
                o.judged());
    }

    private static Run with(
            final Run run,
            final @Nullable String plan,
            final List<Offer> offers,
            final Map<String, NextStep.Progress> issues) {
        return new Run(
                run.id(),
                plan,
                run.story(),
                run.to(),
                run.mode(),
                run.comment(),
                run.coordinator(),
                run.readingRounds(),
                run.issueReadingRounds(),
                run.repositories(),
                run.since(),
                offers,
                issues,
                run.stopped(),
                run.halted(),
                run.pending(),
                run.places(),
                run.placeOffers(),
                run.heldBack());
    }
}
