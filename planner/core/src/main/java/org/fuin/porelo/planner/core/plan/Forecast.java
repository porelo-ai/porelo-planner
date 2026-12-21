package org.fuin.porelo.planner.core.plan;

import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * A story's forecast as last computed.
 *
 * @param endByEstimates the end its estimates give; the plan's end while none is known
 * @param endWithEveryIssueAtP80 the end with every issue at its 80th percentile, or null where that
 *     is not measured
 * @param reached the first time every issue stood in review or closed, or null
 * @param milestones the milestones reached, in the order reached
 */
public record Forecast(
        Instant endByEstimates,
        @Nullable Instant endWithEveryIssueAtP80,
        List<String> milestones,
        @Nullable Instant reached) {

    /**
     * A forecast without a recorded review time.
     *
     * @param endByEstimates the end its estimates give; the plan's end while none is known
     * @param endWithEveryIssueAtP80 the end with every issue at its 80th percentile, or null where
     *     that is not measured
     * @param milestones the milestones reached, in the order reached
     */
    public Forecast(
            final Instant endByEstimates,
            final @Nullable Instant endWithEveryIssueAtP80,
            final List<String> milestones) {
        this(endByEstimates, endWithEveryIssueAtP80, milestones, null);
    }

    /** The story joined the plan. */
    public static final String JOINED = "JOINED";

    /** A task of the story started. */
    public static final String TASK_STARTED = "TASK_STARTED";

    /** The story's work waits at a gate. */
    public static final String WORK_AT_GATE = "WORK_AT_GATE";

    /** The story's work landed. */
    public static final String WORK_LANDED = "WORK_LANDED";

    /** Every group of the story is built. */
    public static final String BUILT = "BUILT";

    /** Keeps the milestones. */
    public Forecast {
        milestones = List.copyOf(milestones);
    }

    /**
     * This forecast with a milestone reached, once.
     *
     * @param milestone the milestone
     * @return the forecast
     */
    public Forecast reached(final String milestone) {
        if (milestones.contains(milestone)) {
            return this;
        }
        final java.util.List<String> more = new java.util.ArrayList<>(milestones);
        more.add(milestone);
        return new Forecast(endByEstimates, endWithEveryIssueAtP80, more, reached);
    }
}
