package org.fuin.porelo.planner.core.plan;

import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The time the planner did not run before this start of it, told once to each plan that ran then,
 * also to one of a project that opens later.
 */
public final class PlannerAbsence {

    /** The member of the event that names when the absence began. */
    public static final String FROM = "from";

    /** The member of the event that names when it ended. */
    public static final String TO = "to";

    private final Instant from;
    private final Instant to;

    /** The plans told, by their ids. */
    private final Set<String> told = ConcurrentHashMap.newKeySet();

    /**
     * An absence.
     *
     * @param from the last time the planner is known to have run
     * @param to when it started again, later than {@code from}
     */
    public PlannerAbsence(final Instant from, final Instant to) {
        if (!to.isAfter(from)) {
            throw new IllegalArgumentException("An absence ends after it began");
        }
        this.from = from;
        this.to = to;
    }

    /**
     * Whether a plan ran when the absence began, or started within it.
     *
     * @param plan the plan as its log holds it, an end by its time not written yet left out
     * @return whether the plan is told of the absence
     */
    public boolean concerns(final Plan plan) {
        return plan.state() == PlanState.RUNNING
                && plan.started().isBefore(to)
                && plan.bounds().end().isAfter(from);
    }

    /**
     * Takes a plan as told.
     *
     * @param plan the plan's id
     * @return false when it was told before
     */
    public boolean tell(final String plan) {
        return told.add(plan);
    }

    /**
     * Takes a plan as not told, as its event could not be written.
     *
     * @param plan the plan's id
     */
    public void untold(final String plan) {
        told.remove(plan);
    }

    /**
     * What the event names.
     *
     * @return when the absence began and ended
     */
    public Map<String, String> change() {
        return Map.of(FROM, from.toString(), TO, to.toString());
    }
}
