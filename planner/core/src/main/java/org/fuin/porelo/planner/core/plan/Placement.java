package org.fuin.porelo.planner.core.plan;

import java.time.Instant;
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
 */
public record Placement(
        String group,
        String lane,
        String kind,
        int order,
        Reason reason,
        boolean startsNow,
        @Nullable Instant start,
        @Nullable Instant end) {

    /** The one kind placed now. */
    public static final String GROUP = "GROUP";

    /** Refuses an order below 1, an empty group and an end before the start. */
    public Placement {
        if (order < 1 || group.isBlank() || kind.isBlank()) {
            throw new IllegalArgumentException("A placement names its group, kind and order");
        }
        if (start != null && end != null && end.isBefore(start)) {
            throw new IllegalArgumentException("A placement's end is not before its start");
        }
    }
}
