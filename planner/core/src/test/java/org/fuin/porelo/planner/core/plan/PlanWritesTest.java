package org.fuin.porelo.planner.core.plan;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.junit.jupiter.api.Test;

/** A run that starts its plan writes the start as the scope's owner it is. */
class PlanWritesTest {

    private static final Instant T0 = Instant.parse("2026-01-01T09:00:00Z");

    /** The calibration the project's results give now. */
    private Calibration current = Calibration.NONE;

    private final PlanWrites writes =
            new PlanWrites(
                    new PlanSetup(
                            new PlanCodec() {
                                @Override
                                public String line(final PlanEvent event) {
                                    throw new AssertionError("no line is written");
                                }

                                @Override
                                public PlanEvent event(final String line) {
                                    throw new AssertionError("no line is read");
                                }

                                @Override
                                public byte[] file(final PlanFile file) {
                                    throw new AssertionError("no file is written");
                                }

                                @Override
                                public int size(final PlanVariant variant) {
                                    throw new AssertionError("no variant is measured");
                                }

                                @Override
                                public PlanFile file(final byte[] bytes) {
                                    throw new AssertionError("no file is read");
                                }
                            },
                            new PlanPlacements() {
                                @Override
                                public Calibration calibration() {
                                    return current;
                                }

                                @Override
                                public PlanPlacements.Schedule place(
                                        final Plan plan,
                                        final Snapshot work,
                                        final String host,
                                        final Instant now) {
                                    return new PlanPlacements.Schedule(List.of(), Map.of(), true);
                                }
                            },
                            work -> Maker.PERSON,
                            () -> PlanRules.DEFAULT,
                            () -> "plan-1",
                            told -> {},
                            "host-1"));

    @Test
    void aRunOfAnIssueOfNoStoryStartsItsPlanHoldingTheIssueAsOneOfNoStory() {
        // Harm: an issue of no story started alone is held as a story of the same id, so the
        // plan's answer names it as a story and weighs it by no priority.
        final Map<String, List<PlanEvent>> events = start(run("NN1", "NN1"));

        final PlanEvent started = events.get("plan-1").getFirst();
        assertThat(started.kind()).as("the plan's start").isEqualTo(EventKind.PLAN_STARTED);
        assertThat(started.change().get(PlanFold.ALONE)).as("held alone").isEqualTo("true");
        final Plan plan =
                java.util.Objects.requireNonNull(PlanFold.apply(null, started.withRevision(1)));
        assertThat(plan.scope().noStory("NN1")).as("an issue of no story").isTrue();
    }

    @Test
    void aPlanEndedInReviewKeepsItsPinRaiseAndForgeBuildPlacedAsItsTasksGoOn() {
        // Harm: a plan that ends once its issues stand in review drops the forge Build and the pin
        // raise still to come, so nobody sees the work its tasks still do.
        Plan plan =
                java.util.Objects.requireNonNull(
                        PlanFold.apply(
                                null,
                                start(run("S1", "A1")).get("plan-1").getFirst().withRevision(1)));
        final Placement forge = step("S1:A1@FORGE_BUILD", "FORGE_BUILD", 1, "S1:A1@PUSH");
        final Placement raise = step("S1:A1@PIN_RAISE", "PIN_RAISE", 2, "S1:A1@FORGE_BUILD");
        long revision = 2;
        for (final PlanEvent event :
                PlanWrites.placements(
                        plan,
                        new PlanPlacements.Schedule(List.of(forge, raise), Map.of(), true),
                        0,
                        T0)) {
            plan =
                    java.util.Objects.requireNonNull(
                            PlanFold.apply(plan, event.withRevision(revision++)));
        }

        final Plan ended =
                java.util.Objects.requireNonNull(
                        PlanFold.apply(
                                plan,
                                new PlanEvent(
                                        revision,
                                        T0.plusSeconds(60),
                                        EventKind.PLAN_ENDED,
                                        Maker.PLANNER,
                                        PlanReasons.ENDED_REVIEWED,
                                        null,
                                        plan.id(),
                                        Map.of())));

        assertThat(ended.state()).as("ended by its review").isEqualTo(PlanState.ENDED);
        assertThat(ended.placements())
                .as("the steps after the push stay placed, each of its kind under its issue")
                .extracting(Placement::group, Placement::kind, Placement::parent)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(
                                "S1:A1@FORGE_BUILD", "FORGE_BUILD", "S1:A1"),
                        org.assertj.core.groups.Tuple.tuple(
                                "S1:A1@PIN_RAISE", "PIN_RAISE", "S1:A1"));
    }

    private static Placement step(
            final String group, final String kind, final int order, final String needs) {
        return new Placement(
                group,
                "alpha",
                null,
                "alpha",
                kind,
                order,
                PlanReasons.BLOCKED_BY,
                false,
                T0.plusSeconds(600L * order),
                T0.plusSeconds(600L * order + 600),
                "S1:A1",
                null,
                List.of(needs),
                false,
                false);
    }

    @Test
    void aRunOfAStoryStartsItsPlanHoldingItsIssuesInTheStory() {
        // Harm: a story's run is taken for an issue of no story and its issues lose their story.
        final PlanEvent started = start(run("ST1", "AA1")).get("plan-1").getFirst();

        assertThat(started.change())
                .as("no mark of an issue alone")
                .doesNotContainKey(PlanFold.ALONE);
        final Plan plan =
                java.util.Objects.requireNonNull(PlanFold.apply(null, started.withRevision(1)));
        assertThat(plan.scope().storyOf("AA1")).as("its story").isEqualTo("ST1");
    }

    @Test
    void anOrderIntoAReleasedPlanNamesTheIssuesThatWaitInItsRunToo() {
        // Harm: the plan's events leave out the issues that wait, so nobody reads that they were
        // ordered.
        final Plan plan =
                java.util.Objects.requireNonNull(
                        PlanFold.apply(
                                null,
                                start(run("ST1", "AA2")).get("plan-1").getFirst().withRevision(1)));

        final PlanEvent ordered =
                events(Map.of("plan-1", plan), run("ST2", "BB2", "BB3", "BB1"))
                        .get("plan-1")
                        .getFirst();

        assertThat(ordered.kind()).isEqualTo(EventKind.RUN_ORDERED);
        assertThat(ordered.change()).containsEntry("issues", "BB1,BB2,BB3");
    }

    // Harm: a first promise within one minute of the plan bound is never frozen.
    @Test
    void theFirstForecastIsKeptEvenWithoutAMovedGroupOrAMinuteOfDifference() {
        final Plan initial =
                java.util.Objects.requireNonNull(
                        PlanFold.apply(
                                null,
                                start(run("ST1", "AA1")).get("plan-1").getFirst().withRevision(1)));
        final Instant first = initial.bounds().end().minusSeconds(30);
        final List<PlanEvent> events =
                PlanWrites.placements(
                        initial,
                        new PlanPlacements.Schedule(
                                List.of(),
                                Map.of("ST1", new PlanPlacements.Ends(first, null)),
                                true,
                                Map.of("ST1", 120.0),
                                Map.of()),
                        0,
                        T0);
        assertThat(events)
                .as("the first end is recorded despite normal movement suppression")
                .hasSize(1);
        final Plan frozen =
                java.util.Objects.requireNonNull(
                        PlanFold.apply(initial, events.getFirst().withRevision(2)));
        final Plan later =
                java.util.Objects.requireNonNull(
                        PlanFold.apply(
                                frozen,
                                new PlanEvent(
                                        3,
                                        T0.plusSeconds(60),
                                        EventKind.PLACED,
                                        Maker.PLANNER,
                                        PlanReasons.ENDS_MOVED,
                                        null,
                                        "ST1",
                                        Map.of(
                                                PlanFold.END_BY_ESTIMATES,
                                                first.plusSeconds(3600).toString()))));
        assertThat(later.baselines().get("ST1").planned())
                .as("later forecasts cannot rewrite the original promise")
                .isEqualTo(first);
        assertThat(later.baselines().get("ST1").estimatedMinutes())
                .as("the joining estimate is retained with that promise")
                .isEqualTo(120.0);
    }

    // Harm: a new plan places by the uncalibrated estimates although earlier rounds were measured,
    // or a running plan's factor moves when another plan ends.
    @Test
    void aRunThatStartsItsPlanFreezesTheCalibrationMeasuredThen() {
        final Calibration measured = new Calibration(0.25, 3, 2, Calibration.Source.MEASURED);
        current = measured;
        final Plan plan =
                java.util.Objects.requireNonNull(
                        PlanFold.apply(
                                null,
                                start(run("ST1", "AA1")).get("plan-1").getFirst().withRevision(1)));
        current = Calibration.NONE;

        assertThat(plan.calibration())
                .as("the plan keeps the calibration of its start")
                .isEqualTo(measured);
        assertThat(plan.analysisOf()).as("a run's own plan is ordinary work").isNull();
    }

    private Map<String, List<PlanEvent>> start(final Run run) {
        return events(Map.of(), run);
    }

    private Map<String, List<PlanEvent>> events(final Map<String, Plan> plans, final Run run) {
        return writes.events(
                plans,
                new Snapshot(1, Map.of(), Map.of(), Map.of()),
                new Snapshot(2, Map.of(run.story(), run)),
                Maker.PERSON,
                id -> T0,
                false,
                Map.of());
    }

    /** A run of a story or of an issue of no story, of the plan {@code plan-1}. */
    private static Run run(final String story, final String issue, final String... heldBack) {
        return new Run(
                "run-" + story,
                "plan-1",
                story,
                "Building",
                "AGENT",
                "",
                "coordinator",
                3,
                List.of(),
                List.of(),
                T0.toString(),
                List.of(),
                Map.of(issue, NextStep.Progress.start(3)),
                false,
                false,
                null,
                Map.of(),
                List.of(),
                List.of(heldBack));
    }
}
