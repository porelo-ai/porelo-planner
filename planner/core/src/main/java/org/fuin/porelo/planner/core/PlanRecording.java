package org.fuin.porelo.planner.core;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.LongFunction;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import org.fuin.porelo.planner.core.plan.EventKind;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.plan.PlanJournal;
import org.fuin.porelo.planner.core.plan.PlanReasons;
import org.fuin.porelo.planner.core.plan.PlanSetup;
import org.fuin.porelo.planner.core.plan.PlanWrites;
import org.fuin.porelo.planner.core.porelo.Installation;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.PlanStore;
import org.jspecify.annotations.Nullable;

/**
 * The work record as the runs write it, each write carrying the plan's events it makes: every
 * replacement of the record, a save's mark and outcome among them, adds the events of what it
 * changes to the events the record carries, numbered 0 for the record to number. A plan that cannot
 * be read or an event that cannot be written is told and the write goes on without it, so the board
 * works as it did.
 */
final class PlanRecording implements WorkRun.Record {

    private final WorkRun.Record record;
    private final PlanSetup setup;
    private final PlanWrites writes;
    private final Plans plans;
    private final Clock clock;
    private final Supplier<Board> board;

    PlanRecording(
            final WorkRun.Record record,
            final PlanSetup setup,
            final Clock clock,
            final Supplier<Board> board) {
        this.record = record;
        this.board = board;
        this.setup = setup;
        this.writes = new PlanWrites(setup);
        this.plans = new Plans(record, setup, clock, board);
        this.clock = clock;
    }

    /** The plan of this record. */
    Plans plans() {
        return plans;
    }

    @Override
    public Snapshot latest() {
        return record.latest();
    }

    @Override
    public <T extends @Nullable Object> T locked(final WorkRun.Action<T> action) {
        final Written done = new Written();
        final T result = record.locked(session -> action.apply(new Recorded(session, done)));
        done.apply();
        return result;
    }

    @Override
    public <T extends @Nullable Object> boolean tryLocked(final WorkRun.Action<T> action) {
        final Written done = new Written();
        final boolean ran = record.tryLocked(session -> action.apply(new Recorded(session, done)));
        done.apply();
        return ran;
    }

    @Override
    public WorkRun.Mark mark(final String id, final UnaryOperator<Snapshot> change) {
        final Written done = new Written();
        final WorkRun.Mark mark =
                record.mark(id, before -> withEvents(before, change.apply(before), false, done));
        done.apply();
        return mark;
    }

    @Override
    public Snapshot outcome(final WorkRun.Mark mark, final UnaryOperator<Snapshot> change) {
        final Written done = new Written();
        final Snapshot after =
                record.outcome(
                        mark, before -> withEvents(before, change.apply(before), false, done));
        done.apply();
        return after;
    }

    @Override
    public Snapshot saved(final WorkRun.Mark mark, final UnaryOperator<Snapshot> change) {
        final Written done = new Written();
        final Snapshot after =
                record.saved(mark, before -> withEvents(before, change.apply(before), true, done));
        done.apply();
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
        return record.plan();
    }

    @Override
    public PlanStore.Line commitPlan(final LongFunction<String> line) {
        return record.commitPlan(line);
    }

    /** The record a write puts in place, with the events of what it changes added. */
    Snapshot withEvents(final Snapshot before, final Snapshot after) {
        return withEvents(before, after, false, new Written());
    }

    /**
     * As {@link #withEvents(Snapshot, Snapshot)}, telling whether a save the store wrote ends, and
     * keeping what the plan's notes learn once the write stands.
     */
    private Snapshot withEvents(
            final Snapshot before, final Snapshot after, final boolean saved, final Written done) {
        if (after == before) {
            return after;
        }
        // The run tells the save the store wrote; the board it left is the planner's own.
        done.saved = saved;
        // Read once a write: under the minimal installation no run makes or joins a plan, and an
        // unreadable fact refuses a new run, which might need one, rather than guess its kind.
        final Installation.Fact installation = setup.installation().read();
        if (installation.kind() == Installation.Kind.UNREADABLE) {
            final String reason = Objects.requireNonNull(installation.reason());
            if (starts(before, after)) {
                throw WorkRefusal.installationUnreadable(reason);
            }
            setup.told().accept("No plan events were written: " + reason);
            return after;
        }
        if (installation.kind() == Installation.Kind.MINIMAL) {
            return after;
        }
        final List<PlanStore.Line> lines = new ArrayList<>(after.planEvents());
        try {
            final Maker maker = setup.makers().maker(before, written(before, after));
            // Refused before it stands: a deputy's or an assistant's write says why.
            PlanReasons.given(maker, setup.makers().reason(before), PlanReasons.SAVED);
            final @Nullable Plan plan = plans.current(before);
            for (final PlanEvent event :
                    writes.events(plan, before, after, maker, clock.instant(), saved)) {
                lines.add(new PlanStore.Line(0, setup.codec().line(event)));
                done.took(event);
            }
        } catch (final UnsupportedOperationException noPlan) {
            // A record that keeps no plan writes as it did before plans were kept.
            return after;
        } catch (final WorkRefusal refused) {
            throw refused;
        } catch (final RuntimeException failed) {
            // The board goes on as it did; the plan misses this write's events, which is told.
            setup.told()
                    .accept(
                            "The plan's events of a write were not kept: "
                                    + failed.getClass().getSimpleName()
                                    + ": "
                                    + failed.getMessage());
            return after;
        }
        return lines.size() == after.planEvents().size() ? after : after.withPlanEvents(lines);
    }

    /** Whether a write starts a run, of a story that had none or in place of an ended one. */
    private static boolean starts(final Snapshot before, final Snapshot after) {
        return after.runs().values().stream()
                .anyMatch(
                        run -> {
                            final @Nullable Run was = before.runs().get(run.story());
                            return was == null || !was.id().equals(run.id());
                        });
    }

    /** The one story whose run a write changes, or null when it changes none or several. */
    private static @Nullable String written(final Snapshot before, final Snapshot after) {
        final Set<String> stories = new TreeSet<>(before.runs().keySet());
        stories.addAll(after.runs().keySet());
        stories.removeIf(
                story -> Objects.equals(before.runs().get(story), after.runs().get(story)));
        return stories.size() == 1 ? stories.iterator().next() : null;
    }

    /**
     * What a write tells the plan's notes once it stands: whether it started or ended a plan, and
     * whether it ends a run's save the store wrote. Kept by the writing thread alone.
     */
    private final class Written {
        private boolean started;
        private @Nullable Boolean runs;
        private boolean saved;

        void took(final PlanEvent event) {
            if (event.kind() == EventKind.PLAN_STARTED) {
                started = true;
                runs = Boolean.TRUE;
            } else if (event.kind() == EventKind.PLAN_ENDED) {
                runs = Boolean.FALSE;
            }
        }

        /** Tells the notes, after the write stood; a write that failed threw before this. */
        void apply() {
            if (started && Boolean.TRUE.equals(runs)) {
                plans.started();
            } else if (runs != null) {
                plans.running(runs);
            }
            if (saved) {
                plans.ownSave();
            }
            started = false;
            runs = null;
            saved = false;
        }
    }

    /** A locked session whose writes carry their events. */
    private final class Recorded implements WorkRun.Session {
        private final WorkRun.Session session;
        private final Written done;
        private @Nullable Snapshot seen;

        Recorded(final WorkRun.Session session, final Written done) {
            this.session = session;
            this.done = done;
        }

        @Override
        public Snapshot read() {
            final Snapshot read = session.read();
            seen = read;
            return read;
        }

        @Override
        public void write(final Snapshot snapshot) {
            final Snapshot before = seen == null ? session.read() : seen;
            final Snapshot written = withEvents(before, snapshot, false, done);
            session.write(written);
            seen = null;
        }

        @Override
        public void preflight(final Snapshot snapshot) {
            session.preflight(snapshot);
        }

        @Override
        public void preflightIssue(
                final Snapshot snapshot,
                final org.fuin.porelo.planner.store.Board board,
                final String issue) {
            session.preflightIssue(snapshot, board, issue);
        }
    }
}
