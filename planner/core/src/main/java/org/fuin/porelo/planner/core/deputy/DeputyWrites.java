package org.fuin.porelo.planner.core.deputy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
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
     * @return whether the record was written
     */
    boolean change(
            final PlanTaskKind kind,
            final String plan,
            final UnaryOperator<PlanDeputy> change,
            final @Nullable PlanEvent event) {
        return written(plan, before -> DeputyRecord.changed(kind, before, plan, change), event);
    }

    /**
     * Orders a plan's task as {@link #change} does, where the plan's deputy is still switched as
     * the order was judged.
     *
     * @param kind the kind
     * @param plan the plan's id
     * @param deputy whether the deputy was on then
     * @param change what changes
     * @return whether the record was written
     */
    boolean ordered(
            final PlanTaskKind kind,
            final String plan,
            final boolean deputy,
            final UnaryOperator<PlanDeputy> change) {
        return written(
                plan,
                before ->
                        DeputyRecord.of(before, plan).on() == deputy
                                ? DeputyRecord.changed(kind, before, plan, change)
                                : before,
                null);
    }

    /**
     * Switches a plan's deputy for the person, with the plan's event of it.
     *
     * @param plan the plan's id
     * @param on whether on or off
     * @param now when
     * @param judge refuses the switch by the record as it stands in the hold
     */
    public void switched(
            final String plan,
            final boolean on,
            final Instant now,
            final Consumer<Snapshot> judge) {
        try {
            // In the hold a plan's end is written in, so no switch is taken after that end.
            record.commitPlanLines(
                    plan,
                    revision -> {
                        final Snapshot before = record.standing();
                        judge.accept(before);
                        if (DeputyRecord.switched(before, plan, on, now) == before) {
                            throw new Unchanged();
                        }
                        return List.of(
                                codec.line(
                                        DeputyRecord.switchedEvent(plan, on, now)
                                                .withRevision(revision)));
                    },
                    before -> DeputyRecord.switched(before, plan, on, now));
        } catch (final Unchanged same) {
            return;
        }
    }

    /** Ends a switch to what the plan has already, before anything is written. */
    private static final class Unchanged extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    /** Writes a change with its event in one hold, nothing where it changes nothing. */
    private boolean written(
            final String plan,
            final UnaryOperator<Snapshot> change,
            final @Nullable PlanEvent event) {
        return record.<Boolean>locked(
                session -> {
                    final Snapshot before = session.read();
                    final Snapshot after = change.apply(before);
                    if (after == before) {
                        return false;
                    }
                    session.write(
                            (event == null ? after : with(after, plan, event))
                                    .withGeneration(Math.addExact(before.generation(), 1)));
                    return true;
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
