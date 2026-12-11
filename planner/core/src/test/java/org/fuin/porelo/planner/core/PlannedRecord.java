package org.fuin.porelo.planner.core;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongFunction;
import java.util.function.UnaryOperator;
import org.fuin.porelo.planner.core.plan.MemoryPlanStore;
import org.fuin.porelo.planner.core.plan.PlanJournal;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.PlanStore;
import org.jspecify.annotations.Nullable;

/**
 * A record in memory that keeps a plan as the durable one does: every write numbers the events it
 * carries that are numbered 0, writes them with the record and then commits them to the plan's log;
 * a change of the plan alone is committed under the record's lock.
 */
final class PlannedRecord implements WorkRun.Record {

    private final WorkRunSupport.Memory record;
    private final PlanJournal journal;

    /** How often the plan's journal was asked for, as each read of the plan's file asks. */
    final java.util.concurrent.atomic.AtomicInteger planReads =
            new java.util.concurrent.atomic.AtomicInteger();

    PlannedRecord(
            final WorkRunSupport.Memory record,
            final PlanJournal.Applier applier,
            final Clock clock) {
        this(record, applier, clock, PlanStore.Retention.DEFAULT);
    }

    PlannedRecord(
            final WorkRunSupport.Memory record,
            final PlanJournal.Applier applier,
            final Clock clock,
            final PlanStore.Retention retention) {
        this.record = record;
        this.journal = new PlanJournal(new MemoryPlanStore(), applier, retention, clock);
        journal.open(List.of());
    }

    /** How often the work record's latest snapshot was asked for. */
    final java.util.concurrent.atomic.AtomicInteger latestReads =
            new java.util.concurrent.atomic.AtomicInteger();

    @Override
    public Snapshot latest() {
        latestReads.incrementAndGet();
        return record.latest();
    }

    @Override
    public <T extends @Nullable Object> T locked(final WorkRun.Action<T> action) {
        return record.locked(
                session ->
                        action.apply(
                                new WorkRun.Session() {
                                    @Override
                                    public Snapshot read() {
                                        return session.read();
                                    }

                                    @Override
                                    public void write(final Snapshot snapshot) {
                                        final Snapshot numbered = numbered(snapshot);
                                        session.write(numbered);
                                        journal.committed(numbered.planEvents());
                                    }

                                    @Override
                                    public void preflight(final Snapshot snapshot) {
                                        session.preflight(snapshot);
                                    }
                                }));
    }

    @Override
    public WorkRun.Mark mark(final String id, final UnaryOperator<Snapshot> change) {
        final List<Snapshot> written = new ArrayList<>();
        final WorkRun.Mark mark =
                record.mark(id, before -> kept(written, numbered(change.apply(before))));
        journal.committed(written.getLast().planEvents());
        return mark;
    }

    @Override
    public Snapshot outcome(final WorkRun.Mark mark, final UnaryOperator<Snapshot> change) {
        final List<Snapshot> written = new ArrayList<>();
        final Snapshot after =
                record.outcome(mark, before -> kept(written, numbered(change.apply(before))));
        if (!written.isEmpty()) {
            journal.committed(written.getLast().planEvents());
        }
        return after;
    }

    @Override
    public void abandon(final WorkRun.Mark mark) {
        record.abandon(mark);
    }

    @Override
    public boolean awaitEnded(final String id) {
        return record.awaitEnded(id);
    }

    @Override
    public PlanJournal plan() {
        planReads.incrementAndGet();
        return journal;
    }

    @Override
    public synchronized PlanStore.Line commitPlan(final LongFunction<String> line) {
        return journal.commit(line, List.of());
    }

    private static Snapshot kept(final List<Snapshot> written, final Snapshot snapshot) {
        written.add(snapshot);
        return snapshot;
    }

    /** The record with each event numbered 0 given the next revision, as the durable one does. */
    private synchronized Snapshot numbered(final Snapshot snapshot) {
        return snapshot.withPlanEvents(journal.number(snapshot.planEvents()));
    }
}
