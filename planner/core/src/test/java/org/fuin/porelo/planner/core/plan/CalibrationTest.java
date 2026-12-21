package org.fuin.porelo.planner.core.plan;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.junit.jupiter.api.Test;

/** Guards the throughput applied to later plans. */
class CalibrationTest {

    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");

    // Harm: forecasts ignore finished rounds and keep overstating their duration.
    @Test
    void threeFinishedStoriesThatReachedInAQuarterOfTheirPlannedSpanGiveAFactorOfAQuarter() {
        final Calibration measured = Calibration.from(List.of(result("one", 1, 1, null, 3)));
        assertThat(measured.factor()).as("the measured throughput").isEqualTo(0.25);
        assertThat(measured.source())
                .as("finished stories supply the factor")
                .isEqualTo(Calibration.Source.MEASURED);
        assertThat(measured.stories()).as("all three finished stories count").isEqualTo(3);
        assertThat(measured.plans()).as("the stories came from one plan").isEqualTo(1);
    }

    // Harm: a small sample changes forecasts before enough stories finished.
    @Test
    void fewerThanTheLeastFinishedStoriesGiveNone() {
        assertThat(Calibration.from(List.of(result("one", 1, 1, null, 2))))
                .as("fewer than three stories leave estimates unchanged")
                .isEqualTo(new Calibration(1, 2, 1, Calibration.Source.NONE));
    }

    // Harm: short analysis rounds bias the throughput of ordinary work.
    @Test
    void aTemporaryAnalysisPlanIsNotCounted() {
        final PlanResult ordinary = Objects.requireNonNull(PlanResult.of(ended("one", null)));
        final PlanResult analysis =
                Objects.requireNonNull(PlanResult.of(ended("analysis", "target")));
        assertThat(Calibration.from(List.of(ordinary)).source())
                .as("the same plan without analysisOf is measured")
                .isEqualTo(Calibration.Source.MEASURED);
        assertThat(analysis.kind())
                .as("the hand-written analysisOf start marks its result")
                .isEqualTo(PlanResult.Kind.TEMPORARY_ANALYSIS);
        assertThat(Calibration.from(List.of(analysis)))
                .as("the analysis plan's result is not counted")
                .isEqualTo(Calibration.NONE);
    }

    // Harm: a second review after rework moves the first reached end, so a reworked story reads
    // as slower than it first came to review.
    @Test
    void aSecondReviewReachedKeepsTheFirstReachedTime() {
        final Plan plan = ended("one", null);
        final Plan again =
                Objects.requireNonNull(
                        PlanFold.apply(
                                plan,
                                new PlanEvent(
                                        plan.revision() + 1,
                                        START.plusSeconds(3600),
                                        EventKind.REVIEW_REACHED,
                                        Maker.PLANNER,
                                        PlanReasons.REVIEW_REACHED,
                                        null,
                                        "story-0",
                                        Map.of())));
        assertThat(again.forecasts().get("story-0").reached())
                .as("the first review time stands")
                .isEqualTo(START.plusSeconds(1800));
    }

    /**
     * A plan of three stories, each planned to end two hours after the start and reached in review
     * after half an hour, ended by time; its start holds analysisOf when one is given.
     */
    private static Plan ended(
            final String id, final @org.jspecify.annotations.Nullable String analysis) {
        final List<Scope.Entry> entries =
                java.util.stream.IntStream.range(0, 3)
                        .mapToObj(index -> new Scope.Entry("issue-" + index, "story-" + index))
                        .toList();
        final Map<String, String> change =
                new java.util.HashMap<>(
                        Map.of(
                                "end",
                                START.plusSeconds(14400).toString(),
                                "tokens",
                                "1",
                                PlanFold.SCOPE,
                                PlanFold.scope(new Scope(entries))));
        if (analysis != null) {
            change.put(PlanFold.ANALYSIS_OF, analysis);
        }
        final List<PlanEvent> events = new java.util.ArrayList<>();
        events.add(
                new PlanEvent(
                        1,
                        START,
                        EventKind.PLAN_STARTED,
                        Maker.PLANNER,
                        PlanReasons.RELEASED,
                        null,
                        id,
                        change));
        for (int index = 0; index < entries.size(); index++) {
            final String story = "story-" + index;
            events.add(
                    new PlanEvent(
                            events.size() + 1,
                            START,
                            EventKind.PLACED,
                            Maker.PLANNER,
                            PlanReasons.ENDS_MOVED,
                            null,
                            story,
                            Map.of(
                                    PlanFold.END_BY_ESTIMATES,
                                    START.plusSeconds(7200).toString(),
                                    PlanFold.ESTIMATED_MINUTES,
                                    "120")));
            events.add(
                    new PlanEvent(
                            events.size() + 1,
                            START.plusSeconds(1800),
                            EventKind.REVIEW_REACHED,
                            Maker.PLANNER,
                            PlanReasons.REVIEW_REACHED,
                            null,
                            story,
                            Map.of()));
        }
        events.add(
                new PlanEvent(
                        events.size() + 1,
                        START.plusSeconds(3600),
                        EventKind.PLAN_ENDED,
                        Maker.PLANNER,
                        PlanReasons.ENDED_TIME,
                        null,
                        id,
                        Map.of()));
        @org.jspecify.annotations.Nullable Plan plan = null;
        for (final PlanEvent event : events) {
            plan = PlanFold.apply(plan, event);
        }
        return Objects.requireNonNull(plan);
    }

    // Harm: an incompatible duration model contaminates the current model.
    @Test
    void anotherModelVersionIsNotCounted() {
        assertThat(Calibration.from(List.of(result("old", 2, 1, null, 3))))
                .as("only the current model supplies samples")
                .isEqualTo(Calibration.NONE);
    }

    // Harm: a round already calibrated swings the next factor back toward one.
    @Test
    void theFactorUsedByTheMeasuredPlanIsIncluded() {
        final PlanResult prior = result("one", 1, 0.25, null, 3);
        final List<PlanResult.Item> items =
                prior.items().stream()
                        .map(
                                item ->
                                        new PlanResult.Item(
                                                item.id(),
                                                START,
                                                START.plusSeconds(1800),
                                                START.plusSeconds(1800),
                                                120.0))
                        .toList();
        final PlanResult calibrated =
                new PlanResult(
                        prior.id(),
                        prior.start(),
                        prior.end(),
                        prior.reason(),
                        prior.modelVersion(),
                        prior.factor(),
                        prior.kind(),
                        items);
        assertThat(Calibration.from(List.of(calibrated)).factor())
                .as("equal reached and planned spans preserve the prior factor")
                .isEqualTo(0.25);
    }

    // Harm: a damaged or incomplete span contaminates the factor or causes nonfinite forecasts.
    @Test
    void incompleteZeroAndNegativeSpansSupplyNoSampleAndOutliersAreBounded() {
        final PlanResult base = result("one", 1, 1, null, 3);
        final List<PlanResult.Item> bad =
                List.of(
                        new PlanResult.Item("missing", START, null, START.plusSeconds(60), null),
                        new PlanResult.Item("zero", START, START, START.plusSeconds(60), null),
                        new PlanResult.Item(
                                "negative",
                                START,
                                START.plusSeconds(60),
                                START.minusSeconds(1),
                                null));
        final PlanResult invalid =
                new PlanResult(
                        base.id(),
                        base.start(),
                        base.end(),
                        base.reason(),
                        base.modelVersion(),
                        base.factor(),
                        base.kind(),
                        bad);
        assertThat(Calibration.from(List.of(invalid)))
                .as("unusable spans never become measurements")
                .isEqualTo(Calibration.NONE);
        for (final double factor : List.of(0.001, 1000.0)) {
            final PlanResult outlier =
                    new PlanResult(
                            base.id(),
                            base.start(),
                            base.end(),
                            base.reason(),
                            base.modelVersion(),
                            factor,
                            base.kind(),
                            base.items());
            assertThat(Calibration.from(List.of(outlier)).factor())
                    .as("the fixed guard bounds a finite outlier")
                    .isEqualTo(factor < 1 ? 0.1 : 10.0);
        }
    }

    // Harm: one very slow round dominates all the ordinary recorded throughput.
    @Test
    void theMedianOfDummyRoundRecordsPredictsWithinAQuarterHour() {
        final PlanResult base = result("one", 1, 1, null, 3);
        final List<PlanResult.Item> items =
                List.of(
                        new PlanResult.Item(
                                "one",
                                START,
                                START.plusSeconds(7200),
                                START.plusSeconds(1500),
                                120.0),
                        new PlanResult.Item(
                                "two",
                                START,
                                START.plusSeconds(7200),
                                START.plusSeconds(1800),
                                120.0),
                        new PlanResult.Item(
                                "three",
                                START,
                                START.plusSeconds(7200),
                                START.plusSeconds(2100),
                                120.0),
                        new PlanResult.Item(
                                "outlier",
                                START,
                                START.plusSeconds(7200),
                                START.plusSeconds(72000),
                                120.0));
        final PlanResult dummy =
                new PlanResult(
                        base.id(),
                        base.start(),
                        base.end(),
                        base.reason(),
                        base.modelVersion(),
                        1,
                        base.kind(),
                        items);
        final Calibration measured = Calibration.from(List.of(dummy));
        assertThat(measured.factor())
                .as("the middle two ratios give a factor near a quarter")
                .isBetween(0.2, 0.3);
        for (final PlanResult.Item item : items.subList(0, 3)) {
            final double predictedSeconds = 7200 * measured.factor();
            final double reachedSeconds =
                    java.time.Duration.between(
                                    START, java.util.Objects.requireNonNull(item.reached()))
                            .toSeconds();
            assertThat(Math.abs(predictedSeconds - reachedSeconds))
                    .as("the dummy's ordinary reached end is within fifteen minutes")
                    .isLessThanOrEqualTo(900);
        }
    }

    private static PlanResult result(
            final String id,
            final int model,
            final double factor,
            final @org.jspecify.annotations.Nullable String analysis,
            final int stories) {
        final Map<String, String> change =
                new java.util.HashMap<>(
                        Map.of(
                                "story",
                                "story",
                                "issues",
                                "issue",
                                "end",
                                START.plusSeconds(7200).toString(),
                                "tokens",
                                "1"));
        if (analysis != null) {
            change.put(PlanFold.ANALYSIS_OF, analysis);
        }
        final Plan started =
                Objects.requireNonNull(
                        PlanFold.apply(
                                null,
                                new PlanEvent(
                                        1,
                                        START,
                                        EventKind.PLAN_STARTED,
                                        Maker.PLANNER,
                                        PlanReasons.STARTED_WORK,
                                        null,
                                        id,
                                        change)));
        final List<PlanResult.Item> items =
                java.util.stream.IntStream.range(0, stories)
                        .mapToObj(
                                index ->
                                        new PlanResult.Item(
                                                "story-" + index,
                                                START,
                                                START.plusSeconds(7200),
                                                START.plusSeconds(1800),
                                                120.0))
                        .toList();
        return new PlanResult(
                id,
                START,
                START.plusSeconds(1800),
                PlanReasons.ENDED_REVIEWED,
                model,
                factor,
                started.analysisOf() == null
                        ? PlanResult.Kind.ORDINARY
                        : PlanResult.Kind.TEMPORARY_ANALYSIS,
                items);
    }
}
