package org.fuin.porelo.planner.core.plan;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.jspecify.annotations.Nullable;

/** Places a plan's groups and forecasts its stories' ends. */
@FunctionalInterface
public interface PlanPlacements {

    /**
     * The calibration a new plan would freeze now.
     *
     * @return the project's current calibration
     */
    default Calibration calibration() {
        return Calibration.NONE;
    }

    /**
     * The groups' placements and the stories' ends, as at a time.
     *
     * @param plan the plan
     * @param work the work record as it is written
     * @param host this planner's host id, which with the plan's id names the issues it may start
     * @param now the time the placements are computed for; nothing else reads a clock
     * @return the schedule
     */
    Schedule place(Plan plan, Snapshot work, String host, Instant now);

    /**
     * The same over a board given, so that what else is judged on that board agrees with the
     * placements; a placer that reads no board places as {@link #place} does.
     *
     * @param board the board
     * @param plan the plan; a draft's issues all count as ready to start
     * @param work the work record as it is written
     * @param host this planner's host id
     * @param now the time the placements are computed for
     * @return the schedule
     */
    default Schedule placeOn(
            final Board board,
            final Plan plan,
            final Snapshot work,
            final String host,
            final Instant now) {
        return place(plan, work, host, now);
    }

    /**
     * A story's two forecast ends.
     *
     * @param byEstimates the end its issues' estimates give
     * @param withEveryIssueAtP80 the end with every issue at its 80th percentile, or null where
     *     that is not measured
     */
    record Ends(Instant byEstimates, @Nullable Instant withEveryIssueAtP80) {}

    /**
     * The placements and, per story with work left that has a time, its ends.
     *
     * @param placements the placements, ordered from 1
     * @param ends each story's ends, by the story's id
     * @param estimatedMinutes whole estimates at joining, where complete
     * @param velocityRead whether the velocity was read, so an absent 80th percentile end is one
     *     not measured; while not, a reader keeps the 80th percentile ends it holds
     * @param estimates the estimate each issue was placed with, before calibration, by the issue's
     *     id; without figures for an issue that has none
     */
    record Schedule(
            List<Placement> placements,
            Map<String, Ends> ends,
            boolean velocityRead,
            Map<String, Double> estimatedMinutes,
            Map<String, Inputs.Estimate> estimates) {

        /**
         * A schedule without estimates.
         *
         * @param placements the placements, ordered from 1
         * @param ends each story's ends, by the story's id
         * @param velocityRead whether the velocity was read
         */
        public Schedule(
                final List<Placement> placements,
                final Map<String, Ends> ends,
                final boolean velocityRead) {
            this(placements, ends, velocityRead, Map.of(), Map.of());
        }

        /** Keeps the list and the map in their order. */
        public Schedule {
            estimatedMinutes = Map.copyOf(estimatedMinutes);
            placements = List.copyOf(placements);
            ends = Collections.unmodifiableMap(new LinkedHashMap<>(ends));
            estimates = Collections.unmodifiableMap(new LinkedHashMap<>(estimates));
        }

        /**
         * This schedule as computed while no velocity was read.
         *
         * @return the schedule
         */
        public Schedule withVelocityUnread() {
            return new Schedule(placements, ends, false, estimatedMinutes, estimates);
        }
    }
}
