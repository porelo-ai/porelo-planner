package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.fuin.porelo.planner.core.plan.Bounds;
import org.fuin.porelo.planner.core.plan.Inputs;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanList;
import org.fuin.porelo.planner.core.plan.PlanState;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Run;
import org.junit.jupiter.api.Test;

/** The tokens a plan's tasks used are named only where every task of it is counted. */
class PlanTokensTest {

    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    void aTaskOfThePlanThatRanWithNoRecordMakesTheTokensUnknownNeverZero() {
        // Harm: a plan whose task Porelo keeps no record of, pruned or never keyed, is shown as
        // having used none, or only its other tasks' tokens.
        final Run run = started();
        final String offer = run.offers().getFirst().id();

        assertThat(PlanList.tokensUsed(plan("ST1"), Map.of("ST1", in(run, "plan-1")), List.of()))
                .as("the task ran and no record names it")
                .isNull();
        assertThat(
                        PlanList.tokensUsed(
                                plan("ST1"),
                                Map.of("ST1", in(run, "plan-1")),
                                List.of(record("build-1", offer, 1_200L))))
                .as("its record counted")
                .isEqualTo(1_200L);
    }

    @Test
    void aStoryOfThePlanWhoseRunAnotherPlanReplacedMakesTheTokensUnknown() {
        // Harm: a plan of two stories, one since run again in another plan, is shown with the
        // tokens of its other story alone.
        final Run run = started();
        final String offer = run.offers().getFirst().id();

        assertThat(
                        PlanList.tokensUsed(
                                plan("ST1", "ST2"),
                                Map.of("ST1", in(run, "plan-2"), "ST2", in(run, "plan-1")),
                                List.of(record("build-1", offer, 1_200L))))
                .as("ST1's run now another plan's")
                .isNull();
    }

    /** ST1's run of the fixture with one offer whose task started. */
    private static Run started() {
        final WorkRunSupport.Fixture f = new WorkRunSupport.Fixture();
        final Offered offered = f.order().tasks().getFirst();
        f.run.report(
                "build-1", new Report(offered.offer(), Event.STARTED, "box", "workstation", null));
        final Run run = Objects.requireNonNull(f.run.work("ST1"), "run");
        assertThat(run.offers().getFirst().task()).as("the task started").isNotNull();
        return run;
    }

    /** The run as a run of the plan given. */
    private static Run in(final Run r, final String plan) {
        return new Run(
                r.id(),
                plan,
                r.story(),
                r.to(),
                r.mode(),
                r.comment(),
                r.coordinator(),
                r.readingRounds(),
                r.issueReadingRounds(),
                r.repositories(),
                r.since(),
                r.offers(),
                r.issues(),
                r.stopped(),
                r.halted(),
                r.pending(),
                r.places(),
                r.placeOffers(),
                r.heldBack());
    }

    /** A running plan {@code plan-1} of one issue of each story given. */
    private static Plan plan(final String... stories) {
        final List<Scope.Entry> entries = new java.util.ArrayList<>();
        for (final String story : stories) {
            entries.add(new Scope.Entry("I-" + story, story));
        }
        return new Plan(
                "plan-1",
                PlanState.RUNNING,
                1,
                T0,
                new Scope(entries),
                Bounds.of(T0.plus(Duration.ofHours(12)), 600_000_000L),
                Inputs.EMPTY,
                List.of(),
                Map.of(),
                Map.of(),
                List.of(),
                null);
    }

    private static TaskRecord record(final String task, final String offer, final long tokens) {
        return new TaskRecord(
                        task,
                        task,
                        "project",
                        null,
                        List.of("AA1"),
                        T0,
                        null,
                        null,
                        List.of(),
                        null,
                        null,
                        null,
                        offer)
                .withTokens(tokens);
    }
}
