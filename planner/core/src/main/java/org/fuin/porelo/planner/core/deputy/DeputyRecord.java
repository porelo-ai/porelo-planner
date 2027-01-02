package org.fuin.porelo.planner.core.deputy;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.function.UnaryOperator;
import org.fuin.porelo.planner.core.plan.EventKind;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.plan.PlanReasons;
import org.fuin.porelo.planner.core.work.PlanDeputy;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.jspecify.annotations.Nullable;

/**
 * What the work record keeps of each plan's deputy. Every change goes through here, so the record
 * never keeps more of the deputies than {@link #MOST}.
 */
public final class DeputyRecord {

    /**
     * The most times, acts and switches the deputies of a project's plans keep together, far below
     * what the work record can hold; above it the oldest go first.
     */
    public static final int MOST = 4_000;

    private DeputyRecord() {}

    /**
     * The deputy of a plan.
     *
     * @param work the work record
     * @param plan the plan's id
     * @return its deputy, {@link PlanDeputy#NONE} where none was started yet
     */
    public static PlanDeputy of(final Snapshot work, final String plan) {
        return DeputyKind.INSTANCE.kept(work, plan);
    }

    /**
     * Notes one answer or report of a plan's deputy. Called in the hold of the work record that
     * writes the plan's event of it, on the record that hold writes, so both stand or neither.
     *
     * @param work the record about to be written
     * @param plan the plan's id
     * @param act the act; a report of a task with several issues is one for each
     * @return the record with the act; the generation is the caller's to raise
     */
    public static Snapshot noted(final Snapshot work, final String plan, final PlanDeputy.Act act) {
        return changed(DeputyKind.INSTANCE, work, plan, deputy -> deputy.did(act));
    }

    /**
     * Switches the deputy of a plan, in the record a hold is about to write.
     *
     * @param work the record about to be written
     * @param plan the plan's id
     * @param on whether on or off
     * @param now when
     * @return the record with the switch, the very one given where it is switched so already; the
     *     generation is the caller's to raise
     */
    public static Snapshot switched(
            final Snapshot work, final String plan, final boolean on, final Instant now) {
        return changed(DeputyKind.INSTANCE, work, plan, deputy -> deputy.switched(on, now));
    }

    /**
     * The plan's event of a switch, not numbered yet.
     *
     * @param plan the plan's id
     * @param on whether on or off
     * @param now when
     * @return the event, by the person
     */
    public static PlanEvent switchedEvent(final String plan, final boolean on, final Instant now) {
        return new PlanEvent(
                0,
                now,
                on ? EventKind.DEPUTY_SWITCHED_ON : EventKind.DEPUTY_SWITCHED_OFF,
                Maker.PERSON,
                on ? PlanReasons.DEPUTY_SWITCHED_ON : PlanReasons.DEPUTY_SWITCHED_OFF,
                null,
                plan,
                Map.of());
    }

    /**
     * Changes the task of a kind of one plan.
     *
     * @param kind the kind
     * @param work the record about to be written
     * @param plan the plan's id
     * @param change what changes
     * @return the record with the change, the very one given where nothing changed
     */
    static Snapshot changed(
            final PlanTaskKind kind,
            final Snapshot work,
            final String plan,
            final UnaryOperator<PlanDeputy> change) {
        final PlanDeputy before = kind.kept(work, plan);
        final PlanDeputy after = change.apply(before);
        if (after.equals(before)) {
            return work;
        }
        final Map<String, PlanDeputy> tasks = new HashMap<>(kind.kept(work));
        tasks.put(plan, after);
        return kind.withKept(work, bounded(tasks));
    }

    /**
     * Drops the oldest times, acts and switches over all plans until no more than {@link #MOST} are
     * kept. Whether a deputy is switched on never changes by it.
     *
     * @param tasks the tasks of a kind by their plans
     * @return those to keep
     */
    public static Map<String, PlanDeputy> bounded(final Map<String, PlanDeputy> tasks) {
        final Map<String, PlanDeputy> deputies = new HashMap<>(tasks);
        int kept = deputies.values().stream().mapToInt(PlanDeputy::kept).sum();
        while (kept > MOST) {
            @Nullable String oldest = null;
            for (final Map.Entry<String, PlanDeputy> each : deputies.entrySet()) {
                final @Nullable Instant at = each.getValue().oldest();
                final @Nullable Instant first =
                        oldest == null ? null : of(deputies, oldest).oldest();
                if (at != null && (first == null || at.isBefore(first))) {
                    oldest = each.getKey();
                }
            }
            if (oldest == null) {
                return deputies;
            }
            deputies.put(oldest, of(deputies, oldest).withoutOldest());
            kept--;
        }
        return deputies;
    }

    private static PlanDeputy of(final Map<String, PlanDeputy> deputies, final String plan) {
        return deputies.getOrDefault(plan, PlanDeputy.NONE);
    }
}
