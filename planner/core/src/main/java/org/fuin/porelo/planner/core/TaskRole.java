package org.fuin.porelo.planner.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.PlanDeputy;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.jspecify.annotations.Nullable;

/**
 * What the planner started a calling task for: the offer the task works for now, with its role, run
 * and plan. A task's name alone proves nothing, since a later task may bear the name of an ended
 * one, so the task is known by the key Porelo lists it under. Porelo keeps the key of a task's
 * first start, so the current offer of a task that runs again is another than the one the key
 * names.
 *
 * @param offer the id of the offer the task works for now
 * @param role the role the task was started in
 * @param run the run's id, or null for a plan's deputy, which stands in no run
 * @param plan the plan's id
 */
public record TaskRole(String offer, Role role, @Nullable String run, String plan) {

    /** Porelo's list of standing tasks, as far as it tells a task's key. */
    @FunctionalInterface
    public interface Keys {

        /**
         * Reads the key a standing task was started under.
         *
         * @param project the project's name
         * @param task the task's name in it
         * @return the key, or null when no such task stands or it was started without one
         * @throws TaskRecords.Unanswered when the list cannot be read, which never counts as no key
         */
        @Nullable String of(String project, String task);
    }

    /**
     * Judges a task's call of an operation below a plan. A write judges in the very hold of the
     * work record it writes in, since the offer may end meanwhile.
     *
     * @param work the work record
     * @param task the calling task's name
     * @param key the key Porelo lists it under, or null for none
     * @param plan the plan the call names
     * @param needed the right the operation needs, or null when any task of the plan may call it
     * @return what the task works for now
     * @throws WorkRefusal {@code NotThisPlan} when the task was started by no offer of the
     *     planner's or works for none of the plan now, {@code NeedsRight} when its role lacks the
     *     right
     */
    public static TaskRole inPlan(
            final Snapshot work,
            final String task,
            final @Nullable String key,
            final String plan,
            final Role.@Nullable Right needed) {
        final TaskRole found = key == null ? null : current(work, task, key);
        if (found == null || !plan.equals(found.plan())) {
            throw WorkRefusal.notThisPlan(plan);
        }
        if (needed != null && !found.role().holds(needed)) {
            throw WorkRefusal.needsRight(needed.word());
        }
        return found;
    }

    /** Whether an offer still holds; a stopped one and one taken back keep no end. */
    private static boolean open(final Offer offer) {
        return offer.ended() == null && Set.of("OFFERED", "STARTED").contains(offer.status());
    }

    /** What the task works for now, or null where that is nothing or not one thing. */
    private static @Nullable TaskRole current(
            final Snapshot work, final String task, final String key) {
        for (final Map.Entry<String, PlanDeputy> each : work.planTasks()) {
            final PlanDeputy.Current standing = each.getValue().current();
            // One an older record left running before anybody switched it on acts for nobody.
            if (standing != null
                    && standing.is(key)
                    && (each.getValue().on()
                            || each.getValue() != work.deputies().get(each.getKey()))) {
                return new TaskRole(key, standing.role(), null, each.getKey());
            }
        }
        boolean started = false;
        @Nullable TaskRole named = null;
        final List<TaskRole> open = new ArrayList<>();
        for (final Run run : work.runs().values()) {
            for (final Offer offer : run.offers()) {
                final boolean first = offer.id().equals(key);
                if (first && offer.task() != null && !task.equals(offer.task())) {
                    return null;
                }
                started |= first;
                if (!open(offer) || !first && !task.equals(offer.task())) {
                    continue;
                }
                if (run.plan() == null) {
                    return null;
                }
                final TaskRole role =
                        new TaskRole(offer.id(), offer.binding().role(), run.id(), run.plan());
                if (first) {
                    named = role;
                } else {
                    open.add(role);
                }
            }
        }
        if (named != null) {
            return open.isEmpty() ? named : null;
        }
        return started && open.size() == 1 ? open.getFirst() : null;
    }
}
