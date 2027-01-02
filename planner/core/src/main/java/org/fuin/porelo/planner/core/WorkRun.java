package org.fuin.porelo.planner.core;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.fuin.porelo.planner.core.porelo.ReleaseRepositories;
import org.fuin.porelo.planner.core.work.Answer;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.IssueBuild;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.Order;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.RunKeys;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.Start;
import org.fuin.porelo.planner.core.work.Started;
import org.fuin.porelo.planner.core.work.Waits;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.DirectQueue;
import org.fuin.porelo.planner.store.PlanStore;
import org.fuin.porelo.planner.store.PlanningStore;
import org.jspecify.annotations.Nullable;

/**
 * Runs story work under one project record lock. It starts and stops no task itself: the planner
 * does both through Porelo.
 */
public final class WorkRun implements RefusedEventResave {

    /** The analysis module a story's analysis or estimate runs through. */
    private volatile StoryAnalyses analyses = StoryAnalyses.NONE;

    private volatile DraftAnalyses drafts = DraftAnalyses.NONE;

    /** Which functions this machine's Porelo offers. */
    private volatile org.fuin.porelo.planner.core.porelo.OfferedFunctions functions =
            org.fuin.porelo.planner.core.porelo.OfferedFunctions.UNSAID;

    private final RunParts parts;
    private final ItemSaves itemSaves;
    private final DeputySwitches deputySwitches;
    private final BoardAssistants boardAssistants;
    private final MoveReactions reactions;
    private final StageResults results;
    private final ReadingChoices choices;
    private final DeputyAnswers deputy;
    private final GiveBacks giveBacks;
    private final @Nullable PlanRecording recording;
    private final DeputyReports deputyReports;
    private final @Nullable PlanMarks marks;
    private final @Nullable PlanSplits splits;
    private final @Nullable PlanJoins joins;
    private final StartTakes takes;
    private final BuildStarts buildStarts;
    private final PlanReleases releases;
    private final ProjectRules rules;
    private final java.util.function.Consumer<String> told;

    /**
     * Supplies the store, the work rules, durable record and time source without depending on
     * Spring.
     */
    public WorkRun(
            final PlanningStore store,
            final ProjectRules rules,
            final Record record,
            final Clock clock) {
        this(store, rules, record, clock, why -> {});
    }

    /**
     * Supplies the store, durable record and time source, and where the run says in one line why an
     * issue's next step could not be taken, once the run that says so is saved.
     *
     * @param store the planning store
     * @param rules the project's work rules
     * @param record the durable work record
     * @param clock the time source
     * @param told takes one line per issue whose next step is unavailable
     */
    public WorkRun(
            final PlanningStore store,
            final ProjectRules rules,
            final Record record,
            final Clock clock,
            final java.util.function.Consumer<String> told) {
        this(store, rules, record, clock, told, new DirectQueue(store));
    }

    /**
     * Supplies everything above and the queue a run's commands are written through.
     *
     * @param store the planning store
     * @param rules the project's work rules
     * @param record the durable work record
     * @param clock the time source
     * @param told takes one line per issue whose next step is unavailable, and one per save whose
     *     outcome could not be recorded
     * @param queue the project's command queue
     */
    public WorkRun(
            final PlanningStore store,
            final ProjectRules rules,
            final Record record,
            final Clock clock,
            final java.util.function.Consumer<String> told,
            final CommandQueue queue) {
        this(store, rules, record, clock, told, queue, null);
    }

    /**
     * Supplies everything above and the plan's setup, by which each write of the record carries the
     * plan's events of what it changes.
     *
     * @param store the planning store
     * @param rules the project's work rules
     * @param given the durable work record
     * @param clock the time source
     * @param told takes one line per issue whose next step is unavailable, and one per save whose
     *     outcome could not be recorded
     * @param queue the project's command queue
     * @param plan the plan's setup, or null for runs that write no plan
     */
    public WorkRun(
            final PlanningStore store,
            final ProjectRules rules,
            final Record given,
            final Clock clock,
            final java.util.function.Consumer<String> told,
            final CommandQueue queue,
            final org.fuin.porelo.planner.core.plan.@Nullable PlanSetup plan) {
        this(
                store,
                rules,
                given,
                clock,
                told,
                queue,
                plan,
                org.fuin.porelo.planner.core.features.FeatureHolder.none().place("", false));
    }

    /**
     * Supplies everything above and the project's place among the holds on this computer's
     * features, which a release takes and the project's plans are read for.
     *
     * @param store the planning store
     * @param rules the project's work rules
     * @param given the durable work record
     * @param clock the time source
     * @param told takes one line per issue whose next step is unavailable, and one per save whose
     *     outcome could not be recorded
     * @param queue the project's command queue
     * @param plan the plan's setup, or null for runs that write no plan
     * @param features the project's place
     */
    public WorkRun(
            final PlanningStore store,
            final ProjectRules rules,
            final Record given,
            final Clock clock,
            final java.util.function.Consumer<String> told,
            final CommandQueue queue,
            final org.fuin.porelo.planner.core.plan.@Nullable PlanSetup plan,
            final org.fuin.porelo.planner.core.features.FeatureHolder.Place features) {
        this.rules = rules;
        this.told = told;
        final PlanRecording recording =
                plan == null
                        ? null
                        : new PlanRecording(given, plan, clock, store::board, queue::ended);
        this.reactions =
                new MoveReactions(
                        recording == null ? given : recording, queue::ended, store::board, told);
        final Record record = reactions;
        this.recording = recording;
        if (recording != null) {
            features.reads(recording::plansNow);
        }
        this.splits =
                recording == null ? null : new PlanSplits(recording::plans, record, queue, told);
        final PlanRecording drafted = recording;
        this.marks =
                plan == null || drafted == null
                        ? null
                        : new PlanMarks(
                                store,
                                record,
                                queue,
                                plan::host,
                                // Whatever is known of the installation: a running plan keeps its
                                // marks.
                                id -> drafted.plans(id).recorded(),
                                told);
        // The stories a resent report waits on, at most one waiter each.
        final Set<String> waiting = java.util.concurrent.ConcurrentHashMap.newKeySet();
        this.parts =
                new RunParts(
                        p ->
                                new StartOrders(
                                        p,
                                        store,
                                        rules,
                                        record,
                                        clock,
                                        told,
                                        plans ->
                                                recording == null
                                                        ? java.util.Set.of()
                                                        : recording.ended(plans),
                                        work ->
                                                recording == null
                                                        ? java.util.Map.of()
                                                        : recording.holds(work),
                                        () -> analyses),
                        p ->
                                new ReportIntake(
                                        p,
                                        store,
                                        rules,
                                        record,
                                        clock,
                                        waiting,
                                        id -> endedPlans(Set.of(id)).contains(id)),
                        p -> new ReadingPlaces(p, store, rules, record, told, this::endedPlans),
                        p ->
                                new RunSaves(
                                        p,
                                        store,
                                        rules,
                                        record,
                                        told,
                                        queue,
                                        id ->
                                                recording == null
                                                        ? null
                                                        : recording.plans(id).recorded(),
                                        (work, draft) ->
                                                recording == null
                                                        ? work
                                                        : recording.merged(work, draft)));
        this.joins =
                plan == null || drafted == null || marks == null
                        ? null
                        : new PlanJoins(
                                parts,
                                store,
                                rules,
                                record,
                                marks,
                                drafted::plans,
                                plan.codec(),
                                told);
        if (splits != null && joins != null) {
            splits.joins(joins);
        }
        this.deputyReports =
                new DeputyReports(rules, record, parts.saves, clock, recording, this::report);
        this.results = new StageResults(store, record, told, parts.saves);
        this.choices = new ReadingChoices(store, rules, parts.saves);
        this.deputy = new DeputyAnswers(store, rules, parts.saves, clock, recording);
        this.deputySwitches = new DeputySwitches(rules, clock, recording);
        this.itemSaves = new ItemSaves(store, queue);
        this.boardAssistants = new BoardAssistants(record, clock);
        this.giveBacks = new GiveBacks(parts, store, record, told);
        this.takes =
                new StartTakes(
                        store,
                        rules,
                        record,
                        queue,
                        recording == null ? null : recording::host,
                        parts.saves::tell);
        this.buildStarts = new BuildStarts(record, parts.saves::tell, store::board);
        this.releases =
                new PlanReleases(
                        store,
                        rules,
                        recording,
                        marks,
                        (story, to, decision, start) ->
                                parts.orders.order(story, to, decision, start),
                        told,
                        features,
                        () -> drafts,
                        () -> functions);
    }

    /**
     * What a project's plans need of this computer's features is judged by, from its record alone,
     * as for a project whose store cannot be opened.
     *
     * @param record the project's work record
     * @param plan the plan's setup, whose placements are not asked
     * @param clock the time source
     * @return the facts as they stand
     */
    public static org.fuin.porelo.planner.core.features.PlansNow plansNow(
            final Record record,
            final org.fuin.porelo.planner.core.plan.PlanSetup plan,
            final Clock clock) {
        return new PlanRecording(
                        record,
                        plan,
                        clock,
                        WorkRun::noBoard,
                        () -> org.fuin.porelo.planner.store.EndedSaves.NONE)
                .plansNow();
    }

    private static org.fuin.porelo.planner.store.Board noBoard() {
        throw new IllegalStateException("The project is not open.");
    }

    /**
     * The project's work rules, which its runs are judged by.
     *
     * @return the rules
     */
    public ProjectRules rules() {
        return rules;
    }

    /**
     * The ways the board is written beside the runs.
     *
     * @return the saves
     */
    public ItemSaves itemSaves() {
        return itemSaves;
    }

    /**
     * Answers each run with tasks at work over what a batch of moves touches, for the question a
     * person is asked before the moves; writes nothing and takes no lock.
     *
     * @param moves the moves, in the order sent
     * @param laid lays the saves still to be written on a board the store holds
     * @return the runs, each once
     * @throws Moves.Refused when the save would refuse the batch itself
     */
    public List<RunOverMoves> over(final List<Moves.Move> moves, final LaidBoard laid) {
        return parts.saves.over(moves, laid);
    }

    /**
     * The project's newest running plan, else its newest ended plan, which the plan paths answer
     * until every plan path names its plan.
     *
     * @return the plan, or null for runs that write none or a project that has none
     */
    public @Nullable Plans plans() {
        return recording == null ? null : recording.plans();
    }

    /**
     * One plan of the project, by its id.
     *
     * @param id the plan's id
     * @return the plan, or null for runs that write none
     * @throws IllegalArgumentException for an id outside a plan id's form
     */
    public @Nullable Plans plans(final String id) {
        return recording == null ? null : recording.plans(id);
    }

    /**
     * Whether the homeserver plans need is known to be under removal, during which Porelo starts no
     * task in a plan's chat.
     *
     * @return false where it stays or is gone, and where nobody can tell
     */
    public boolean homeserverRemoving() {
        return recording != null && recording.homeserverRemoving();
    }

    /**
     * Every plan of the project, ended ones included.
     *
     * @return the plans, none for runs that write none
     */
    public List<Plans> allPlans() {
        return recording == null ? List.of() : recording.allPlans();
    }

    /**
     * Writes the deputies of the project's plans.
     *
     * @return the writes, or null for runs that write no plan
     */
    public org.fuin.porelo.planner.core.deputy.@Nullable DeputyWrites deputies() {
        return recording == null ? null : recording.deputies();
    }

    /**
     * The running plan that holds each story or issue of no story, by its scope or its run.
     *
     * @return the plan's id by the story's, or the issue's, id; empty for runs that write no plan
     */
    public Map<String, String> storiesHeld() {
        return recording == null ? Map.of() : recording.holds(snapshot());
    }

    /**
     * The plans the runs of a record name that are known to have ended. One that cannot be read is
     * left out, so a plan that may still run keeps its stock.
     *
     * @param work the record
     * @return their ids
     */
    public java.util.Set<String> endedPlans(final org.fuin.porelo.planner.core.work.Snapshot work) {
        return endedPlans(PlanRecording.named(work));
    }

    /**
     * Those of the plans named that are known to have ended; one that cannot be read is left out.
     *
     * @param plans the plans' ids
     * @return the ids of those that ended
     */
    public java.util.Set<String> endedPlans(final java.util.Set<String> plans) {
        return recording == null ? java.util.Set.of() : recording.ended(plans);
    }

    /**
     * Reads the saves that ended before the project was opened, first of all: the runs answer the
     * moves among them and the plans note them. A save made from here on is numbered above what is
     * read.
     */
    public void opened() {
        reactions.opened();
        if (recording != null) {
            recording.opened();
        }
    }

    /**
     * Writes into each plan that ran then that the planner did not run for a time.
     *
     * @param absence the time
     */
    public void away(final org.fuin.porelo.planner.core.plan.PlannerAbsence absence) {
        if (recording != null) {
            recording.away(absence);
        }
    }

    /**
     * Takes what became of the saves that ended since the last look: the run or the result of a
     * save a stop left waiting is settled, the marks of each draft whose release a stop cut off are
     * cleared once no save of them waits any more, and the runs answer the moves. It waits for the
     * work record's lock only while a save from before the opening is still to be settled.
     *
     * @throws RuntimeException when a save from before could not be settled; the next call tries
     *     again
     */
    public void savesEnded() {
        try {
            parts.saves.settleLeft();
            final @Nullable PlanMarks own = marks;
            // A split a stop cut off may have marked issues its plan does not hold yet.
            if (own != null && !marksSettled && !own.waits() && !splitting()) {
                marksSettled = true;
                settleMarks(own);
            }
        } finally {
            reactions.ended();
        }
    }

    private boolean splitting() {
        return splits != null && splits.pending();
    }

    /**
     * The splits of the plans' stories by the plans' assistants.
     *
     * @return them, or null for runs that write no plan
     */
    public @Nullable PlanSplits splits() {
        return splits;
    }

    /** Settles what is noted of marks, the joins a stop cut off first, which keep theirs. */
    private void settleMarks(final PlanMarks own) {
        final @Nullable PlanJoins joining = joins;
        if (joining != null) {
            joining.finish();
        }
        own.settle();
    }

    /** Whether the marks of the releases a stop cut off were looked at since the opening. */
    private volatile boolean marksSettled;

    /**
     * Has the runs look at the board, told after each save that ended and after each read of the
     * tracker: an issue a person works while a task does asks the person, and the run of a story
     * two complete reads in a row lacked goes. It never waits for the work record's lock.
     *
     * @param read the board a read of the tracker found, or null after a save
     */
    public void looked(final org.fuin.porelo.planner.store.@Nullable Board read) {
        reactions.looked(read);
    }

    /**
     * The answers given in place of the person to what a plan's issues ask.
     *
     * @return them
     */
    public DeputyAnswers deputy() {
        return deputy;
    }

    /**
     * The switch of each running plan's deputy.
     *
     * @return it
     */
    public DeputySwitches deputySwitches() {
        return deputySwitches;
    }

    /**
     * The project's drafts of plans and their release.
     *
     * @return them
     */
    public PlanReleases releases() {
        return releases;
    }

    /**
     * The joins of a split's new issues to the project's running plans.
     *
     * @return them, or null for runs that write no plan
     */
    public @Nullable PlanJoins joins() {
        return joins;
    }

    /**
     * Opens a write of a call that may save in every plan of the project, a plan started while it
     * is open included.
     *
     * @return closes the write; called once
     */
    public Runnable writingPlans() {
        return recording == null ? () -> {} : recording.writing();
    }

    /** The queue the run's commands are written through, for the tests of what wires it. */
    CommandQueue queue() {
        return parts.saves.queue();
    }

    /**
     * Clears the {@code Plan} field this planner wrote on each issue not built of every plan of the
     * project that ended, whatever ended it; nothing is written while no such field stands. A clear
     * that fails is told and tried again at the next call.
     *
     * @return the issues whose field was cleared, none for runs that write no plan
     */
    public List<String> clearEndedMarks() {
        final @Nullable PlanMarks own = marks;
        final @Nullable PlanRecording plans = recording;
        if (own == null || plans == null) {
            return List.of();
        }
        settleMarks(own);
        return own.clearEnded(plans.allPlans());
    }

    /**
     * A project writer holds its lock across every record operation in the action; a save in flight
     * marks the record in a short step and records its outcome in another, holding no lock while
     * its commands are written.
     */
    public interface Record {
        /**
         * Reads the last complete written generation without waiting for a writer or repairing it.
         */
        Snapshot latest();

        /**
         * Reads the record as it stands now without waiting for a writer: a run whose save is in
         * flight carries that save's mark, where {@link #latest} answers it as it was last settled.
         *
         * @return the record with the marks of the saves in flight
         */
        Snapshot standing();

        /** Refuses competing writers rather than waiting on a different planner. */
        <T extends @Nullable Object> T locked(Action<T> action);

        /**
         * Runs the action under the writer lock only when it is free at once, and never waits for
         * it; a record that has no other writer to wait for takes it as {@link #locked} does.
         *
         * @param action the action
         * @param <T> what it answers, which the caller keeps itself
         * @return whether the action ran
         */
        default <T extends @Nullable Object> boolean tryLocked(final Action<T> action) {
            locked(action);
            return true;
        }

        /**
         * Marks a save in flight: applies {@code change} to the record as it now stands and writes
         * it, without waiting for a caller of {@link #locked}.
         *
         * @param id the save's own id
         * @param change what the mark changes
         * @return the mark, for its outcome
         */
        Mark mark(String id, java.util.function.UnaryOperator<Snapshot> change);

        /**
         * Records a save's outcome: applies {@code change} to the record as it now stands, writes
         * it and ends the mark; a write that fails leaves the mark standing.
         *
         * @param mark the save's mark
         * @param change what the outcome changes
         * @return the record as it now stands
         */
        Snapshot outcome(Mark mark, java.util.function.UnaryOperator<Snapshot> change);

        /**
         * Records the outcome of a save the store wrote, as {@link #outcome} does; a record that
         * keeps the plan's events tells it apart, since only such a save moved items.
         *
         * @param mark the save's mark
         * @param change what the outcome changes
         * @return the record as it now stands
         */
        default Snapshot saved(
                final Mark mark, final java.util.function.UnaryOperator<Snapshot> change) {
            return outcome(mark, change);
        }

        /**
         * Ends a mark with nothing written; the record keeps what the mark wrote, for the repair at
         * the next open.
         *
         * @param mark the save's mark
         */
        void abandon(Mark mark);

        /**
         * Waits, at most the record's own bound, until no mark of that id stands.
         *
         * @param id the save's id
         * @return whether no such mark stands any more
         */
        boolean awaitEnded(String id);

        /**
         * The journal of the project's plan, opened with the record: events a write of the record
         * carries as pending are committed by that write and appended to the plan's log by it.
         *
         * @return the journal
         * @throws UnsupportedOperationException for a record that keeps no plan
         */
        default org.fuin.porelo.planner.core.plan.PlanJournal plan(final String id) {
            throw new UnsupportedOperationException("This work record keeps no plan");
        }

        /**
         * The ids of the plans whose journals the record keeps, ended ones included.
         *
         * @return the ids
         */
        default java.util.Set<String> planIds() {
            return java.util.Set.of();
        }

        /**
         * The plan a new run an order makes belongs to, asked under the record's lock before the
         * run is written.
         *
         * @param old the run of the story the new run replaces, or null for none
         * @param into the plan the Start names, or null for none
         * @return the plan's id, or null for a run of no plan or a record that keeps none
         * @throws WorkRefusal {@code InstallationUnreadable} when the installation cannot be read,
         *     {@code PlansNeedHomeserver} when the Start names a plan and the homeserver is missing
         */
        default @Nullable String planFor(final @Nullable Run old, final @Nullable String into) {
            return null;
        }

        /**
         * Commits a change of the plan alone under the record's lock: gives the next revision, asks
         * for the event's line with it, appends and forces it before it answers.
         *
         * @param line builds the event's line with its revision; it may throw to refuse the change
         * @return the line committed
         * @throws UnsupportedOperationException for a record that keeps no plan
         */
        default org.fuin.porelo.planner.store.PlanStore.Line commitPlan(
                final String id, final java.util.function.LongFunction<String> line) {
            return commitPlanLines(id, revision -> java.util.List.of(line.apply(revision)))
                    .getFirst();
        }

        /**
         * Commits a change of the plan alone as {@link #commitPlan} does, as several events in one
         * write: all of them stand or none does.
         *
         * @param id the plan's id
         * @param lines builds the events' lines, the first for the revision given and each further
         *     one for the next; none changes nothing, and it may throw to refuse the change
         * @return the lines committed
         * @throws UnsupportedOperationException for a record that keeps no plan
         */
        default java.util.List<org.fuin.porelo.planner.store.PlanStore.Line> commitPlanLines(
                final String id,
                final java.util.function.LongFunction<java.util.List<String>> lines) {
            throw new UnsupportedOperationException("This work record keeps no plan");
        }

        /**
         * Commits a change of the plan as {@link #commitPlanLines(String,
         * java.util.function.LongFunction)} does, together with a change of the record, in one
         * write of the record: both stand or neither does.
         *
         * @param id the plan's id
         * @param lines builds the events' lines, the first for the revision given and each further
         *     one for the next; it may throw to refuse the change
         * @param change what changes in the record as it stands then
         * @throws UnsupportedOperationException for a record that keeps no plan
         */
        default void commitPlanLines(
                final String id,
                final java.util.function.LongFunction<java.util.List<String>> lines,
                final java.util.function.UnaryOperator<Snapshot> change) {
            throw new UnsupportedOperationException("This work record keeps no plan");
        }

        /**
         * Replaces a plan's file under the record's lock by a change that is none of the plan's
         * own: what is kept beside the plan. It makes no event and moves no revision, and nobody is
         * told.
         *
         * @param id the plan's id
         * @param change the file's bytes after the change, made from those with every event of the
         *     log applied; the very bytes given write nothing, and what it throws refuses the
         *     change with the file as it was
         * @throws org.fuin.porelo.planner.store.PlanStore.Unavailable when the plan has no file yet
         *     or it cannot be read or written; the change is then refused
         * @throws UnsupportedOperationException for a record that keeps no plan
         */
        default void rewritePlan(
                final String id, final java.util.function.UnaryOperator<byte[]> change) {
            throw new UnsupportedOperationException("This work record keeps no plan");
        }
    }

    /** A save's mark on the record, between the step that marks and the one that settles it. */
    public interface Mark {
        /**
         * Answers the id the save gave its mark.
         *
         * @return the id
         */
        String id();
    }

    /** A unit of work performed entirely inside the record lock. */
    @FunctionalInterface
    public interface Action<T extends @Nullable Object> {
        /** Uses the locked record session. */
        T apply(Session session);
    }

    /** The locked record, with a capacity check before any store save. */
    public interface Session {
        /** Reads a bounded, validated snapshot inside the lock. */
        Snapshot read();

        /** Durably replaces the complete record before returning. */
        void write(Snapshot snapshot);

        /** Refuses a record that cannot be published, including space reserved for active ends. */
        void preflight(Snapshot snapshot);

        /** Also checks the issue carried by a reading decision before its state is saved. */
        default void preflightIssue(
                final Snapshot snapshot, final Board board, final String issue) {
            preflight(snapshot);
        }
    }

    /**
     * The reasons a Start from a raised row may pass over; a blocked task said it cannot go on
     * unless something changes, so BLOCKED is none of them.
     */
    public static final Set<String> PASSABLE =
            Set.of(
                    "NEXT_STEP_UNAVAILABLE",
                    "SAVE_REFUSED",
                    "STOPPED",
                    "FAILED",
                    ReportedTasks.STOPPED_ON_REPORT);

    /**
     * The reason an issue asks the person when what was read at its kept place, or a later author's
     * end, names another task or place than the one kept; nothing kept changes and nothing moves.
     */
    public static final String PLACE_CHANGED = "PLACE_CHANGED";

    /** Returns a proposal using recorded activity and refusing lost runs. */
    public WorkProposal propose(final String story, final String to) {
        return parts.orders.propose(story, to);
    }

    /**
     * Returns a proposal for the story's issues {@code issues}, or its own when null, using
     * recorded activity and refusing lost runs; a halted run is proposed for, since only its own
     * pass-over may start it again, which the order checks.
     */
    public WorkProposal propose(
            final String story, final String to, final @Nullable List<String> issues) {
        return parts.orders.propose(story, to, issues);
    }

    /**
     * A proposal with what the stock of its Start has to name, read before a run exists.
     *
     * @param proposal the proposal
     * @param release what the stock's release has to name
     * @param issue the one issue the work is for: the one the Start names, where it names exactly
     *     one and the run would hold back no other; null for the work of a story
     * @param analysis the analysis the Start would make, or null for a stage's work
     */
    public record Proposed(
            WorkProposal proposal,
            ReleaseRepositories release,
            @Nullable String issue,
            StoryAnalyses.@Nullable Proposal analysis) {

        /**
         * A proposal of a stage's work.
         *
         * @param proposal the proposal
         * @param release what the stock's release has to name
         * @param issue the one issue the work is for, or null
         */
        public Proposed(
                final WorkProposal proposal,
                final ReleaseRepositories release,
                final @Nullable String issue) {
            this(proposal, release, issue, null);
        }
    }

    /**
     * Returns a proposal as {@link #propose(String, String, List)} does, with what the stock of its
     * Start has to name and the one issue the work is for.
     *
     * @param story the story
     * @param to the working state
     * @param issues the story's issues named, or null for its own
     * @return the proposal and its release
     */
    public Proposed proposed(
            final String story, final String to, final @Nullable List<String> issues) {
        return parts.orders.proposed(story, to, issues);
    }

    /**
     * The issues a start with these choices reworks from outside their reading, judged as its order
     * judges it but writing nothing.
     *
     * @param storyId the story
     * @param to the working state
     * @param decision the person's choices, the findings among them
     * @param start the run it replaces and the reason it passes over, as the person saw them
     * @return the issues whose Findings the person's findings are written as
     * @throws WorkRefusal as the order refuses on the board as it stands, or its findings
     */
    public List<String> reworkedFromOutside(
            final String storyId,
            final String to,
            final WorkOrder.Decision decision,
            final Start start) {
        return parts.orders.reworkedFromOutside(storyId, to, decision, start);
    }

    /** Orders work naming no run, retaining completed readings and their allowances. */
    public Order order(final String storyId, final String to, final WorkOrder.Decision decision) {
        return parts.orders.order(storyId, to, decision);
    }

    /**
     * Replaces the story's run with a new one, retaining completed readings and their allowances.
     *
     * @param storyId the story
     * @param to the working state
     * @param decision the person's choices
     * @param start the run it replaces and the reason it passes over, as the person saw them
     * @return the offers the planner starts
     * @throws WorkRefusal {@code RunChanged} when the run or reason named is not the one standing,
     *     or when unstarted offers stand and the Start does not name their run
     */
    public Order order(
            final String storyId,
            final String to,
            final WorkOrder.Decision decision,
            final Start start) {
        return parts.orders.order(storyId, to, decision, start);
    }

    /**
     * Accepts one checked report, replaying an identical report without another save or judgment.
     */
    public Answer report(final String task, final Report report) {
        return parts.intake.report(task, report);
    }

    /**
     * Whether a landing of an offer's work would be taken as its end stands, so one that would not
     * is never offered.
     *
     * @param snapshot the work record
     * @param offer the offer's id
     * @return true for work that ended done and has not landed
     */
    public static boolean takesLanding(final Snapshot snapshot, final String offer) {
        return snapshot.runs().values().stream()
                .flatMap(run -> run.offers().stream())
                .anyMatch(o -> o.id().equals(offer) && ReadingPlaces.takesLanding(o));
    }

    /**
     * Whether a finished task's end left work and an issue of it still asks the person for that.
     *
     * @param run the run
     * @param offer an offer of it
     * @return true while the landing of that work is waited for
     */
    public static boolean asksForLeftWork(final Run run, final Offer offer) {
        return !ReportIntake.askingForLeftWork(run, offer).isEmpty();
    }

    /**
     * Takes the landing of work a finished task had left unpushed, once all of it landed: its end
     * is judged again as one whose work arrived, so its issues that still ask for it go on as after
     * any finished build. One answered or moved since stays as it is.
     *
     * @param task the task
     * @param report the task's end as it reads now, with nothing unpushed and where the work
     *     landed; the caller has made sure that the task holds nothing any more and that its last
     *     push is what landed
     * @return the run with the offers that follow
     * @throws WorkRefusal {@code TaskEventConflict} where no issue of the task asks for its work,
     *     or where the end as it reads now is not done
     */
    public Answer landedAfterAll(final String task, final Report report) {
        return parts.intake.landedAfterAll(task, report);
    }

    /**
     * The reports of the plans' deputies on tasks of their plans.
     *
     * @return them
     */
    public DeputyReports deputyReports() {
        return deputyReports;
    }

    /**
     * The held saves a run takes to save again: each keeps a task's end the store refused before it
     * wrote, while the run is not halted and no save of it is in flight.
     *
     * @param run the run
     * @return the saves' ids
     */
    public static List<String> resavable(final Run run) {
        return ReportIntake.resavable(run);
    }

    /**
     * Whether a run keeps a task's end under a held save, also while another save of it is in
     * flight.
     *
     * @param run the run
     * @param group the save's id
     * @return false for a halted run
     */
    public static boolean keeps(final Run run, final String group) {
        return ReportIntake.kept(run, group) != null;
    }

    @Override
    public boolean resavable(final String group) {
        return parts.intake.resavable(group);
    }

    @Override
    public Board resave(final String group) {
        return parts.intake.resave(group);
    }

    @Override
    public Board resave(final String group, final Predicate<String> stands) {
        return parts.intake.resave(group, stands);
    }

    /** What a read of a kept place did. */
    public enum PlaceOutcome {
        /**
         * The read changed what is kept of the issue, a new version of its answer or the end of the
         * stop an unreadable read made, and it asks for no step.
         */
        KEPT,
        /** The read is of the kept place and keeps or changes nothing. */
        UNCHANGED,
        /**
         * The read names another task or place: the issue asks the person, nothing kept changed.
         */
        PLACE_CHANGED,
        /** The run's save is in flight, so nothing is judged now; the next read tries again. */
        WAITING,
        /** Points stand open at the place: the issue went back to rework, its author offered. */
        REWORK,
        /** The issue now asks the person, for a reason the read gave, and nothing moved. */
        NEEDS_YOU,
        /**
         * A new head stands at the place, or work landed there that no reader read: a task that
         * reads it is offered, nothing moved.
         */
        READING_OFFERED,
        /** The work is done at the place: its issue moved on to Review. */
        DONE
    }

    /**
     * The reason an issue asks the person when its push was rejected with nothing open, so no
     * rework can say what to change.
     */
    public static final String REJECTED_WITHOUT_POINTS = "REJECTED_WITHOUT_POINTS";

    /** The reason an issue asks the person when its pull request was closed unmerged. */
    public static final String PLACE_CLOSED = "PLACE_CLOSED";

    /**
     * The reason an issue asks the person when its place merged another head than the last one read
     * there, or one when none was read.
     */
    public static final String MERGED_OTHER_HEAD = "MERGED_OTHER_HEAD";

    /** The reason an issue asks the person when its author runs at its place are used up. */
    public static final String REVIEW_ROUNDS_USED = "REVIEW_ROUNDS_USED";

    /**
     * The reason an issue asks the person when what is open at its place cannot be read, wholly or
     * in part; it is read again on the next read.
     */
    public static final String PLACE_UNREADABLE = "PLACE_UNREADABLE";

    /**
     * The reason an issue asks the person when Porelo refused the Start of its offered task; the
     * offer stays offered, and the refusal stands on it.
     */
    public static final String START_REFUSED = "START_REFUSED";

    /**
     * The reason an issue asks the person when Porelo would not stop the task of its started offer
     * because it holds work; the task and the issue's lane stay, and the offer carries Porelo's
     * words.
     */
    public static final String STOP_HELD = "STOP_HELD";

    /**
     * The reason an issue asks the person when its offer found no certified key for one polling
     * period; the offer is started once a start draws a key, or dropped with its run. Porelo's
     * refusal of the offer replaces it.
     */
    public static final String NO_CERTIFIED_KEY = "NO_CERTIFIED_KEY";

    /**
     * The reason an issue asks the person when its offer found keys left in its stock for one
     * polling period, but none whose release names the offer's repository, or the whole project for
     * an offer that reads every repository; it ends as {@link #NO_CERTIFIED_KEY} does, and the two
     * replace each other when the cause changes.
     */
    public static final String NOT_RELEASED = "NOT_RELEASED";

    /**
     * Whether a reason asks for a key: none left in the stock, or none released for the offer.
     *
     * @param reason an issue's reason
     * @return true for {@link #NO_CERTIFIED_KEY} and {@link #NOT_RELEASED}
     */
    public static boolean forKey(final String reason) {
        return reason.equals(NO_CERTIFIED_KEY) || reason.equals(NOT_RELEASED);
    }

    /**
     * The reason an issue asks the person when Porelo holds the result of its stage's task but the
     * planner cannot take it for want of access to the forge; it is taken when the task hands it in
     * again after access is given. The reason ends with that save, a later hand-in refused or found
     * missing, a stop, a halt or the person's move.
     */
    public static final String RESULT_WAITS = "RESULT_WAITS";

    /** The name of the refusal an offer carries while its task holds work Porelo would not stop. */
    public static final String HOLDS_WORK = "HoldsWork";

    /** The name of the refusal an offer carries while a stop of its task is not yet answered. */
    public static final String STOP_PENDING = "StopPending";

    /**
     * The tasks started for the offers of every run, read without waiting for a save in flight.
     *
     * @return each task, in its run's order
     */
    public List<Started> started() {
        return parts.places.started();
    }

    /**
     * Whether a started offer's task hands back a result that no outcome is recorded for yet, so
     * its result is to be taken before its end.
     *
     * @param snapshot the run record
     * @param offer an offer
     * @return true while the offer awaits its result's outcome
     */
    public static boolean awaitsResult(final Snapshot snapshot, final Offer offer) {
        final HandedResults.Handed kept = HandedResults.told(snapshot, offer.id());
        return offer.status().equals("STARTED")
                && RunSaves.staged(offer.binding())
                && offer.binding().rule().result() != null
                && (kept == null || HandedResults.again(kept));
    }

    /**
     * Whether an offer of a run is at work: started, or the ended author's offer whose task the
     * person started again by hand at the place its work still waits at, until that run ends.
     *
     * @param run the run
     * @param offer an offer of the run
     * @param board the board the issue's place is judged on, or null for a bound unchecked against
     *     it
     * @return true while it works
     */
    public static boolean atWork(final Run run, final Offer offer, final @Nullable Board board) {
        return ReadingPlaces.atWork(run, offer, board);
    }

    /**
     * Whether the person's run started by hand in the task of an issue's kept place works there:
     * the run is neither stopped nor halted, and the issue's work still waits where its author's
     * end left it.
     *
     * @param run the run
     * @param issue the issue
     * @param board the board the issue's place is judged on, or null for a bound unchecked against
     *     it
     * @return true while that run works
     */
    public static boolean againAt(final Run run, final String issue, final @Nullable Board board) {
        return ReadingPlaces.againAt(run, issue, board);
    }

    /**
     * The run whose stopped reading of an issue waits for a choice: the newest of those given that
     * is neither stopped nor halted, while the issue stands where it was read and no person works
     * it. The choice is made on this run, so what is shown of the issue is told from it too.
     *
     * @param board the board
     * @param runs the runs looked through
     * @param issue the issue
     * @return the run, or null where no reading of the issue waits
     */
    public static @Nullable Run readingWaits(
            final Board board, final java.util.Collection<Run> runs, final String issue) {
        return ReadingChoices.waiting(board, runs, issue);
    }

    /**
     * The issues whose work still waits at a kept place, read without waiting for a save in flight:
     * never one moved on from where its author's end left it, nor one an offer of its run binds.
     *
     * @return each such issue with its place
     */
    public List<Waits> waiting() {
        return parts.places.waiting();
    }

    /**
     * Whether an issue's work waits at the place its run keeps: the run neither stopped nor halted,
     * and the work still waiting there as {@link #waiting()} reads it.
     *
     * @param board the board the issue's place is judged on
     * @param run the run
     * @param issue the issue
     * @return true while the work waits at its kept place
     */
    public static boolean placeWaits(final Board board, final Run run, final String issue) {
        return ReadingPlaces.placeWaits(board, run, issue);
    }

    /**
     * Ends the stop of each issue that asks the person because what is open at its place could not
     * be read, once its work no longer waits there: moved on by hand, bound by an offer of its run,
     * or its place given up. A stop for any other reason stands; a stopped or halted run and one
     * whose save is in flight are left as they are.
     *
     * @return the stories whose runs changed, none when nothing did
     */
    public Set<String> placesLeft() {
        return parts.places.placesLeft();
    }

    /**
     * The offers of a run made without any request of the window's, which may wait for the planner
     * to start them, unchecked against the board: an author's rework at its kept place or a
     * reviewer there, or the building work of an issue its Start held back, following no end; never
     * an order's own offers, nor an end's. What the window is given is {@link #placeStarts(Run,
     * Board, Work)}; this answers at most as much, for a bound.
     *
     * @param run the run
     * @return those offers, none for a stopped or halted run
     */
    public static List<Offered> placeStarts(final Run run) {
        return ReadingPlaces.placeStarts(run);
    }

    /**
     * The offers of a run the planner starts without the person, as {@link #placeStarts(Run)}
     * answers them, a freed issue's building work only while its issue is still free to be built on
     * the board as it stands: one whose blocker went back to rework, or that was moved or became a
     * person's since, waits, and is served again once it is free again.
     *
     * @param run the run
     * @param board the board as it stands
     * @param work the project's work rules
     * @return those offers, none for a stopped or halted run
     */
    public static List<Offered> placeStarts(final Run run, final Board board, final Work work) {
        return ReadingPlaces.placeStarts(run, board, work);
    }

    /**
     * The issues a run holds back that its building rule would take once nothing blocks them, each
     * of which will want a key: of its story, where the rule takes from and an agent's.
     *
     * @param run the run
     * @param board the board as it stands
     * @param work the project's work rules
     * @return them, none for a stopped or halted run
     */
    public static List<String> waitingToStart(final Run run, final Board board, final Work work) {
        return ReadingPlaces.waitingToStart(run, board, work);
    }

    /**
     * Whether an offer of a run has the shape of a freed issue's building work: an author's builder
     * of one issue at no place, into the run's own working state under a rule that hands back no
     * result and reads nothing, and that is given nothing and reads nothing itself.
     *
     * @param run the run
     * @param offer the offer
     * @return true for that shape
     */
    public static boolean freedOffer(final Run run, final Offer offer) {
        return ReadingPlaces.freedOffer(run, offer);
    }

    /**
     * Offers the building work of each issue a run's Start held back by a blocker or a wait, once
     * nothing holds it back any more, so it starts without the person: one story's run at a time,
     * each judged on a fresh read of the record and the board. A run that is stopped, halted, has a
     * save in flight or works under any rule but the building one offers nothing; an issue is
     * offered only while it stands where that rule takes from, is an agent's, holds no warning, its
     * story none either, no run offers or works it already, and none of its waits holds as the
     * tracker answers them when it would be offered. It leaves the issues held back once offered,
     * so it is offered once; an offer not started whose issue is no longer free is taken back and
     * its issue held back again, to be offered anew once it is free. An issue whose work cannot be
     * built is told and stays held back; a run that fails is told and left as it stood. The tracker
     * is asked outside the record's lock; a run whose tracker read fails is told, offers nothing
     * new and still takes back what is no longer free. A run of an ended plan offers nothing new,
     * as nothing of such a plan starts.
     *
     * <p>A plan's run keeps the blockers each issue waited for, since a blocker's link goes once it
     * is done: one sent back before the issue's work started holds the issue again.
     *
     * @return the stories whose runs changed, none when nothing was offered or taken back
     */
    public Set<String> freed() {
        return parts.places.freed();
    }

    /**
     * Gives back what each offer took on the board that ended without its task starting - refused,
     * stopped, replaced, voided, halted, dropped, its story gone or its wait for a key run out:
     * each issue its own take moved to the working state goes back to the state it came from, in
     * one write per offer checked against the versions read just before, outside the record's lock;
     * the take is cleared once written. A write the store refused before writing, as busy or
     * rate-limited, stays owed for the next pass. Where an issue of the take is no longer in the
     * working state, nothing of it is given back, the take is cleared and each of its issues asks
     * the person under {@code NEXT_STEP_UNAVAILABLE}; an issue another offer took or works on since
     * is left to it. A write that may have written in part halts the run, as a run's save does. No
     * issue an offer of this planner did not take is ever moved.
     *
     * @return the stories whose runs changed, none when nothing did
     */
    public Set<String> giveBack() {
        return giveBacks.pass();
    }

    /**
     * Takes what was read of an issue's kept place from Porelo, never waiting for a save in flight.
     * A read naming another task or place than the one kept changes nothing kept and moves nothing:
     * the issue asks the person, under {@link #PLACE_CHANGED}, with one line naming both. A
     * complete answer at the kept place is kept once per version and judged on every read: points
     * or findings open there with nothing held and no run of the issue bound send the issue back to
     * rework and offer its author again at the place, under the same task's name, while its author
     * runs there are not used up ({@link #REVIEW_ROUNDS_USED}); a rejection with nothing open asks
     * the person ({@link #REJECTED_WITHOUT_POINTS}). An incomplete answer, or none, keeps nothing
     * and asks the person ({@link #PLACE_UNREADABLE}) until a complete one is read, naming Porelo's
     * reason by its name alone. A reason asked once is neither written nor told again, and no read
     * replaces another reason the issue asks for but an unreadable read's, except that an
     * unreadable read replaces the ask that no rework could be offered for the place's points. An
     * issue moved on from where its author's end left it, bound by an offer of its run, or whose
     * place a run started by hand still works at, takes nothing from a read. A read whose save the
     * store refused before writing, for items changed meanwhile, is judged once more.
     *
     * @param story the story whose run keeps the place
     * @param issue the issue
     * @param found what was read
     * @return what the read did
     * @throws WorkRefusal {@code NoSuchStory} for a story without a run, {@code RunChanged} for an
     *     issue whose run keeps no place
     */
    public PlaceOutcome placeRead(final String story, final String issue, final PlaceRead found) {
        return parts.places.placeRead(story, issue, found);
    }

    /**
     * Sets the analysis module the planner runs a story's analysis or estimate through.
     *
     * @param analyses the module, as the app runs it
     */
    public void analyses(final StoryAnalyses analyses) {
        this.analyses = analyses;
    }

    /**
     * Moves the story's issues on once the person accepted the analysis its run names; does nothing
     * while it is not accepted, or where the run names none.
     *
     * @param story the story
     */
    public void analysisAccepted(final String story) {
        parts.orders.analysisAccepted(story);
    }

    /**
     * Sets the analysis module the planner runs a draft's analysis through.
     *
     * @param drafts the module, as the app runs it
     */
    public void draftAnalyses(final DraftAnalyses drafts) {
        this.drafts = drafts;
    }

    /**
     * Sets what says which functions this machine's Porelo offers.
     *
     * @param functions asks Porelo
     */
    public void functions(final org.fuin.porelo.planner.core.porelo.OfferedFunctions functions) {
        this.functions = functions;
    }

    /**
     * Which functions this machine's Porelo offers, asked anew.
     *
     * @return the functions, or null where Porelo did not say
     */
    public java.util.@Nullable Set<String> offeredFunctions() {
        return functions.read();
    }

    /**
     * Refuses the order of a story's work this machine's Porelo cannot carry. It asks Porelo anew,
     * so it is never called under the record's lock. An order that replaces a run of a running plan
     * stays in that plan, so its starts name the plan's conversation; any other joins no plan.
     *
     * @param project the project's name, for the refusal
     * @param story the story ordered
     * @param start the Start as given, which may name the run it replaces
     * @param to the working state ordered
     * @throws WorkRefusal {@code FunctionsNotOffered} naming every missing function, or as the
     *     order itself where the installation cannot be read for a run of a plan
     */
    public void requireFunctions(
            final String project, final String story, final Start start, final String to) {
        final Snapshot stands = snapshot();
        final @Nullable Run replaced = stands.runs().get(StartOrders.key(stands, story, start));
        final boolean conversation = recording != null && recording.planFor(replaced, null) != null;
        final List<String> missing =
                org.fuin.porelo.planner.core.porelo.NeededFunctions.missing(
                        functions.read(),
                        conversation,
                        StageOrder.givesFiles(rules.current().rules().get(to)));
        if (!missing.isEmpty()) {
            throw WorkRefusal.functionsNotOffered(
                    project,
                    missing,
                    org.fuin.porelo.planner.core.porelo.NeededFunctions.words(missing));
        }
    }

    /**
     * A draft's checks with its analysis's, as a release judges them.
     *
     * @param checks the draft's other checks
     * @param draft the draft
     * @return the checks, last ANALYSIS_NOT_MADE while it has no analysis, or ANALYSIS_NOT_ACCEPTED
     *     while the one it has is not accepted
     */
    public List<org.fuin.porelo.planner.core.plan.DraftCheck.Check> draftChecked(
            final List<org.fuin.porelo.planner.core.plan.DraftCheck.Check> checks,
            final org.fuin.porelo.planner.core.plan.Plan draft) {
        return releases.analysisChecked(checks, draft);
    }

    /**
     * The analysis of the draft's stories as they are now that stands.
     *
     * @param draft the draft
     * @return the analysis's id, or null where none of these stories stands or no module runs
     */
    public @Nullable String draftAnalysis(final org.fuin.porelo.planner.core.plan.Plan draft) {
        return drafts.runs() ? DraftAnalyses.covering(draft, drafts) : null;
    }

    /**
     * Moves on the issues of an accepted draft's analysis that stand where a rule asking for an
     * analysis or an estimate takes from, each to that rule's done state, as an accepted story
     * analysis moves its issues; an issue standing anywhere else stays, and so does one the
     * accepted analysis keeps.
     *
     * @param analysis the analysis's id
     * @param issues the issues of its stories
     * @return whether the moves were written, or there were none
     */
    public boolean draftAnalysisAccepted(final String analysis, final List<String> issues) {
        return parts.orders.analyzed(analysis, moving(analysis, issues));
    }

    /**
     * What the acceptance of an analysis moves by the board as it stands, as {@link
     * #analysisAccepted} and {@link #draftAnalysisAccepted} do it, writing nothing.
     *
     * @param analysis the analysis's id
     * @param ofDraft the issues of a plan draft's analysis, none for any other
     * @param kept the issues that stay, since their analysis was rejected or nobody gave them one
     * @return the state each issue goes to, by issue
     */
    public Map<String, String> acceptedMoves(
            final String analysis, final List<String> ofDraft, final Set<String> kept) {
        return parts.orders.acceptedMoves(analysis, ofDraft, kept);
    }

    /**
     * Moves on the issues of every run whose analysis the person accepted and whose moves did not
     * stand yet, and moves back those of a run whose analysis ended without it: tried again on the
     * analyses' poll and at the project's opening.
     */
    public void analysesAccepted() {
        parts.orders.analysesAccepted();
    }

    /**
     * Tries again the moves of accepted drafts' analyses that were not written. After the project
     * opened it also looks once at each draft whose analysis is accepted, as a stop may have come
     * between the acceptance and its moves, and moves what the acceptance itself moves, never an
     * issue the draft alone holds; a draft that cannot be read is told once, holds up no other and
     * is looked at again at the next call. Called on the analyses' poll, never at the opening.
     */
    public synchronized void draftAnalysesAccepted() {
        final List<Plans> look = draftsLeft == null ? allPlans() : draftsLeft;
        final Map<String, List<String>> more = new java.util.LinkedHashMap<>();
        final List<Plans> unread = new java.util.ArrayList<>();
        for (final Plans plans : look) {
            try {
                acceptedDraft(plans, more);
            } catch (final PlanStore.Unavailable failed) {
                // The store tells a plan it cannot read, once.
                unread.add(plans);
            } catch (final RuntimeException failed) {
                unread.add(plans);
                if (draftsLeft == null) {
                    told.accept(
                            "The draft "
                                    + plans.id()
                                    + " is looked at again, since its analysis cannot be read: "
                                    + failed.getMessage());
                }
            }
        }
        draftsLeft = List.copyOf(unread);
        parts.orders.draftAnalysesAccepted(more);
    }

    /** Adds the issues to move where the plan is a draft whose analysis is accepted. */
    private void acceptedDraft(final Plans plans, final Map<String, List<String>> more) {
        // As recorded: plan() names no plan while Porelo's installation cannot be read.
        final org.fuin.porelo.planner.core.plan.@Nullable Plan plan = plans.recorded();
        if (plan == null || plan.state() != org.fuin.porelo.planner.core.plan.PlanState.DRAFT) {
            return;
        }
        final @Nullable String analysis = draftAnalysis(plan);
        if (analysis != null && drafts.accepted(analysis)) {
            more.put(analysis, moving(analysis, drafts.issues(analysis)));
        }
    }

    /** The issues an accepted draft's analysis moves: all but those it leaves where they stand. */
    private List<String> moving(final String analysis, final List<String> issues) {
        final Set<String> kept = drafts.kept(analysis);
        return issues.stream().filter(issue -> !kept.contains(issue)).toList();
    }

    /** The drafts still to look at since the project opened, or null before the first look. */
    private @Nullable List<Plans> draftsLeft;

    /**
     * Reads the run as last written, without waiting for a save in flight and without inferring
     * anything from a working state when its record was lost.
     */
    public @Nullable Run work(final String story) {
        return parts.saves.work(story);
    }

    /**
     * Repairs the record once, as a project opens and its queue settled what a stop cut off: a run
     * or a result a save left pending, which only a save that died midway leaves, is settled by
     * what the queue knows of that save, and readers of an older record are named their builds. One
     * whose save still waits stays pending until {@link #savesEnded} finds it ended. Neither
     * readers nor writers repair, since a run pending while they read is a save's own in flight.
     */
    public void repair() {
        parts.saves.repair();
    }

    /**
     * The ids of the saves the record marks, of runs and of results.
     *
     * @param snapshot the record as it stands
     * @return the ids
     */
    public static Set<String> marked(final Snapshot snapshot) {
        return RunSaves.marked(snapshot).collect(java.util.stream.Collectors.toSet());
    }

    /**
     * Reads the board and the last written work generation without waiting for an ongoing save; the
     * two may come from either side of a save, so nothing written may be decided on them.
     */
    public <T> T view(final java.util.function.BiFunction<Board, Snapshot, T> answer) {
        return parts.saves.view(answer);
    }

    /**
     * Reads one story's or one run's view as {@link #view} does: when the key names a run of an
     * issue of no story, the board carries the story of that one issue the run is worked under, so
     * the run's work and detail name its issue and title; every other board is the store's own.
     *
     * @param key the story, or the issue of no story a run is keyed by
     * @param answer what is read of the board and the work
     * @param <T> the answer
     * @return the answer
     */
    public <T> T view(
            final String key, final java.util.function.BiFunction<Board, Snapshot, T> answer) {
        return parts.saves.view(key, answer);
    }

    /**
     * The board every run of a snapshot is read on: beside its own stories, the story of its one
     * issue for each run of an issue of no story, as {@link #view(String,
     * java.util.function.BiFunction)} answers it for one run.
     *
     * @param board the board as the store holds it
     * @param snapshot the runs
     * @return the board, the one given when no run is of an issue of no story
     */
    public static Board withNoStoryRuns(final Board board, final Snapshot snapshot) {
        return NoStoryRuns.with(board, snapshot.runs().values());
    }

    /** Reads the last complete written generation for board decoration, without waiting. */
    public Snapshot snapshot() {
        return parts.saves.snapshot();
    }

    /** Returns recorded active task names, never names inferred from board states. */
    public List<String> active(final String story) {
        return parts.saves.active(story);
    }

    /** Records cancellation without clearing activity until the follow reports a terminal event. */
    public @Nullable Run stop(final String story) {
        return parts.orders.ended(parts.saves.stop(story));
    }

    /**
     * Records that Porelo would not stop a started offer's task as it holds work.
     *
     * @param key the key of the offer's run, as {@link RunKeys#of} gives it
     * @param offer the offer's id
     * @param name the refusal's name: {@link #HOLDS_WORK}, or {@link #STOP_PENDING} while Porelo's
     *     stop is not answered
     * @param detail Porelo's words
     * @return the run, or null when none is recorded
     */
    public @Nullable Run stopHeld(
            final String key, final String offer, final String name, final String detail) {
        return parts.saves.stopHeld(key, offer, name, detail);
    }

    /**
     * Records on an ended offer that its work never will land, with the reason, so the follower
     * reads Porelo's records no more for it, a restart included. A call for an offer that is not
     * ended and waiting to land, or that is settled already, writes nothing.
     *
     * @param key the key of the offer's run, as {@link RunKeys#of} gives it
     * @param offer the id of the offer
     * @param why why its work never lands; cut to one line of at most {@link Ended#MOST_REASON}
     * @return the run as written, or null when nothing was written
     */
    public @Nullable Run neverLands(final String key, final String offer, final String why) {
        return parts.saves.neverLands(key, offer, why);
    }

    /**
     * Takes the offer's issues on the board right before Porelo's Start: those in a state its rule
     * takes from move to its working state by one write checked against the versions read just
     * before, holding no lock of the record, and the take is kept on the offer. An offer whose
     * issues another planner took is voided quietly; a take that may have written in part halts its
     * run.
     *
     * @param offer the offer's id
     * @return what became of the take
     */
    public org.fuin.porelo.planner.core.porelo.OfferTakes.Take take(final String offer) {
        return takes.take(offer);
    }

    /**
     * The commits the task of an offer is known to have landed its work as, by any run of it. An
     * offer no task is bound to yet can only go on in the task that built its issues.
     *
     * @param snapshot the record
     * @param offer the offer
     * @return the commits
     */
    public static Set<String> landed(final Snapshot snapshot, final Offer offer) {
        final String bound = offer.task();
        if (bound != null) {
            return IssueBuilds.landed(snapshot, bound);
        }
        final Set<String> commits = new java.util.HashSet<>();
        for (final String issue : offer.binding().issues()) {
            final IssueBuild build = IssueBuilds.of(snapshot, issue);
            if (build != null) {
                commits.addAll(IssueBuilds.landed(snapshot, build.task()));
            }
        }
        return commits;
    }

    /**
     * The tasks whose landed work waits at a pull request whose address is not known yet.
     *
     * @return the tasks' names
     */
    public Set<String> unaddressed() {
        return buildStarts.unaddressed();
    }

    /**
     * Keeps the address of the pull request that holds a task's work, by which it is found once it
     * is no longer open.
     *
     * @param task the task's name
     * @param address the pull request's address
     */
    public void addressed(final String task, final String address) {
        buildStarts.addressed(task, address);
    }

    /**
     * Where an author's offer starts whose issue was built before.
     *
     * @return the record's part of that decision
     */
    BuildStarts buildStarts() {
        return buildStarts;
    }

    /**
     * Keeps on the offer's take that its Start is sent now, before it is sent, so a restart finds
     * it by the offer's key instead of starting it twice.
     *
     * @param offer the offer's id
     * @param releaseEnd the latest end of a key in the stock the Start draws from, kept on the run
     *     where it is later than the one kept, or null where none was read
     * @return whether the Start may be sent: false where its take does not stand or its run's save
     *     is in flight
     */
    public boolean startSent(final String offer, final @Nullable Instant releaseEnd) {
        return takes.sent(offer, releaseEnd);
    }

    /**
     * Keeps on the offer's run the latest end of a key a pass read in its stock, so a release that
     * runs out unused still reads as one.
     *
     * @param offer the offer's id
     * @param end the end read, kept where it is later than the one kept
     * @return whether the run keeps it or a later one; false while its save is in flight
     */
    public boolean releaseSeen(final String offer, final Instant end) {
        return takes.releaseSeen(offer, end);
    }

    /**
     * The release end the offer's run keeps.
     *
     * @param offer the offer's id
     * @return the end, or null where the run keeps none
     */
    public java.time.@Nullable Instant releaseEnd(final String offer) {
        return takes.releaseEnd(offer);
    }

    /**
     * Keeps on the offer's take that its Start made no task, as when Porelo answered that it waits,
     * so a restart starts it again instead of asking the person.
     *
     * @param offer the offer's id
     * @return whether the record says so; false while a save of its run is on its way
     */
    public boolean startUnsent(final String offer) {
        return takes.unsent(offer);
    }

    /**
     * Keeps that the offer's take is owed back to the states its issues came from.
     *
     * @param offer the offer's id
     */
    public void oweTake(final String offer) {
        takes.owe(offer);
    }

    /**
     * Records that an offer found no certified key in its plan's stock for one polling period, or
     * none released for it: each of its issues that asks nobody yet, or asks for a key for the
     * other cause, asks the person under the reason given, and the offer stays offered. A call that
     * finds the record already asking so writes nothing.
     *
     * @param key the key of the offer's run, as {@link RunKeys#of} gives it
     * @param offer the id of the offer without a key
     * @param reason {@link #NO_CERTIFIED_KEY} or {@link #NOT_RELEASED}
     * @return the run as written, or null when nothing was written
     */
    public @Nullable Run keyMissing(final String key, final String offer, final String reason) {
        return parts.saves.keyMissing(key, offer, reason);
    }

    /**
     * Records cancellation of the run named without clearing activity until the window reports a
     * terminal event.
     *
     * @param story the story
     * @param named the run the person saw, or null to stop whichever stands
     * @return the run, or null when none is recorded
     * @throws WorkRefusal {@code RunChanged} when the run named is not the one standing
     */
    public @Nullable Run stop(final String story, final @Nullable String named) {
        return parts.orders.ended(parts.saves.stop(story, named));
    }

    /**
     * Stops the run a person was shown, as {@link #stop(String, String)} does, and only while it
     * has no task at work and no offer beside those shown.
     *
     * @param story the story
     * @param shown what the person was shown of the run
     * @param judged judges, right before the stop, the moves the run is stopped for and answers the
     *     issues they move; what it throws refuses the stop. Those issues stay where they stand
     *     instead of being given back
     * @return the run, or null when none is recorded
     * @throws WorkRefusal {@code RunChanged} when the run is another one or has more at work
     */
    public @Nullable Run stop(
            final String story,
            final ShownRun shown,
            final java.util.function.Supplier<Set<String>> judged) {
        return parts.orders.ended(parts.saves.stop(story, shown, judged));
    }

    /**
     * Records one reading choice before its offers can leave the record lock.
     *
     * @param story the story
     * @param issueId the issue whose reading stopped
     * @param round the round the person saw
     * @param choice the choice
     * @param comment the person's words
     * @param seen the versions the person saw: of the issue, and of every item the choice saves
     * @param rework the settings a rework runs with, null for the Reworking rule's first mode and
     *     model; only a rework takes them
     * @return the run and the offers that follow
     */
    public Answer choose(
            final String story,
            final String issueId,
            final int round,
            final ReadingCycle.Choice choice,
            final String comment,
            final Basis seen,
            final NextStep.@Nullable Settings rework) {
        return choices.choose(story, issueId, round, choice, comment, seen, rework);
    }

    /**
     * Notes the offer an assistant of the person is started under, and when.
     *
     * @param offer the assistant's offer, a canonical lowercase UUID
     * @param story the story whose pre-analysis it is for, or null for none
     * @throws IllegalArgumentException when the offer is none
     * @throws WorkRefusal {@code WorkRecordUnavailable} when the record cannot be written
     */
    public void boardAssistant(final String offer, final @Nullable String story) {
        boardAssistants.note(offer, story);
    }

    /**
     * Claims a story for the pre-analysis one assistant is started for, before the story is moved,
     * so a planner stopped between the two knows the pre-analysis as its own.
     *
     * @param offer the assistant's offer, a canonical lowercase UUID
     * @param story the story
     * @param settled the story's earlier offers whose moves of it are known to have ended
     * @return false, and nothing noted, while another offer's move of the story is not settled
     * @throws WorkRefusal {@code WorkRecordUnavailable} when the record cannot be written
     */
    public boolean claimPreAnalysis(
            final String offer, final String story, final java.util.Set<String> settled) {
        return boardAssistants.claim(offer, story, settled);
    }

    /**
     * Takes back the claim of an offer whose move of the story was refused, so nothing started.
     *
     * @param offer the assistant's offer
     */
    public void forgetPreAnalysis(final String offer) {
        boardAssistants.forget(offer);
    }

    /**
     * Lets go of the story of an offer once it was moved back, and keeps the offer's start.
     *
     * @param offer the assistant's offer
     */
    public void endPreAnalysis(final String offer) {
        boardAssistants.letGo(offer);
    }

    /**
     * Takes the result a stage's task handed in for its offer, once per offer: a sound result is
     * saved through the store, which moves its issues to the rule's done state, those a readiness
     * check finds not ready back to the rule's from state, and the offer's outcome is recorded, so
     * a repeated hand-in answers the first outcome and writes nothing.
     *
     * @param task the task's name, as the offer was bound to it when it started
     * @param offer the offer
     * @param handIn the hand-in
     * @return the outcome, saved or missing
     * @throws WorkRefusal {@code InvalidSettings} for a malformed task name, {@code
     *     TaskNotAnswered} for an unknown, void or foreign offer, {@code ResultRefused} for an
     *     offer that takes no result now or a result that is refused
     */
    public HandedResults.Answer result(
            final String task, final String offer, final HandedResults.HandIn handIn) {
        return results.result(task, offer, handIn);
    }

    /**
     * As {@link #result(String, String, HandedResults.HandIn)}, with the result's texts judged
     * under the record's lock: the refusals come in this order - a malformed task name, an unknown,
     * void or foreign offer, an offer in flight, taking no result or not at work, then whatever
     * {@code judge} throws, then the result's own faults. A refusal the judge throws records
     * nothing, so the result may be sent again, repaired or confirmed.
     *
     * @param task the task's name, as the offer was bound to it when it started
     * @param offer the offer
     * @param handIn the hand-in
     * @param judge judges the result's texts against the board read under the lock, the same board
     *     the result is then checked against, and throws to refuse them
     * @return the outcome, saved or missing
     * @throws WorkRefusal {@code InvalidSettings} for a malformed task name, {@code
     *     TaskNotAnswered} for an unknown, void or foreign offer, {@code ResultRefused} for an
     *     offer that takes no result now or a result that is refused
     */
    public HandedResults.Answer result(
            final String task,
            final String offer,
            final HandedResults.HandIn handIn,
            final Consumer<Board> judge) {
        return results.result(task, offer, handIn, judge);
    }

    /**
     * The runs of the record that work an issue now: a run of a story holding it, or one whose
     * offer names it, with a task offered or started. A run whose tasks all ended or stopped holds
     * nothing, so its story's issues can be moved by hand again.
     *
     * @param snapshot the work record
     * @return the runs that hold an issue now
     */
    public static java.util.function.BiPredicate<String, Set<String>> held(
            final Snapshot snapshot) {
        return RunGuards.held(snapshot);
    }
}
