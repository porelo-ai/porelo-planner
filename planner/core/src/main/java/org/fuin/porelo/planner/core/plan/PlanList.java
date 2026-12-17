package org.fuin.porelo.planner.core.plan;

import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Run;
import org.jspecify.annotations.Nullable;

/**
 * The figures a list of every plan names beside what a plan itself holds: the tokens its tasks
 * used, the share of its time used, and when it ended.
 */
public final class PlanList {

    private PlanList() {}

    /**
     * The tokens a plan's tasks used, from Porelo's task records: each record whose caller's key
     * names an offer of a run that belongs to the plan, a work offer or a read of a kept place.
     *
     * @param plan the plan
     * @param runs the runs the work record holds, by their key: a story, or an issue of no story
     * @param records the task records, of the plan's time at least
     * @return the sum; null where it would be short: while the work record holds no run of the
     *     plan, while a run of the plan's scope is held by a run of another plan that replaced it,
     *     where an offer of the plan started a task no record names, or where a record of its tasks
     *     holds no whole totals
     */
    public static @Nullable Long tokensUsed(
            final Plan plan, final Map<String, Run> runs, final List<TaskRecord> records) {
        for (final String key : plan.scope().runs()) {
            final @Nullable Run run = runs.get(key);
            // The plan's own run was replaced: its tasks' offers are no longer named.
            if (run != null && !plan.id().equals(run.plan())) {
                return null;
            }
        }
        final Set<String> offers = new HashSet<>();
        final Set<String> started = new HashSet<>();
        boolean held = false;
        for (final Run run : runs.values()) {
            if (plan.id().equals(run.plan())) {
                held = true;
                for (final Offer offer : run.offers()) {
                    offers.add(offer.id());
                    if (offer.task() != null) {
                        started.add(offer.id());
                    }
                }
                offers.addAll(run.placeOffers());
            }
        }
        if (!held) {
            return null;
        }
        for (final TaskRecord record : records) {
            started.remove(record.callerKey());
        }
        // A task that ran with no record of it, pruned or never keyed, leaves the sum short.
        return started.isEmpty() ? tokens(offers, records) : null;
    }

    /**
     * The tokens the tasks of some offers used.
     *
     * @param offers the offers' ids, which their tasks carry as the caller's key
     * @param records the task records
     * @return the sum over every record of the offers, 0 for none; null where one of them holds no
     *     whole totals, or the sum passes a whole number's bound
     */
    public static @Nullable Long tokens(final Set<String> offers, final List<TaskRecord> records) {
        long sum = 0;
        for (final TaskRecord record : records) {
            final @Nullable String key = record.callerKey();
            if (key == null || !offers.contains(key)) {
                continue;
            }
            final @Nullable Long used = record.tokens();
            if (used == null) {
                return null;
            }
            try {
                sum = Math.addExact(sum, used);
            } catch (final ArithmeticException tooMany) {
                return null;
            }
        }
        return sum;
    }

    /**
     * The share of a plan's time used: from its start to now, or to when it ended, over its start
     * to its end.
     *
     * @param plan the plan
     * @param ended when it ended, or null while it has not
     * @param now the time
     * @return 0 to 1; null for a draft, whose time has not begun
     */
    public static @Nullable Double timeUsed(
            final Plan plan, final @Nullable Instant ended, final Instant now) {
        if (plan.state() == PlanState.DRAFT) {
            return null;
        }
        final long whole = Duration.between(plan.started(), plan.bounds().end()).toMillis();
        if (whole <= 0) {
            return 1.0;
        }
        final Instant upTo = ended != null ? ended : now;
        final double used =
                (double) Duration.between(plan.started(), upTo).toMillis() / (double) whole;
        return Math.max(0.0, Math.min(1.0, used));
    }

    /**
     * When an ended plan ended: the time of the last event that ended it, else, for a plan whose
     * end passed without one, that end.
     *
     * @param plan the plan
     * @param events its events, in revision order
     * @return the time; null for a plan that has not ended
     */
    public static @Nullable Instant ended(final Plan plan, final List<PlanEvent> events) {
        if (plan.state() != PlanState.ENDED) {
            return null;
        }
        Instant at = plan.bounds().end();
        for (final PlanEvent event : events) {
            if (event.kind() == EventKind.PLAN_ENDED) {
                at = event.at();
            }
        }
        return at;
    }
}
