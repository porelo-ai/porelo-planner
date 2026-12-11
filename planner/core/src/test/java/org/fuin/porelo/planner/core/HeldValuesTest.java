package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.fuin.porelo.planner.core.HeldValues.Verdict;
import org.junit.jupiter.api.Test;

/** Whether a value a held save would write is the board's already, or one the item has passed. */
class HeldValuesTest {

    private static final List<String> ORDER = List.of("Ready", "Implementing", "Review", "Done");

    @Test
    void aValueTheBoardHoldsSettles() {
        // Harm: a save whose value the tracker holds stays in Needs you for the person to clear.
        assertThat(HeldValues.of(ORDER, "Review", "Review", true)).isEqualTo(Verdict.SETTLED);
        assertThat(HeldValues.of(List.of(), "M", "M", true)).isEqualTo(Verdict.SETTLED);
    }

    @Test
    void anIssueStateTheIssueHasPassedIsPassed() {
        // Harm: a resend sets an issue the work carried on back to the state saved before.
        assertThat(HeldValues.of(ORDER, "Implementing", "Review", true)).isEqualTo(Verdict.PASSED);
    }

    @Test
    void aStateTheItemStandsBeforeStaysOpen() {
        // Harm: a deliberate move back, or a save not written yet, taken as written and lost.
        assertThat(HeldValues.of(ORDER, "Review", "Implementing", true)).isEqualTo(Verdict.OPEN);
    }

    @Test
    void anUnknownOrUnreadValueStaysOpen() {
        // Harm: a save dropped on a guess, so the person's change never reaches the tracker.
        assertThat(HeldValues.of(ORDER, "Implementing", "Elsewhere", true))
                .as("a state outside the workflow")
                .isEqualTo(Verdict.OPEN);
        assertThat(HeldValues.of(ORDER, "Somewhere", "Review", true))
                .as("a saved state outside the workflow")
                .isEqualTo(Verdict.OPEN);
        assertThat(HeldValues.of(ORDER, "Review", "Review", false))
                .as("a value not read")
                .isEqualTo(Verdict.OPEN);
        assertThat(HeldValues.of(List.of(), "Implementing", "Review", true))
                .as("a field without an order, such as a story's state or a size")
                .isEqualTo(Verdict.OPEN);
    }

    @Test
    void anEmptiedValueSettlesOnlyWhereTheBoardReadNone() {
        // Harm: a cleared worker taken as written while the item still has one.
        assertThat(HeldValues.of(List.of(), null, null, true)).isEqualTo(Verdict.SETTLED);
        assertThat(HeldValues.of(List.of(), "", null, true)).isEqualTo(Verdict.SETTLED);
        assertThat(HeldValues.of(List.of(), null, "AGENT", true)).isEqualTo(Verdict.OPEN);
        assertThat(HeldValues.of(List.of(), null, null, false)).isEqualTo(Verdict.OPEN);
    }
}
