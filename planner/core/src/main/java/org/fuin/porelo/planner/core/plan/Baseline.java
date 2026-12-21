package org.fuin.porelo.planner.core.plan;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * What the plan promised a story when it joined the running plan, frozen then.
 *
 * @param at when the story joined
 * @param end the plan bound when it joined
 * @param planned its first end by estimates, frozen once known
 * @param estimatedMinutes the whole estimate at joining, or null when incomplete
 */
public record Baseline(
        Instant at, Instant end, @Nullable Instant planned, @Nullable Double estimatedMinutes) {

    /**
     * A baseline whose first forecast has not been computed.
     *
     * @param at when the story joined
     * @param end the plan bound when it joined
     */
    public Baseline(final Instant at, final Instant end) {
        this(at, end, null, null);
    }
}
