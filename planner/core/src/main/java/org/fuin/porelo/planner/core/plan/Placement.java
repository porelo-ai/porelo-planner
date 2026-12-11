package org.fuin.porelo.planner.core.plan;

import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Where a group is placed: a group is the issues of one story in one repository that one task
 * works. A reader ignores a kind it does not know.
 *
 * @param group the group, {@code <story>:<repository>}, with {@code :2}, {@code :3} for a later
 *     group of the same story and repository that waits for a blocker
 * @param lane the lane, the repository whose task works it
 * @param kind {@link #GROUP}
 * @param order its place, counted from 1
 * @param reason why it stands there: its start reason when it starts now, else its wait reason
 * @param startsNow whether its task is at work or starts now
 * @param start when the forecast starts it, or null where it has no time
 * @param end when the forecast ends it, or null where it has no time
 * @param parent for a sub-issue placed as a step of its issue, the group of that issue, on whose
 *     row it stands before the issue's remaining work; null for any other group
 * @param step for such a step, the sub-issue it is, by its id; null otherwise
 * @param needs the groups whose end it waits for, a step's end being its issue's early delivery
 * @param critical whether it lies on the chain of waits that sets the plan's last end
 */
public record Placement(
        String group,
        String lane,
        String kind,
        int order,
        Reason reason,
        boolean startsNow,
        @Nullable Instant start,
        @Nullable Instant end,
        @Nullable String parent,
        @Nullable String step,
        List<String> needs,
        boolean critical) {

    /** The one kind placed now. */
    public static final String GROUP = "GROUP";

    /**
     * A placement that is no step, needs no group and is off the critical path, as one written
     * before those were placed is read.
     *
     * @param group the group
     * @param lane the lane
     * @param kind the kind
     * @param order its place
     * @param reason why it stands there
     * @param startsNow whether it starts now
     * @param start its start, or null
     * @param end its end, or null
     */
    public Placement(
            final String group,
            final String lane,
            final String kind,
            final int order,
            final Reason reason,
            final boolean startsNow,
            final @Nullable Instant start,
            final @Nullable Instant end) {
        this(group, lane, kind, order, reason, startsNow, start, end, null, null, List.of(), false);
    }

    /** Refuses an order below 1, an empty group and an end before the start; keeps the needs. */
    public Placement {
        needs = List.copyOf(needs);
        if (order < 1 || group.isBlank() || kind.isBlank()) {
            throw new IllegalArgumentException("A placement names its group, kind and order");
        }
        if (start != null && end != null && end.isBefore(start)) {
            throw new IllegalArgumentException("A placement's end is not before its start");
        }
    }
}
