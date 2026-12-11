package org.fuin.porelo.planner.core.plan;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** A preview names what moved against the running plan and the chain that decides its end. */
class PlanPreviewTest {

    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

    private static @Nullable Instant at(final @Nullable Integer minutes) {
        return minutes == null ? null : T0.plus(Duration.ofMinutes(minutes));
    }

    private static Placement placed(
            final String group,
            final String lane,
            final int order,
            final @Nullable Integer start,
            final @Nullable Integer end) {
        return new Placement(
                group,
                lane,
                Placement.GROUP,
                order,
                PlanReasons.ENDED_BY_PERSON,
                false,
                at(start),
                at(end));
    }

    private static Placement flagged(
            final String group,
            final String lane,
            final int order,
            final @Nullable Integer start,
            final @Nullable Integer end,
            final boolean critical) {
        return new Placement(
                group,
                lane,
                Placement.GROUP,
                order,
                PlanReasons.ENDED_BY_PERSON,
                false,
                at(start),
                at(end),
                null,
                null,
                List.of(),
                critical);
    }

    @Test
    void theCriticalPathIsTheGroupsThePlacementsFlagInTheOrderTheyEnd() {
        // Harm: the answer's critical path names other groups than the placements it answers
        // flag, as where a group waited for a free place under the WIP limit rather than for the
        // group that ended as it started.
        final List<Placement> placements =
                List.of(
                        flagged("ST2:beta", "beta", 1, 90, 150, true),
                        flagged("ST1:alpha", "alpha", 2, 0, 60, true),
                        flagged("ST1:beta", "beta", 3, 0, 30, false),
                        flagged("ST2:alpha", "alpha", 4, 70, 90, true),
                        flagged("ST3:gamma", "gamma", 5, 0, 20, false),
                        flagged("ST4:gamma", "gamma", 6, null, null, false));

        assertThat(PlanPreview.critical(placements))
                .as("the flagged groups, from the one ending first to the one ending last")
                .containsExactly("ST1:alpha", "ST2:alpha", "ST2:beta");
    }

    @Test
    void aGroupWhoseLaneOrTimesChangedHasMovedAndOneNewOrUnchangedHasNot() {
        // Harm: a caller acts on groups the inputs leave where they stand, or misses one they move.
        final List<Placement> before =
                List.of(
                        placed("ST1:alpha", "alpha", 1, 0, 60),
                        placed("ST1:beta", "beta", 2, 0, 30),
                        placed("ST2:alpha", "alpha", 3, 60, 90));
        final List<Placement> after =
                List.of(
                        placed("ST2:alpha", "alpha", 1, 0, 30),
                        placed("ST1:alpha", "alpha", 2, 30, 90),
                        placed("ST1:beta", "beta", 3, 0, 30),
                        placed("ST3:alpha", "alpha", 4, 90, 120));

        assertThat(PlanPreview.moved(before, after))
                .as("the groups moved, in the preview's order")
                .extracting(PlanPreview.Moved::group)
                .containsExactly("ST2:alpha", "ST1:alpha");
        assertThat(PlanPreview.moved(before, after).getFirst())
                .as("where it stood and where it stands")
                .satisfies(
                        moved -> {
                            assertThat(moved.from().start()).as("from").isEqualTo(at(60));
                            assertThat(moved.to().start()).as("to").isEqualTo(at(0));
                        });
    }
}
