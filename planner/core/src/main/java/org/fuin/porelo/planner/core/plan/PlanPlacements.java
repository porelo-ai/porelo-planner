package org.fuin.porelo.planner.core.plan;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.jspecify.annotations.Nullable;

/** Places a plan's groups and forecasts its stories' ends. */
@FunctionalInterface
public interface PlanPlacements {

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
     * @param velocityRead whether the velocity was read, so an absent 80th percentile end is one
     *     not measured; while not, a reader keeps the 80th percentile ends it holds
     */
    record Schedule(List<Placement> placements, Map<String, Ends> ends, boolean velocityRead) {

        /** Keeps the list and the map in their order. */
        public Schedule {
            placements = List.copyOf(placements);
            ends = Collections.unmodifiableMap(new LinkedHashMap<>(ends));
        }

        /**
         * This schedule as computed while no velocity was read.
         *
         * @return the schedule
         */
        public Schedule withVelocityUnread() {
            return new Schedule(placements, ends, false);
        }
    }
}
