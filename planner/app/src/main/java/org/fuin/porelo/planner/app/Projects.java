package org.fuin.porelo.planner.app;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.ItemSaves;
import org.fuin.porelo.planner.core.Plans;
import org.fuin.porelo.planner.core.ProjectRules;
import org.fuin.porelo.planner.core.WorkBeside;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.features.FeatureHolder;
import org.fuin.porelo.planner.core.porelo.Installation;
import org.fuin.porelo.planner.core.work.PendingSave;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.DirectQueue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Tracker;
import org.fuin.porelo.planner.store.git.LogText;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;

/** The projects the planner plans, each with its store, while the planner runs. */
public final class Projects implements WorkProjects {

    private static final Logger LOG = LoggerFactory.getLogger(Projects.class);

    /** Opens a project's store from its own repository. */
    @FunctionalInterface
    public interface Opener {

        /**
         * Opens a store.
         *
         * @param project the project's name
         * @param repository its own repository's clone URL
         * @param branch the own repository's branch, or null for the remote's default
         * @return the store
         * @throws Refusal if the URL or the branch is refused
         */
        PlanningStore open(String project, String repository, @Nullable String branch);

        /**
         * Opens a store with the project's work rules, which the planner holds beside it.
         *
         * @param project the project's name
         * @param repository its own repository's clone URL
         * @param branch the own repository's branch, or null for the remote's default
         * @return the store and the rules; no rules from an opener that reads none
         * @throws Refusal if the URL or the branch is refused
         */
        default Opened opened(
                final String project, final String repository, final @Nullable String branch) {
            return new Opened(open(project, repository, branch), ProjectRules.NONE);
        }

        /**
         * An opener that reads a project's work rules too.
         *
         * @param opener opens the store with the rules
         * @return the opener
         */
        static Opener ruled(final Ruled opener) {
            return new Opener() {
                @Override
                public PlanningStore open(
                        final String project,
                        final String repository,
                        final @Nullable String branch) {
                    return opener.open(project, repository, branch).store();
                }

                @Override
                public Opened opened(
                        final String project,
                        final String repository,
                        final @Nullable String branch) {
                    return opener.open(project, repository, branch);
                }
            };
        }
    }

    /** Opens a project's store together with its work rules. */
    @FunctionalInterface
    public interface Ruled {

        /**
         * Opens a store with the project's work rules.
         *
         * @param project the project's name
         * @param repository its own repository's clone URL
         * @param branch the own repository's branch, or null for the remote's default
         * @return the store and the rules
         * @throws Refusal if the URL or the branch is refused
         */
        Opened open(String project, String repository, @Nullable String branch);
    }

    /**
     * An opened project: what its tracker keeps and the rules its work follows.
     *
     * @param store the project's store
     * @param rules the project's work rules
     */
    public record Opened(PlanningStore store, ProjectRules rules) {}

    private record Source(String repository, @Nullable String branch) {}

    /**
     * One given project.
     *
     * @param source where it is read from
     * @param store its store
     * @param work its work service
     * @param queue the queue its saves are handed to
     * @param kept the same queue when it keeps the saves in an outbox, or null
     * @param features its place among the holds on this computer's features
     */
    private record Entry(
            Source source,
            PlanningStore store,
            WorkRun work,
            CommandQueue queue,
            @Nullable ProjectQueue kept,
            FeatureHolder.Place features) {}

    private final Map<String, Entry> projects = new ConcurrentHashMap<>();

    /** Whether the planner's stop began. */
    private volatile boolean stopping;

    private final Map<String, Object> locks = new ConcurrentHashMap<>();

    private final List<Consumer<String>> retired = new CopyOnWriteArrayList<>();

    private final List<Consumer<String>> saved = new CopyOnWriteArrayList<>();

    private final List<Consumer<String>> changed = new CopyOnWriteArrayList<>();

    /**
     * The queues of projects no longer given whose drain did not end in time, drained again before
     * the project's next outbox opens; changed only under the project's lock.
     */
    private final Map<String, ProjectQueue> draining = new ConcurrentHashMap<>();

    private final ProjectQueues queues;

    private final Opener opener;

    private final WorkRecord records;

    private final PlanVelocities velocities;
    private final Installation installation;

    /** The planner's own host id, which its plans' issues carry in their field Plan. */
    private final String host;

    private final FeatureHolder features;

    /** The projects this computer hosts, as Porelo's list says, open here or not. */
    private final java.util.Set<String> hostedHere = ConcurrentHashMap.newKeySet();

    /**
     * What the kept records of projects not open hold meanwhile; changed only under the project's
     * lock.
     */
    private final Map<String, FeatureHolder.Place> unopened = new ConcurrentHashMap<>();

    private volatile @Nullable Source opensUnknown;

    /**
     * Makes a registry that keeps every project it is given.
     *
     * @param opener opens a project's store
     */
    public Projects(final Opener opener) {
        this(opener, new WorkRecord(Map.of(), true));
    }

    /** Creates a registry using the supplied durable or mock work records. */
    public Projects(final Opener opener, final WorkRecord records) {
        this(opener, records, new RunnerQueues());
    }

    /**
     * Creates a registry using the supplied work records, a GitHub project's saves kept in an
     * outbox beside its durable record by the given queues.
     *
     * @param opener opens a project's store
     * @param records the durable or mock work records
     * @param queues makes the queue of a project whose saves are kept in an outbox
     */
    Projects(final Opener opener, final WorkRecord records, final ProjectQueues queues) {
        this(opener, records, queues, PlanVelocities.NONE);
    }

    /**
     * Creates a registry whose plans read the velocity samples given.
     *
     * @param opener opens a project's store
     * @param records the durable or mock work records
     * @param queues makes the queue of a project whose saves are kept in an outbox
     * @param velocities makes the velocity samples each project's plan reads
     */
    Projects(
            final Opener opener,
            final WorkRecord records,
            final ProjectQueues queues,
            final PlanVelocities velocities) {
        this(opener, records, queues, velocities, Installation.READY);
    }

    /**
     * Creates projects whose work reads the installation before writing plan events, under a host
     * id drawn for this registry alone, as for a planner that keeps no state folder.
     */
    Projects(
            final Opener opener,
            final WorkRecord records,
            final ProjectQueues queues,
            final PlanVelocities velocities,
            final Installation installation) {
        this(opener, records, queues, velocities, installation, UUID.randomUUID().toString());
    }

    /**
     * Creates projects whose work reads the installation before writing plan events and marks its
     * plans' issues with the host id given.
     *
     * @param opener opens a project's store
     * @param records the durable or mock work records
     * @param queues makes the queue of a project whose saves are kept in an outbox
     * @param velocities makes the velocity samples each project's plan reads
     * @param installation reads the installation
     * @param host the planner's own host id, as its state folder keeps it
     */
    Projects(
            final Opener opener,
            final WorkRecord records,
            final ProjectQueues queues,
            final PlanVelocities velocities,
            final Installation installation,
            final String host) {
        this(opener, records, queues, velocities, installation, host, FeatureHolder.none());
    }

    /**
     * Creates projects as above whose plans hold the features of this computer they need.
     *
     * @param opener opens a project's store
     * @param records the durable or mock work records
     * @param queues makes the queue of a project whose saves are kept in an outbox
     * @param velocities makes the velocity samples each project's plan reads
     * @param installation reads the installation
     * @param host the planner's own host id, as its state folder keeps it
     * @param features holds the features
     */
    Projects(
            final Opener opener,
            final WorkRecord records,
            final ProjectQueues queues,
            final PlanVelocities velocities,
            final Installation installation,
            final String host,
            final FeatureHolder features) {
        this.features = features;
        this.opener = opener;
        this.records = records;
        this.queues = queues;
        this.velocities = velocities;
        this.installation = installation;
        this.host = host;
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
        final Entry open = projects.get(project);
        if (open != null) {
            open.features().hostedHere(here);
        }
        final FeatureHolder.Place waiting = unopened.get(project);
        if (waiting != null) {
            waiting.hostedHere(here);
        }
    }

    /**
     * Looks again, on another thread, at which features a project's plans need, as after a save.
     *
     * @param project the project's name
     */
    void featuresSoon(final String project) {
        final Entry open = projects.get(project);
        if (open != null) {
            open.features().soon();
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
     * Gives the planner a project; the same source again changes nothing, another replaces it,
     * retiring the old one first once its save in flight ended, so a failure leaves the project
     * unknown. Projects are given one at a time each, never waiting on another.
     *
     * @param project the project's name, already checked
     * @param repository its own repository's clone URL
     * @param branch the own repository's branch, or null
     */
    public void put(final String project, final String repository, final @Nullable String branch) {
        final Source source = new Source(repository, branch);
        synchronized (locks.computeIfAbsent(project, any -> new Object())) {
            final Entry known = projects.get(project);
            if (known == null || !known.source().equals(source)) {
                openAnew(project, source, known);
            }
        }
    }

    /**
     * Opens a project the planner kept, unless it is no longer wanted once the project's lock is
     * held: a removal or a give of another source that ended before wins, and none comes between
     * the check and the open. A project given from the same source meanwhile stays as it is.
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
        final Source source = new Source(repository, branch);
        synchronized (locks.computeIfAbsent(project, any -> new Object())) {
            if (!wanted.getAsBoolean()) {
                return false;
            }
            final Entry known = projects.get(project);
            if (known == null) {
                openAnew(project, source, null);
            } else if (!known.source().equals(source)) {
                return false;
            }
            try {
                opened.run();
            } catch (final RuntimeException | Error failed) {
                if (known == null) {
                    unknownAfter(project, failed);
                }
                throw failed;
            }
            return true;
        }
    }

    /** Makes a project unknown after a failure, which keeps whatever closing it refuses. */
    private void unknownAfter(final String project, final Throwable failure) {
        final Entry open = projects.get(project);
        if (open == null) {
            return;
        }
        try {
            closed(project, open);
        } catch (final RuntimeException notClosed) {
            failure.addSuppressed(notClosed);
        }
    }

    /**
     * Answers whether the planner was given the project.
     *
     * @param project the project's name
     * @return true when it is given
     */
    @Override
    public boolean known(final String project) {
        return projects.containsKey(project);
    }

    /**
     * The names of every project the planner was given, sorted.
     *
     * @return the names
     */
    @Override
    public java.util.List<String> names() {
        return projects.keySet().stream().sorted().toList();
    }

    /**
     * Opens a known project's store anew from the same source, after a change the store reads only
     * when it is opened, such as the directory a local project's items are kept in; the change is
     * made under the project's lock, so no call opens the store meanwhile. A failure after the
     * change leaves the project unknown, as a project given anew does.
     *
     * @param project the project's name, already checked
     * @param change the change, made before the old store is retired; a change that fails leaves
     *     the project as it was
     * @throws Refusal {@code NoSuchProject} when the planner does not plan it
     */
    @Override
    public void reopen(final String project, final Runnable change) {
        synchronized (locks.computeIfAbsent(project, any -> new Object())) {
            final Entry known = projects.get(project);
            if (known == null) {
                store(project);
                throw new IllegalStateException("The project was retired");
            }
            change.run();
            openAnew(project, known.source(), known);
        }
    }

    /**
     * Opens the project from the source in place of the one known, if any, whose features stay held
     * until the new one holds what its plans need; held under the project's lock. What its kept
     * record needs is held before its repository is asked for and as long as it cannot be opened.
     */
    private void openAnew(final String project, final Source source, final @Nullable Entry known) {
        boolean opened = false;
        try {
            if (known == null) {
                holdUnopened(project, source);
            }
            replace(project, source, known);
            opened = true;
        } finally {
            if (opened) {
                letGoUnopened(project);
            } else {
                holdUnopened(project, source);
            }
            // Last, so the features its plans need stay held while it is opened anew.
            if (known != null) {
                known.features().close();
            }
        }
    }

    /** Holds what the kept record of a project not open needs; it never fails. */
    private void holdUnopened(final String project, final Source source) {
        final FeatureHolder.Place place = features.place(project, hostedHere.contains(project));
        final org.fuin.porelo.planner.core.plan.PlanSetup setup =
                planSetup(
                        project,
                        () -> {
                            throw new IllegalStateException("The project is not open.");
                        },
                        ProjectRules.NONE,
                        () -> null);
        place.reads(
                () ->
                        records.read(
                                project,
                                source.repository(),
                                source.branch(),
                                record ->
                                        WorkRun.plansNow(
                                                record, setup, java.time.Clock.systemUTC())));
        place.look();
        final FeatureHolder.@Nullable Place before = unopened.put(project, place);
        // Read again now that it is found: it may have been said meanwhile.
        place.hostedHere(hostedHere.contains(project));
        if (before != null) {
            before.close();
        }
    }

    private void letGoUnopened(final String project) {
        final FeatureHolder.@Nullable Place waiting = unopened.remove(project);
        if (waiting != null) {
            waiting.close();
        }
    }

    /**
     * Closes the project's work record, retires its store, if any, and opens it from the source;
     * held under the project's lock alone. The record is closed first, while the project is still
     * given, since a save holding it reaches its store through this registry; and always, so a
     * record left by a save that outlasted an earlier try is waited for before the source's clones
     * are touched.
     *
     * @throws org.fuin.porelo.planner.core.WorkRefusal {@code WorkRecordUnavailable} when the
     *     record's save did not end in time; the project is then unknown, as after any failure
     */
    private void replace(final String project, final Source source, final @Nullable Entry known) {
        try {
            // The old queue first: its groups end, or are refused, before the record they settle
            // in closes and before a new outbox of the project can open.
            final Closing time = new Closing(records.drainBound());
            drained(project, known, time);
            records.forget(project, time.left());
        } finally {
            if (known != null) {
                retired(project, known);
            }
        }
        final Opened given = opener.opened(project, source.repository(), source.branch());
        final ProjectRules rules = given.rules();
        final PlanningStore store =
                new LoggedStore(project, Objects.requireNonNull(given.store(), "store"));
        // Before its first read: the labels that read begins are told when read.
        store.whenChanged(() -> changed.forEach(listener -> listener.accept(project)));
        final FeatureHolder.Place place = features.place(project, hostedHere.contains(project));
        @Nullable ProjectQueue kept = null;
        boolean opened = false;
        final Entry entry;
        try {
            // The record's file guard first: a second planner on the same state directory is
            // refused here, before anything reads or writes the outbox beside it.
            final WorkRun.Record record =
                    records.open(project, source.repository(), source.branch());
            opened = true;
            final CommandQueue queue;
            java.util.Set<String> waiting = java.util.Set.of();
            if (records.durable() && store.tracker().kind() == Tracker.Kind.GITHUB) {
                final ProjectQueue opening =
                        queues.queue(records.place(project), store, () -> told(project));
                kept = opening;
                opening.open(
                        named -> {
                            // The board is read from the adapter's cache, then the named items
                            // are read afresh over it: a command
                            // written before the stop shows only on the tracker.
                            final org.fuin.porelo.planner.store.Board held = store.board();
                            if (named.isEmpty()) {
                                return held;
                            }
                            return store.lookUp(named);
                        });
                waiting = reconciled(kept, record.locked(WorkRun.Session::read));
                queue = kept;
            } else {
                // The Git and the local store write a group under their own lock, all or none,
                // on the call; how each ended is kept for the save's state.
                queue =
                        new DirectSaves(
                                project,
                                new DirectQueue(store),
                                java.time.Clock.systemUTC(),
                                store::board);
            }
            final WorkRun work =
                    new WorkRun(
                            store,
                            rules,
                            record,
                            java.time.Clock.systemUTC(),
                            why ->
                                    LOG.info(
                                            "No next step in project {}: {}",
                                            LogText.of(project),
                                            LogText.of(why)),
                            // Its corrections are a call's saves, which name a task's call.
                            new CallerQueue(project, queue),
                            planSetup(project, store::board, rules, velocities.of(project, store)),
                            place);
            // Its runs and plans read the saves that ended before they were opened, first of all:
            // a save made from here on is numbered above what they read.
            work.opened();
            // What its plans need is held again before anything else of it goes on.
            place.look();
            // Readers no longer repair, so a save that died midway is settled here, once; one the
            // queue still sends when it ended.
            work.repair(waiting);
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
            entry = new Entry(source, store, work, queue, kept, place);
        } catch (final RuntimeException | Error e) {
            place.close();
            try {
                boolean drained = true;
                if (kept != null) {
                    try {
                        drainedOrKept(project, kept, Duration.ZERO);
                    } catch (final RuntimeException notDrained) {
                        // Its guard stays held while a command of it may be at the store.
                        drained = false;
                        e.addSuppressed(notDrained);
                    }
                }
                if (opened && drained) {
                    try {
                        records.forget(project);
                    } catch (final RuntimeException unforgotten) {
                        e.addSuppressed(unforgotten);
                    }
                }
            } finally {
                // The store is kept nowhere, so it is retired here or never.
                store.retire();
            }
            throw e;
        }
        if (kept != null) {
            kept.given();
        }
        projects.put(project, entry);
        if (stopping) {
            // Opened while the stop began, which may have passed it by.
            takesNoMore(entry);
        }
        // Read again now that the entry is found: it may have been said while this one opened.
        try {
            place.hostedHere(hostedHere.contains(project));
            place.soon();
        } finally {
            // Whatever the look meets: every new save waits for what this runs.
            if (kept != null) {
                kept.resumeAside(entry.work());
            }
        }
    }

    /**
     * The plan's setup of a project's runs: its events as JSON, its groups placed by the scheduler
     * over the board as last read, the maker by the call, the bounds from the work rules as they
     * stand now, else the built-in ones. The velocity samples are those last read outside the
     * record's lock; until a read ended, the forecasts keep their stored 80th percentile ends.
     */
    private org.fuin.porelo.planner.core.plan.PlanSetup planSetup(
            final String project,
            final Supplier<org.fuin.porelo.planner.store.Board> board,
            final ProjectRules rules,
            final Supplier<@Nullable Map<String, Map<String, List<Double>>>> samples) {
        return org.fuin.porelo.planner.core.plan.PlanSetup.of(
                new PlanFileCodec(),
                new org.fuin.porelo.planner.core.plan.PlanSchedule(board, samples),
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
     * Sorts each save of a run or of a stage's result that the work record still marks, once the
     * outbox settled what was begun. The queue sends on a run's save whose every command is written
     * or waits, as judged before the stop, and what waits of a result, whose issues are saved each
     * for itself. Any other is held whole for the owner account, since a part of it was refused or
     * may stand unseen. A stop after this leaves the marks, and the next open does the same again.
     *
     * @param queue the project's queue, its outbox open
     * @param snapshot the work record as it stands, a save's pending marks included
     * @return the ids of the saves the queue still sends, whose marks stay until they ended
     */
    static java.util.Set<String> reconciled(final ProjectQueue queue, final Snapshot snapshot) {
        final java.util.Set<String> marked = new java.util.HashSet<>();
        for (final Run run : snapshot.runs().values()) {
            final @Nullable PendingSave pending = run.pending();
            if (pending != null) {
                marked.add(pending.id());
            }
        }
        final java.util.Set<String> results = new java.util.HashSet<>();
        snapshot.results().values().forEach(result -> results.add(result.save()));
        marked.addAll(results);
        final java.util.Set<String> waiting = new java.util.HashSet<>();
        for (final CommandOutbox.Group group : queue.pending()) {
            if (group.earlier() || !marked.contains(group.id())) {
                continue;
            }
            final java.util.function.Predicate<CommandOutbox.Told> waits =
                    told -> told.state() == CommandOutbox.State.QUEUED;
            if (results.contains(group.id())
                    ? group.commands().stream().anyMatch(waits)
                    : group.commands().stream()
                            .allMatch(waits.or(told -> told.state() == CommandOutbox.State.DONE))) {
                waiting.add(group.id());
            } else {
                queue.hold(
                        group.id(),
                        new StoreException.PartlySaved(
                                "", List.of(), "The run's save stopped; a new Start goes on."));
            }
        }
        queue.resumesMarked(waiting);
        return waiting;
    }

    /**
     * Begins the planner's stop, before any project is drained and while requests still end: no
     * queue begins another save, so what waits stays in its outbox for the next start, and the
     * saves being written share the one time a stop has.
     */
    public void stopping() {
        stopping = true;
        records.ending(WorkRecord.DRAIN);
        projects.values().forEach(Projects::takesNoMore);
    }

    private static void takesNoMore(final Entry entry) {
        final @Nullable ProjectQueue kept = entry.kept();
        if (kept != null) {
            kept.takeNoMore();
        }
    }

    /**
     * The one time a project's close has, which its queue and then its record wait within: the
     * record last, since a save that ends writes into it.
     */
    private static final class Closing {

        private final long end;

        Closing(final Duration within) {
            end = System.nanoTime() + within.toNanos();
        }

        /** What is left of it, never less than none. */
        Duration left() {
            return Duration.ofNanos(Math.max(0, end - System.nanoTime()));
        }
    }

    /** Drains the project's queue left from before, then the one of the project as given. */
    private void drained(final String project, final @Nullable Entry known, final Closing time) {
        final ProjectQueue left = draining.get(project);
        if (left != null) {
            drainedOrKept(project, left, time.left());
            draining.remove(project, left);
        }
        final @Nullable ProjectQueue kept = known == null ? null : known.kept();
        if (kept != null) {
            drainedOrKept(project, kept, time.left());
        }
    }

    /**
     * Drains a queue; one whose groups did not end in time is kept to drain again before the
     * project's next outbox opens, since a command of it may still be at the store.
     */
    private void drainedOrKept(
            final String project, final ProjectQueue queue, final Duration within) {
        if (!queue.drain(within)) {
            draining.put(project, queue);
            throw WorkRefusal.recordUnavailable(
                    project,
                    "A save of "
                            + project
                            + " did not end in time; the project was not given anew.");
        }
    }

    /** Tells the listeners a save of the project's queue that no window's call answers. */
    private void told(final String project) {
        saved.forEach(listener -> listener.accept(project));
    }

    /** Makes a given project unknown for good, letting go what its plans hold. */
    private void retire(final String project, final Entry known) {
        try {
            retired(project, known);
        } finally {
            known.features().close();
        }
    }

    /** Makes a given project unknown, retires its store and tells the listeners. */
    private void retired(final String project, final Entry known) {
        projects.remove(project, known);
        known.store().retire();
        retired.forEach(listener -> listener.accept(project));
    }

    /**
     * Forgets every project, retiring its store, each under its own lock as a project given anew
     * is; the mock mode's reset and the planner's shutdown, which drains every queue before the
     * work record releases its file guards. A project whose save does not end in time is forgotten
     * all the same and logged, its record left to that save; one whose queue did not drain keeps
     * its record's guard until the planner ends, since a command of it may still be at the store.
     */
    public void forgetAll() {
        for (final String project : List.copyOf(unopened.keySet())) {
            synchronized (locks.computeIfAbsent(project, any -> new Object())) {
                letGoUnopened(project);
            }
        }
        for (final String project : List.copyOf(projects.keySet())) {
            synchronized (locks.computeIfAbsent(project, any -> new Object())) {
                final Entry known = projects.get(project);
                if (known == null) {
                    continue;
                }
                final Closing time = new Closing(records.drainBound());
                try {
                    drained(project, known, time);
                } catch (final org.fuin.porelo.planner.core.WorkRefusal refused) {
                    LOG.warn(
                            "Project {} is forgotten while its queue still writes; its record's"
                                    + " guard stays held until the planner ends: {}",
                            LogText.of(project),
                            LogText.of(String.valueOf(refused.getMessage())));
                    records.keep(project);
                    retire(project, known);
                    continue;
                }
                try {
                    records.forget(project, time.left());
                } catch (final org.fuin.porelo.planner.core.WorkRefusal refused) {
                    LOG.warn(
                            "Project {} is forgotten while a save of it goes on: {}",
                            LogText.of(project),
                            LogText.of(String.valueOf(refused.getMessage())));
                }
                retire(project, known);
            }
        }
    }

    /**
     * Removes one given project under its lock, as a project given anew retires the old one: its
     * queue drains, its work record closes and its store is retired. A save that does not end in
     * time leaves the project removed all the same, its record's guard held until the planner ends
     * since a command of it may still be at the store, and is answered as a refusal.
     *
     * @param project the project's name, already checked
     * @param removed run first under the project's lock, so no give of it comes between; told
     *     whether the planner has the project open; when it fails, the project stays as it is
     * @return false when the project is neither open nor known to {@code removed}
     * @throws WorkRefusal {@code WorkRecordUnavailable} when its save did not end in time; the
     *     project is removed
     */
    public boolean remove(
            final String project, final java.util.function.Predicate<Boolean> removed) {
        synchronized (locks.computeIfAbsent(project, any -> new Object())) {
            final Entry known = projects.get(project);
            final boolean keptElsewhere = removed.test(known != null);
            letGoUnopened(project);
            if (known == null) {
                return keptElsewhere;
            }
            closed(project, known);
            return true;
        }
    }

    /**
     * Drains a given project's queue, closes its work record and retires its store; held under the
     * project's lock. The project is unknown afterwards also when it throws.
     *
     * @throws WorkRefusal {@code WorkRecordUnavailable}, in the removal's words, when a save of the
     *     project did not end in time
     */
    private void closed(final String project, final Entry known) {
        final Closing time = new Closing(records.drainBound());
        try {
            drained(project, known, time);
        } catch (final WorkRefusal refused) {
            records.keep(project);
            retire(project, known);
            throw removedWhileSaving(project, refused);
        }
        try {
            records.forget(project, time.left());
        } catch (final WorkRefusal refused) {
            throw removedWhileSaving(project, refused);
        } finally {
            retire(project, known);
        }
    }

    private static WorkRefusal removedWhileSaving(final String project, final WorkRefusal cause) {
        final WorkRefusal removed =
                WorkRefusal.recordUnavailable(
                        project,
                        "A save of "
                                + project
                                + " did not end in time; the project is removed and the save"
                                + " goes on alone.");
        removed.addSuppressed(cause);
        return removed;
    }

    /**
     * Tells a listener each project whose store is retired, given anew or forgotten.
     *
     * @param listener takes the project's name
     */
    @Override
    public void onRetired(final Consumer<String> listener) {
        retired.add(listener);
    }

    /**
     * Tells a listener each project a save was made in that no window's call answers, such as a
     * group its queue ran again after the planner started.
     *
     * @param listener takes the project's name
     */
    @Override
    public void onSaved(final Consumer<String> listener) {
        saved.add(listener);
    }

    /**
     * Tells a listener each project whose store's board changed outside every call to it, such as
     * by its repositories' labels read after its first board; told on the store's own thread.
     *
     * @param listener takes the project's name
     */
    @Override
    public void onChanged(final Consumer<String> listener) {
        changed.add(listener);
    }

    /**
     * Answers the saves a project's outbox keeps for the owner account: for a project whose saves
     * go through no outbox only how its newest saves ended, and none for one not given.
     *
     * @param project the project's name
     * @return its held saves
     */
    @Override
    public HeldSaves held(final String project) {
        final Entry entry = projects.get(project);
        if (entry == null) {
            return HeldSaves.NONE;
        }
        final @Nullable ProjectQueue kept = entry.kept();
        if (kept != null) {
            return kept.held(outbox -> new OutboxResave(entry.work(), outbox));
        }
        return entry.queue() instanceof DirectSaves direct ? direct : HeldSaves.NONE;
    }

    /**
     * Answers the saves kept of a project a save is sent to, as {@link #held} does, once the
     * project is open: the first call that names it opens it. One that cannot be opened answers
     * none, and the save's own operation says why.
     *
     * @param project the project's name
     * @return its held saves
     */
    HeldSaves opened(final String project) {
        try {
            store(project);
        } catch (final RuntimeException unopened) {
            LOG.debug("A keyed save's project is not open: {}", unopened.getClass().getName());
        }
        return held(project);
    }

    /**
     * Answers the queue a project's saves are handed to, the one its work service writes through.
     *
     * @param project the project's name
     * @param store the store the caller read the project's board from
     * @return the queue
     * @throws Refusal {@code NoSuchProject} when the planner does not plan it
     * @throws StoreException.Busy when the project was given anew since the caller read its store,
     *     so the caller's judgment is not handed to the new project's queue
     */
    public CommandQueue queue(final String project, final PlanningStore store) {
        final Entry entry = projects.get(project);
        if (entry == null) {
            store(project);
            throw new IllegalStateException("The project was retired");
        }
        if (entry.store() != store) {
            throw new StoreException.Busy("");
        }
        return entry.queue();
    }

    /**
     * One given project as one entry: its source, its store and its work, read together, so a call
     * that reads them never mixes a project given anew with the one before.
     *
     * @param repository its own repository's clone URL
     * @param branch its branch, or null for the remote's default
     * @param store its store
     * @param saves the ways its board is written beside its runs
     * @param work its work service
     */
    public record Given(
            String repository,
            @Nullable String branch,
            PlanningStore store,
            ItemSaves saves,
            WorkRun work)
            implements WorkProjects.Given {

        /**
         * The work its board is told with.
         *
         * @return the work
         */
        @Override
        public WorkBeside beside() {
            return work;
        }
    }

    /**
     * Makes the registry open a project it is asked for and does not plan, from one source: the
     * mock mode, where any name has a board and no Porelo lists projects.
     *
     * @param repository the clone URL every such project is opened from
     * @param branch its branch
     */
    public void opensUnknown(final String repository, final String branch) {
        opensUnknown = new Source(repository, branch);
    }

    private @Nullable Entry entry(final String project) {
        final Entry entry = projects.get(project);
        final Source from = opensUnknown;
        if (entry != null || from == null) {
            return entry;
        }
        put(project, from.repository(), from.branch());
        return projects.get(project);
    }

    /**
     * Answers a known project's source, store and work from one entry.
     *
     * @param project the project's name
     * @return the project as given
     * @throws Refusal {@code NoSuchProject} when the planner does not plan it
     */
    @Override
    public Given given(final String project) {
        final Entry entry = entry(project);
        if (entry == null) {
            store(project);
            throw new IllegalStateException("The project was retired");
        }
        return new Given(
                entry.source().repository(),
                entry.source().branch(),
                entry.store(),
                entry.work().itemSaves(),
                entry.work());
    }

    /**
     * Tells each order a released plan's resume made at the project's opening; their offers start
     * as every offer does, an attended one when the person presses it.
     */
    private static void resumed(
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

    /** Has a project's runs answer the moves of the saves that ended. */
    @Override
    public void savesEnded(final String project) {
        work(project).savesEnded();
    }

    /** Has a project's plans note the board a save of the planner left. */
    @Override
    public void planNotesSaved(final String project) {
        work(project).allPlans().forEach(Plans::saved);
    }

    /** Has a project's plans note the board a read of the tracker found. */
    @Override
    public void planNotesRead(final String project, final Board board) {
        work(project).allPlans().forEach(plans -> plans.polled(board));
    }

    /** Answers a known project's work service with the same lifetime as its store. */
    @Override
    public WorkRun work(final String project) {
        final Entry entry = entry(project);
        if (entry == null) {
            store(project);
            throw new IllegalStateException("The project was retired");
        }
        return entry.work();
    }

    /**
     * Answers a known project's store.
     *
     * @param project the project's name
     * @return its store
     */
    @Override
    public PlanningStore store(final String project) {
        final Entry entry = entry(project);
        if (entry == null) {
            throw new Refusal(
                    "NoSuchProject",
                    HttpStatus.NOT_FOUND,
                    "The planner does not plan project " + project,
                    Map.of("project", project));
        }
        return entry.store();
    }
}
