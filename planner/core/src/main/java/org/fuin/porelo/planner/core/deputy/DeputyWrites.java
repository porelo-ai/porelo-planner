package org.fuin.porelo.planner.core.deputy;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.plan.PlanCodec;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.work.PlanDeputy;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.PlanStore;
import org.jspecify.annotations.Nullable;

/** Writes the deputies of one project's plans into its work record, each change in one hold. */
public final class DeputyWrites {

    private final WorkRun.Record record;

    private final PlanCodec codec;

    /**
     * Writes into a record.
     *
     * @param record the work record
     * @param codec writes a plan's event as its log's line
     */
    public DeputyWrites(final WorkRun.Record record, final PlanCodec codec) {
        this.record = record;
        this.codec = codec;
    }

    /**
     * Reads the record as last written, without waiting.
     *
     * @return the record
     */
    public Snapshot latest() {
        return record.latest();
    }

    /**
     * Changes a plan's task of a kind as it stands in the hold.
     *
     * @param kind the kind
     * @param plan the plan's id
     * @param change what changes; nothing is written where it changes nothing
     * @param event the plan's event of the change, or null for none
     */
    void change(
            final PlanTaskKind kind,
            final String plan,
            final UnaryOperator<PlanDeputy> change,
            final @Nullable PlanEvent event) {
        record.<Snapshot>locked(
                session -> {
                    final Snapshot before = session.read();
                    Snapshot after = DeputyRecord.changed(kind, before, plan, change);
                    if (after == before) {
                        return after;
                    }
                    if (event != null) {
                        after = with(after, plan, event);
                    }
                    session.write(after.withGeneration(Math.addExact(before.generation(), 1)));
                    return after;
                });
    }

    private Snapshot with(final Snapshot work, final String plan, final PlanEvent event) {
        final Map<String, List<PlanStore.Line>> events = new LinkedHashMap<>(work.planEvents());
        final List<PlanStore.Line> pending = new ArrayList<>(events.getOrDefault(plan, List.of()));
        pending.add(new PlanStore.Line(0, codec.line(event)));
        events.put(plan, pending);
        return work.withPlanEvents(events);
    }
}
