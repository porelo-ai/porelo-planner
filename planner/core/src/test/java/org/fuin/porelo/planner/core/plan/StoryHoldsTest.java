package org.fuin.porelo.planner.core.plan;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** A running plan holds its stories by its scope and by its runs, until it ends. */
class StoryHoldsTest {

    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    void aRunningPlanHoldsTheStoriesOfItsScopeBeforeTheirRunsAreOrdered() {
        // Harm: a plan whose orders a restart cut off loses its stories to another plan or a
        // Start.
        assertThat(StoryHolds.of(List.of(plan("plan-1", PlanState.RUNNING, "ST1")), empty()))
                .as("its scope's story")
                .containsExactlyEntriesOf(Map.of("ST1", "plan-1"));
    }

    @Test
    void aRunningPlanHoldsTheStoryOfItsRunOutsideItsScope() {
        // Harm: a story a running plan works through its run is taken by another plan.
        final Snapshot work = new Snapshot(1, Map.of("ST2@plan-1", run("plan-1", "ST2")));

        assertThat(StoryHolds.of(List.of(plan("plan-1", PlanState.RUNNING, "ST1")), work))
                .as("its scope's story and its run's")
                .containsExactlyInAnyOrderEntriesOf(Map.of("ST1", "plan-1", "ST2", "plan-1"));
    }

    @Test
    void anEndedPlanAndARunOfNoPlanHoldNothing() {
        // Harm: a story stays held by a plan the person ended, or by the person's own work.
        final Snapshot work =
                new Snapshot(
                        1, Map.of("ST1@plan-1", run("plan-1", "ST1"), "ST2", run(null, "ST2")));

        assertThat(StoryHolds.of(List.of(plan("plan-1", PlanState.ENDED, "ST1")), work))
                .as("nothing held")
                .isEmpty();
    }

    private static Snapshot empty() {
        return new Snapshot(1, Map.of());
    }

    private static Plan plan(final String id, final PlanState state, final String story) {
        return new Plan(
                id,
                state,
                1,
                T0,
                new Scope(List.of(new Scope.Entry("I-" + story, story))),
                new Bounds(T0.plus(Duration.ofHours(12)), 600_000_000L, Map.of(), Map.of()),
                Inputs.EMPTY,
                List.of(),
                Map.of(),
                Map.of(),
                List.of(),
                null);
    }

    private static Run run(final @Nullable String plan, final String story) {
        return new Run(
                java.util.UUID.randomUUID().toString(),
                plan,
                story,
                "Building",
                "AGENT",
                "",
                "START",
                2,
                List.of(),
                List.of(),
                T0.toString(),
                List.of(),
                Map.of(),
                false,
                false,
                null,
                Map.of(),
                List.of(),
                List.of());
    }
}
