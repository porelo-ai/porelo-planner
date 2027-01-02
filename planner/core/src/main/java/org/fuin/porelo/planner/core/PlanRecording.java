package org.fuin.porelo.planner.core;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.LongFunction;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import org.fuin.porelo.planner.core.features.PlansNow;
import org.fuin.porelo.planner.core.plan.EventKind;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.plan.PlanJournal;
import org.fuin.porelo.planner.core.plan.PlanReasons;
import org.fuin.porelo.planner.core.plan.PlanSetup;
import org.fuin.porelo.planner.core.plan.PlanState;
import org.fuin.porelo.planner.core.plan.PlanWrites;
import org.fuin.porelo.planner.core.plan.PlannerAbsence;
import org.fuin.porelo.planner.core.porelo.Installation;
import org.fuin.porelo.planner.core.work.DeputyItem;
import org.fuin.porelo.planner.core.work.PendingSave;
import org.fuin.porelo.planner.core.work.PlanIds;
import org.fuin.porelo.planner.core.work.ReportedTask;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.RunKeys;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.EndedSaves;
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
    private final Map<String, Plans> plans = new LinkedHashMap<>();

    /** The writes of calls that may save, open now; a plan made meanwhile counts them too. */
    private final java.util.concurrent.atomic.AtomicInteger writing =
            new java.util.concurrent.atomic.AtomicInteger();

    private final Clock clock;
    private final Supplier<Board> board;
    private final Supplier<EndedSaves> ended;

    PlanRecording(
            final WorkRun.Record record,
            final PlanSetup setup,
            final Clock clock,
            final Supplier<Board> board,
            final Supplier<EndedSaves> ended) {
        this.record = record;
        this.board = board;
        this.ended = ended;
        this.setup = setup;
        this.writes = new PlanWrites(setup);
        this.clock = clock;
    }

    @Override
    public Snapshot standing() {
        return record.standing();
    }

    /** Whether the homeserver plans need is being taken out, so no task starts in a chat. */
    boolean homeserverRemoving() {
        return setup.installation().read().kind() == Installation.Kind.HOMESERVER_REMOVING;
    }

    /**
     * The project's newest running plan, else its newest ended plan, of those that can be read: a
     * damaged plan is told and passed over, and refuses only when no other plan can be read.
     *
     * @return the plan's operations, or null while the project has no plan
     */
    @Nullable Plans plans() {
        @Nullable Plans selected = null;
        @Nullable Plan newest = null;
        @Nullable RuntimeException unread = null;
        for (final Plans each : allPlans()) {
            final @Nullable Plan plan;
            try {
                plan = each.plan();
            } catch (final RuntimeException failed) {
                told(each.id(), "was passed over", failed);
                if (unread == null) {
                    unread = failed;
                }
                continue;
            }
            if (plan != null && (newest == null || newer(plan, newest))) {
                selected = each;
                newest = plan;
            }
        }
        if (selected == null && unread != null) {
            throw unread;
        }
        return selected;
    }

    /** Tells that one plan could not be read, the others going on; one refused at its open once. */
    private void told(final String id, final String what, final RuntimeException failed) {
        if (PlanStore.Unavailable.toldAtOpening(failed)) {
            return;
        }
        setup.told()
                .accept(
                        "The plan "
                                + id
                                + " "
                                + what
                                + ": "
                                + failed.getClass().getSimpleName()
                                + ": "
                                + failed.getMessage());
    }

    /** Whether a plan comes before another for the plan paths: running first, then started last. */
    private static boolean newer(final Plan plan, final Plan than) {
        if (plan.running() != than.running()) {
            return plan.running();
        }
        return !plan.started().isBefore(than.started());
    }

    /**
     * The operations of one plan, made on first use; a plan whose first write has not stood yet
     * reads as none.
     *
     * @param id the plan's id
     * @return its operations
     */
    Plans plans(final String id) {
        if (!PlanIds.valid(id)) {
            throw new IllegalArgumentException("A plan's id is 1 to 64 of a-z, 0-9 and -.");
        }
        synchronized (plans) {
            return plans.computeIfAbsent(
                    id, key -> new Plans(key, record, setup, clock, board, ended, writing));
        }
    }

    /**
     * This planner's host id, which with a plan's id names the plan's mark in an issue's {@code
     * Plan} field.
     *
     * @return the host id
     */
    String host() {
        return setup.host();
    }

    /**
     * A new plan's id, as each plan's id is made.
     *
     * @return the id
     */
    String newId() {
        return setup.ids().get();
    }

    /**
     * Every plan of the project: each the record keeps a journal of, and each a run names.
     *
     * @return their operations
     */
    List<Plans> allPlans() {
        final Set<String> ids = new TreeSet<>(record.planIds());
        ids.addAll(named(record.latest()));
        ids.forEach(this::plans);
        synchronized (plans) {
            return List.copyOf(plans.values());
        }
    }

    /**
     * The running plan that holds each story or issue of no story, by its scope or its run.
     *
     * @param work the work record as it stands
     * @return the plan's id by the story's, or the issue's, id
     */
    java.util.Map<String, String> holds(final Snapshot work) {
        final List<org.fuin.porelo.planner.core.plan.Plan> plans = new java.util.ArrayList<>();
        for (final Plans each : allPlans()) {
            final org.fuin.porelo.planner.core.plan.@Nullable Plan plan = each.plan();
            if (plan != null) {
                plans.add(plan);
            }
        }
        return org.fuin.porelo.planner.core.plan.StoryHolds.of(plans, work);
    }

    /** Has every plan read the saves that ended while it was not open. */
    void opened() {
        allPlans().forEach(Plans::opened);
    }

    /** Tells each plan that ran then that the planner did not run for a time. */
    void away(final PlannerAbsence absence) {
        if (setup.installation().read().kind() == Installation.Kind.HOMESERVER_MISSING) {
            return;
        }
        for (final Plans each : allPlans()) {
            try {
                each.away(absence);
            } catch (final RuntimeException failed) {
                told(each.id(), "misses the time the planner was away", failed);
            }
        }
    }

    /**
     * What the project's plans need of this computer's features is judged by; a plan that cannot be
     * read is counted, and stops no other plan's look.
     *
     * @return the facts as they stand, read without waiting
     */
    PlansNow plansNow() {
        final List<Plan> read = new ArrayList<>();
        int unread = 0;
        for (final Plans each : allPlans()) {
            try {
                final @Nullable Plan plan = each.recorded();
                if (plan != null) {
                    read.add(plan);
                }
            } catch (final RuntimeException unreadable) {
                unread++;
            }
        }
        return PlansNow.of(
                read,
                unread,
                record.latest(),
                setup.installation().read().kind() != Installation.Kind.HOMESERVER_MISSING);
    }

    /** Those of the plans named that ended; one that cannot be read is not known to. */
    Set<String> ended(final Set<String> plans) {
        final Set<String> ended = new TreeSet<>();
        for (final String id : plans) {
            try {
                final @Nullable Plan plan = plans(id).recorded();
                if (plan != null && plan.state() == PlanState.ENDED) {
                    ended.add(id);
                }
            } catch (final RuntimeException unreadable) {
                // Not known to have ended: its runs keep waiting for the plan's stock.
            }
        }
        return ended;
    }

    /** The ids of the plans the runs of a record name. */
    static Set<String> named(final Snapshot work) {
        final Set<String> ids = new TreeSet<>();
        work.runs()
                .values()
                .forEach(
                        run -> {
                            final @Nullable String id = run.plan();
                            if (id != null) {
                                ids.add(id);
                            }
                        });
        return ids;
    }

    /**
     * Refuses a draft's release while the homeserver its plan needs is missing or being taken out,
     * on an answer asked for now; it waits for that answer, so it is never called under the work
     * record's lock.
     *
     * @param project the project's name, for the refusal
     * @throws WorkRefusal when no plan may be released now
     */
    void requireRelease(final String project) {
        setup.installation().readForRelease().requireRelease(project);
    }

    /**
     * The plan of a run an order makes: the plan of the run it replaces while that plan runs, else
     * the plan the Start names, which only a draft's release names; none for a Start on a story,
     * which makes no plan and joins none, and none without the homeserver. A run never moves to
     * another plan.
     */
    @Override
    public @Nullable String planFor(final @Nullable Run old, final @Nullable String into) {
        final @Nullable String kept = old == null ? null : old.plan();
        if (kept == null && into == null) {
            return null;
        }
        final Installation.Fact installation = setup.installation().read();
        if (installation.kind() == Installation.Kind.UNREADABLE) {
            throw WorkRefusal.installationUnreadable(Objects.requireNonNull(installation.reason()));
        }
        if (installation.kind() == Installation.Kind.HOMESERVER_MISSING) {
            if (into != null) {
                // A released plan's story never runs beside its plan; it is ordered again later.
                throw WorkRefusal.plansNeedHomeserver();
            }
            return null;
        }
        if (kept != null && runs(kept)) {
            return kept;
        }
        if (into != null && !PlanIds.valid(into)) {
            throw new IllegalArgumentException("A plan's id is 1 to 64 of a-z, 0-9 and -.");
        }
        return into;
    }

    /**
     * Whether a plan runs; one that cannot be read is taken as running, so its story never starts a
     * second plan on a guess.
     */
    private boolean runs(final String id) {
        try {
            final @Nullable Plan plan = plans(id).plan();
            return plan != null && plan.running();
        } catch (final RuntimeException unreadable) {
            told(id, "was not read for a new run", unreadable);
            return true;
        }
    }

    /**
     * Opens a write of a call that may save in every plan of the project, a plan made while it is
     * open included. It waits for nothing; closing it reads the plans.
     *
     * @return closes the write; called once
     */
    Runnable writing() {
        return Plans.writing(writing, () -> allPlans().forEach(Plans::flush));
    }

    /** Writes the deputies of the plans through this record. */
    org.fuin.porelo.planner.core.deputy.DeputyWrites deputies() {
        return new org.fuin.porelo.planner.core.deputy.DeputyWrites(this, setup.codec());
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
    public PlanJournal plan(final String id) {
        return record.plan(id);
    }

    @Override
    public List<PlanStore.Line> commitPlanLines(
            final String id, final LongFunction<List<String>> lines) {
        return record.commitPlanLines(id, lines);
    }

    @Override
    public void commitPlanLines(
            final String id,
            final LongFunction<List<String>> lines,
            final UnaryOperator<Snapshot> change) {
        record.commitPlanLines(id, lines, change);
    }

    @Override
    public void rewritePlan(final String id, final UnaryOperator<byte[]> change) {
        record.rewritePlan(id, change);
    }

    @Override
    public Set<String> planIds() {
        return record.planIds();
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
            final Snapshot before,
            final Snapshot changed,
            final boolean saved,
            final Written done) {
        return DeputyItems.recorded(before, eventful(before, changed, saved, done));
    }

    private Snapshot eventful(
            final Snapshot before,
            final Snapshot changed,
            final boolean saved,
            final Written done) {
        if (changed == before) {
            return changed;
        }
        final Snapshot after =
                ReportedTasks.noted(
                        before,
                        ReportedTasks.settled(before, DeputyItems.settled(before, changed)));
        // Only a plan a run names, before or after, can change by a write of the runs; a write of
        // runs of no plan writes as without the homeserver.
        final Set<String> ids = named(before);
        ids.addAll(named(after));
        if (ids.isEmpty()) {
            return after;
        }
        // The run tells the save the store wrote; the board it left is its plan's own.
        if (saved) {
            done.settled.addAll(settled(before, after));
        }
        // Read once a write: without the homeserver no run makes a plan, and an
        // unreadable fact refuses a new run, which might need one, rather than guess its kind.
        final Installation.Fact installation = setup.installation().read();
        if (installation.kind() == Installation.Kind.UNREADABLE) {
            final String reason = Objects.requireNonNull(installation.reason());
            if (startsInAPlan(before, after)) {
                throw WorkRefusal.installationUnreadable(reason);
            }
            setup.told().accept("No plan events were written: " + reason);
            return after;
        }
        if (installation.kind() == Installation.Kind.HOMESERVER_MISSING) {
            if (startsInAPlan(before, after)) {
                // The homeserver went after the run's plan was chosen.
                throw WorkRefusal.plansNeedHomeserver();
            }
            return after;
        }
        final Map<String, List<PlanStore.Line>> lines = new LinkedHashMap<>(after.planEvents());
        final Snapshot numbered;
        try {
            // An answer and a report name their maker themselves: the deputy's task works for no
            // run
            // of the story.
            final DeputyItem.@Nullable Last answer = DeputyItems.given(before, after);
            final @Nullable ReportedTask report = ReportedTasks.acted(before, after);
            final Maker maker =
                    answer != null
                            ? PlanWrites.answerer(answer)
                            : report != null
                                    ? Maker.task(report.role(), report.by())
                                    : setup.makers().maker(before, written(before, after));
            // Refused before it stands: a deputy's or an assistant's write says why.
            PlanReasons.given(maker, setup.makers().reason(before), PlanReasons.SAVED);
            final Map<String, Plan> current = new LinkedHashMap<>();
            final Set<String> unread = new TreeSet<>();
            final Map<String, Instant> times = new LinkedHashMap<>();
            for (final String id : ids) {
                // One damaged plan misses this write's events; the other plans keep theirs.
                final @Nullable Plan plan;
                try {
                    plan = plans(id).current(before);
                    times.put(id, plans(id).now(plan, before));
                } catch (final UnsupportedOperationException | WorkRefusal whole) {
                    throw whole;
                } catch (final RuntimeException failed) {
                    told(id, "misses the events of a write", failed);
                    unread.add(id);
                    continue;
                }
                if (plan != null) {
                    current.put(id, plan);
                }
            }
            final Instant now = clock.instant();
            final Map<String, List<PlanStore.Line>> given = given(current.keySet(), before, after);
            final Map<String, List<PlanEvent>> made =
                    new LinkedHashMap<>(
                            writes.events(
                                    current,
                                    before,
                                    after,
                                    maker,
                                    id -> times.getOrDefault(id, now),
                                    saved,
                                    decoded(given)));
            // A plan not read would be taken as one not started yet and started again.
            made.keySet().removeAll(unread);
            made.forEach(
                    (id, events) -> {
                        final List<PlanStore.Line> pending =
                                new ArrayList<>(lines.getOrDefault(id, List.of()));
                        // They stand first among the events made.
                        pending.removeAll(given.getOrDefault(id, List.of()));
                        for (final PlanEvent each : events) {
                            final PlanEvent event =
                                    each.kind() == EventKind.PLAN_STARTED
                                            ? Plans.readingFrom(each, ended.get())
                                            : each;
                            pending.add(new PlanStore.Line(0, setup.codec().line(event)));
                            done.took(id, event);
                        }
                        lines.put(id, pending);
                    });
            numbered =
                    ReportedTasks.numbered(
                            DeputyItems.numbered(after, current, made), current, made);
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
        return lines.equals(after.planEvents()) ? numbered : numbered.withPlanEvents(lines);
    }

    /**
     * The record a save writes, with the merges told that it forgets the places of, as no write
     * after it knows them.
     */
    Snapshot merged(final Snapshot work, final Draft draft) {
        final @Nullable String id = draft.original.plan();
        if (id == null || draft.merged.isEmpty()) {
            return work;
        }
        try {
            final @Nullable Plan plan = plans(id).current(work);
            if (plan == null || !setup.installation().read().plansGoOn()) {
                return work;
            }
            final List<PlanEvent> told =
                    writes.merged(
                            plan,
                            draft.original,
                            draft.merged,
                            setup.makers().maker(work),
                            plans(id).now(plan, work));
            if (told.isEmpty()) {
                return work;
            }
            final List<PlanStore.Line> pending =
                    new ArrayList<>(work.planEvents().getOrDefault(id, List.of()));
            told.forEach(each -> pending.add(new PlanStore.Line(0, setup.codec().line(each))));
            final Map<String, List<PlanStore.Line>> lines = new LinkedHashMap<>(work.planEvents());
            lines.put(id, pending);
            return work.withPlanEvents(lines);
        } catch (final RuntimeException failed) {
            // The issue moves on as it did; the plan misses the merge, which is told.
            told(id, "misses a merge", failed);
            return work;
        }
    }

    /** The events a write names itself, not numbered yet, of the plans given. */
    private static Map<String, List<PlanStore.Line>> given(
            final Set<String> plans, final Snapshot before, final Snapshot after) {
        final Map<String, List<PlanStore.Line>> given = new LinkedHashMap<>();
        for (final String id : plans) {
            final List<PlanStore.Line> added =
                    new ArrayList<>(after.planEvents().getOrDefault(id, List.of()));
            added.removeAll(before.planEvents().getOrDefault(id, List.of()));
            added.removeIf(line -> line.revision() != 0);
            if (!added.isEmpty()) {
                given.put(id, added);
            }
        }
        return given;
    }

    private Map<String, List<PlanEvent>> decoded(final Map<String, List<PlanStore.Line>> lines) {
        final Map<String, List<PlanEvent>> events = new LinkedHashMap<>();
        lines.forEach(
                (id, each) ->
                        events.put(
                                id,
                                each.stream()
                                        .map(line -> setup.codec().event(line.line()))
                                        .toList()));
        return events;
    }

    /**
     * Whether a write starts a run that belongs to a plan, of a story that had none or in place of
     * an ended one.
     */
    private static boolean startsInAPlan(final Snapshot before, final Snapshot after) {
        return after.runs().values().stream()
                .anyMatch(
                        run -> {
                            final @Nullable Run was = before.runs().get(RunKeys.of(run));
                            return run.plan() != null
                                    && (was == null || !was.id().equals(run.id()));
                        });
    }

    /**
     * The plans of the runs whose save a write settles: a run that held a pending save before and
     * holds none, or another, after.
     */
    private static Set<String> settled(final Snapshot before, final Snapshot after) {
        final Set<String> ids = new TreeSet<>();
        before.runs()
                .forEach(
                        (story, run) -> {
                            final @Nullable PendingSave was = run.pending();
                            final @Nullable String plan = run.plan();
                            if (was == null || plan == null) {
                                return;
                            }
                            final @Nullable Run now = after.runs().get(story);
                            final @Nullable PendingSave left = now == null ? null : now.pending();
                            if (left == null || !left.id().equals(was.id())) {
                                ids.add(plan);
                            }
                        });
        return ids;
    }

    /** The one story whose run a write changes, or null when it changes none or several. */
    static @Nullable String written(final Snapshot before, final Snapshot after) {
        final Set<String> keys = new TreeSet<>(before.runs().keySet());
        keys.addAll(after.runs().keySet());
        keys.removeIf(key -> Objects.equals(before.runs().get(key), after.runs().get(key)));
        // Two runs of one story changed by one write, as an order that drops an ended plan's run
        // does, are still a write of that story.
        final Set<String> stories = new TreeSet<>();
        keys.forEach(key -> stories.add(RunKeys.story(key)));
        return stories.size() == 1 ? stories.iterator().next() : null;
    }

    /**
     * What a write tells the plans' notes once it stands: which plans it started or ended, and the
     * plans of the runs whose save the store wrote it settles. Kept by the writing thread alone.
     */
    private final class Written {
        private final Set<String> started = new TreeSet<>();
        private final Map<String, Boolean> runs = new LinkedHashMap<>();
        private final Set<String> settled = new TreeSet<>();

        void took(final String id, final PlanEvent event) {
            if (event.kind() == EventKind.PLAN_STARTED) {
                started.add(id);
                runs.put(id, Boolean.TRUE);
            } else if (event.kind() == EventKind.PLAN_ENDED) {
                runs.put(id, Boolean.FALSE);
            }
        }

        /** Tells the notes after the write stood; a failed write threw before this. */
        void apply() {
            runs.forEach(
                    (id, running) -> {
                        if (started.contains(id) && running) {
                            plans(id).started();
                        } else {
                            plans(id).running(running);
                        }
                    });
            // Only the plan whose run's save settled notes the board as its own; another plan's
            // move the board shows is still its to tell.
            settled.forEach(id -> plans(id).ownSave());
            started.clear();
            runs.clear();
            settled.clear();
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
