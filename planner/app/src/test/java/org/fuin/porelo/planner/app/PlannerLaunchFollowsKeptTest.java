package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** Which planners end themselves when the kept limits line changes. */
class PlannerLaunchFollowsKeptTest {

    // Harm: a planner given its limits on the command line ends for a line it never runs on, in a
    // loop, or the mock mode ends for a line of the real planner.
    @Test
    void onlyAPlannerWithNeitherACommandLinesLimitsNorTheMockModeFollowsTheKeptLine() {
        assertThat(PlannerApplication.Launch.of().followsKept())
                .as("a plain start runs on the kept line")
                .isTrue();
        assertThat(PlannerApplication.Launch.of("--limits", "services=3.0").followsKept())
                .as("the command line's limits are its own")
                .isFalse();
        assertThat(PlannerApplication.Launch.of("--mock").followsKept())
                .as("the mock mode keeps no line")
                .isFalse();
    }
}
