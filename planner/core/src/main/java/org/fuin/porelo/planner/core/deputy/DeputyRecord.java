package org.fuin.porelo.planner.core.deputy;

import java.util.HashMap;
import java.util.Map;
import java.util.function.UnaryOperator;
import org.fuin.porelo.planner.core.work.PlanDeputy;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.jspecify.annotations.Nullable;

/**
 * What the work record keeps of each plan's deputy. Every change goes through here, so the record
 * never keeps more of the deputies than {@link #MOST}.
 */
public final class DeputyRecord {

    /**
     * The most times and acts the deputies of a project's plans keep together, far below what the
     * work record can hold; above it the oldest go first.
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
        return work.deputies().getOrDefault(plan, PlanDeputy.NONE);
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
        return changed(work, plan, deputy -> deputy.did(act));
    }

    /**
     * Changes the deputy of one plan.
     *
     * @param work the record about to be written
     * @param plan the plan's id
     * @param change what changes
     * @return the record with the change, the very one given where nothing changed
     */
    static Snapshot changed(
            final Snapshot work, final String plan, final UnaryOperator<PlanDeputy> change) {
        final PlanDeputy before = of(work, plan);
        final PlanDeputy after = change.apply(before);
        if (after.equals(before)) {
            return work;
        }
        final Map<String, PlanDeputy> deputies = new HashMap<>(work.deputies());
        deputies.put(plan, after);
        bound(deputies);
        return work.withDeputies(deputies);
    }

    /** Drops the oldest times and acts over all plans until no more than the most are kept. */
    private static void bound(final Map<String, PlanDeputy> deputies) {
        int kept = deputies.values().stream().mapToInt(PlanDeputy::kept).sum();
        while (kept > MOST) {
            @Nullable String oldest = null;
            for (final Map.Entry<String, PlanDeputy> each : deputies.entrySet()) {
                final java.time.@Nullable Instant at = each.getValue().oldest();
                final java.time.@Nullable Instant first =
                        oldest == null ? null : of(deputies, oldest).oldest();
                if (at != null && (first == null || at.isBefore(first))) {
                    oldest = each.getKey();
                }
            }
            if (oldest == null) {
                return;
            }
            deputies.put(oldest, of(deputies, oldest).withoutOldest());
            kept--;
        }
    }

    private static PlanDeputy of(final Map<String, PlanDeputy> deputies, final String plan) {
        return deputies.getOrDefault(plan, PlanDeputy.NONE);
    }
}
