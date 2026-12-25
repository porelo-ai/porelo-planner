package org.fuin.porelo.planner.app;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.Plans;
import org.fuin.porelo.planner.core.ProjectRules;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.features.FeatureHolder;
import org.fuin.porelo.planner.core.porelo.Installation;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.DefaultFile;
import org.fuin.porelo.planner.store.LogText;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Traces;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The work of the projects the tracker has open: each one's runs and plans over its own work
 * record, opened beside the tracker's part once that is open. What fails or hangs here leaves the
 * tracker's part as it is, and is tried again after a pause and at each call that needs it.
 */
public final class Projects implements WorkProjects, TrackerListener {

    private static final Logger LOG = LoggerFactory.getLogger(Projects.class);

    /** The pause before a work part that could not be opened, or a save of it, is tried again. */
    static final Duration PAUSE = Duration.ofSeconds(10);

    /** How long a call waits for a work part another thread opens. */
    static final Duration WAIT = Duration.ofSeconds(10);

    /** Reads the work rules of a project the tracker has open. */
    @FunctionalInterface
    interface RulesOf {

        /**
         * Answers a project's work rules.
         *
         * @param project the project's name
         * @param given the project as the tracker has it open
         * @return its rules
         */
        ProjectRules of(String project, TrackerProjects.Given given);
    }

    /** A project's source, as given or last seen. */
    private record Source(String repository, @Nullable String branch) {}

    /**
     * One project's work part.
     *
     * @param given the tracker's part it was opened beside
     * @param work its work service
     * @param features its place among the holds on this computer's features
     */
    private record Part(TrackerProjects.Given given, WorkRun work, FeatureHolder.Place features) {}

    /** One project's way through its opens and closes, one thread at a time. */
    private static final class Lane {

        /** Held while a part opens or closes. */
        private final ReentrantLock lock = new ReentrantLock();

        private volatile @Nullable Part part;

        /** Whether the thread that has the lock opens a part now; guarded by the lock. */
        private boolean opening;

        /** Whether the project left for good. */
        private volatile boolean gone;

        /** The writes of calls that ended, closed once the saves of those calls were taken. */
        private final java.util.Queue<Runnable> closings =
                new java.util.concurrent.ConcurrentLinkedQueue<>();

        /** What the kept record of a project not open holds meanwhile; guarded by the lock. */
        private volatile FeatureHolder.@Nullable Place unopened;

        /** Whether a later try is set. */
        private final java.util.concurrent.atomic.AtomicBoolean later =
                new java.util.concurrent.atomic.AtomicBoolean();

        /** What the last failure said, so one that stays fills no log. */
        private volatile String said = "";

        /** Why the work is not open, as a refusal says it; null for any other reason or none. */
        private volatile @Nullable WorkRefusal refused;
    }

    private final Map<String, Lane> lanes = new ConcurrentHashMap<>();

    /** The analysis module each project's work run is given, none until the app gives it. */
    private volatile java.util.function.Function<String, org.fuin.porelo.planner.core.StoryAnalyses>
            storyAnalyses = project -> org.fuin.porelo.planner.core.StoryAnalyses.NONE;

    /** The analysis module each project's work run analyzes a draft through, none until given. */
    private volatile java.util.function.Function<String, org.fuin.porelo.planner.core.DraftAnalyses>
            draftAnalyses = project -> org.fuin.porelo.planner.core.DraftAnalyses.NONE;

    /** What makes the issues of each project's splits, given by the app before the first call. */
    private volatile java.util.function.@Nullable Function<
                    String, org.fuin.porelo.planner.core.SplitSaves>
            splitSaves;

    /** Which functions this machine's Porelo offers, unsaid until given. */
    private volatile org.fuin.porelo.planner.core.porelo.OfferedFunctions functions =
            org.fuin.porelo.planner.core.porelo.OfferedFunctions.UNSAID;

    /** What judges the tools of the roles that work uses, unasked until given. */
    private volatile org.fuin.porelo.planner.core.ToolCheck tools =
            org.fuin.porelo.planner.core.ToolCheck.UNASKED;

    /** The time the planner did not run before this start, or null where none is known. */
    private volatile org.fuin.porelo.planner.core.plan.@Nullable PlannerAbsence absence;

    private final TrackerProjects tracker;

    private final RulesOf rules;

    private final WorkRecord records;

    private final PlanVelocities velocities;
    private final Installation installation;

    /** The planner's own host id, which its plans' issues carry in their field Plan. */
    private final String host;

    private final FeatureHolder features;

    /** The pause before a failed step is tried again, or null where only a call tries it. */
    private final @Nullable Duration pause;

    private final Duration wait;

    /** The projects this computer hosts, as Porelo's list says, open here or not. */
    private final Set<String> hostedHere = ConcurrentHashMap.newKeySet();

    private final List<Consumer<String>> opened = new CopyOnWriteArrayList<>();

    private final List<Consumer<String>> reacted = new CopyOnWriteArrayList<>();

    private final List<Consumer<String>> reported = new CopyOnWriteArrayList<>();

    private final List<java.util.function.BiConsumer<String, Boolean>> followed =
            new CopyOnWriteArrayList<>();

    private volatile boolean stopping;

    /**
     * Creates the work beside the tracker's projects given.
     *
     * @param tracker the projects the tracker has open
     * @param rules reads each project's work rules
     * @param records the durable or mock work records
     * @param velocities makes the velocity samples each project's plan reads
     * @param installation reads the installation
     * @param host the planner's own host id, as its state folder keeps it
     * @param features holds the features
     * @param pause the pause before a failed step is tried again, or null for none
     * @param wait how long a call waits for a work part another thread opens
     */
    Projects(
            final TrackerProjects tracker,
            final RulesOf rules,
            final WorkRecord records,
            final PlanVelocities velocities,
            final Installation installation,
            final String host,
            final FeatureHolder features,
            final @Nullable Duration pause,
            final Duration wait) {
        this.tracker = tracker;
        this.rules = rules;
        this.records = records;
        this.velocities = velocities;
        this.installation = installation;
        this.host = host;
        this.features = features;
        this.pause = pause;
        this.wait = wait;
        tracker.tells(this);
    }

    @Override
    public TrackerProjects tracker() {
        return tracker;
    }

    private Lane lane(final String project) {
        return lanes.computeIfAbsent(project, any -> new Lane());
    }

    /**
     * The planner's own host id, which with a plan's id names the plan's mark in an issue's field
     * Plan.
     *
     * @return the host id
     */
    @Override
    public String host() {
        return host;
    }

    /**
     * Has each project that opens tell its plans that the planner did not run for a time.
     *
     * @param before the time before this start, or null where none is known
     */
    void absence(final org.fuin.porelo.planner.core.plan.@Nullable PlannerAbsence before) {
        this.absence = before;
    }

    /**
     * Says whether this computer hosts a project, whose plans then need its forge as well; the
     * project stays as it is, open or not.
     *
     * @param project the project's name
     * @param here whether it does
     */
    void hostedHere(final String project, final boolean here) {
        if (here) {
            hostedHere.add(project);
        } else {
            hostedHere.remove(project);
        }
        final Lane lane = lane(project);
        final @Nullable Part open = lane.part;
        if (open != null) {
            open.features().hostedHere(here);
        }
        final FeatureHolder.@Nullable Place waiting = lane.unopened;
        if (waiting != null) {
            waiting.hostedHere(here);
        }
    }

    /**
     * The current installation, without opening a store or changing the board.
     *
     * @return the fact, including a reason when unreadable
     */
    @Override
    public Installation.Fact installation() {
        return installation.read();
    }

    /**
     * The installation for a call of a plan, asked anew where the one known would refuse it.
     *
     * @return the fact
     */
    @Override
    public Installation.Fact installationForPlans() {
        return installation.readForPlans();
    }

    /**
     * Gives the tracker a project, as {@link TrackerProjects#put} does. What the project's kept
     * record needs is held before its repository is asked for and as long as it is not open.
     *
     * @param project the project's name, already checked
     * @param repository its own repository's clone URL
     * @param branch the own repository's branch, or null
     */
    public void put(final String project, final String repository, final @Nullable String branch) {
        wanted(project, new Source(repository, branch));
        tracker.put(project, repository, branch);
    }

    /**
     * Opens a project the planner kept, as {@link TrackerProjects#openKept} does, holding what its
     * kept record needs meanwhile.
     *
     * @param project the project's name, already checked
     * @param repository its own repository's clone URL
     * @param branch the own repository's branch, or null
     * @param wanted asked under the project's lock whether the project is still to be opened
     * @param opened run under the same lock once the project is open; when it fails, a project
     *     opened here is made unknown again
     * @return false when the project was not wanted or is given from another source
     */
    public boolean openKept(
            final String project,
            final String repository,
            final @Nullable String branch,
            final BooleanSupplier wanted,
            final Runnable opened) {
        if (wanted.getAsBoolean()) {
            wanted(project, new Source(repository, branch));
        }
        return tracker.openKept(project, repository, branch, wanted, opened);
    }

    /**
     * Holds what the kept record of a project about to be opened needs; its open waits for none.
     */
    private void wanted(final String project, final Source source) {
        final Lane lane = lane(project);
        lane.gone = false;
        aside(
                () -> {
                    if (!lane.lock.tryLock()) {
                        // Another thread opens its work, which holds what it needs.
                        return;
                    }
                    try {
                        if (lane.part == null && !lane.opening && !lane.gone && !stopping) {
                            holdUnopened(project, lane, source);
                        }
                    } finally {
                        lane.lock.unlock();
                    }
                });
    }

    /** Runs a step no call waits for; on the thread itself where tells are taken there too. */
    private void aside(final Runnable step) {
        if (pause == null) {
            step.run();
        } else {
            Thread.ofVirtual()
                    .name("planner-work-aside")
                    .start(Traces.passing("planner.work", step));
        }
    }

    /**
     * Opens a write of a call that may save in every plan of a project whose work is open. The call
     * waits for nothing of it, neither here nor as it closes.
     *
     * @param project the project's name
     * @return closes the write once the saves of the call were taken, called once; or null for a
     *     project whose work is not open
     */
    @Nullable Runnable writing(final String project) {
        final @Nullable Lane lane = lanes.get(project);
        final @Nullable Part part = lane == null ? null : lane.part;
        if (lane == null || part == null) {
            return null;
        }
        final Runnable close = part.work().writingPlans();
        return () -> {
            lane.closings.add(close);
            tracker.savesEnded(project);
        };
    }

    /**
     * Removes one given project, as {@link TrackerProjects#remove} does, then closes its work.
     *
     * @param project the project's name, already checked
     * @param removed run first under the project's lock, so no give of it comes between; told
     *     whether the project is open; when it fails, the project stays as it is
     * @return false when the project is neither open nor known to {@code removed}
     * @throws WorkRefusal when a save of it did not end in time; the project is removed
     */
    public boolean remove(final String project, final Predicate<Boolean> removed) {
        final boolean known;
        try {
            known = tracker.remove(project, removed);
        } catch (final WorkRefusal saving) {
            leaves(project);
            throw saving;
        }
        if (!leaves(project)) {
            throw WorkRefusal.recordUnavailable(
                    project,
                    "A save of "
                            + project
                            + " did not end in time; the project is removed and the save goes on"
                            + " alone.");
        }
        return known;
    }

    /** Closes the work of a project that left for good; false when it did not end in time. */
    private boolean leaves(final String project) {
        final Lane lane = lane(project);
        // First: whoever opens it now holds nothing more for it once it ended.
        lane.gone = true;
        if (!locked(lane, records.drainBound())) {
            LOG.warn("The work of project {} is left while it opens", LogText.of(project));
            return false;
        }
        try {
            closes(project, lane);
            return true;
        } catch (final WorkRefusal refused) {
            LOG.warn(
                    "Project {} is left while a save of its work goes on: {}",
                    LogText.of(project),
                    LogText.of(String.valueOf(refused.getMessage())));
            return false;
        } finally {
            letGoUnopened(lane);
            lane.lock.unlock();
        }
    }

    /** Holds what the kept record of a project not open needs; it never fails. */
    private void holdUnopened(final String project, final Lane lane, final Source source) {
        final FeatureHolder.Place place = features.place(project, hostedHere.contains(project));
        final org.fuin.porelo.planner.core.plan.PlanSetup setup =
                planSetup(
                        project,
                        () -> {
                            throw new IllegalStateException("The project is not open.");
                        },
                        ProjectRules.NONE,
                        () -> null,
                        () -> org.fuin.porelo.planner.core.plan.Calibration.NONE);
        place.reads(
                () ->
                        records.read(
                                project,
                                source.repository(),
                                source.branch(),
                                record -> WorkRun.plansNow(record, setup, Clock.systemUTC())));
        place.look();
        final FeatureHolder.@Nullable Place before = lane.unopened;
        lane.unopened = place;
        // Read again now that it is found: it may have been said meanwhile.
        place.hostedHere(hostedHere.contains(project));
        if (before != null) {
            before.close();
        }
    }

    private static void letGoUnopened(final Lane lane) {
        final FeatureHolder.@Nullable Place waiting = lane.unopened;
        lane.unopened = null;
        if (waiting != null) {
            waiting.close();
        }
    }

    private static boolean locked(final Lane lane, final Duration within) {
        try {
            return lane.lock.tryLock(within.toNanos(), TimeUnit.NANOSECONDS);
        } catch (final InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Answers the project's work part beside the tracker's part given, opening it when it is not
     * open yet.
     */
    private Part part(final String project, final TrackerProjects.Given given) {
        final Lane lane = lane(project);
        final @Nullable Part open = lane.part;
        if (open != null && open.given() == given) {
            return open;
        }
        if (!locked(lane, wait)) {
            throw opens(project);
        }
        final Part brought;
        final boolean anew;
        try {
            if (lane.opening) {
                throw opens(project);
            }
            final @Nullable Part before = lane.part;
            final @Nullable Part now = brought(project, lane);
            if (now == null) {
                tracker.given(project);
                throw opens(project);
            }
            anew = now != before;
            brought = now;
        } finally {
            lane.lock.unlock();
        }
        if (anew) {
            begins(project, brought);
        }
        return brought;
    }

    private static WorkRefusal opens(final String project) {
        return WorkRefusal.recordUnavailable(
                project, "The work of " + project + " is being opened; try again.");
    }

    /**
     * Brings the project's work part to the tracker's part as it stands: the old one closes, and a
     * new one opens beside the present one. Held under the lane's lock.
     *
     * @return the part, or null when the tracker has the project open no more
     */
    private @Nullable Part brought(final String project, final Lane lane) {
        while (true) {
            final TrackerProjects.@Nullable Given given = tracker.open(project);
            final @Nullable Part known = lane.part;
            if (known != null && known.given() == given) {
                return known;
            }
            if (given == null) {
                if (known != null && !lane.gone && !stopping) {
                    // Its plans' needs stay held while it is opened anew.
                    holdUnopened(
                            project,
                            lane,
                            new Source(known.given().repository(), known.given().branch()));
                }
                closes(project, lane);
                return null;
            }
            if (stopping) {
                throw WorkRefusal.recordUnavailable(project, "The planner is stopping.");
            }
            lane.opening = true;
            try {
                final FeatureHolder.@Nullable Place before =
                        known == null ? null : known.features();
                // The record is read from its file anew, whoever opened it before.
                records.forget(project, records.drainBound());
                lane.part = null;
                try {
                    lane.part = opened(project, given);
                } finally {
                    // Last, so the features its plans need stay held while it is opened anew.
                    if (before != null) {
                        if (lane.part == null) {
                            holdUnopened(
                                    project, lane, new Source(given.repository(), given.branch()));
                        }
                        before.close();
                    }
                }
                letGoUnopened(lane);
                lane.said = "";
                lane.refused = null;
            } finally {
                lane.opening = false;
            }
        }
    }

    /** Closes the part that is open, if any: its record refuses new writes first. */
    private void closes(final String project, final Lane lane) {
        final @Nullable Part known = lane.part;
        if (known == null) {
            return;
        }
        tracker.readings().forget(project, known.work().rules());
        records.forget(project, records.drainBound());
        lane.part = null;
        known.features().close();
    }

    /**
     * A project's work rules that tell the tracker side the reading states each time they are read:
     * the state of each rule whose role reads. The tracker side asks nothing; a rules file that
     * could not be read or checked tells no states, so the ones told before stand.
     */
    private static final class ToldRules implements ProjectRules {

        private final String project;
        private final ProjectRules rules;
        private final Supplier<@Nullable DefaultFile> file;
        private final ReadingStates readings;

        ToldRules(
                final String project,
                final ProjectRules rules,
                final Supplier<@Nullable DefaultFile> file,
                final ReadingStates readings) {
            this.project = project;
            this.rules = rules;
            this.file = file;
            this.readings = readings;
        }

        @Override
        public Work current() {
            final @Nullable DefaultFile read = file.get();
            final Work work = rules.current();
            readings.set(project, this, read, sound(read, work) ? reading(work) : null);
            return work;
        }

        /**
         * Whether rules read beside the file may be trusted: those of a file read and checked whose
         * rules all could be read, or rules that come from no file at all. A rule dropped for a
         * fault may be a reading one, so a file with any fault keeps the states told before.
         */
        private boolean sound(final @Nullable DefaultFile read, final Work work) {
            if (!(rules instanceof FileRules)) {
                return true;
            }
            return read != null
                    && read.failure() == null
                    && read.checked()
                    && work.faults().isEmpty();
        }

        /** The state of each rule whose role reads. */
        private static Set<String> reading(final Work work) {
            final Set<String> states = new TreeSet<>();
            work.rules()
                    .forEach(
                            (state, rule) -> {
                                if (rule.role().reads()) {
                                    states.add(state);
                                }
                            });
            return states;
        }
    }

    /** Opens the work beside the tracker's part given; a failure leaves nothing of it open. */
    private Part opened(final String project, final TrackerProjects.Given given) {
        final PlanningStore store = given.store();
        final ToldRules ruled =
                new ToldRules(
                        project, rules.of(project, given), given.beside(), tracker.readings());
        final FeatureHolder.Place place = features.place(project, hostedHere.contains(project));
        // Told once the place stands, so a place that cannot be had leaves no entry behind.
        tracker.readings().opened(project, ruled);
        boolean recorded = false;
        try {
            // The record's file guard first: a second planner on the same state directory is
            // refused here.
            final WorkRun.Record record = records.open(project, given.repository(), given.branch());
            recorded = true;
            final WorkRun work =
                    new WorkRun(
                            store,
                            ruled,
                            record,
                            Clock.systemUTC(),
                            why ->
                                    LOG.info(
                                            "No next step in project {}: {}",
                                            LogText.of(project),
                                            LogText.of(why)),
                            // Its saves name the task whose call made them.
                            new CallerQueue(project, given.queue()),
                            planSetup(
                                    project,
                                    store::board,
                                    ruled,
                                    velocities.of(project, store),
                                    () -> records.calibration(project)),
                            place);
            work.analyses(storyAnalyses.apply(project));
            work.draftAnalyses(draftAnalyses.apply(project));
            work.functions(() -> functions.read());
            splitting(project, work);
            // Its runs and plans read the saves that ended before they were opened, first of all:
            // a save made from here on is numbered above what they read.
            work.opened();
            final org.fuin.porelo.planner.core.plan.@Nullable PlannerAbsence away = absence;
            if (away != null) {
                work.away(away);
            }
            // What its plans need is held again before anything else of it goes on.
            place.look();
            final List<String> sendable =
                    reconciled(given.left(), record.locked(WorkRun.Session::read));
            // Readers no longer repair, so a save that died midway is settled here, once; one the
            // queue still sends when it ended.
            work.repair();
            sendable.forEach(given.left()::release);
            // A released plan whose orders a stop cut off orders each story it left, once; a
            // failure of that is told, and the project opens all the same.
            try {
                resumed(project, work.releases().resume(project));
            } catch (final RuntimeException unresumed) {
                LOG.warn(
                        "The released plans of project {} were not resumed: {}",
                        LogText.of(project),
                        LogText.of(unresumed.toString()));
            }
            // An accepted analysis whose moves a stop cut off moves its issues on now.
            accepted(project, work);
            // The reading states are told before the first move the part may judge.
            ruled.current();
            // Read again now that the part stands: it may have been said while it opened.
            place.hostedHere(hostedHere.contains(project));
            place.soon();
            return new Part(given, work, place);
        } catch (final RuntimeException | Error failed) {
            place.close();
            tracker.readings().forget(project, ruled);
            if (recorded) {
                try {
                    records.forget(project, records.drainBound());
                } catch (final RuntimeException unforgotten) {
                    failed.addSuppressed(unforgotten);
                }
            }
            throw failed;
        }
    }

    /** Looks once for the saves that ended while a part opened, then tells that it is open. */
    private void begins(final String project, final Part part) {
        tell(project, opened);
        reacts(project, part, null, false);
    }

    /**
     * The plan's setup of a project's runs: its events as JSON, its groups placed by the scheduler
     * over the board as last read, the maker by the call, the bounds and the steps beside each
     * build from the work rules as they stand now, else the built-in ones. The velocity samples are
     * those last read outside the record's lock; until a read ended, the forecasts keep their
     * stored 80th percentile ends.
     */
    private org.fuin.porelo.planner.core.plan.PlanSetup planSetup(
            final String project,
            final Supplier<org.fuin.porelo.planner.store.Board> board,
            final ProjectRules rules,
            final Supplier<@Nullable Map<String, Map<String, List<Double>>>> samples,
            final Supplier<org.fuin.porelo.planner.core.plan.Calibration> calibration) {
        return org.fuin.porelo.planner.core.plan.PlanSetup.of(
                new PlanFileCodec(),
                new org.fuin.porelo.planner.core.plan.PlanSchedule(
                        board,
                        samples,
                        () -> org.fuin.porelo.planner.core.plan.Steps.of(rules.current().plan()),
                        calibration),
                new CallerMakers(),
                () -> org.fuin.porelo.planner.core.plan.PlanRules.of(rules.current().plan()),
                why ->
                        LOG.warn(
                                "The plan of project {} is not written: {}",
                                LogText.of(project),
                                LogText.of(why)),
                installation,
                host);
    }

    /**
     * Sorts each save of a run or of a stage's result a stop left. One whose every command is
     * written or waits, as judged before the stop, goes on, and so does what waits of a result,
     * whose issues are saved each for itself. Any other the work record still marks is held whole
     * for the owner account, since a part of it was refused or may stand unseen. A stop after this
     * leaves the marks, and the next open does the same again.
     *
     * @param left the groups left
     * @param snapshot the work record as it stands, a save's pending marks included
     * @return the ids of the saves that go on, to be released once the record is repaired
     */
    static List<String> reconciled(
            final LeftGroups left, final org.fuin.porelo.planner.core.work.Snapshot snapshot) {
        final Set<String> marked = WorkRun.marked(snapshot);
        final Set<String> results = new java.util.HashSet<>();
        snapshot.results().values().forEach(result -> results.add(result.save()));
        final List<String> on = new java.util.ArrayList<>();
        for (final CommandOutbox.Group group : left.left()) {
            final Predicate<CommandOutbox.Told> waits =
                    told -> told.state() == CommandOutbox.State.QUEUED;
            final boolean goes =
                    results.contains(group.id())
                            ? group.commands().stream().anyMatch(waits)
                            : group.commands().stream()
                                    .allMatch(
                                            waits.or(
                                                    told ->
                                                            told.state()
                                                                    == CommandOutbox.State.DONE));
            if (goes || !marked.contains(group.id())) {
                on.add(group.id());
            } else {
                left.hold(
                        group.id(),
                        new StoreException.PartlySaved(
                                "", List.of(), "The run's save stopped; a new Start goes on."));
            }
        }
        return on;
    }

    @Override
    public void openedOrLeft(final String project) {
        told(project, null, false);
    }

    /** Has a project's runs and plans take the saves that ended. */
    @Override
    public void savesEnded(final String project) {
        told(project, null, true);
    }

    /** Has a project's runs and plans take the board a read of the tracker found. */
    @Override
    public void boardRead(final String project, final Board board) {
        told(project, board, true);
    }

    @Override
    public void followed(final String project, final boolean by) {
        followed.forEach(listener -> listener.accept(project, by));
    }

    /**
     * Tells whoever reads the places of a project's work that a task of it reported an event.
     *
     * @param project the project's name
     */
    @Override
    public void taskReported(final String project) {
        tell(project, reported);
    }

    /** Brings the part to the tracker's as it stands, then has it react; it never throws. */
    private void told(final String project, final @Nullable Board read, final boolean reacts) {
        final Lane lane = lane(project);
        @Nullable Part now = null;
        boolean anew = false;
        boolean fails = false;
        lane.lock.lock();
        try {
            if (lane.opening) {
                // Told by the opening itself, which looks once it ended.
                return;
            }
            final @Nullable Part before = lane.part;
            now = brought(project, lane);
            anew = now != null && now != before;
        } catch (final RuntimeException | Error failed) {
            fails = failed(project, lane, failed);
        } finally {
            lane.lock.unlock();
        }
        if (fails) {
            // The windows told that it is being opened hear why it is not.
            tell(project, reacted);
        }
        if (now == null) {
            return;
        }
        if (anew) {
            begins(project, now);
        }
        if (reacts) {
            reacts(project, now, read, true);
        }
    }

    /** Has the runs and the plans of a part take what ended and, where given, the board read. */
    private void reacts(
            final String project,
            final Part part,
            final @Nullable Board read,
            final boolean notes) {
        // Taken first: what a call saved ended before its write was added here.
        final List<Runnable> closings = new java.util.ArrayList<>();
        if (notes) {
            final java.util.Queue<Runnable> ended = lane(project).closings;
            for (Runnable each = ended.poll(); each != null; each = ended.poll()) {
                closings.add(each);
            }
        }
        try {
            // The rules file is read with the board: a changed one tells its reading states now.
            // Its failure is told on its own, so the saves and the plans still take what ended.
            try {
                part.work().rules().current();
            } catch (final RuntimeException unread) {
                failed(project, lane(project), unread);
            }
            part.work().savesEnded();
            if (notes) {
                part.work().looked(read);
                part.work()
                        .allPlans()
                        .forEach(read == null ? Plans::saved : plans -> plans.polled(read));
            }
        } catch (final RuntimeException | Error unsettled) {
            failed(project, lane(project), unsettled);
        } finally {
            closings.forEach(Runnable::run);
        }
        // A save may start or end a plan, or a task of one.
        part.features().soon();
        tell(project, reacted);
    }

    private static void tell(final String project, final List<Consumer<String>> listeners) {
        for (final Consumer<String> listener : listeners) {
            try {
                listener.accept(project);
            } catch (final RuntimeException failed) {
                LOG.warn(
                        "A listener to the work of project {} failed: {}",
                        LogText.of(project),
                        LogText.of(failed.toString()));
            }
        }
    }

    /**
     * Logs a failure once per kind and sets one later try, where a pause is given.
     *
     * @return whether it is another failure than the last
     */
    private boolean failed(final String project, final Lane lane, final Throwable failed) {
        final String words =
                failed instanceof WorkRefusal refused
                        ? String.valueOf(refused.getMessage())
                        : failed.toString();
        final boolean other = !words.equals(lane.said);
        if (other) {
            lane.said = words;
            lane.refused = failed instanceof WorkRefusal refused ? refused : null;
            LOG.warn(
                    "The work of project {} is tried again later, its board stays: {}",
                    LogText.of(project),
                    LogText.of(words));
        }
        final @Nullable Duration after = pause;
        if (after == null || stopping || !lane.later.compareAndSet(false, true)) {
            return other;
        }
        Thread.ofVirtual()
                .name("planner-work-later")
                .start(
                        () -> {
                            try {
                                Thread.sleep(after);
                            } catch (final InterruptedException stopped) {
                                Thread.currentThread().interrupt();
                                return;
                            } finally {
                                lane.later.set(false);
                            }
                            if (!stopping) {
                                Traces.passing("planner.work", () -> told(project, null, true))
                                        .run();
                            }
                        });
        return other;
    }

    /**
     * Tells a listener each project whose work part was opened.
     *
     * @param listener takes the project's name
     */
    void onOpened(final Consumer<String> listener) {
        opened.add(listener);
    }

    /**
     * Tells a listener each project whose runs and plans took what the tracker told, once they did.
     *
     * @param listener takes the project's name
     */
    void onReacted(final Consumer<String> listener) {
        reacted.add(listener);
    }

    /**
     * Tells a listener each project a window begins to follow or the last one leaves.
     *
     * @param listener takes the project's name and whether a window follows it
     */
    void onFollowed(final java.util.function.BiConsumer<String, Boolean> listener) {
        followed.add(listener);
    }

    /**
     * Tells a listener each project a task of which reported an event.
     *
     * @param listener takes the project's name
     */
    void onTaskReported(final Consumer<String> listener) {
        reported.add(listener);
    }

    /**
     * Begins the planner's stop: no queue begins another save, no work part opens any more, and the
     * records share the one time a stop has.
     */
    public void stopping() {
        stopping = true;
        tracker.stopping();
        records.ending(WorkRecord.DRAIN);
    }

    /**
     * Forgets every project: the tracker's part first, whose saves end, then each one's work; the
     * mock mode's reset and the planner's shutdown. Work whose save does not end in time is logged
     * and left to it.
     */
    public void forgetAll() {
        tracker.close();
        lanes.keySet().forEach(this::leaves);
    }

    /**
     * One given project: the tracker's part and its work.
     *
     * @param board the tracker's part
     * @param work its work service
     */
    public record Given(BoardProjects.Given board, WorkRun work) implements WorkProjects.Given {}

    /**
     * Has the tracker open a project it is asked for and does not know, from one source.
     *
     * @param repository the clone URL every such project is opened from
     * @param branch its branch
     */
    public void opensUnknown(final String repository, final String branch) {
        tracker.opensUnknown(repository, branch);
    }

    /**
     * Tells each order a released plan's resume made at the project's opening; their offers start
     * as every offer does, an attended one when the person presses it.
     */
    static void resumed(
            final String project,
            final List<org.fuin.porelo.planner.core.PlanReleases.Ordered> orders) {
        for (final org.fuin.porelo.planner.core.PlanReleases.Ordered order : orders) {
            final org.fuin.porelo.planner.core.@Nullable WorkRefusal refused = order.refused();
            LOG.info(
                    "Resumed the release's order of {} in project {}: {}",
                    LogText.of(order.run()),
                    LogText.of(project),
                    refused == null ? "ordered" : LogText.of(refused.name()));
        }
    }

    @Override
    public boolean known(final String project) {
        return tracker.known(project);
    }

    @Override
    public List<String> names() {
        return tracker.names();
    }

    /**
     * Answers a known project's parts, its work opened when it is not open yet.
     *
     * @param project the project's name
     * @return the project as given
     * @throws Refusal {@code NoSuchProject} when the planner does not plan it
     * @throws WorkRefusal {@code WorkRecordUnavailable} when its work cannot be opened
     */
    @Override
    public Given given(final String project) {
        final TrackerProjects.Given board = tracker.given(project);
        final Part part = part(project, board);
        return new Given(part.given(), part.work());
    }

    /**
     * Gives each project's work run the analysis module, as the app runs it for one story.
     *
     * @param by the story analyses of a project, by its name
     */
    public void storyAnalyses(
            final java.util.function.Function<String, org.fuin.porelo.planner.core.StoryAnalyses>
                    by) {
        storyAnalyses = by;
        lanes.forEach(
                (project, lane) -> {
                    final @Nullable Part open = lane.part;
                    if (open != null) {
                        open.work().analyses(by.apply(project));
                        accepted(project, open.work());
                    }
                });
    }

    /**
     * Gives each project's work run the analysis module, as the app runs it for a plan's draft.
     *
     * @param by the draft analyses of a project, by its name
     */
    public void draftAnalyses(
            final java.util.function.Function<String, org.fuin.porelo.planner.core.DraftAnalyses>
                    by) {
        draftAnalyses = by;
        lanes.forEach(
                (project, lane) -> {
                    final @Nullable Part open = lane.part;
                    if (open != null) {
                        open.work().draftAnalyses(by.apply(project));
                    }
                });
    }

    /**
     * Gives each project's work run what makes the issues of a split.
     *
     * @param by makes a project's, by its name
     */
    void splitSaves(
            final java.util.function.Function<String, org.fuin.porelo.planner.core.SplitSaves> by) {
        splitSaves = by;
        lanes.forEach(
                (project, lane) -> {
                    final @Nullable Part open = lane.part;
                    if (open != null) {
                        splitting(project, open.work());
                    }
                });
    }

    private void splitting(final String project, final WorkRun work) {
        final java.util.function.@Nullable Function<String, org.fuin.porelo.planner.core.SplitSaves>
                by = splitSaves;
        final org.fuin.porelo.planner.core.@Nullable PlanSplits splits = work.splits();
        if (by != null && splits != null) {
            splits.saves(by.apply(project));
        }
    }

    /**
     * Gives each project's work run what says which functions this machine's Porelo offers.
     *
     * @param offered asks Porelo
     */
    void offeredFunctions(final org.fuin.porelo.planner.core.porelo.OfferedFunctions offered) {
        functions = offered;
    }

    /**
     * Gives what judges the tools of the roles that work uses.
     *
     * @param check the check
     */
    void tools(final org.fuin.porelo.planner.core.ToolCheck check) {
        tools = check;
    }

    @Override
    public org.fuin.porelo.planner.core.ToolCheck tools() {
        return tools;
    }

    /** Moves on what accepted analyses left waiting; a failure is told, and tried again later. */
    private static void accepted(final String project, final WorkRun work) {
        try {
            work.analysesAccepted();
        } catch (final RuntimeException unmoved) {
            LOG.warn(
                    "The issues of the accepted analyses of project {} were not moved on: {}",
                    LogText.of(project),
                    LogText.of(unmoved.toString()));
        }
    }

    /** Answers a known project's work service with the same lifetime as its store. */
    @Override
    public WorkRun work(final String project) {
        return given(project).work();
    }

    @Override
    public WorkRun openWork(final String project) {
        final TrackerProjects.Given given = tracker.given(project);
        final Lane lane = lane(project);
        final @Nullable Part open = lane.part;
        if (open != null && open.given() == given) {
            return open.work();
        }
        final @Nullable WorkRefusal refused = lane.refused;
        throw refused == null ? opens(project) : refused;
    }

    @Override
    public PlanningStore store(final String project) {
        return tracker.store(project);
    }

    /**
     * Answers the queue a project's saves are handed to, as {@link TrackerProjects#queue} does.
     *
     * @param project the project's name
     * @param store the store the caller read the project's board from
     * @return the queue
     */
    CommandQueue queue(final String project, final PlanningStore store) {
        return tracker.queue(project, store);
    }
}
