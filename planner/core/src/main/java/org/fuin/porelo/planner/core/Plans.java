package org.fuin.porelo.planner.core;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.LongFunction;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;
import org.fuin.porelo.planner.core.deputy.DeputyRecord;
import org.fuin.porelo.planner.core.plan.AssistantChange;
import org.fuin.porelo.planner.core.plan.BoardStates;
import org.fuin.porelo.planner.core.plan.Bounds;
import org.fuin.porelo.planner.core.plan.EventKind;
import org.fuin.porelo.planner.core.plan.InputsChange;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanDrafts;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.plan.PlanFile;
import org.fuin.porelo.planner.core.plan.PlanFold;
import org.fuin.porelo.planner.core.plan.PlanHeld;
import org.fuin.porelo.planner.core.plan.PlanPlacements;
import org.fuin.porelo.planner.core.plan.PlanReasons;
import org.fuin.porelo.planner.core.plan.PlanReport;
import org.fuin.porelo.planner.core.plan.PlanRules;
import org.fuin.porelo.planner.core.plan.PlanSetup;
import org.fuin.porelo.planner.core.plan.PlanState;
import org.fuin.porelo.planner.core.plan.PlanVariant;
import org.fuin.porelo.planner.core.plan.PlanWrites;
import org.fuin.porelo.planner.core.plan.PlannerAbsence;
import org.fuin.porelo.planner.core.plan.Reason;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.core.plan.UsageBoundSet;
import org.fuin.porelo.planner.core.porelo.Installation;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.StorySplit;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.EndedSave;
import org.fuin.porelo.planner.store.EndedSaves;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.PlanStore;
import org.jspecify.annotations.Nullable;

/**
 * One plan of a project as its runs write it, kept in a journal of its own: read as last computed,
 * without waiting, and ended by the person, or by the planner once a look at the board finds every
 * issue of it in review. A plan whose end time passed reads as ended; its end is written by the
 * next write.
 */
public final class Plans {

    private final String id;
    private final WorkRun.Record record;
    private final PlanSetup setup;
    private final Clock clock;

    /** The offers the log names as started, up to the revision read next. */
    private final java.util.Set<String> startedOffers = new java.util.HashSet<>();

    /**
     * When the log names the usage bound as last set by the person, and the tasks gone on since.
     */
    private @Nullable Instant usageBoundSet;

    private final java.util.Set<String> againSince = new java.util.HashSet<>();

    private long startedFrom = 1;

    /** Whether the log was read from the plan's start on, so that no started offer is missing. */
    private boolean startedWhole = true;

    /**
     * The end this plan was last found past: what follows that end, its keys and its marks gone, is
     * not undone by a clock that steps back.
     */
    private volatile @Nullable Instant passed;

    /** The plan's last event, so its time is read from the log once. */
    private volatile @Nullable LastEvent lastEvent;

    private record LastEvent(long revision, Instant at) {}

    /** The most bytes of the log's lines one read of it takes. */
    private static final int READ = 256 * 1024;

    /** Guards what the plan knows of its items. */
    private final Object noting = new Object();

    /**
     * The state the plan knows each item of its scope in, by the saves it read and the board it
     * looked at last; null before its first look.
     */
    private java.util.@Nullable Map<String, String> known;

    /** How often a save changed what is known, so a look begun before one is told from a later. */
    private long changes;

    /**
     * The stories an issue of which a save moved since the last look, with that save: a story's
     * state follows from its issues', so what moves it then is that save.
     */
    private final java.util.Map<String, Follows> following = new java.util.HashMap<>();

    /**
     * Where each item a save moved stood before it, until a board shows it elsewhere: the store may
     * hold a board the save's answer could not be laid on, which shows no move back.
     */
    private final java.util.Map<String, String> unshown = new java.util.HashMap<>();

    /** The number of the newest ended save read, below 0 before the first read. */
    private volatile long readTo = -1;

    /** Reads the project's ended saves. */
    private final Supplier<EndedSaves> ended;

    /** A save a story's state follows. */
    private record Follows(Maker maker, String save) {}

    /** The writes of calls that may save, open now across the project's plans. */
    private final java.util.concurrent.atomic.AtomicInteger writes;

    /** Whether a read ended while a save was under way and waits to be told. */
    private boolean deferred;

    /** Whether a plan runs, as the plan's writes and the last look found it. */
    private final java.util.concurrent.atomic.AtomicInteger running =
            new java.util.concurrent.atomic.AtomicInteger(UNKNOWN);

    private static final int UNKNOWN = 0;
    private static final int RUNS = 1;
    private static final int NONE = 2;

    /** Reads the board the store holds. */
    private final Supplier<Board> board;

    /**
     * One plan of a record.
     *
     * @param id the plan's id, which names its journal
     * @param record the work record, which keeps the plan's journal
     * @param setup the plan's setup
     * @param clock the time source
     * @param board reads the board the store holds
     * @param ended reads the project's ended saves
     * @param writes counts the writes of calls that may save, open now across the project's plans
     */
    Plans(
            final String id,
            final WorkRun.Record record,
            final PlanSetup setup,
            final Clock clock,
            final Supplier<Board> board,
            final Supplier<EndedSaves> ended,
            final java.util.concurrent.atomic.AtomicInteger writes) {
        this.id = id;
        this.writes = writes;
        this.ended = ended;
        this.record = record;
        this.board = board;
        this.setup = setup;
        this.clock = clock;
    }

    /**
     * The plan's id.
     *
     * @return the id
     */
    public String id() {
        return id;
    }

    /**
     * The time on this plan's clock.
     *
     * @return now
     */
    Instant now() {
        return clock.instant();
    }

    /**
     * The calibration a release would freeze now: a draft has frozen none yet, so every answer of a
     * draft names this one, as its placed picture uses it.
     *
     * @return the project's current calibration
     * @throws PlanStore.Unavailable when the project's results cannot be read
     */
    public org.fuin.porelo.planner.core.plan.Calibration calibrationNow() {
        return setup.placements().calibration();
    }

    /**
     * The plan as last computed, never waiting for a writer: the plan's file with the events the
     * work record carries that the file has not taken yet; one whose end passed reads as ended.
     *
     * @return the plan, or null when the project never had one or the homeserver is not known to be
     *     installed: no plan bounds a start, or is shown, while no write can keep it going
     * @throws PlanStore.Unavailable when the plan's files cannot be read
     */
    public @Nullable Plan plan() {
        if (!setup.installation().read().plansGoOn()) {
            return null;
        }
        return standing();
    }

    /**
     * The plan as its journal keeps it, whatever is known of the installation: what decides whether
     * the homeserver may go must see a running plan also while the installation cannot be read.
     *
     * @return the plan, or null when the project never had one; one whose end passed reads as ended
     * @throws PlanStore.Unavailable when the plan's files cannot be read
     */
    @Nullable Plan recorded() {
        return standing();
    }

    /**
     * A plan as the plan list names it.
     *
     * @param plan the plan as last computed
     * @param ended when an ended plan ended, or null for one not ended
     */
    public record Listed(Plan plan, @Nullable Instant ended) {}

    /**
     * The plan as last computed, with when it ended, both read from one snapshot of the work
     * record: an end the record carries that the plan's log has not taken yet counts as well.
     *
     * @return the plan, or null as {@link #plan()} answers null
     * @throws PlanStore.Unavailable when the plan's files cannot be read
     */
    public @Nullable Listed listed() {
        if (!setup.installation().read().plansGoOn()) {
            return null;
        }
        final Snapshot work = record.latest();
        final @Nullable Plan plan = current(work, clock.instant());
        if (plan == null) {
            return null;
        }
        if (plan.state() != PlanState.ENDED) {
            return new Listed(plan, null);
        }
        // The events kept, then those still carried: the last end event among them names when.
        final List<PlanEvent> events = new java.util.ArrayList<>(kept());
        for (final PlanStore.Line line : work.planEvents().getOrDefault(id, List.of())) {
            events.add(setup.codec().event(line.line()));
        }
        return new Listed(plan, org.fuin.porelo.planner.core.plan.PlanList.ended(plan, events));
    }

    /**
     * The plan that bounds a start, as {@link #plan()} answers it, but never taken as none while
     * nobody can tell.
     *
     * @return the plan, or null when the project never had one
     * @throws PlanStore.Unavailable when the plan's files or the installation cannot be read, or no
     *     homeserver is installed, whose chat the plan's tasks start in
     */
    public @Nullable Plan forStarts() {
        final Installation.Fact installation = setup.installation().read();
        if (installation.kind() == Installation.Kind.UNREADABLE) {
            throw new PlanStore.Unavailable(
                    "The installation cannot be read: " + installation.reason());
        }
        if (!installation.plansGoOn()) {
            throw new PlanStore.Unavailable("This computer has no homeserver.");
        }
        return standing();
    }

    /** The plan as it stands now. */
    private @Nullable Plan standing() {
        return current(record.latest(), clock.instant());
    }

    /**
     * The time a write of the work record judges the plan by.
     *
     * @param plan the plan as the record holds it, or null for none
     * @param work the work record
     * @return the clock's time, or a later one the plan already knows
     */
    Instant now(final @Nullable Plan plan, final Snapshot work) {
        return reached(plan, work, clock.instant());
    }

    /**
     * The clock's time, or a later one the plan already knows: the end it was found past, else its
     * last event's time, as a clock earlier than that is never taken as now.
     */
    private Instant reached(final @Nullable Plan plan, final Snapshot work, final Instant clocked) {
        if (plan == null || !plan.running()) {
            return clocked;
        }
        final Instant end = plan.bounds().end();
        if (!clocked.isBefore(end)) {
            passed = end;
            return clocked;
        }
        final @Nullable Instant before = passed;
        if (before != null && !before.isBefore(end)) {
            return before;
        }
        final Instant last = lastEventAt(plan, work);
        return last.isAfter(clocked) ? last : clocked;
    }

    /** When the plan's last event was made: one the record still carries, else the log's. */
    private Instant lastEventAt(final Plan plan, final Snapshot work) {
        final @Nullable LastEvent known = lastEvent;
        if (known != null && known.revision() == plan.revision()) {
            return known.at();
        }
        Instant at = Instant.MIN;
        for (final PlanStore.Line line : work.planEvents().getOrDefault(id, List.of())) {
            if (line.unnumbered() || line.revision() == plan.revision()) {
                at = setup.codec().event(line.line()).at();
            }
        }
        if (at.equals(Instant.MIN)) {
            for (final PlanStore.Line line : record.plan(id).read(plan.revision(), 1).lines()) {
                at = setup.codec().event(line.line()).at();
            }
        }
        if (plan.revision() > 0) {
            // Events not numbered yet share the revision 0, so they are read anew.
            lastEvent = new LastEvent(plan.revision(), at);
        }
        return at;
    }

    /** The plan over a snapshot of the work record; one whose end passed reads as ended. */
    private @Nullable Plan current(final Snapshot work, final Instant now) {
        return expired(current(work), work, now);
    }

    /** A plan as read from a snapshot of the work record; one whose end passed reads as ended. */
    private @Nullable Plan expired(
            final @Nullable Plan plan, final Snapshot work, final Instant now) {
        final @Nullable PlanEvent expired = PlanWrites.expired(plan, reached(plan, work, now));
        if (plan == null || expired == null) {
            return plan;
        }
        return PlanFold.apply(plan, expired.withRevision(plan.revision()));
    }

    /**
     * Ends the running plan the person saw.
     *
     * @param seen the plan's revision the person saw
     * @param project the project's name, for a refusal
     * @return the plan as ended
     * @throws WorkRefusal {@code NoPlan} when the plan does not run, {@code PlanChanged} when its
     *     revision is not the one seen
     */
    public Plan end(final long seen, final String project) {
        final Plan[] ended = new Plan[1];
        record.commitPlan(
                id,
                revision -> {
                    final Plan plan = standing();
                    if (plan == null || !plan.running()) {
                        throw WorkRefusal.noPlan(project, "The plan does not run.");
                    }
                    if (plan.revision() != seen) {
                        throw WorkRefusal.planChanged(project);
                    }
                    final PlanEvent event =
                            new PlanEvent(
                                    revision,
                                    clock.instant(),
                                    EventKind.PLAN_ENDED,
                                    Maker.PERSON,
                                    PlanReasons.ENDED_BY_PERSON,
                                    null,
                                    plan.id(),
                                    java.util.Map.of());
                    ended[0] = PlanFold.apply(plan, event);
                    return setup.codec().line(event);
                });
        running.set(NONE);
        return java.util.Objects.requireNonNull(ended[0], "ended");
    }

    /**
     * Gives the running plan the name the person chose, as one event of the person's; nothing is
     * placed anew and the board is not written.
     *
     * @param seen the plan's revision the person saw
     * @param name the new name, its blanks at the ends taken off
     * @param project the project's name, for a refusal
     * @return the plan with its new name
     * @throws WorkRefusal {@code NoPlan} when the plan does not run, {@code PlanChanged} when its
     *     revision is not the one seen, {@code InvalidInput} for a name outside the rules of {@link
     *     PlanFold#checkedName}
     */
    public Plan rename(final long seen, final String name, final String project) {
        final String kept = PlanFold.checkedName(name);
        if (kept == null) {
            throw WorkRefusal.invalidInput(
                    project, "A plan's name is 1 to 120 characters on one line.", null);
        }
        final Plan[] renamed = new Plan[1];
        record.commitPlan(
                id,
                revision -> {
                    final Plan plan = standing();
                    if (plan == null || !plan.running()) {
                        throw WorkRefusal.noPlan(project, "The plan does not run.");
                    }
                    if (plan.revision() != seen) {
                        throw WorkRefusal.planChanged(project);
                    }
                    final PlanEvent event =
                            new PlanEvent(
                                    revision,
                                    clock.instant(),
                                    EventKind.PLAN_RENAMED,
                                    Maker.PERSON,
                                    PlanReasons.RENAMED,
                                    null,
                                    plan.id(),
                                    java.util.Map.of(PlanFold.NAME, kept));
                    renamed[0] = PlanFold.apply(plan, event);
                    return setup.codec().line(event);
                });
        return java.util.Objects.requireNonNull(renamed[0], "renamed");
    }

    /**
     * The plan while it is a draft.
     *
     * @param project the project's name, for a refusal
     * @return the draft
     * @throws WorkRefusal {@code NoPlan} when the plan is no draft
     */
    public Plan draft(final String project) {
        final @Nullable Plan plan = plan();
        if (plan == null || plan.state() != PlanState.DRAFT) {
            throw notADraft(project);
        }
        return plan;
    }

    /**
     * Sets the draft's scope as the person chose it, as one event of the person's; a plan of no
     * event yet becomes a draft with it. Nothing runs and the board is not written.
     *
     * @param seen the draft's revision the person saw, or null for a new draft
     * @param scope the issues chosen, each with its story or none
     * @param project the project's name, for a refusal
     * @return the draft as it then stands
     * @throws WorkRefusal {@code NoPlan} when the plan is no draft, or a new draft's id names a
     *     plan already, {@code PlanChanged} when its revision is not the one seen
     */
    public Plan setDraft(final @Nullable Long seen, final Scope scope, final String project) {
        return setDraft(seen, scope, Map.of(), project);
    }

    /**
     * Sets the draft's scope and the work modes as the person chose them, as one event of the
     * person's; a plan of no event yet becomes a draft with it. A mode of a story or issue of no
     * story the scope does not hold is dropped, so one taken out and in again has no choice. Which
     * modes a run may take is not judged here but where its work rule is read, before this.
     *
     * @param seen the draft's revision the person saw, or null for a new draft
     * @param scope the issues chosen, each with its story or none
     * @param modes the mode chosen for each story and issue of no story, by its id
     * @param project the project's name, for a refusal
     * @return the draft as it then stands
     * @throws WorkRefusal {@code NoPlan} when the plan is no draft, or a new draft's id names a
     *     plan already, {@code PlanChanged} when its revision is not the one seen, {@code
     *     InvalidSettings} when the draft takes more than one event may
     */
    public Plan setDraft(
            final @Nullable Long seen,
            final Scope scope,
            final Map<String, String> modes,
            final String project) {
        final Map<String, String> kept = new java.util.LinkedHashMap<>();
        final java.util.Set<String> runs = scope.byRun().keySet();
        modes.forEach(
                (run, mode) -> {
                    if (runs.contains(run)) {
                        kept.put(run, mode);
                    }
                });
        final Plan[] drafted = new Plan[1];
        record.commitPlan(
                id,
                revision -> {
                    final @Nullable Plan plan = standing();
                    if (seen == null) {
                        // A new draft's id is made for it, so a plan of that id is no draft.
                        if (plan != null) {
                            throw notADraft(project);
                        }
                    } else if (plan == null || plan.state() != PlanState.DRAFT) {
                        throw notADraft(project);
                    } else if (plan.revision() != seen.longValue()) {
                        throw WorkRefusal.planChanged(project);
                    }
                    // The blockers the draft's analysis set stay between the issues it keeps.
                    final PlanEvent event =
                            PlanDrafts.drafted(
                                            id,
                                            scope,
                                            kept,
                                            plan == null ? Map.of() : plan.inputs().blockers(),
                                            most(plan, scope),
                                            setup.rules().get(),
                                            Maker.PERSON,
                                            null,
                                            clock.instant())
                                    .withRevision(revision);
                    drafted[0] = PlanFold.apply(plan, event);
                    return draftLine(event);
                });
        return java.util.Objects.requireNonNull(drafted[0], "drafted");
    }

    /**
     * The most sub-agents per lane a draft keeps with a new scope: none once its stories change, as
     * its lanes' agents judged the work of the stories it had.
     */
    private static Map<String, Integer> most(final @Nullable Plan plan, final Scope scope) {
        return plan != null
                        && new java.util.HashSet<>(DraftAnalyses.stories(plan.scope()))
                                .equals(new java.util.HashSet<>(DraftAnalyses.stories(scope)))
                ? plan.inputs().subAgentsMost()
                : Map.of();
    }

    /**
     * Sets a draft's order as its analysis's agent gave it: the draft's issues in that order, with
     * the blockers and the most sub-agents per lane it set and the work modes the draft holds, as
     * one change of the planner's whose reason names the agent. It applies one result of the
     * analysis once: a change that names the analysis and revision already stands is not written
     * again. A plan that is no draft any more takes nothing, nor one changed since it was read, so
     * a person's change made meanwhile stands.
     *
     * @param analysis the analysis's id
     * @param revision the analysis's revision whose result it applies
     * @param read the draft's revision the order was formed on
     * @param agent the agent's name
     * @param scope the draft's issues in the agent's order, the same issues the draft holds
     * @param blockers the draft's blockers as the agent leaves them, by the issue's id
     * @param most the most sub-agents per lane as the agent leaves them, by the lane's name
     * @return whether the change stands now: written, or written before
     * @throws WorkRefusal {@code InvalidSettings} when the draft takes more than one event may
     * @throws PlanStore.Unavailable when the plan's log cannot be read or written
     */
    public boolean orderDraft(
            final String analysis,
            final int revision,
            final long read,
            final String agent,
            final Scope scope,
            final Map<String, List<String>> blockers,
            final Map<String, Integer> most) {
        if (ordered(analysis, revision)) {
            return true;
        }
        try {
            record.commitPlan(
                    id,
                    number -> {
                        final @Nullable Plan plan = standing();
                        if (plan == null
                                || plan.state() != PlanState.DRAFT
                                || plan.revision() != read
                                || !new java.util.HashSet<>(plan.scope().ids())
                                        .equals(new java.util.HashSet<>(scope.ids()))) {
                            throw new NotOrdered();
                        }
                        final PlanEvent event =
                                PlanDrafts.ordered(
                                                id,
                                                scope,
                                                plan.modes(),
                                                blockers,
                                                most,
                                                setup.rules().get(),
                                                agent,
                                                analysis,
                                                revision,
                                                clock.instant())
                                        .withRevision(number);
                        return draftLine(event);
                    });
        } catch (final NotOrdered taken) {
            return false;
        }
        return true;
    }

    /**
     * Whether the order of an analysis's result stands in the draft already.
     *
     * @param analysis the analysis's id
     * @param revision the analysis's revision whose result it applies
     * @return true where a change of the draft names both
     * @throws PlanStore.Unavailable when the plan's log cannot be read
     */
    public boolean ordered(final String analysis, final int revision) {
        final String applies = Integer.toString(revision);
        for (final PlanEvent event : kept()) {
            if (event.kind() == EventKind.DRAFT_CHANGED
                    && analysis.equals(event.change().get(PlanFold.ANALYSIS))
                    && applies.equals(event.change().get(PlanFold.ANALYSIS_REVISION))) {
                return true;
            }
        }
        return false;
    }

    /** Refuses an order of a plan that is no draft, or no longer holds the issues ordered. */
    private static final class NotOrdered extends RuntimeException {
        private static final long serialVersionUID = 1L;

        NotOrdered() {
            super("The plan is no draft holding these issues.", null, false, false);
        }
    }

    /**
     * Deletes the draft the person saw: it ends as one event of the person's before it ever ran,
     * its log kept, and no plan path answers it after.
     *
     * @param seen the draft's revision the person saw
     * @param project the project's name, for a refusal
     * @throws WorkRefusal {@code NoPlan} when the plan is no draft, {@code PlanChanged} when its
     *     revision is not the one seen
     */
    public void deleteDraft(final long seen, final String project) {
        record.commitPlan(
                id,
                revision -> {
                    final @Nullable Plan plan = standing();
                    if (plan == null || plan.state() != PlanState.DRAFT) {
                        throw notADraft(project);
                    }
                    if (plan.revision() != seen) {
                        throw WorkRefusal.planChanged(project);
                    }
                    return setup.codec()
                            .line(
                                    new PlanEvent(
                                            revision,
                                            clock.instant(),
                                            EventKind.PLAN_ENDED,
                                            Maker.PERSON,
                                            PlanReasons.DRAFT_DELETED,
                                            null,
                                            id,
                                            java.util.Map.of()));
                });
    }

    /**
     * Whether a plan was deleted as a draft, which no plan path answers.
     *
     * @param plan the plan
     * @return whether it ended by the deletion of its draft
     */
    public static boolean deleted(final Plan plan) {
        final @Nullable Reason ended = plan.ended();
        return plan.state() == PlanState.ENDED
                && ended != null
                && ended.code().equals(PlanReasons.DRAFT_DELETED.code());
    }

    /**
     * Releases the draft the person saw while no check of it is open: one event starts it as a
     * running plan of its own with the draft's issues, which never joins another plan. Its stories
     * and issues are ordered after, each by itself.
     *
     * @param seen the draft's revision the person saw
     * @param given the end and tokens the person released it with
     * @param board the board read now, on which the plan held by an issue is read from its {@code
     *     Plan} field
     * @param project the project's name, for a refusal
     * @param held reads, where the start is recorded, the running plan that holds each story or
     *     issue of no story, so two releases over one story never both start
     * @return the plan as it started
     * @throws WorkRefusal {@code NoPlan} when the plan is no draft, {@code PlanChanged} when its
     *     revision is not the one seen, {@code DraftNotReady} with the open checks, {@code
     *     InvalidSettings} when the end or the tokens cannot be taken, or the start takes more than
     *     one event may
     */
    public Plan release(
            final long seen,
            final PlanDrafts.Given given,
            final Board board,
            final String project,
            final Supplier<java.util.Map<String, String>> held) {
        final @Nullable String problem = given.problem(clock.instant());
        if (problem != null) {
            throw WorkRefusal.invalidSettings(problem);
        }
        final Plan[] released = new Plan[1];
        final Instant now = clock.instant();
        final LongFunction<List<String>> start =
                revision -> {
                    final @Nullable Plan plan = standing();
                    if (plan == null || plan.state() != PlanState.DRAFT) {
                        throw notADraft(project);
                    }
                    if (plan.revision() != seen) {
                        throw WorkRefusal.planChanged(project);
                    }
                    final PlanDrafts.Release release =
                            PlanDrafts.release(
                                    plan.measured(
                                            setup.placements().calibration(),
                                            plan.analysisOf(),
                                            null),
                                    setup.rules().get(),
                                    given,
                                    board,
                                    setup.host(),
                                    Maker.PERSON,
                                    null,
                                    now,
                                    held.get());
                    final PlanEvent event =
                            switch (release) {
                                case PlanDrafts.Started started ->
                                        readingFrom(started.event(), ended.get())
                                                .withRevision(revision);
                                case PlanDrafts.DraftNotReady open ->
                                        throw DraftRefusals.draftNotReady(project, open.checks());
                                case PlanDrafts.NotADraft none -> throw notADraft(project);
                                case PlanDrafts.EmptyDraft empty ->
                                        throw WorkRefusal.draftEmpty(project);
                            };
                    final List<String> lines = new ArrayList<>();
                    Plan next = PlanFold.apply(plan, event);
                    lines.add(draftLine(event));
                    if (given.deputy()) {
                        next =
                                added(
                                        java.util.Objects.requireNonNull(next, "started"),
                                        DeputyRecord.switchedEvent(id, true, now)
                                                .withRevision(revision + 1),
                                        lines,
                                        project);
                    }
                    released[0] = next;
                    return lines;
                };
        if (given.deputy()) {
            // One write, so a planner stopped in between leaves no plan that runs without it.
            record.commitPlanLines(id, start, work -> DeputyRecord.switched(work, id, true, now));
        } else {
            record.commitPlanLines(id, start);
        }
        started();
        return java.util.Objects.requireNonNull(released[0], "released");
    }

    /**
     * Refuses a release whose start would take more than one event may, before anything of it is
     * written.
     *
     * @param draft the draft as judged
     * @param given the end and tokens the person releases it with
     * @throws WorkRefusal {@code InvalidSettings} when it does
     */
    void requireStartFits(final Plan draft, final PlanDrafts.Given given) {
        final PlanEvent start =
                PlanDrafts.start(
                        draft.measured(setup.placements().calibration(), draft.analysisOf(), null),
                        setup.rules().get(),
                        given,
                        Maker.PERSON,
                        null,
                        clock.instant());
        // The longest revision, so whichever the start is given fits too.
        draftLine(readingFrom(start, ended.get()).withRevision(Long.MAX_VALUE));
    }

    /** The line of a draft's change or its release, refused in words where it is over its size. */
    private String draftLine(final PlanEvent event) {
        try {
            return setup.codec().line(event);
        } catch (final IllegalArgumentException tooLong) {
            throw WorkRefusal.invalidSettings(DRAFT_TOO_LARGE);
        }
    }

    /**
     * Whether an order an agent gives a draft fits into the one event {@link #orderDraft} writes.
     *
     * @param plan the draft
     * @param agent the agent's name
     * @param scope the draft's issues in the agent's order
     * @param blockers the draft's blockers as the agent leaves them, by the issue's id
     * @param most the most sub-agents per lane as the agent leaves them, by the lane's name
     * @return whether it fits
     */
    public boolean orderFits(
            final Plan plan,
            final String agent,
            final Scope scope,
            final Map<String, List<String>> blockers,
            final Map<String, Integer> most) {
        // The analysis's id and every number at their longest, so the event written later fits too.
        final PlanEvent event =
                PlanDrafts.ordered(
                                id,
                                scope,
                                plan.modes(),
                                blockers,
                                most,
                                setup.rules().get(),
                                agent,
                                "a".repeat(Ids.MOST),
                                Integer.MAX_VALUE,
                                clock.instant())
                        .withRevision(Long.MAX_VALUE);
        try {
            setup.codec().line(event);
            return true;
        } catch (final IllegalArgumentException tooLong) {
            return false;
        }
    }

    /**
     * Writes that the order of a released plan's story or issue of no story was refused, so it is
     * not ordered again; the plan's other stories and issues run.
     *
     * @param run the story, or the issue of no story
     * @param refusal the refusal's name
     */
    public void orderRefused(final String run, final String refusal) {
        record.commitPlan(
                id,
                revision ->
                        setup.codec()
                                .line(
                                        new PlanEvent(
                                                revision,
                                                clock.instant(),
                                                EventKind.RUN_ORDERED,
                                                Maker.PLANNER,
                                                PlanReasons.ORDER_REFUSED,
                                                null,
                                                run,
                                                java.util.Map.of("refused", refusal))));
    }

    /**
     * The stories and issues of no story of a released, running plan whose order its log does not
     * name, neither as made nor as refused: those a stop of the planner cut off after the release.
     *
     * @return them, in the plan's order; none for a plan that does not run or was not released
     * @throws PlanStore.Unavailable when the plan's log cannot be read
     */
    public List<String> unordered() {
        final @Nullable Plan plan = plan();
        if (plan == null || !plan.running()) {
            return List.of();
        }
        // A run the record holds in the plan was ordered, whatever the log kept of it; the log is
        // read only for a plan that names a story no such run holds.
        final java.util.Set<String> ordered = new java.util.HashSet<>();
        record.latest()
                .runs()
                .values()
                .forEach(
                        run -> {
                            if (id.equals(run.plan())) {
                                ordered.add(run.story());
                            }
                        });
        if (ordered.containsAll(plan.scope().runs())) {
            return List.of();
        }
        boolean released = false;
        for (final PlanEvent event : kept()) {
            if (event.kind() == EventKind.PLAN_STARTED) {
                released = event.reason().code().equals(PlanReasons.RELEASED.code());
            } else if (event.kind() == EventKind.RUN_ORDERED) {
                ordered.add(event.subject());
            }
        }
        if (!released) {
            return List.of();
        }
        return plan.scope().runs().stream().filter(run -> !ordered.contains(run)).toList();
    }

    private static WorkRefusal notADraft(final String project) {
        return WorkRefusal.noPlan(project, "The plan is no draft.");
    }

    /**
     * Sets the running plan's inputs the person saw, as one event, then places its groups anew; the
     * board is not written.
     *
     * @param seen the plan's revision the person saw
     * @param change the inputs to set
     * @param project the project's name, for a refusal
     * @return the plan with its new placements
     * @throws WorkRefusal {@code NoPlan} when the plan does not run, {@code PlanChanged} when its
     *     revision is not the one seen, {@code InvalidInput} for an issue of the order the plan
     *     does not hold or one named twice, or sub-agents above {@link
     *     org.fuin.porelo.planner.core.plan.Inputs#mostOf its lane's most}, {@code InvalidSettings}
     *     for another end than the plan's that is {@link PlanDrafts#tooLate}
     */
    public Plan setInputs(final long seen, final InputsChange change, final String project) {
        return changed(
                seen,
                plan -> {
                    checked(plan, change, clock.instant(), project);
                    return change.change();
                },
                project);
    }

    /**
     * Makes a kept variant's inputs the running plan's, as one event of the person's that names the
     * variant and holds only the members that differ from the plan's own, then places the groups
     * anew. What the variant names that the plan no longer has is left out.
     *
     * @param seen the plan's revision the person saw
     * @param name the variant's name
     * @param project the project's name, for a refusal
     * @return the plan with its new placements
     * @throws WorkRefusal {@code NoPlan} when the plan does not run, {@code PlanChanged} when its
     *     revision is not the one seen, {@code NoVariant} when it keeps no variant of the name,
     *     {@code InvalidInput} for a name outside the rules, a variant whose end has passed, or
     *     inputs longer than one event may be, {@code InvalidSettings} for a variant whose end is
     *     not the plan's and is {@link PlanDrafts#tooLate}
     */
    public Plan takeVariant(final long seen, final String name, final String project) {
        final String kept = PlanVariants.name(name, project);
        return changed(
                seen,
                plan -> {
                    final @Nullable PlanFile file = file();
                    final PlanVariant variant =
                            PlanVariants.find(file == null ? List.of() : file.variants(), kept);
                    if (variant == null) {
                        throw WorkRefusal.noVariant(project);
                    }
                    final InputsChange change =
                            PlanVariants.differing(
                                    plan,
                                    lanes(plan),
                                    variant,
                                    now(plan, record.latest()),
                                    project);
                    checked(plan, change, clock.instant(), project);
                    return PlanVariants.taken(change, variant);
                },
                project);
    }

    /**
     * Commits the inputs a change of the running plan gives as one event of the person's, then
     * places its groups anew.
     *
     * @param change the event's members for the plan as it stands under the record's lock
     */
    private Plan changed(
            final long seen,
            final Function<Plan, java.util.Map<String, String>> change,
            final String project) {
        final Plan[] set = new Plan[1];
        final PlanStore.Line committed =
                record.commitPlan(
                        id,
                        revision -> {
                            final Plan plan = standing();
                            if (plan == null || !plan.running()) {
                                throw WorkRefusal.noPlan(project, "The plan does not run.");
                            }
                            if (plan.revision() != seen) {
                                throw WorkRefusal.planChanged(project);
                            }
                            final PlanEvent event =
                                    new PlanEvent(
                                            revision,
                                            clock.instant(),
                                            EventKind.INPUT_CHANGED,
                                            Maker.PERSON,
                                            PlanReasons.INPUTS_SET,
                                            null,
                                            plan.id(),
                                            change.apply(plan));
                            set[0] = PlanFold.apply(plan, event);
                            return line(event, project);
                        });
        return placedAnew(java.util.Objects.requireNonNull(set[0], "set"), committed.revision());
    }

    /**
     * Places a running plan's groups anew and writes what moved, unless another write is first.
     *
     * @param from the plan as it stands
     * @param movedBy the revision of the event that caused it, 0 for none
     * @return the plan as placed, or as another write left it
     */
    private Plan placedAnew(final Plan from, final long movedBy) {
        Plan plan = from;
        final Instant now = clock.instant();
        final List<PlanEvent> placed =
                PlanWrites.placements(
                        plan,
                        setup.placements().place(plan, record.latest(), setup.host(), now),
                        movedBy,
                        now);
        for (final PlanEvent event : placed) {
            final long expected = plan.revision();
            final Plan[] after = new Plan[1];
            try {
                record.commitPlan(
                        id,
                        revision -> {
                            final Plan current = standing();
                            if (current == null
                                    || !current.running()
                                    || current.revision() != expected) {
                                throw new Superseded();
                            }
                            final PlanEvent numbered = event.withRevision(revision);
                            after[0] = PlanFold.apply(current, numbered);
                            return setup.codec().line(numbered);
                        });
            } catch (final Superseded superseded) {
                // A write of a run placed the groups since, under the inputs just set, or the plan
                // ended.
                final Plan current = standing();
                return current == null ? plan : current;
            }
            plan = java.util.Objects.requireNonNull(after[0], "after");
        }
        return plan;
    }

    /** An event's line, refused as the inputs' fault where it is over the size one may have. */
    private String line(final PlanEvent event, final String project) {
        try {
            return setup.codec().line(event);
        } catch (final IllegalArgumentException tooLong) {
            throw WorkRefusal.invalidInput(
                    project,
                    "The inputs take more than the "
                            + PlanStore.MOST_EVENT
                            + " bytes one change of a plan may take.",
                    null);
        }
    }

    /**
     * One change of the plan's inputs as its assistant asks for it.
     *
     * @param change the change
     * @param reason why, one line
     * @param seen the plan's revision the assistant saw
     */
    public record InputCall(AssistantChange change, String reason, long seen) {}

    /**
     * What a change of the plan's inputs led to.
     *
     * @param revision the revision of the change's event; of the plan, where nothing was to change
     * @param plan the plan as it stands
     */
    public record InputChanged(long revision, Plan plan) {}

    /** Says that a draft's change or release takes more than one event may. */
    public static final String DRAFT_TOO_LARGE =
            "The draft's issues, order and blockers take more than one change of a plan may take.";

    /** The member of an assistant's change that names the plan's revision it saw. */
    private static final String SEEN = "seen";

    /** The changes after which an assistant has to look at the plan anew. */
    private static final java.util.Set<EventKind> JUDGED_ANEW =
            java.util.EnumSet.of(
                    EventKind.PLAN_STARTED,
                    EventKind.PLAN_ENDED,
                    EventKind.PLAN_HELD,
                    EventKind.PLAN_RESUMED,
                    EventKind.USAGE_REACHED,
                    EventKind.SCOPE_CHANGED,
                    EventKind.BOUND_CHANGED,
                    EventKind.INPUT_CHANGED);

    /**
     * Changes one input of the running plan in place of the person, as one event of the calling
     * task's with its reason, and places the groups anew in the same write; the board is not
     * written. The same call of the same task counts once: sent again it writes nothing and is
     * judged by nothing but who calls. Everything is judged in the hold that writes.
     *
     * @param asked the change
     * @param caller judges who calls
     * @param held whether the plan starts nothing now
     * @param read the board the change is judged and placed on, read before the write, which other
     *     writes wait for
     * @param project the project's name, for a refusal
     * @return the revision of the change, the first one's for a call sent again, and the plan
     * @throws WorkRefusal {@code NoPlan} for a draft and a plan the project does not hold, what the
     *     caller's judgment refuses, {@code PlanNotRunning} for a plan ended, held or past a bound,
     *     {@code InvalidInput} for a value out of its bounds, a revision above the plan's, a
     *     blocker that makes a circle and a lane the plan does not know, {@code PlanChanged} when
     *     an input, the scope or the plan's state changed since the revision seen or its events are
     *     kept no more, {@code NotInPlan}, or {@code BoundReached}
     * @throws org.fuin.porelo.planner.store.StoreException.Busy while it is not known whether the
     *     plan is held
     */
    public InputChanged changeInputs(
            final InputCall asked,
            final DeputyReports.Caller caller,
            final DeputyAnswers.Hold held,
            final Board read,
            final String project) {
        // Refused here too, as a commit makes the journal of a plan it does not know.
        final Snapshot before = record.standing();
        caller.judge(before);
        released(before, project);
        final InputChanged[] done = new InputChanged[1];
        record.commitPlanLines(
                id,
                revision -> {
                    final Snapshot work = record.standing();
                    final TaskRole task = caller.judge(work);
                    final Plan plan = released(work, project);
                    final Maker maker = Maker.task(task.role().name(), task.offer());
                    final @Nullable List<PlanEvent> since = keptAfter(asked.seen(), plan);
                    final @Nullable Long first = first(since, asked, maker);
                    if (first != null) {
                        done[0] = new InputChanged(first, plan);
                        return List.of();
                    }
                    DeputyAnswers.refuseAtRest(project, id, !plan.running(), held, true);
                    final Reason reason =
                            checked(
                                    asked.change().fault(),
                                    asked.seen(),
                                    () -> PlanReasons.inputChanged(asked.reason()),
                                    plan,
                                    project);
                    refuseChanged(since, project);
                    if (!new AssistantLimits(plan, work, read, lanes(plan), project)
                            .changes(asked.change())) {
                        done[0] = new InputChanged(plan.revision(), plan);
                        return List.of();
                    }
                    final Instant now = now(plan, work);
                    final List<String> lines = new ArrayList<>();
                    Plan next = plan;
                    final PlanEvent event =
                            new PlanEvent(
                                    revision,
                                    now,
                                    EventKind.INPUT_CHANGED,
                                    maker,
                                    reason,
                                    null,
                                    id,
                                    members(asked));
                    next = added(next, event, lines, project);
                    for (final PlanEvent placed :
                            PlanWrites.placements(
                                    next,
                                    setup.placements().placeOn(read, next, work, setup.host(), now),
                                    revision,
                                    now)) {
                        next =
                                added(
                                        next,
                                        placed.withRevision(revision + lines.size()),
                                        lines,
                                        project);
                    }
                    done[0] = new InputChanged(revision, next);
                    return lines;
                });
        return java.util.Objects.requireNonNull(done[0], "done");
    }

    /** The plan after an event, whose line is added to those one write takes. */
    private Plan added(
            final Plan plan,
            final PlanEvent event,
            final List<String> lines,
            final String project) {
        lines.add(line(event, project));
        return java.util.Objects.requireNonNull(PlanFold.apply(plan, event), "plan");
    }

    /** The plan as a snapshot of the work record holds it, refused where it is none or a draft. */
    Plan released(final Snapshot work, final String project) {
        final @Nullable Plan plan = current(work, clock.instant());
        if (plan == null || plan.state() == PlanState.DRAFT) {
            throw WorkRefusal.noPlan(project, "The project has no such plan.");
        }
        return plan;
    }

    /** An assistant's call as its event names it. */
    private static Map<String, String> members(final InputCall asked) {
        final Map<String, String> members = new java.util.HashMap<>(asked.change().members());
        members.put(SEEN, Long.toString(asked.seen()));
        return members;
    }

    /** The events after a revision, or null where the log no longer keeps each of them. */
    private @Nullable List<PlanEvent> keptAfter(final long seen, final Plan plan) {
        if (seen >= plan.revision()) {
            return List.of();
        }
        try {
            final List<PlanEvent> events = page(seen + 1, Integer.MAX_VALUE, event -> 0).events();
            // A log that dropped its newest too answers fewer, never as if nothing happened.
            return events.size() < plan.revision() - seen ? null : events;
        } catch (final PlanStore.Gone gone) {
            return null;
        }
    }

    /** The revision of the event the same call of the same task made, or null for a new call. */
    private static @Nullable Long first(
            final @Nullable List<PlanEvent> since, final InputCall asked, final Maker maker) {
        final Map<String, String> members = members(asked);
        return since == null
                ? null
                : since.stream()
                        .filter(event -> event.kind() == EventKind.INPUT_CHANGED)
                        .filter(event -> event.maker().equals(maker))
                        .filter(event -> event.reason().text().equals(asked.reason()))
                        .filter(event -> event.change().equals(members))
                        .map(PlanEvent::revision)
                        .findFirst()
                        .orElse(null);
    }

    /** Refuses a call when the plan changed so since the revision seen that it is judged anew. */
    private static void refuseChanged(final @Nullable List<PlanEvent> since, final String project) {
        if (since == null || since.stream().anyMatch(e -> JUDGED_ANEW.contains(e.kind()))) {
            throw WorkRefusal.planChanged(project);
        }
    }

    /**
     * Judges an assistant's split of a story by the fields it sent and by what it saw of the plan.
     *
     * @throws WorkRefusal {@code InvalidInput}, or {@code PlanChanged} as for a change of inputs
     */
    void judge(final SplitCall asked, final Plan plan, final String project) {
        checked(
                asked.fault(),
                asked.seen(),
                () -> PlanReasons.issueCreated(asked.reason()),
                plan,
                project);
        refuseChanged(keptAfter(asked.seen(), plan), project);
    }

    /** Whether the plan runs and works a story now. */
    boolean works(final String story) {
        final @Nullable Plan plan = standing();
        return plan != null && plan.running() && plan.scope().touches(story);
    }

    /** Whether the plan is known to run no more. */
    boolean over() {
        final @Nullable Plan plan = standing();
        return plan == null || !plan.running();
    }

    /**
     * Writes one event for each issue a split made that the log does not tell of yet, all in one
     * write; a plan that ended meanwhile takes them too, as what was used of its bound is told of
     * it.
     *
     * @param split the split, of which each issue is known
     * @return the revision of the last of its events; the plan's present one where nothing was made
     */
    long splitMade(final StorySplit split) {
        final @Nullable Plan before = standing();
        if (before == null || split.made().isEmpty()) {
            return before == null ? split.seen() : before.revision();
        }
        final long[] last = new long[1];
        record.commitPlanLines(
                id,
                revision -> {
                    final Map<String, Long> told = told(split);
                    final List<StorySplit.Part> left =
                            split.made().stream()
                                    .filter(part -> !told.containsKey(part.issue()))
                                    .toList();
                    if (left.isEmpty()) {
                        last[0] = java.util.Collections.max(told.values());
                        return List.of();
                    }
                    final List<String> lines = new ArrayList<>();
                    final Snapshot work = record.standing();
                    final Instant now = now(current(work, clock.instant()), work);
                    for (final StorySplit.Part part : left) {
                        last[0] = revision + lines.size();
                        lines.add(setup.codec().line(created(split, part, last[0], now)));
                    }
                    return lines;
                });
        return last[0];
    }

    private PlanEvent created(
            final StorySplit split,
            final StorySplit.Part part,
            final long revision,
            final Instant at) {
        return new PlanEvent(
                revision,
                at,
                EventKind.ISSUE_CREATED,
                Maker.task(split.role(), split.key()),
                PlanReasons.issueCreated(split.reason()),
                null,
                java.util.Objects.requireNonNull(part.issue()),
                Map.of(
                        "story",
                        split.story(),
                        PlanFold.MINUTES,
                        Integer.toString(part.minutes()),
                        PlanFold.SPLIT,
                        split.id()));
    }

    /**
     * The issues of a split the log tells of, each with its event's revision: a power cut inside
     * the write can leave its first events alone.
     */
    private Map<String, Long> told(final StorySplit split) {
        return keptFrom(split.seen() + 1).events().stream()
                .filter(event -> split.id().equals(event.change().get(PlanFold.SPLIT)))
                .collect(
                        java.util.stream.Collectors.toMap(
                                PlanEvent::subject, PlanEvent::revision, Math::max));
    }

    /** The events from a revision on, or from the oldest kept. */
    private EventPage keptFrom(final long revision) {
        try {
            return page(revision, Integer.MAX_VALUE, event -> 0);
        } catch (final PlanStore.Gone gone) {
            return page(gone.oldest(), Integer.MAX_VALUE, event -> 0);
        }
    }

    /** The call's reason, once no field of the call is out of its bounds. */
    private static Reason checked(
            final @Nullable String fault,
            final long seen,
            final Supplier<Reason> reason,
            final Plan plan,
            final String project) {
        if (fault != null) {
            throw WorkRefusal.invalidInput(project, fault, null);
        }
        if (seen < 1 || seen > plan.revision()) {
            throw WorkRefusal.invalidInput(
                    project, "The revision seen is none of the plan's; read the plan.", null);
        }
        try {
            return reason.get();
        } catch (final IllegalArgumentException notALine) {
            throw WorkRefusal.invalidInput(
                    project, "The reason is one line of 1 to 400 characters.", null);
        }
    }

    /**
     * The running plan as given inputs and a further story would place it, computed over a copy:
     * nothing is written, no event, no revision and no board.
     *
     * @param seen the plan's revision the caller saw
     * @param change the inputs to weigh
     * @param story a story of the board to weigh as joined, or null for none
     * @param project the project's name, for a refusal
     * @return the preview at the plan's revision
     * @throws WorkRefusal {@code NoPlan} when the plan does not run, {@code PlanChanged} when its
     *     revision is not the one seen, {@code InvalidInput} for a story the board does not hold,
     *     an issue of the order the plan and the preview do not hold or one named twice, or
     *     sub-agents above {@link org.fuin.porelo.planner.core.plan.Inputs#mostOf its lane's most},
     *     {@code InvalidSettings} for an end as {@link #setInputs}
     */
    public org.fuin.porelo.planner.core.plan.PlanPreview preview(
            final long seen,
            final InputsChange change,
            final @Nullable String story,
            final String project) {
        final Weighed weighed = weighed(seen, change, story, project);
        return org.fuin.porelo.planner.core.plan.PlanPreview.of(
                placed(weighed.running(), weighed.work(), weighed.now()), weighed.placed());
    }

    /**
     * Inputs weighed on the running plan over a copy.
     *
     * @param running the plan as it runs
     * @param work the work record it was read from
     * @param now the time everything was placed for
     * @param schedule what the inputs give, with the estimates it was computed with
     * @param placed the plan with the inputs and that schedule
     */
    private record Weighed(
            Plan running,
            Snapshot work,
            Instant now,
            PlanPlacements.Schedule schedule,
            Plan placed) {}

    /** Weighs inputs as {@link #preview} answers them. */
    private Weighed weighed(
            final long seen,
            final InputsChange change,
            final @Nullable String story,
            final String project) {
        // One read: the plan checked against `seen` is the one placed over the same work.
        final Snapshot work = record.latest();
        final Instant now = clock.instant();
        final @Nullable Plan running = current(work, now);
        if (running == null || !running.running()) {
            throw WorkRefusal.noPlan(project, "The plan does not run.");
        }
        if (running.revision() != seen) {
            throw WorkRefusal.planChanged(project);
        }
        Plan given = running;
        if (story != null && !given.scope().touches(story)) {
            final org.fuin.porelo.planner.store.Story found =
                    board.get()
                            .story(story)
                            .orElseThrow(
                                    () ->
                                            WorkRefusal.invalidInput(
                                                    project,
                                                    "The board holds no such story.",
                                                    story));
            given =
                    java.util.Objects.requireNonNull(
                            PlanFold.apply(
                                    given,
                                    new PlanEvent(
                                            running.revision(),
                                            now,
                                            EventKind.SCOPE_CHANGED,
                                            Maker.PERSON,
                                            PlanReasons.STORY_JOINED,
                                            null,
                                            story,
                                            java.util.Map.of(
                                                    "issues", String.join(",", found.issues())))),
                            "given");
        }
        checked(given, change, now, project);
        given =
                java.util.Objects.requireNonNull(
                        PlanFold.apply(
                                given,
                                new PlanEvent(
                                        running.revision(),
                                        now,
                                        EventKind.INPUT_CHANGED,
                                        Maker.PERSON,
                                        PlanReasons.INPUTS_SET,
                                        null,
                                        running.id(),
                                        change.change())),
                        "given");
        final PlanPlacements.Schedule schedule =
                setup.placements().place(given, work, setup.host(), now);
        return new Weighed(running, work, now, schedule, placed(given, schedule, now));
    }

    /**
     * Keeps inputs under a name beside the running plan, with what they give now: the result {@link
     * #preview} gives for them. It is no change of the plan, so it makes no event and moves no
     * revision; a variant of the same name is replaced, unless it holds the same inputs at the same
     * revision, which is then the answer.
     *
     * @param seen the plan's revision the person saw
     * @param name the variant's name, its blanks at the ends taken off
     * @param change the inputs; a member left null stands for the plan's own
     * @param project the project's name, for a refusal
     * @return the variant as kept
     * @throws WorkRefusal {@code NoPlan} when the plan does not run, {@code PlanChanged} when its
     *     revision is not the one seen, {@code InvalidInput} and {@code InvalidSettings} as {@link
     *     #setInputs}, the first also for a name outside the rules, {@code VariantLimit} for a
     *     further name beside the most, {@code VariantTooLarge} for one longer than a variant may
     *     be
     * @throws PlanStore.Unavailable when the plan's file cannot be read or written
     */
    public PlanVariant keepVariant(
            final long seen, final String name, final InputsChange change, final String project) {
        final String kept = PlanVariants.name(name, project);
        // Placed before the lock, which other writes wait for; the revision is judged under it.
        final Weighed weighed = weighed(seen, change, null, project);
        final PlanVariant made =
                PlanVariants.of(kept, weighed.now(), weighed.placed(), weighed.schedule());
        final PlanVariant[] answer = new PlanVariant[1];
        besideRunning(
                (plan, file) -> {
                    if (plan.revision() != seen) {
                        throw WorkRefusal.planChanged(project);
                    }
                    final @Nullable PlanVariant was = PlanVariants.find(file.variants(), kept);
                    if (was != null && PlanVariants.same(was, made)) {
                        answer[0] = was;
                        return file;
                    }
                    answer[0] = made;
                    return file.withVariants(
                            PlanVariants.with(
                                    file.variants(), made, setup.codec().size(made), project));
                },
                project);
        return java.util.Objects.requireNonNull(answer[0], "answer");
    }

    /**
     * Removes a variant of the running plan; no event is made and no revision moves.
     *
     * @param name the variant's name
     * @param project the project's name, for a refusal
     * @throws WorkRefusal {@code NoPlan} when the plan does not run, {@code NoVariant} when it
     *     keeps no variant of the name, {@code InvalidInput} for a name outside the rules
     * @throws PlanStore.Unavailable when the plan's file cannot be read or written
     */
    public void removeVariant(final String name, final String project) {
        final String kept = PlanVariants.name(name, project);
        final @Nullable Plan plan = standing();
        if (plan == null || !plan.running()) {
            throw WorkRefusal.noPlan(project, "The plan does not run.");
        }
        besideRunning(
                (current, file) -> {
                    if (PlanVariants.find(file.variants(), kept) == null) {
                        throw WorkRefusal.noVariant(project);
                    }
                    return file.withVariants(PlanVariant.without(file.variants(), kept));
                },
                project);
    }

    /**
     * One page of the plan's variants, by name: whole variants while their sizes and one separator
     * between each two stay within the most, at least one where any is left.
     *
     * @param after the name the page starts after, or null for the first page
     * @param most the most the page's variants may measure together
     * @param size measures one variant as its answer writes it
     * @param project the project's name, for a refusal
     * @return the page; none for an ended plan
     * @throws WorkRefusal {@code NoPlan} for a draft and a plan of no event
     * @throws PlanStore.Unavailable when the plan's file cannot be read
     */
    public VariantPage variants(
            final @Nullable String after,
            final int most,
            final ToIntFunction<PlanVariant> size,
            final String project) {
        // The record first: an end it no longer carries is in the file read after it.
        final Snapshot work = record.latest();
        final @Nullable PlanFile file = file();
        final @Nullable Plan plan = expired(current(work, file), work, clock.instant());
        if (plan == null || plan.state() == PlanState.DRAFT || deleted(plan)) {
            throw WorkRefusal.noPlan(project, "The project has no such plan.");
        }
        return PlanVariants.page(
                file == null || !plan.running() ? List.of() : file.variants(), after, most, size);
    }

    /**
     * One page of the plan's variants.
     *
     * @param variants the variants, by name
     * @param next the name the next page starts after, or null on the last
     */
    public record VariantPage(List<PlanVariant> variants, @Nullable String next) {

        /** Keeps the variants as they are. */
        public VariantPage {
            variants = List.copyOf(variants);
        }
    }

    /**
     * Changes what is kept beside the plan under the record's lock while the plan runs, as the
     * record holds it then: an end the plan's file has not taken yet counts.
     *
     * @param change the file after the change; the very file given writes nothing
     */
    private void besideRunning(
            final BiFunction<Plan, PlanFile, PlanFile> change, final String project) {
        record.rewritePlan(
                id,
                bytes -> {
                    final PlanFile file = setup.codec().file(bytes);
                    final Snapshot work = record.latest();
                    final @Nullable Plan plan = expired(current(work, file), work, clock.instant());
                    if (plan == null || !plan.running()) {
                        throw WorkRefusal.noPlan(project, "The plan does not run.");
                    }
                    final PlanFile after = change.apply(plan, file);
                    return after == file ? bytes : setup.codec().file(after);
                });
    }

    /**
     * A draft as its release now would start it, placed on a board over a copy: nothing is written,
     * no event, no revision, no mark and no order. The bounds and owners are that board's too.
     *
     * @param draft the draft
     * @param board the board to place it on
     * @param work the project's work rules
     * @return the draft at its revision, with the bounds, placements and forecasts of that start
     */
    Plan placedDraft(final Plan draft, final Board board, final Work work) {
        final Instant now = clock.instant();
        final Plan started =
                java.util.Objects.requireNonNull(
                        PlanFold.apply(
                                draft,
                                PlanDrafts.start(
                                                draft.measured(
                                                        setup.placements().calibration(),
                                                        draft.analysisOf(),
                                                        null),
                                                PlanRules.of(work.plan()),
                                                PlanDrafts.Given.of(PlanRules.of(work.plan()), now),
                                                Maker.PERSON,
                                                null,
                                                now)
                                        .withRevision(draft.revision())),
                        "started");
        // The start runs the copy; as the draft it still is, its issues count as ready unmarked.
        final Plan copy =
                new Plan(
                        started.id(),
                        PlanState.DRAFT,
                        draft.revision(),
                        draft.started(),
                        started.scope(),
                        started.bounds(),
                        started.inputs(),
                        started.placements(),
                        started.baselines(),
                        started.forecasts(),
                        started.held(),
                        started.ended(),
                        started.name(),
                        started.saves(),
                        started.calibration(),
                        started.analysisOf(),
                        started.endedAt(),
                        started.modes());
        return placed(
                copy,
                setup.placements().placeOn(board, copy, record.latest(), setup.host(), now),
                now);
    }

    /** A plan with its groups placed anew as at a time, folded over a copy and never written. */
    private Plan placed(final Plan plan, final Snapshot work, final Instant now) {
        return placed(plan, setup.placements().place(plan, work, setup.host(), now), now);
    }

    /** A plan with a schedule folded over a copy. */
    private static Plan placed(
            final Plan plan, final PlanPlacements.Schedule schedule, final Instant now) {
        Plan placed = plan;
        for (final PlanEvent event : PlanWrites.placements(plan, schedule, 0, now)) {
            placed =
                    java.util.Objects.requireNonNull(
                            PlanFold.apply(placed, event.withRevision(plan.revision())), "placed");
        }
        return placed;
    }

    /**
     * Writes why the running plan starts nothing as the planner's events: {@code PLAN_HELD} for
     * each reason that begins or changes its words, {@code USAGE_REACHED} for the plan's own usage
     * bound, {@code PLAN_RESUMED} for each that no longer stands, each through its own line against
     * the plan as it stands then, so two writers never write one twice. Nothing is written while no
     * plan runs, and the record's lock is taken only where the plan holds other reasons.
     *
     * @param standing the reasons that stand now
     */
    public void held(final List<PlanHeld> standing) {
        if (!setup.installation().read().plansGoOn()) {
            return;
        }
        final List<Reason> now = new ArrayList<>();
        standing.forEach(each -> now.add(new Reason(each.code().name(), each.text())));
        final @Nullable Plan read = plan();
        // Read first without the record's lock, which a pass that changes nothing never takes.
        if (read == null || !read.running() || heldEvent(read, now, 1) == null) {
            return;
        }
        // Each pass writes at most one event per reason begun and one per reason ended.
        for (int left = now.size() + PlanHeld.Code.values().length; left > 0; left--) {
            try {
                record.commitPlan(
                        id,
                        revision -> {
                            final @Nullable Plan plan = standing();
                            final @Nullable PlanEvent event =
                                    plan == null || !plan.running()
                                            ? null
                                            : heldEvent(plan, now, revision);
                            if (event == null) {
                                throw new Superseded();
                            }
                            return setup.codec().line(event);
                        });
            } catch (final Superseded settled) {
                return;
            }
        }
    }

    /** The next event that brings the plan's held reasons to those standing, or null for none. */
    private @Nullable PlanEvent heldEvent(
            final Plan plan, final List<Reason> now, final long revision) {
        for (final Reason was : plan.held()) {
            if (now.stream().noneMatch(reason -> reason.code().equals(was.code()))) {
                return new PlanEvent(
                        revision,
                        clock.instant(),
                        EventKind.PLAN_RESUMED,
                        Maker.PLANNER,
                        was,
                        null,
                        plan.id(),
                        java.util.Map.of("held", was.code()));
            }
        }
        for (final Reason reason : now) {
            // Porelo's figures of the free memory change at every look, which begins no new wait.
            final boolean told =
                    reason.code().equals(PlanHeld.Code.MEMORY_SHORT.name())
                            ? plan.held().stream().anyMatch(was -> was.code().equals(reason.code()))
                            : plan.held().contains(reason);
            if (!told) {
                return new PlanEvent(
                        revision,
                        clock.instant(),
                        reason.code().equals(PlanHeld.Code.PLAN_USAGE_REACHED.name())
                                ? EventKind.USAGE_REACHED
                                : EventKind.PLAN_HELD,
                        Maker.PLANNER,
                        reason,
                        null,
                        plan.id(),
                        java.util.Map.of("held", reason.code()));
            }
        }
        return null;
    }

    /**
     * Refuses another end than the plan's that is too late, an issue of the order the plan does not
     * hold or one named twice, a story bound of a story no issue of the plan is in, and too many
     * sub-agents.
     */
    private static void checked(
            final Plan plan, final InputsChange change, final Instant now, final String project) {
        final Instant end = change.end();
        // The plan's own end is no change: one stored before ends had a bound goes on with it.
        if (end != null && !end.equals(plan.bounds().end())) {
            final @Nullable String problem = PlanDrafts.tooLate(end, now);
            if (problem != null) {
                throw WorkRefusal.invalidSettings(problem);
            }
        }
        final List<String> order = change.order();
        if (order != null) {
            final java.util.Set<String> named = new java.util.HashSet<>();
            for (final String issue : order) {
                if (!plan.scope().holds(issue)) {
                    throw WorkRefusal.invalidInput(project, "The plan holds no such issue.", issue);
                }
                if (!named.add(issue)) {
                    throw WorkRefusal.invalidInput(
                            project, "The issue is named twice in the order.", issue);
                }
            }
        }
        final java.util.Map<String, Bounds.StoryBound> bounds = change.storyBounds();
        if (bounds != null) {
            for (final String story : bounds.keySet()) {
                if (!plan.scope().touches(story)) {
                    throw WorkRefusal.invalidInput(project, "The plan holds no such story.", story);
                }
            }
        }
        final java.util.Map<String, Integer> subAgents = change.subAgents();
        if (subAgents != null) {
            final java.util.Set<String> lanes = lanes(plan);
            for (final java.util.Map.Entry<String, Integer> lane : subAgents.entrySet()) {
                if (!lanes.contains(lane.getKey())) {
                    throw WorkRefusal.invalidInput(
                            project, "The plan has no such lane.", lane.getKey());
                }
                final int most = plan.inputs().mostOf(lane.getKey());
                if (lane.getValue() > most) {
                    throw WorkRefusal.invalidInput(
                            project,
                            "The lane " + lane.getKey() + " takes at most " + most + " sub-agents.",
                            lane.getKey());
                }
            }
        }
    }

    /** The lanes a plan knows: those it places on and those of its owners. */
    private static java.util.Set<String> lanes(final Plan plan) {
        final java.util.Set<String> lanes = new java.util.HashSet<>();
        plan.placements().forEach(placement -> lanes.add(placement.lane()));
        lanes.addAll(plan.bounds().owners().values());
        return lanes;
    }

    /** The plan changed since what a write rests on was read. */
    private static final class Superseded extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Superseded() {
            super(null, null, false, false);
        }
    }

    /**
     * A plan's start naming the newest save that ended before it: the plan reads those after it.
     *
     * @param start the start's event
     * @param saves the project's ended saves
     * @return the event with the number
     */
    static PlanEvent readingFrom(final PlanEvent start, final EndedSaves saves) {
        final java.util.Map<String, String> change = new java.util.HashMap<>(start.change());
        change.put(PlanFold.SAVES, Long.toString(saves.since(Long.MAX_VALUE).newest()));
        return new PlanEvent(
                start.revision(),
                start.at(),
                start.kind(),
                start.maker(),
                start.reason(),
                start.rule(),
                start.subject(),
                change);
    }

    /**
     * Reads the saves that ended since the plan was last open and writes their moves to its log,
     * before any other save of the project is made. A failure is told; the next read makes up for
     * it.
     */
    void opened() {
        try {
            read();
        } catch (final RuntimeException failed) {
            told("the saves ended before it was opened", failed);
        }
    }

    /**
     * Reads the saves that ended since the last read and writes their moves to the plan's log, then
     * looks at the board the store holds for what no save moved. It is called after a save; a
     * failure is told, as the save stands whatever the plan does.
     */
    public void saved() {
        try {
            look("a save", null);
        } finally {
            flush();
        }
    }

    /**
     * Takes the board the store holds after a run's save it wrote as known, whose moves the run's
     * write tells; the saves that ended before are read first and told as ever.
     */
    void ownSave() {
        try {
            while (true) {
                if (read() == null) {
                    return;
                }
                // The board first, as a look does.
                final Board held = board.get();
                final @Nullable Read read = read();
                if (read == null || unchanged(held) && noted(read, held, true, false)) {
                    return;
                }
            }
        } catch (final RuntimeException failed) {
            told("a run's save", failed);
        } finally {
            flush();
        }
    }

    /** Notes the board as the plan's start found it, so the first move after the start is told. */
    void started() {
        running.set(RUNS);
        try {
            final @Nullable Plan plan = runningPlan();
            if (plan == null) {
                return;
            }
            final java.util.Map<String, String> shown = BoardStates.of(plan, this.board.get());
            synchronized (noting) {
                known = shown;
                following.clear();
                unshown.clear();
                deferred = false;
            }
        } catch (final RuntimeException failed) {
            told("the plan's start", failed);
        }
    }

    /**
     * Notes that a write in the plan's record ended or started a plan, so no save or read looks at
     * the plan while none runs.
     *
     * @param runs whether a plan runs after the write
     */
    void running(final boolean runs) {
        running.set(runs ? RUNS : NONE);
    }

    /**
     * Opens a write of a call that may save: a read of the tracker that ends while one is open is
     * told only once it closes, so a save whose note comes after the read is never taken for the
     * tracker's own. It waits for nothing.
     *
     * @return closes the write; called once
     */
    public Runnable writing() {
        return writing(writes, this::flush);
    }

    /**
     * Counts a write as open.
     *
     * @param writes counts the writes open now
     * @param closed run once it is open no more
     * @return closes the write; a second call does nothing
     */
    static Runnable writing(
            final java.util.concurrent.atomic.AtomicInteger writes, final Runnable closed) {
        writes.incrementAndGet();
        final java.util.concurrent.atomic.AtomicBoolean open =
                new java.util.concurrent.atomic.AtomicBoolean(true);
        return () -> {
            if (open.compareAndSet(true, false)) {
                writes.decrementAndGet();
                closed.run();
            }
        };
    }

    /**
     * Looks at the board a read of the tracker found: the saves that ended are read first, so an
     * item of the running plan the board shows moved against what is known then was moved by no
     * save of the planner and is an event of the maker {@code OUTSIDE}. An item whose save has not
     * ended is left to it. A board the store no longer holds is older than the one a save left and
     * is not looked at; a read while a call that saves is open waits for its end. A failure is
     * told.
     *
     * @param found the board the read found
     */
    public void polled(final Board found) {
        look("a read", found);
    }

    /** Tells a read that waited for a save, once no save of the planner is under way. */
    void flush() {
        synchronized (noting) {
            if (!deferred || writes.get() > 0 || saving()) {
                return;
            }
            deferred = false;
        }
        look("a read", null);
    }

    /** Reads the ended saves, then looks at the board found, or at the one the store holds. */
    private void look(final String what, final @Nullable Board found) {
        try {
            while (true) {
                if (read() == null) {
                    return;
                }
                // The board first: whatever of a save it shows, the save ended by the read after
                // it or is still open then. Read later, it could show one neither tells of.
                final Board held = board.get();
                final @Nullable Read read = read();
                if (read == null) {
                    return;
                }
                synchronized (noting) {
                    if (writes.get() > 0 || saving()) {
                        deferred = true;
                        return;
                    }
                }
                if (found != null && !found.revision().equals(held.revision())) {
                    // A save replaced it since it was read; that save looks at its own board.
                    return;
                }
                if (unchanged(held) && noted(read, held, false, found != null)) {
                    return;
                }
            }
        } catch (final RuntimeException failed) {
            told(what, failed);
        }
    }

    /** Whether the store still holds a board, so no save read since stands on a newer one. */
    private boolean unchanged(final Board held) {
        return held.revision().equals(board.get().revision());
    }

    /**
     * What a read of the ended saves left.
     *
     * @param plan the running plan, every save that ended read
     * @param since what was open when nothing was left to read
     * @param changes how often a save had changed what is known then
     */
    private record Read(Plan plan, EndedSaves.Since since, long changes) {}

    /**
     * Writes the moves of every save that ended since the plan's log last named one, each as one
     * event that names the save and its number: the event and that the save was read are one write,
     * so a stop between two of them leaves the rest to the next read, and none is written twice.
     *
     * <p>Of an ended plan whose tasks run on only what the planner moved on after one of them is
     * written, as their ends are.
     *
     * @return what is open once nothing is left to read, or null while no plan runs
     * @throws PlanStore.Unavailable when the plan's log cannot be read or written
     */
    private @Nullable Read read() {
        while (true) {
            final @Nullable Plan running = runningPlan();
            final @Nullable Plan plan = running == null ? endedPlan() : running;
            if (plan == null) {
                return null;
            }
            final Plan.@Nullable SavesRead log = plan.saves();
            if (log == null && readTo < 0) {
                // A plan started before saves were numbered: those that ended by now are not its.
                readTo = ended.get().since(Long.MAX_VALUE).newest();
            }
            final long logged = log == null ? -1 : log.number();
            final long last = Math.max(logged, readTo);
            // The log's newest save may have moves left that a stop cut off.
            final boolean partly = log != null && logged > readTo && !log.items().isEmpty();
            final long seen;
            synchronized (noting) {
                seen = changes;
            }
            final EndedSaves.Since since = ended.get().since(partly ? last - 1 : last);
            if (since.newest() < last) {
                // The saves were lost with their count: those to come are numbered above it.
                ended.get().past(last);
                continue;
            }
            if (since.lost() && plan.running()) {
                setup.told()
                        .accept(
                                "The plan "
                                        + id
                                        + " read the saves up to "
                                        + last
                                        + ", and some that ended after it are kept no more: what"
                                        + " they moved is told as moved outside the planner.");
            }
            final int wrote = written(plan, since.saves());
            if (wrote < 0) {
                // Another read of the same saves was first, or the plan changed meanwhile.
                continue;
            }
            readTo = Math.max(readTo, since.newest());
            if (wrote == 0) {
                return plan.running() ? new Read(plan, since, seen) : null;
            }
        }
    }

    /**
     * Writes the moves of the saves given to the plan's log, in order.
     *
     * @return how many were written, or below 0 when the log went on meanwhile
     */
    private int written(final Plan plan, final List<EndedSave> saves) {
        final java.util.Map<String, String> storyOf = storyOf(plan);
        Plan.@Nullable SavesRead at = plan.saves();
        int count = 0;
        for (final EndedSave save : saves) {
            if (!plan.running() && save.rules().isEmpty()) {
                // What others move after its end is not the plan's.
                continue;
            }
            for (final String item : new java.util.TreeSet<>(save.after().keySet())) {
                final @Nullable String story = storyOf.get(item);
                final @Nullable String from = save.before().get(item);
                final String to = java.util.Objects.requireNonNull(save.after().get(item));
                if (story == null
                        || from == null
                        || from.equals(to)
                        || at != null && at.number() == save.number() && at.items().contains(item)
                        || before(plan, story, save)) {
                    continue;
                }
                final @Nullable String rule = save.rules().get(item);
                // Beside the moves of a rule stand only those a run tells itself.
                if (rule == null && !save.rules().isEmpty()
                        || rule != null && !plan.running() && !ownTask(item, rule)) {
                    continue;
                }
                final Maker maker =
                        rule == null
                                ? setup.makers().saved(record.latest(), story, save.caller())
                                : Maker.PLANNER;
                final Plan.@Nullable SavesRead expected = at;
                final Plan[] after = new Plan[1];
                try {
                    record.commitPlan(
                            id,
                            revision -> {
                                final @Nullable Plan current = standing();
                                if (current == null
                                        || current.state() != plan.state()
                                        || !java.util.Objects.equals(current.saves(), expected)
                                        || !story.equals(storyOf(current).get(item))) {
                                    throw new Superseded();
                                }
                                final PlanEvent event =
                                        new PlanEvent(
                                                revision,
                                                clock.instant(),
                                                EventKind.ISSUE_MOVED,
                                                maker,
                                                PlanReasons.MOVED,
                                                rule,
                                                item,
                                                java.util.Map.of(
                                                        "story",
                                                        story,
                                                        "from",
                                                        from,
                                                        "to",
                                                        to,
                                                        PlanFold.SAVE,
                                                        save.id(),
                                                        PlanFold.NUMBER,
                                                        Long.toString(save.number())));
                                after[0] = PlanFold.apply(current, event);
                                // Before the log names it: who finds the save read finds it known.
                                if (current.running()) {
                                    moved(item, story, from, to, new Follows(maker, save.id()));
                                }
                                return setup.codec().line(event);
                            });
                } catch (final Superseded goneOn) {
                    return -1;
                }
                at = java.util.Objects.requireNonNull(after[0], "after").saves();
                count++;
            }
            for (final java.util.Map.Entry<String, String> made :
                    new java.util.TreeMap<>(save.made()).entrySet()) {
                // A split writes its own event of each issue it made.
                if (SplitGroups.is(id, save.id())
                        || at != null
                                && at.number() == save.number()
                                && at.items().contains(made.getKey())
                        || !plan.scope().touches(made.getValue())
                        || before(plan, made.getValue(), save)) {
                    continue;
                }
                final @Nullable Plan after = created(save, made.getKey(), made.getValue(), at);
                if (after == null) {
                    return -1;
                }
                at = after.saves();
                count++;
            }
        }
        return count;
    }

    /**
     * Writes that a save made an issue in a story of the plan, with the save as read.
     *
     * @return the plan after it, or null when the log went on meanwhile
     */
    private @Nullable Plan created(
            final EndedSave save,
            final String issue,
            final String story,
            final Plan.@Nullable SavesRead expected) {
        final Maker maker = setup.makers().saved(record.latest(), story, save.caller());
        final Plan[] after = new Plan[1];
        try {
            record.commitPlan(
                    id,
                    revision -> {
                        final @Nullable Plan current = standing();
                        if (current == null
                                || !current.running()
                                || !java.util.Objects.equals(current.saves(), expected)
                                || !current.scope().touches(story)) {
                            throw new Superseded();
                        }
                        final PlanEvent event =
                                new PlanEvent(
                                        revision,
                                        clock.instant(),
                                        EventKind.ISSUE_CREATED,
                                        maker,
                                        PlanReasons.ISSUE_CREATED,
                                        null,
                                        issue,
                                        java.util.Map.of(
                                                "story",
                                                story,
                                                PlanFold.SAVE,
                                                save.id(),
                                                PlanFold.NUMBER,
                                                Long.toString(save.number())));
                        after[0] = PlanFold.apply(current, event);
                        return setup.codec().line(event);
                    });
        } catch (final Superseded goneOn) {
            return null;
        }
        return after[0];
    }

    /**
     * Whether an issue the planner moved on was worked by a task of this plan alone: another plan
     * or a run of no plan may work it once this plan ended, and its moves are not this plan's.
     */
    private boolean ownTask(final String issue, final String rule) {
        boolean own = false;
        for (final org.fuin.porelo.planner.core.work.Run run : record.latest().runs().values()) {
            final boolean worked =
                    run.offers().stream()
                            .anyMatch(
                                    offer ->
                                            offer.task() != null
                                                    && offer.binding().state().equals(rule)
                                                    && offer.binding().issues().contains(issue));
            if (worked && !id.equals(run.plan())) {
                return false;
            }
            own |= worked;
        }
        return own;
    }

    /** Whether a save ended before the story joined the plan, so its moves are not the plan's. */
    private static boolean before(final Plan plan, final String story, final EndedSave save) {
        final org.fuin.porelo.planner.core.plan.@Nullable Baseline joined =
                plan.baselines().get(story);
        return joined != null && save.at().isBefore(joined.at());
    }

    /** Takes an item as known in the state a save gave it. */
    private void moved(
            final String item,
            final String story,
            final String from,
            final String to,
            final Follows by) {
        synchronized (noting) {
            changes++;
            final java.util.@Nullable Map<String, String> now = known;
            if (now != null) {
                now.put(item, to);
            }
            unshown.put(item, from);
            if (!item.equals(story)) {
                following.put(story, by);
            }
        }
    }

    /** Whether a save of a run of this plan is marked and not yet ended. */
    private boolean saving() {
        return record.latest().runs().values().stream()
                .anyMatch(run -> id.equals(run.plan()) && run.pending() != null && !run.halted());
    }

    /**
     * The plan once it ended, while a run of it stands and a save ended that it has not read; else
     * null, so an ended plan costs a look nothing more.
     */
    private @Nullable Plan endedPlan() {
        final Installation.Kind installed = setup.installation().read().kind();
        if (ended.get().since(readTo).saves().stream().allMatch(save -> save.rules().isEmpty())
                || installed == Installation.Kind.UNREADABLE
                || installed == Installation.Kind.HOMESERVER_MISSING
                || record.latest().runs().values().stream()
                        .noneMatch(run -> id.equals(run.plan()))) {
            return null;
        }
        final @Nullable Plan plan = standing();
        return plan != null && plan.state() == PlanState.ENDED ? plan : null;
    }

    /**
     * The plan while one runs, else null; nothing is read once a write or a look found none
     * running, until a write starts one.
     */
    private @Nullable Plan runningPlan() {
        final Installation.Fact installation = setup.installation().read();
        if (installation.kind() == Installation.Kind.UNREADABLE) {
            setup.told().accept("No plan writes: " + installation.reason());
            return null;
        }
        if (installation.kind() == Installation.Kind.HOMESERVER_MISSING) {
            return null;
        }
        final int looked = running.get();
        if (looked == NONE) {
            synchronized (noting) {
                known = null;
                following.clear();
                unshown.clear();
                deferred = false;
            }
            return null;
        }
        // Not through plan(), which reads the installation again and may find the homeserver gone.
        final @Nullable Plan plan = standing();
        final boolean runs = plan != null && plan.running();
        // A start written meanwhile set the flag after this read; it is not overwritten.
        running.compareAndSet(looked, runs ? RUNS : NONE);
        return runs ? plan : null;
    }

    /**
     * Compares the board with what is known once every ended save was read, and writes each other
     * move as a change of the plan alone: a story's that follows a save of its issue by that save's
     * maker, any other as made outside the planner. The board is known first, so a later look never
     * tells the same move again. Without a first look before, the board is known alone. A plan
     * whose every issue then stands in review, or is closed, ends.
     *
     * @param read what the read of the ended saves left
     * @param board the board
     * @param own whether what moved is a run's, whose write tells it
     * @param fresh whether a read of the tracker just found the board, so it lags behind no save
     * @return false when a save changed what is known since that read; nothing is written then
     */
    private boolean noted(
            final Read read, final Board board, final boolean own, final boolean fresh) {
        final Plan plan = read.plan();
        final java.util.Map<String, String> storyOf = storyOf(plan);
        final java.util.Map<String, String> shown = BoardStates.of(plan, board);
        final List<PlanEvent> events = new ArrayList<>();
        final boolean first;
        synchronized (noting) {
            if (changes != read.changes()) {
                return false;
            }
            final java.util.@Nullable Map<String, String> before = known;
            final java.util.Set<String> left = new java.util.HashSet<>();
            first = before == null && !own;
            if (before != null) {
                final java.util.Set<String> open = open(read.since(), shown, storyOf);
                for (final java.util.Map.Entry<String, String> each : shown.entrySet()) {
                    final String item = each.getKey();
                    final @Nullable String from = before.get(item);
                    if (from == null || from.equals(each.getValue())) {
                        unshown.remove(item);
                        continue;
                    }
                    final boolean lags = !fresh && each.getValue().equals(unshown.get(item));
                    if (lags || open.contains(item)) {
                        left.add(item);
                        continue;
                    }
                    unshown.remove(item);
                    if (own) {
                        continue;
                    }
                    final java.util.Map<String, String> change = new java.util.HashMap<>();
                    change.put("story", java.util.Objects.requireNonNull(storyOf.get(item)));
                    change.put("from", from);
                    change.put("to", each.getValue());
                    final @Nullable Follows by = following.get(item);
                    if (by != null) {
                        change.put(PlanFold.SAVE, by.save());
                    }
                    events.add(
                            new PlanEvent(
                                    0,
                                    clock.instant(),
                                    EventKind.ISSUE_MOVED,
                                    by == null ? Maker.OUTSIDE : by.maker(),
                                    by == null ? PlanReasons.MOVED_OUTSIDE : PlanReasons.MOVED,
                                    null,
                                    item,
                                    change));
                }
                left.forEach(item -> shown.put(item, before.get(item)));
            }
            known = shown;
            following.keySet().retainAll(left);
        }
        for (final PlanEvent event : events) {
            record.commitPlan(id, revision -> setup.codec().line(event.withRevision(revision)));
        }
        if (first) {
            // The planner before this one may have placed by other rules, and no write may come.
            final @Nullable Plan standing = runningPlan();
            if (standing != null) {
                placedAnew(standing, 0);
            }
        }
        for (final java.util.Map.Entry<String, List<String>> run :
                plan.scope().byRun().entrySet()) {
            final org.fuin.porelo.planner.core.plan.Forecast forecast =
                    plan.forecasts().get(run.getKey());
            if (forecast != null
                    && forecast.reached() == null
                    && BoardStates.reviewed(run.getValue(), board, shown)) {
                reachedReview(plan.scope(), run.getKey());
            }
        }
        // What a save still open moves is judged as it stood before it, as that save tells it.
        if (BoardStates.reviewed(plan, board, shown)) {
            reviewed(plan.scope());
        }
        return true;
    }

    /** A guarded write prevents two simultaneous board looks from recording two first ends. */
    private void reachedReview(final Scope scope, final String story) {
        try {
            record.commitPlan(
                    id,
                    revision -> {
                        final Instant now = clock.instant();
                        final Plan current = current(record.latest(), now);
                        final org.fuin.porelo.planner.core.plan.Forecast forecast =
                                current == null ? null : current.forecasts().get(story);
                        if (current == null
                                || !current.running()
                                || !current.scope().equals(scope)
                                || forecast == null
                                || forecast.reached() != null) {
                            throw new Superseded();
                        }
                        return setup.codec()
                                .line(
                                        new PlanEvent(
                                                revision,
                                                now,
                                                EventKind.REVIEW_REACHED,
                                                Maker.PLANNER,
                                                PlanReasons.REVIEW_REACHED,
                                                null,
                                                story,
                                                java.util.Map.of()));
                    });
        } catch (final Superseded already) {
            return;
        }
    }

    /**
     * Ends the plan as its issues all stand in review, once: a plan that ended meanwhile, whose end
     * time passed or whose scope changed since the look is left as it is.
     */
    private void reviewed(final Scope scope) {
        try {
            record.commitPlan(
                    id,
                    revision -> {
                        final Instant now = clock.instant();
                        final @Nullable Plan plan = current(record.latest(), now);
                        if (plan == null || !plan.running() || !plan.scope().equals(scope)) {
                            throw new Superseded();
                        }
                        return setup.codec()
                                .line(
                                        new PlanEvent(
                                                revision,
                                                now,
                                                EventKind.PLAN_ENDED,
                                                Maker.PLANNER,
                                                PlanReasons.ENDED_REVIEWED,
                                                null,
                                                id,
                                                java.util.Map.of()));
                    });
        } catch (final Superseded left) {
            return;
        }
        running.set(NONE);
    }

    /**
     * The items whose move the board may show before the save that makes it ended: those a save
     * waiting or under way moves, those a held save left in the very state shown, and the story of
     * each, whose state follows.
     */
    private static java.util.Set<String> open(
            final EndedSaves.Since since,
            final java.util.Map<String, String> shown,
            final java.util.Map<String, String> storyOf) {
        final java.util.Set<String> items = new java.util.HashSet<>(since.open());
        since.standing()
                .forEach(
                        (item, state) -> {
                            if (state.equals(shown.get(item))) {
                                items.add(item);
                            }
                        });
        final java.util.Set<String> open = new java.util.HashSet<>(items);
        for (final String item : items) {
            final @Nullable String story = storyOf.get(item);
            if (story != null) {
                open.add(story);
            }
        }
        return open;
    }

    /**
     * The run of the plan's scope each item belongs to, by the item's id: a story its own, an issue
     * its story's, and an issue of no story its own.
     */
    private static java.util.Map<String, String> storyOf(final Plan plan) {
        final java.util.Map<String, String> of = new java.util.HashMap<>();
        plan.scope().stories().forEach(story -> of.put(story, story));
        for (final org.fuin.porelo.planner.core.plan.Scope.Entry entry : plan.scope().issues()) {
            of.putIfAbsent(entry.issue(), plan.scope().runOf(entry.issue()));
        }
        return of;
    }

    private void told(final String what, final RuntimeException failed) {
        if (failed instanceof UnsupportedOperationException
                || PlanStore.Unavailable.toldAtOpening(failed)) {
            // A record that keeps no plan has no moves to tell; a plan refused is told already.
            return;
        }
        setup.told()
                .accept(
                        "The plan's moves of "
                                + what
                                + " were not kept: "
                                + failed.getClass().getSimpleName()
                                + ": "
                                + failed.getMessage());
    }

    /**
     * One page of the plan's events from a revision on, in revision order with none skipped: whole
     * events while their sizes and one separator between each two stay within the most, at least
     * one; {@code next} names the first event left out.
     *
     * @param since the first revision wanted
     * @param most the most the page's events may measure together
     * @param size measures one event as its answer writes it
     * @return the page
     * @throws PlanStore.Gone when {@code since}, or the start of a later read of the log, lies
     *     below the oldest revision kept
     * @throws PlanStore.Unavailable when the plan's log cannot be read
     */
    public EventPage page(final long since, final int most, final ToIntFunction<PlanEvent> size) {
        final List<PlanEvent> events = new ArrayList<>();
        long from = since;
        long taken = 0;
        while (true) {
            final PlanStore.Page page = record.plan(id).read(from, READ);
            for (final PlanStore.Line line : page.lines()) {
                if (line.revision() != from) {
                    throw new PlanStore.Unavailable(
                            "The plan's log skips from revision "
                                    + from
                                    + " to "
                                    + line.revision());
                }
                final PlanEvent event = setup.codec().event(line.line());
                final long measured = size.applyAsInt(event) + (events.isEmpty() ? 0 : 1);
                if (!events.isEmpty() && taken + measured > most) {
                    return new EventPage(events, from);
                }
                events.add(event);
                taken += measured;
                from++;
            }
            final @Nullable Long next = page.next();
            if (next == null || page.lines().isEmpty()) {
                return new EventPage(events, null);
            }
            from = next;
        }
    }

    /**
     * Every event the plan's log keeps, from the oldest on.
     *
     * @return the events, in revision order; none while the homeserver is not known to be
     *     installed, as the plan's routes answer none
     * @throws PlanStore.Unavailable when the plan's log cannot be read
     */
    public List<PlanEvent> kept() {
        if (!setup.installation().read().plansGoOn()) {
            return List.of();
        }
        long since = 1;
        while (true) {
            try {
                final List<PlanEvent> events = new ArrayList<>();
                EventPage page = page(since, Integer.MAX_VALUE, event -> 0);
                events.addAll(page.events());
                while (page.next() != null) {
                    page = page(page.next(), Integer.MAX_VALUE, event -> 0);
                    events.addAll(page.events());
                }
                return events;
            } catch (final PlanStore.Gone gone) {
                // Dropped while it was read: read again from what is kept now.
                if (gone.oldest() <= since) {
                    throw new PlanStore.Unavailable("The plan's log keeps no revision it names");
                }
                since = gone.oldest();
            }
        }
    }

    /**
     * One page of what happened under the plan, by the events its log keeps.
     *
     * @param since the revision to start at, or null for the plan's start
     * @param unread whether a report that names no revision starts after the person's read mark
     *     instead, where one is set
     * @param most the most the page's entries may measure together
     * @param size measures one entry as its answer writes it
     * @param project the project's name, for a refusal
     * @return the page with the person's read mark
     * @throws WorkRefusal {@code NoPlan} for a draft and for a plan the project does not hold
     * @throws PlanStore.Gone when the page's start is no longer kept
     * @throws PlanStore.Unavailable when the plan's files cannot be read
     */
    public Report report(
            final @Nullable Long since,
            final boolean unread,
            final int most,
            final ToIntFunction<PlanReport.Entry> size,
            final String project) {
        final @Nullable Plan plan = plan();
        if (plan == null || plan.state() == PlanState.DRAFT || deleted(plan)) {
            throw WorkRefusal.noPlan(project, "The project holds no such plan at work or ended.");
        }
        final byte @Nullable [] bytes = record.plan(id).plan();
        final @Nullable Long readTo = bytes == null ? null : setup.codec().file(bytes).readTo();
        final List<PlanEvent> kept = kept();
        final long from;
        if (since != null) {
            from = since;
        } else if (unread && readTo != null) {
            from = readTo + 1;
        } else {
            from = PlanReport.start(kept);
        }
        return new Report(PlanReport.page(kept, plan.started(), from, most, size), readTo);
    }

    /**
     * A page of the plan's report.
     *
     * @param page the page
     * @param readTo the last revision the person marked as read, or null while they marked none
     */
    public record Report(PlanReport page, @Nullable Long readTo) {}

    /**
     * Marks the plan's events up to a revision as read by the person. The mark only moves forward;
     * it is no event and changes no revision.
     *
     * @param revision the last revision read
     * @param project the project's name, for a refusal
     * @return the mark as it then stands
     * @throws WorkRefusal {@code NoPlan} for a draft and for a plan the project does not hold,
     *     {@code InvalidInput} for a revision the plan does not have
     * @throws PlanStore.Unavailable when the plan's file cannot be written
     */
    public long markRead(final long revision, final String project) {
        final @Nullable Plan plan = plan();
        if (plan == null || plan.state() == PlanState.DRAFT || deleted(plan)) {
            throw WorkRefusal.noPlan(project, "The project holds no such plan at work or ended.");
        }
        final long[] mark = new long[1];
        record.rewritePlan(
                id,
                bytes -> {
                    final PlanFile file = setup.codec().file(bytes);
                    if (revision < 1 || revision > file.taken()) {
                        throw WorkRefusal.invalidInput(
                                project, "The plan has no such revision.", null);
                    }
                    final @Nullable Long stood = file.readTo();
                    if (stood != null && stood >= revision) {
                        mark[0] = stood;
                        return bytes;
                    }
                    mark[0] = revision;
                    return setup.codec().file(file.withReadTo(revision));
                });
        return mark[0];
    }

    /**
     * Writes into the plan that the planner did not run for a time, once for each start of the
     * planner; a plan that did not run then is left as it is. A plan whose end passed meanwhile
     * gets it before its end, which the next write of a run tells.
     *
     * @param absence the time
     */
    void away(final PlannerAbsence absence) {
        final Snapshot work = record.latest();
        // As the log holds it: the end that passed meanwhile is written after this event.
        final @Nullable Plan ran = current(work);
        if (ran == null || !absence.concerns(ran) || !absence.tell(id)) {
            return;
        }
        boolean told = false;
        try {
            record.commitPlan(
                    id,
                    revision -> {
                        final @Nullable Plan plan = current(record.latest());
                        if (plan == null || !absence.concerns(plan)) {
                            throw new Superseded();
                        }
                        return setup.codec()
                                .line(
                                        new PlanEvent(
                                                revision,
                                                now(plan, work),
                                                EventKind.PLANNER_AWAY,
                                                Maker.PLANNER,
                                                PlanReasons.PLANNER_AWAY,
                                                null,
                                                plan.id(),
                                                absence.change()));
                    });
            told = true;
        } catch (final Superseded ended) {
            // The plan ended meanwhile, so it is told nothing more.
            told = true;
        } finally {
            if (!told) {
                absence.untold(id);
            }
        }
    }

    /**
     * What names the record of the task an event started: its offer, or, for a start that went on
     * in a task that stood already, that task's name. Null for an event that starts nothing.
     */
    private static @Nullable String startOf(final PlanEvent event) {
        if (event.kind() != EventKind.TASK_STARTED) {
            return null;
        }
        return "true".equals(event.change().get(PlanFold.AGAIN))
                ? event.change().get(PlanFold.TASK)
                : event.subject();
    }

    /**
     * The offers of the plan its log names as started, those of a run a later order replaced among
     * them, and those whose start the work record still carries for the log. One that went on in a
     * task that stood already is named by that task instead, whose one record names the offer it
     * was made for. Each event is read once while the planner runs.
     *
     * @return the offers' ids and those tasks' names, or null where the log dropped events since
     *     the plan's start before they were read, so that an offer may be missing
     * @throws PlanStore.Unavailable when the plan's log cannot be read
     */
    public java.util.@Nullable Set<String> startedOffers() {
        // The record first: what it no longer carries then, the log read after it holds.
        final List<PlanStore.Line> carried =
                record.latest().planEvents().getOrDefault(id, List.of());
        synchronized (startedOffers) {
            while (true) {
                try {
                    final EventPage page = page(startedFrom, Integer.MAX_VALUE, event -> 0);
                    for (final PlanEvent event : page.events()) {
                        final String start = startOf(event);
                        if (event.kind() == EventKind.PLAN_STARTED) {
                            // What was dropped before it was the draft's, which starts nothing.
                            startedWhole = true;
                        } else if (start != null) {
                            startedOffers.add(start);
                            if (!start.equals(event.subject())) {
                                againSince.add(start);
                            }
                        } else if (UsageBoundSet.sets(event)) {
                            usageBoundSet = event.at();
                            againSince.clear();
                        }
                        startedFrom = event.revision() + 1;
                    }
                    if (page.next() == null) {
                        if (!startedWhole) {
                            return null;
                        }
                        final java.util.Set<String> started =
                                new java.util.HashSet<>(startedOffers);
                        for (final PlanStore.Line line : carried) {
                            final String start = startOf(setup.codec().event(line.line()));
                            if (start != null) {
                                started.add(start);
                            }
                        }
                        return started;
                    }
                } catch (final PlanStore.Gone gone) {
                    // Dropped while it was read: read on from what is kept now.
                    if (gone.oldest() <= startedFrom) {
                        throw new PlanStore.Unavailable(
                                "The plan's log keeps no revision it names");
                    }
                    startedFrom = gone.oldest();
                    startedWhole = false;
                }
            }
        }
    }

    /**
     * When the person last set the plan's usage bound, as the log tells it.
     *
     * @return when, with the tasks that went on since; null where they never set it since the
     *     plan's start, or where the log does not tell every start
     * @throws PlanStore.Unavailable when the plan's log cannot be read
     */
    public @Nullable UsageBoundSet usageBoundSet() {
        final List<PlanStore.Line> carried =
                record.latest().planEvents().getOrDefault(id, List.of());
        if (startedOffers() == null) {
            return null;
        }
        synchronized (startedOffers) {
            if (usageBoundSet == null) {
                return null;
            }
            final java.util.Set<String> again = new java.util.HashSet<>(againSince);
            for (final PlanStore.Line line : carried) {
                // One of before the bound counts a pass longer at most.
                final String start = startOf(setup.codec().event(line.line()));
                if (start != null) {
                    again.add(start);
                }
            }
            return new UsageBoundSet(usageBoundSet, again);
        }
    }

    /**
     * One page of the plan's events.
     *
     * @param events the events, in revision order, none skipped
     * @param next the revision to read from for the next page, or null on the last
     */
    public record EventPage(List<PlanEvent> events, @Nullable Long next) {

        /** Keeps the events as they are. */
        public EventPage {
            events = List.copyOf(events);
        }
    }

    /**
     * The plan as the work record leaves it: the file's plan with the record's events the file has
     * not taken, in the order the record holds them.
     *
     * @param work the work record
     * @return the plan, or null for none
     */
    @Nullable Plan current(final Snapshot work) {
        return current(work, file());
    }

    /** The plan's file with every event of its log, or null for none. */
    private @Nullable PlanFile file() {
        final byte[] bytes = record.plan(id).plan();
        return bytes == null ? null : setup.codec().file(bytes);
    }

    private @Nullable Plan current(final Snapshot work, final @Nullable PlanFile file) {
        final long taken = file == null ? 0 : file.taken();
        final List<PlanStore.Line> carried =
                work.planEvents().getOrDefault(id, List.of()).stream()
                        .filter(line -> line.revision() == 0 || line.revision() > taken)
                        .toList();
        return PlanFold.apply(setup.codec(), file == null ? null : file.plan(), carried);
    }
}
