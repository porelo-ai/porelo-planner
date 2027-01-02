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
    private final java.util.Map<String, PlanJournal> journals = new java.util.LinkedHashMap<>();

    /** The plans a commit of lines went to, refused ones too. */
    private final java.util.Set<String> written = new java.util.HashSet<>();

    private final PlanJournal.Applier applier;
    private final Clock clock;
    private final PlanStore.Retention retention;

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
        this.applier = applier;
        this.clock = clock;
        this.retention = retention;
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
    public Snapshot standing() {
        return record.standing();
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
                                        committed(numbered);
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
        committed(written.getLast());
        return mark;
    }

    @Override
    public Snapshot outcome(final WorkRun.Mark mark, final UnaryOperator<Snapshot> change) {
        final List<Snapshot> written = new ArrayList<>();
        final Snapshot after =
                record.outcome(mark, before -> kept(written, numbered(change.apply(before))));
        if (!written.isEmpty()) {
            committed(written.getLast());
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
    public synchronized PlanJournal plan(final String id) {
        planReads.incrementAndGet();
        return journals.computeIfAbsent(
                id,
                key -> {
                    final PlanJournal journal =
                            new PlanJournal(new MemoryPlanStore(), applier, retention, clock);
                    journal.open(List.of());
                    return journal;
                });
    }

    /** Runs right before a write of the plan's log alone, as a stop of the planner there does. */
    volatile Runnable beforePlanLines = () -> {};

    /** Whether a write of the plan's log alone keeps its first line only, as a power cut may. */
    volatile boolean cutsPlanLines;

    /** Runs once such a write was cut off, as the stop that cut it does. */
    volatile Runnable afterCutPlanLines = () -> {};

    @Override
    public synchronized List<PlanStore.Line> commitPlanLines(
            final String id, final LongFunction<List<String>> lines) {
        written.add(id);
        beforePlanLines.run();
        if (cutsPlanLines) {
            plan(id).commit(revision -> lines.apply(revision).subList(0, 1), List.of());
            afterCutPlanLines.run();
        }
        return plan(id).commit(lines, List.of());
    }

    @Override
    public synchronized void commitPlanLines(
            final String id,
            final LongFunction<List<String>> lines,
            final UnaryOperator<Snapshot> change) {
        written.add(id);
        beforePlanLines.run();
        final java.util.Map<String, List<PlanStore.Line>> events =
                new java.util.LinkedHashMap<>(record.value.planEvents());
        long last = plan(id).last();
        final List<PlanStore.Line> made = new java.util.ArrayList<>();
        for (final String line : lines.apply(last + 1)) {
            made.add(new PlanStore.Line(++last, line));
        }
        events.put(id, made);
        final Snapshot next = numbered(change.apply(record.value).withPlanEvents(events));
        record.value = next.withGeneration(record.value.generation() + 1);
        committed(next);
    }

    /**
     * Runs right before a change beside a plan takes the lock, as a write that comes first does.
     */
    volatile Runnable beforeRewrite = () -> {};

    @Override
    public void rewritePlan(final String id, final UnaryOperator<byte[]> change) {
        beforeRewrite.run();
        synchronized (this) {
            plan(id).rewrite(change);
        }
    }

    @Override
    public synchronized java.util.Set<String> planIds() {
        return java.util.Set.copyOf(journals.keySet());
    }

    /** Whether the plans' logs fail to take what the record writes, as a log that cannot append. */
    volatile boolean logsFail;

    /** Writes plan lines into the record as a write of the planner carries them, under its lock. */
    void carry(final java.util.Map<String, List<PlanStore.Line>> lines) {
        locked(
                session -> {
                    session.write(session.read().withPlanEvents(lines));
                    return null;
                });
    }

    /** Appends each plan's events; a damaged plan's wait, as the durable record keeps them. */
    private void committed(final Snapshot snapshot) {
        if (logsFail) {
            return;
        }
        snapshot.planEvents()
                .forEach(
                        (id, lines) -> {
                            try {
                                plan(id).committed(lines);
                            } catch (final PlanStore.Unavailable damaged) {
                                // The record holds them pending for the plan's next open.
                            }
                        });
    }

    /**
     * Damages a plan's files: every read of the plan refuses from now on, as a journal whose files
     * failed their open does.
     *
     * @param id the plan's id
     */
    synchronized void damage(final String id) {
        journals.put(id, new PlanJournal(new MemoryPlanStore(), applier, retention, clock));
    }

    private static Snapshot kept(final List<Snapshot> written, final Snapshot snapshot) {
        written.add(snapshot);
        return snapshot;
    }

    /** The record with each event numbered 0 given the next revision, as the durable one does. */
    private synchronized Snapshot numbered(final Snapshot snapshot) {
        final java.util.Map<String, List<PlanStore.Line>> numbered =
                new java.util.LinkedHashMap<>();
        snapshot.planEvents().forEach((id, lines) -> numbered.put(id, plan(id).number(lines)));
        return snapshot.withPlanEvents(numbered);
    }

    /** The plans a commit of lines went to, which makes the journal of one not known. */
    synchronized java.util.Set<String> written() {
        return java.util.Set.copyOf(written);
    }
}
