package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.fuin.porelo.wire.LimitFactors;
import org.junit.jupiter.api.Test;

/** The limit factors a test run is given through the build's property. */
class TestLimitsTest {

    @Test
    void aBlankValueIsTheDefaultAndAFactorStretchesTheMachinesLimits() {
        // Harm: an empty property read as some other factor, so a laptop's run asserts limits the
        // planner never keeps, or a box's factor dropped, so a loaded box fails a healthy move.
        assertThat(TestLimits.of("")).isEqualTo(LimitFactors.DEFAULT);
        assertThat(TestLimits.of("  ")).isEqualTo(LimitFactors.DEFAULT);
        assertThat(TestLimits.of("machines=3").machines(Duration.ofSeconds(2)))
                .isEqualTo(Duration.ofSeconds(6));
    }

    @Test
    void anUnreadableValueFailsLoudInsteadOfFallingBackToTheDefault() {
        // Harm: a mistyped factor silently runs with the default, so the run's limits are not the
        // ones its machine was given.
        assertThatThrownBy(() -> TestLimits.of("machines=x"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
