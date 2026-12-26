package org.fuin.porelo.planner.core.plan;

import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Where a group is placed: a group is one issue of a story, which the task of its story and
 * repository works on its agent's lane, or one of its sub-issues placed as a step of it. A reader
 * ignores a kind it does not know.
 *
 * @param group the group, {@code <story>:<issue>}, or {@code <story>:<issue>:<sub-issue>} for a
 *     step, or {@code <story>:<issue>@<kind>} for a step beside the issue's build; a plan written
 *     before issues were placed one by one holds {@code <story>:<repository>} groups until its next
 *     recompute
 * @param lane the lane, the agent responsible for the issue's repository, else the repository
 * @param subLane the agent's sub-agent that works it, {@code sub-agent <n>}, {@link #READINGS} for
 *     a reading by another model, or null for the agent
 * @param repository the repository whose task works it, or null in a plan written before it was
 *     named
 * @param kind {@link #GROUP}, or for a step beside an issue's build its {@link Steps.Kind}
 * @param order its place, counted from 1
 * @param reason why it stands there: its start reason when it starts now, else its wait reason
 * @param startsNow whether its task is at work or starts now
 * @param start when the forecast starts it, or null where it has no time
 * @param end when the forecast ends it, or null where it has no time
 * @param parent for a sub-issue placed as a step of its issue, the group of that issue, on whose
 *     row it stands before the issue's remaining work, and for a step beside the build that issue's
 *     group; null for any other group
 * @param step for such a step, the sub-issue it is, by its id; null otherwise
 * @param needs the groups whose end it waits for, a step's end being its issue's early delivery
 * @param critical whether it lies on the chain of waits that sets the plan's last end
 * @param unestimated whether its issue has no estimate, so it counts zero minutes and its times say
 *     only when its turn comes
 */
public record Placement(
        String group,
        String lane,
        @Nullable String subLane,
        @Nullable String repository,
        String kind,
        int order,
        Reason reason,
        boolean startsNow,
        @Nullable Instant start,
        @Nullable Instant end,
        @Nullable String parent,
        @Nullable String step,
        List<String> needs,
        boolean critical,
        boolean unestimated) {

    /**
     * The kind of an issue's own work, its build, or of a sub-issue placed as a step of it; a step
     * beside the build carries its {@link Steps.Kind}'s name.
     */
    public static final String GROUP = "GROUP";

    /** The prefix of a sub-agent's sub-lane, which its number follows. */
    public static final String SUB_AGENT = "sub-agent ";

    /** The sub-lane of the sub-agent of another model that reads an issue's plan or code. */
    public static final String READINGS = "readings";

    /**
     * A placement on its lane's own row that names no repository, is no step, needs no group and is
     * off the critical path, as one written before those were placed is read.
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
        this(
                group, lane, null, null, kind, order, reason, startsNow, start, end, null, null,
                List.of(), false, false);
    }

    /**
     * A placement on a row of its lane, of a repository, that is no step, needs no group and is off
     * the critical path.
     *
     * @param group the group
     * @param lane the lane
     * @param subLane the sub-agent's row, or null for the agent's own
     * @param repository the repository, or null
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
            final @Nullable String subLane,
            final @Nullable String repository,
            final String kind,
            final int order,
            final Reason reason,
            final boolean startsNow,
            final @Nullable Instant start,
            final @Nullable Instant end) {
        this(
                group,
                lane,
                subLane,
                repository,
                kind,
                order,
                reason,
                startsNow,
                start,
                end,
                null,
                null,
                List.of(),
                false,
                false);
    }

    /**
     * A placement on its lane's own row that names no repository, with its step, needs and critical
     * mark.
     *
     * @param group the group
     * @param lane the lane
     * @param kind the kind
     * @param order its place
     * @param reason why it stands there
     * @param startsNow whether it starts now
     * @param start its start, or null
     * @param end its end, or null
     * @param parent the issue's group of a step, or null
     * @param step the sub-issue of a step, or null
     * @param needs the groups whose end it waits for
     * @param critical whether it lies on the critical path
     */
    public Placement(
            final String group,
            final String lane,
            final String kind,
            final int order,
            final Reason reason,
            final boolean startsNow,
            final @Nullable Instant start,
            final @Nullable Instant end,
            final @Nullable String parent,
            final @Nullable String step,
            final List<String> needs,
            final boolean critical) {
        this(
                group, lane, null, null, kind, order, reason, startsNow, start, end, parent, step,
                needs, critical, false);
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

    /**
     * The issue the group belongs to: for a step, a sub-issue's too, the issue it is a step of.
     *
     * @return the issue's id; the repository's name in a plan written before issues were placed one
     *     by one
     */
    public String issue() {
        return last(parent == null ? group : parent);
    }

    /**
     * What a group names last: its issue, or for a sub-issue's step that sub-issue; a step beside
     * an issue's build names that issue. No id holds the {@code :} or the {@code @} that joins one.
     *
     * @param group the group
     * @return the id
     */
    public static String last(final String group) {
        final int kind = group.indexOf('@');
        final String own = kind < 0 ? group : group.substring(0, kind);
        return own.substring(own.lastIndexOf(':') + 1);
    }
}
