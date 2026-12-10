package org.fuin.porelo.planner.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** The bound of one event's line, taken where the event is made. */
class PlanLineTest {

    // Prevents an event too long for the plan's log from being written into the work record,
    // where every later open of the project would stop on it.
    @Test
    void refusesAnEventThatCouldNotBeAppendedOnceNumbered() {
        final String fits = padded(0, PlanStore.MOST_EVENT - PlanStore.Line.NUMBER_ROOM);
        assertThat(new PlanStore.Line(0, fits).line())
                .as("an unnumbered event that fits with any revision")
                .isEqualTo(fits);
        assertThat(new PlanStore.Line(Long.MAX_VALUE, numbered(fits, Long.MAX_VALUE)).line())
                .as("the same event with the longest revision still fits the log")
                .hasSize(PlanStore.MOST_EVENT);
        assertThatThrownBy(
                        () ->
                                new PlanStore.Line(
                                        0,
                                        padded(
                                                0,
                                                PlanStore.MOST_EVENT
                                                        - PlanStore.Line.NUMBER_ROOM
                                                        + 1)))
                .as("one byte more could not be numbered")
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PlanStore.Line(1, padded(1, PlanStore.MOST_EVENT + 1)))
                .as("a numbered event over the log's bound")
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static String padded(final long revision, final int length) {
        final String head = "{\"revision\":" + revision + ",\"pad\":\"";
        return head + "x".repeat(length - head.length() - 2) + "\"}";
    }

    private static String numbered(final String line, final long revision) {
        return "{\"revision\":" + revision + "," + line.substring("{\"revision\":0,".length());
    }
}
