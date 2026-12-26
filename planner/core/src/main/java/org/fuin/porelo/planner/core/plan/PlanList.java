package org.fuin.porelo.planner.core.plan;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.PlanTaskKeys;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.RunKeys;
import org.jspecify.annotations.Nullable;

/**
 * The figures a list of every plan names beside what a plan itself holds: the tokens its tasks
 * used, the share of its time used, and when it ended.
 */
public final class PlanList {

    private static final String VOID = "VOID";

    private PlanList() {}

    /**
     * The tokens a plan's tasks used, from Porelo's task records: each record whose caller's key
     * names an offer of the plan.
     *
     * @param plan the plan
     * @param runs the runs the work record holds, by their key: a story, or an issue of no story
     * @param started the offers of the plan its log names as started, those of a run a later order
     *     replaced among them, and the names of the standing tasks they went on in, or null where
     *     its log does not tell them all
     * @param records the task records, of the plan's time at least
     * @return the sum; null where it would be short: while the work record holds no run of the plan
     *     and no record is its deputy's or its assistant's, while a run of the plan's scope is held
     *     by a run of another plan that replaced it, where the offers it started are not all known,
     *     where an offer of the plan started a task no record names, or where a record of its tasks
     *     holds no whole totals
     */
    public static @Nullable Long tokensUsed(
            final Plan plan,
            final Map<String, Run> runs,
            final @Nullable Set<String> started,
            final List<TaskRecord> records) {
        if (started == null) {
            return null;
        }
        for (final String story : plan.scope().runs()) {
            // The plan's own run was replaced by another of its story: its tasks' offers are no
            // longer named.
            if (!runs.containsKey(RunKeys.key(story, plan.id()))
                    && runs.values().stream().anyMatch(run -> run.story().equals(story))) {
                return null;
            }
        }
        if (!used(plan, runs, records)) {
            return null;
        }
        final @Nullable List<TaskRecord> own = ownRecords(plan, runs, started, records);
        return own == null ? null : sum(own);
    }

    /**
     * Whether a task of the plan may have used tokens: one of a run of it, its deputy or assistant.
     */
    static boolean used(
            final Plan plan,
            final Map<String, Run> runs,
            final @Nullable List<TaskRecord> records) {
        return runs.values().stream().anyMatch(run -> plan.id().equals(run.plan()))
                || records != null
                        && records.stream()
                                .anyMatch(
                                        record ->
                                                PlanTaskKeys.anyNames(
                                                        plan.id(), record.callerKey()));
    }

    /**
     * The records of a plan's tasks: those whose caller's key names a work offer or a read of a
     * kept place of a run of the plan, or an offer its log names as started, and those of the
     * standing tasks its log names, and those of its deputies and assistants, whose keys name the
     * plan. A task a run carries void is of the run it replaced, maybe another plan's, so the log
     * alone tells whether it counts.
     *
     * @param plan the plan
     * @param runs the runs the work record holds
     * @param started the offers of the plan its log names as started, and the names of the standing
     *     tasks they went on in
     * @param records the task records
     * @return the records; null where an offer of the plan started a task no record names, pruned
     *     or never keyed
     */
    static @Nullable List<TaskRecord> ownRecords(
            final Plan plan,
            final Map<String, Run> runs,
            final Set<String> started,
            final List<TaskRecord> records) {
        final Set<String> offers = new HashSet<>(started);
        final Set<String> missing = new HashSet<>(started);
        for (final Run run : runs.values()) {
            if (plan.id().equals(run.plan())) {
                for (final Offer offer : run.offers()) {
                    if (VOID.equals(offer.status()) && offer.task() != null) {
                        continue;
                    }
                    offers.add(offer.id());
                    if (offer.task() != null) {
                        missing.add(offer.id());
                    }
                }
                offers.addAll(run.placeOffers());
            }
        }
        final List<TaskRecord> own = new ArrayList<>(named(offers, records));
        own.forEach(record -> missing.remove(record.callerKey()));
        for (final TaskRecord record : records) {
            if (PlanTaskKeys.anyNames(plan.id(), record.callerKey()) && !own.contains(record)) {
                own.add(record);
            }
            if (started.contains(record.name())) {
                missing.remove(record.name());
                if (!own.contains(record)) {
                    own.add(record);
                }
            }
        }
        // A task that ran again for a rework keeps its one record under the key of its first start,
        // and that record's tokens are those of all its runs.
        for (final Run run : runs.values()) {
            for (final Offer offer : run.offers()) {
                if (offer.arguments().again() && missing.contains(offer.id())) {
                    for (final TaskRecord record : records) {
                        if (record.name().equals(offer.task())) {
                            missing.remove(offer.id());
                            if (!own.contains(record)) {
                                own.add(record);
                            }
                        }
                    }
                }
            }
        }
        return missing.isEmpty() ? own : null;
    }

    /** The records whose caller's key names one of the offers. */
    static List<TaskRecord> named(final Set<String> offers, final List<TaskRecord> records) {
        return records.stream()
                .filter(record -> record.callerKey() != null)
                .filter(record -> offers.contains(record.callerKey()))
                .toList();
    }

    /**
     * The tokens some tasks used.
     *
     * @param records the tasks' records
     * @return the sum, 0 for none; null where one of them holds no whole totals, or the sum passes
     *     a whole number's bound
     */
    static @Nullable Long sum(final List<TaskRecord> records) {
        long sum = 0;
        for (final TaskRecord record : records) {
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
