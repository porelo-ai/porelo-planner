package org.fuin.porelo.planner.core.plan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import java.util.Objects;
import org.junit.jupiter.api.Test;

/** An issue's field Plan is read as the host id and the plan id it names, or as no plan. */
class PlanMarkTest {

    @Test
    void aFieldOfHostAndPlanIsReadAndWrittenBackAsTheSameText() {
        // Harm: a release writes a text its own read takes for another plan, or for none, so its
        // own issues are never started.
        final PlanMark mark = Objects.requireNonNull(PlanMark.of("host-1/plan-7"));
        assertThat(mark).isEqualTo(new PlanMark("host-1", "plan-7"));
        assertThat(mark.text()).isEqualTo("host-1/plan-7");
        assertThat(PlanMark.of(mark.text())).isEqualTo(mark);
        assertThat(PlanMark.of("  host-1/plan-7\n"))
                .as("blanks at the ends, as a person may leave them")
                .isEqualTo(mark);
    }

    @Test
    void anEmptyOrMalformedFieldNamesNoPlan() {
        // Harm: a text no planner wrote is taken as a plan's, or a blank field as one that holds
        // the issue.
        for (final String text :
                Arrays.asList(
                        null,
                        "",
                        "   ",
                        "host-1",
                        "host-1/plan-7/x",
                        "/plan-7",
                        "host-1/",
                        " / ",
                        "host-1 /plan-7",
                        "host-1/ plan-7")) {
            assertThat(PlanMark.of(text)).as("%s", text).isNull();
        }
    }

    @Test
    void itNamesOnlyItsOwnHostAndPlan() {
        // Harm: a plan starts an issue another plan, or another planner's plan, holds.
        final PlanMark mark = new PlanMark("host-1", "plan-7");
        assertThat(mark.names("host-1", "plan-7")).isTrue();
        assertThat(mark.names("host-1", "plan-8")).as("another plan").isFalse();
        assertThat(mark.names("host-2", "plan-7")).as("another host").isFalse();
    }

    @Test
    void aMarkThatWouldReadBackAsAnotherIsRefused() {
        // Harm: a plan id holding the separator is written and read back as another mark.
        assertThatThrownBy(() -> new PlanMark("host-1", "a/b"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PlanMark(" ", "plan-7"))
                .isInstanceOf(IllegalArgumentException.class);
        // Harm: a padded part is written, read back stripped, and names another plan than its own.
        assertThatThrownBy(() -> new PlanMark(" host-1", "plan-7"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PlanMark("host-1", "plan-7 "))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
