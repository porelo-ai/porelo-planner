package org.fuin.porelo.planner.app;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.fuin.porelo.planner.core.Changes;
import org.fuin.porelo.planner.core.Plans;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.git.LogText;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One {@link Changes} per project while a window follows it, each polled on its own virtual thread
 * and no more once the last window has gone; one scheduler only times the polls.
 */
public final class ChangesRegistry implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(ChangesRegistry.class);

    /**
     * The longest wait between two polls of a project, a day, whatever its store names, before the
     * factor {@code polling}.
     */
    static final Duration LONGEST_WAIT = Duration.ofDays(1);

    private final Projects projects;

    private final Duration interval;

    private final Duration probed;

    private final ScheduledExecutorService scheduler;

    /** The longest wait between two polls of a project. */
    private final Duration longestWait;

    private final Map<String, Followed> followed = new HashMap<>();

    private final HeldSavesOf held;

    private boolean closed;

    /** What else follows a project while a window does, told as the registry starts and stops. */
    public interface Follower {

        /**
         * A window began to follow a project no window followed.
         *
         * @param project the project's checked name
         */
        void followed(String project);

        /**
         * The last window left a project, or the project is followed no more.
         *
         * @param project the project's checked name
         */
        void left(String project);

        /**
         * A task of a project reported an event.
         *
         * @param project the project's checked name
         */
        default void reported(final String project) {}
    }

    private final List<Follower> followers = new java.util.concurrent.CopyOnWriteArrayList<>();

    /**
     * Adds a follower, told of the projects followed from now on.
     *
     * @param follower the follower
     */
    public void addFollower(final Follower follower) {
        followers.add(follower);
    }

    /**
     * Tells the followers that a task of a project reported an event.
     *
     * @param project the project's checked name
     */
    public void taskReported(final String project) {
        tell(f -> f.reported(project));
    }

    private void tell(final java.util.function.Consumer<Follower> told) {
        for (final Follower follower : followers) {
            try {
                told.accept(follower);
            } catch (final RuntimeException e) {
                LOG.warn("A follower of the projects failed: {}", LogText.of(e.getMessage()));
            }
        }
    }

    private record Followed(Changes changes, Polling polling) {}

    /** The lock of each project's judgment of its held saves against a board. */
    private final Map<String, Object> settling = new java.util.concurrent.ConcurrentHashMap<>();

    /** The projects followed without a window, guarded by this registry. */
    private final java.util.Set<String> kept = new java.util.HashSet<>();

    private final java.util.List<java.util.function.Consumer<String>> announced =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    /**
     * A read of a followed project that failed, which its streams tell as the read's problem.
     *
     * @param at when it failed
     * @param cause what the read threw
     */
    public record ReadFailure(java.time.Instant at, RuntimeException cause) {}

    /**
     * The poll each project ran last, while it runs: a project followed again waits for it before
     * its first poll, so no two timed polls of a project ever run at once, and the registry's close
     * interrupts it, as it stops the planner.
     */
    private final Map<String, Thread> polls = new java.util.HashMap<>();

    /** The last read of each followed project that failed, until a read succeeds. */
    private final Map<String, ReadFailure> failures =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * How many reads of a project ended, failed ones among them, each counted once its failure or
     * success is recorded: every read, the timed polls among them, and the whole reads a Reload
     * asked for alone. A stream compares them with those it told, so it tells every read's end
     * once, however quickly the read began and ended.
     *
     * @param all every read that ended
     * @param whole the whole reads a Reload asked for that ended
     */
    public record ReadEnds(long all, long whole) {

        /** No read ended. */
        static final ReadEnds NONE = new ReadEnds(0, 0);

        private ReadEnds ended(final boolean reload) {
            return new ReadEnds(all + 1, reload ? whole + 1 : whole);
        }
    }

    private final Map<String, ReadEnds> ends = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Answers how many reads of a project ended, at once and from any thread.
     *
     * @param project the project's checked name
     * @return the reads ended, none before the first
     */
    public ReadEnds readEnds(final String project) {
        return ends.getOrDefault(project, ReadEnds.NONE);
    }

    /**
     * Answers the last failed read of a project, if no read succeeded since.
     *
     * @param project the project's checked name
     * @return the failure, or empty
     */
    public java.util.Optional<ReadFailure> lastFailure(final String project) {
        return java.util.Optional.ofNullable(failures.get(project));
    }

    /** Records a read's end, unless the store it read is no longer the project's own. */
    private synchronized void readEnded(
            final String project,
            final PlanningStore from,
            final boolean reload,
            final @Nullable RuntimeException failure) {
        final boolean current;
        try {
            current = projects.store(project) == from;
        } catch (final Refusal gone) {
            return;
        }
        if (current) {
            readEnded(project, reload, failure);
        }
    }

    /** Records a poll's end, unless its project is no longer followed through those changes. */
    private synchronized void readEnded(
            final String project,
            final Changes from,
            final boolean reload,
            final @Nullable RuntimeException failure) {
        final Followed known = followed.get(project);
        if (known != null && known.changes() == from) {
            readEnded(project, reload, failure);
        }
    }

    private void readEnded(
            final String project, final boolean reload, final @Nullable RuntimeException failure) {
        if (failure == null) {
            failures.remove(project);
        } else {
            failures.put(project, new ReadFailure(java.time.Instant.now(), failure));
        }
        // Counted after its outcome, so a stream that sees the count reads the outcome too.
        ends.merge(project, ReadEnds.NONE.ended(reload), (was, one) -> was.ended(reload));
    }

    /**
     * Makes the registry, polling every project at one interval.
     *
     * @param projects the projects the planner plans
     * @param interval how often a followed project's repositories are fetched
     * @param scheduler times the polls; closed with the registry
     */
    public ChangesRegistry(
            final Projects projects,
            final Duration interval,
            final ScheduledExecutorService scheduler) {
        this(projects, interval, interval, scheduler);
    }

    /**
     * Makes the registry.
     *
     * @param projects the projects the planner plans
     * @param interval how often a followed project's repositories are fetched
     * @param probed how often a followed project whose store asks cheaply whether it changed is
     *     asked, as its store's pace allows
     * @param scheduler times the polls; closed with the registry
     */
    public ChangesRegistry(
            final Projects projects,
            final Duration interval,
            final Duration probed,
            final ScheduledExecutorService scheduler) {
        this(projects, interval, probed, scheduler, LONGEST_WAIT);
    }

    /**
     * Makes the registry with its own longest wait between two polls.
     *
     * @param projects the projects the planner plans
     * @param interval how often a followed project's repositories are fetched
     * @param probed how often a followed project whose store asks cheaply whether it changed is
     *     asked, as its store's pace allows
     * @param scheduler times the polls; closed with the registry
     * @param longestWait the longest wait between two polls of a project, whatever its store names
     */
    public ChangesRegistry(
            final Projects projects,
            final Duration interval,
            final Duration probed,
            final ScheduledExecutorService scheduler,
            final Duration longestWait) {
        this(projects, interval, probed, scheduler, longestWait, HeldSavesOf.NONE);
    }

    /**
     * Makes the registry whose boards carry the saves each project's outbox keeps for the person.
     *
     * @param projects the projects the planner plans
     * @param interval how often a followed project's repositories are fetched
     * @param probed how often a followed project whose store asks cheaply whether it changed is
     *     asked, as its store's pace allows
     * @param scheduler times the polls; closed with the registry
     * @param longestWait the longest wait between two polls of a project, whatever its store names
     * @param held gives each project the saves its outbox keeps
     */
    ChangesRegistry(
            final Projects projects,
            final Duration interval,
            final Duration probed,
            final ScheduledExecutorService scheduler,
            final Duration longestWait,
            final HeldSavesOf held) {
        this.projects = projects;
        this.interval = interval;
        this.probed = probed;
        this.scheduler = scheduler;
        this.longestWait = longestWait;
        this.held = held;
        projects.onRetired(this::drop);
        projects.onSaved(this::saved);
        projects.onChanged(this::changedAside);
    }

    /**
     * Answers the projects the planner plans.
     *
     * @return the projects
     */
    public Projects projects() {
        return projects;
    }

    /**
     * Follows a project's changes.
     *
     * @param project the project's checked name
     * @return a subscription holding the current board
     * @throws Refusal {@code NoSuchProject} for a project not planned, before anything is followed
     */
    public Changes.Subscription subscribe(final String project) {
        // The first read may clone over the network, so it holds no lock another project needs;
        // the read under the lock below then answers from memory.
        projects.store(project).board();
        return follow(project);
    }

    private synchronized Changes.Subscription follow(final String project) {
        if (closed) {
            throw new IllegalStateException("The planner is stopping");
        }
        final Followed known = followed.get(project);
        if (known != null) {
            return known.changes().subscribe();
        }
        final Changes changes = changes(project);
        // Subscribed before it is followed, so a board that cannot be read leaves no polling.
        final Changes.Subscription subscription = changes.subscribe();
        followed(project, changes);
        return subscription;
    }

    /**
     * Follows a project no window has subscribed to, as one the planner opened at its start: its
     * repositories are polled as a window's would be, and it stays followed when the last window
     * leaves, until {@link #unkeep} or the planner stops. A project given anew is followed again
     * once a window subscribes to it.
     *
     * @param project the project's checked name
     * @throws Refusal {@code NoSuchProject} for a project not planned, before anything is followed
     */
    public synchronized void keep(final String project) {
        // At once first: the store may answer its clones as an earlier run left them.
        kept(project, Duration.ZERO);
        // A planner started anew looks once at each project it keeps, with no window and no change.
        announce(project);
    }

    /**
     * Keeps a project followed without a window for a run just ordered in it, so its work goes on
     * with no window; the order offered the run's tasks itself, so nothing is announced.
     *
     * @param project the project's checked name
     */
    public synchronized void keepRunning(final String project) {
        // The order read the board just now, so the first poll waits its interval.
        kept(project, interval);
    }

    private void kept(final String project, final Duration first) {
        if (closed) {
            throw new IllegalStateException("The planner is stopping");
        }
        if (!followed.containsKey(project)) {
            followed(project, changes(project), first);
        }
        // Only once it is followed, so a project retired meanwhile is not kept.
        kept.add(project);
    }

    /**
     * Stops keeping a project followed without a window, as when it is removed; a window that still
     * subscribes keeps it followed until it leaves.
     *
     * @param project the project's checked name
     */
    public synchronized void unkeep(final String project) {
        kept.remove(project);
        idle(project);
    }

    /**
     * The changes of a given project, telling its board with the saves its outbox keeps beside it.
     */
    private Changes changes(final String project) {
        final Projects.Given given = projects.given(project);
        final PlanningStore store = given.store();
        return new Changes(
                store,
                () -> idle(project),
                given.work(),
                board -> {
                    // The held saves, then the saves of the queue not yet ended: the board's answer
                    // takes the pending ones, and the stream tells the held ones by event saves.
                    final HeldSaves saves = held.of(project);
                    final java.util.List<Object> told =
                            new java.util.ArrayList<>(
                                    HeldSaveLines.answers(
                                            project, saves, board, store.boardReadAt(board)));
                    told.addAll(HeldSaveLines.pending(saves, board, store.boardReadAt(board)));
                    return told;
                });
    }

    /** Follows the project through these changes and polls it. */
    private void followed(final String project, final Changes changes) {
        // At once first: the store may answer its clones as an earlier run left them.
        followed(project, changes, Duration.ZERO);
    }

    private void followed(final String project, final Changes changes, final Duration first) {
        final Polling polling = new Polling(project, changes);
        followed.put(project, new Followed(changes, polling));
        polling.schedule(first);
        tell(f -> f.followed(project));
    }

    /**
     * Fetches a project's repositories now and tells a new revision to its followers.
     *
     * @param project the project's checked name
     * @return the revision after the fetch; for a followed store that reloads alone the revision
     *     held when the read began, or null while it holds no board yet
     * @throws Refusal {@code NoSuchProject} for a project not planned
     */
    public @Nullable String refresh(final String project) {
        final Followed known;
        synchronized (this) {
            known = followed.get(project);
        }
        final PlanningStore store = projects.store(project);
        if (known == null) {
            if (!store.reloadsAlone()) {
                return reloaded(project, store, () -> polled(project, store.refresh()));
            }
            // Before any window follows the project its first read may outlast the window's wait
            // too; a stream opened meanwhile joins that read and tells its board.
            final @Nullable String held =
                    store.held().map(org.fuin.porelo.planner.store.Revision::value).orElse(null);
            Thread.ofVirtual()
                    .name("planner-refresh")
                    .start(
                            () -> {
                                store.reloadAsked();
                                try {
                                    polled(project, store.refresh());
                                    readEnded(project, store, true, null);
                                } catch (final RuntimeException e) {
                                    readEnded(project, store, true, e);
                                    LOG.warn(
                                            "Refreshing project {} failed: {}",
                                            LogText.of(project),
                                            LogText.of(String.valueOf(e.getMessage())));
                                } finally {
                                    store.reloadEnded();
                                }
                            });
            return held;
        }
        if (!store.reloadsAlone()) {
            return reloaded(project, store, () -> polled(project, known.changes().poll()));
        }
        // A whole read of a large project outlasts the window's wait, so the board kept is
        // answered at once, none before the first, and the read goes on alone; its stream tells
        // the window what it finds.
        final @Nullable String kept =
                store.held().map(org.fuin.porelo.planner.store.Revision::value).orElse(null);
        Thread.ofVirtual()
                .name("planner-refresh")
                .start(
                        () -> {
                            try {
                                polled(project, known.changes().poll());
                                readEnded(project, known.changes(), true, null);
                            } catch (final RuntimeException e) {
                                readEnded(project, known.changes(), true, e);
                                LOG.warn(
                                        "Refreshing project {} failed: {}",
                                        LogText.of(project),
                                        LogText.of(String.valueOf(e.getMessage())));
                            }
                        });
        return kept;
    }

    /**
     * Runs a Reload's whole read in the caller's thread and records its end as a read ends alone,
     * then answers its revision or throws what it threw.
     */
    private String reloaded(
            final String project,
            final PlanningStore store,
            final java.util.function.Supplier<Board> read) {
        final Board board;
        try {
            board = read.get();
        } catch (final RuntimeException e) {
            readEnded(project, store, true, e);
            throw e;
        }
        readEnded(project, store, true, null);
        return board.revision().value();
    }

    /**
     * Tells a listener each project the planner's own save changed, or opened to follow, whether a
     * window follows it or not, so what needs no window, such as the start of new offers, runs.
     *
     * @param listener takes the project's name
     */
    public void onAnnounced(final java.util.function.Consumer<String> listener) {
        announced.add(listener);
    }

    private void announce(final String project) {
        for (final java.util.function.Consumer<String> listener : announced) {
            try {
                listener.accept(project);
            } catch (final RuntimeException e) {
                LOG.warn(
                        "A save of project {} was not announced: {}",
                        LogText.of(project),
                        LogText.of(String.valueOf(e.getMessage())));
            }
        }
    }

    /**
     * Tells a followed project's windows the board the planner's own save made, judging its held
     * saves on the project's store now.
     *
     * @param project the project's checked name
     */
    public void saved(final String project) {
        savedOn(project, null);
    }

    /**
     * Tells a followed project's windows the board the planner's own save made, and judges the
     * project's held saves only on the store the save wrote to: a project given anew meanwhile is
     * judged at its own store's next read, never read for a save it did not take.
     *
     * @param project the project's checked name
     * @param given the project as the save found it
     */
    public void saved(final String project, final Projects.Given given) {
        savedOn(project, given.store());
    }

    /**
     * Tells a followed project's windows the board its store changed outside every call, such as by
     * the repositories' labels read after its first board; nothing is saved, so the plan notes
     * nothing and no held save is judged. A project no window follows is told nothing: its next
     * subscription reads the board as it stands.
     *
     * @param project the project's checked name
     */
    void changedAside(final String project) {
        final Followed known;
        synchronized (this) {
            known = followed.get(project);
        }
        if (known == null) {
            return;
        }
        try {
            known.changes().saved();
        } catch (final RuntimeException e) {
            // The windows see the change at the next poll.
            LOG.warn(
                    "Telling project {} its changed board failed: {}",
                    LogText.of(project),
                    LogText.of(String.valueOf(e.getMessage())));
        }
    }

    private void savedOn(final String project, final @Nullable PlanningStore wrote) {
        noteSaved(project);
        announce(project);
        final Followed known;
        synchronized (this) {
            known = followed.get(project);
        }
        if (known == null) {
            settle(project, wrote, null);
            return;
        }
        try {
            known.changes().saved();
            settle(project, wrote, null);
        } catch (final StoreException.NoForgeAccess refused) {
            LOG.warn(
                    "Reading project {} after a save was refused, its streams end: {}",
                    LogText.of(project),
                    LogText.of(refused.getMessage()));
            // Its windows open their stream again, are told the refusal and offer a token.
            end(project, known.changes());
        } catch (final RuntimeException e) {
            // The save's own answer, a refusal or the board, is what the window must get.
            LOG.warn(
                    "Reading project {} after a save failed: {}",
                    LogText.of(project),
                    LogText.of(e.getMessage()));
        }
    }

    /**
     * Notes the board a save of the planner left in the project's plan, so a later read of the
     * tracker tells only what no save of the planner made; outside every lock of the registry, as
     * it may write the plan's log.
     */
    private void noteSaved(final String project) {
        try {
            // First what the runs do about the moves, so a window told of the save finds it done.
            projects.work(project).savesEnded();
        } catch (final RuntimeException e) {
            LOG.warn(
                    "The runs of project {} did not look at a save: {}",
                    LogText.of(project),
                    LogText.of(String.valueOf(e.getMessage())));
        }
        try {
            projects.work(project).allPlans().forEach(Plans::saved);
        } catch (final RuntimeException e) {
            LOG.warn(
                    "The plan of project {} did not note a save: {}",
                    LogText.of(project),
                    LogText.of(String.valueOf(e.getMessage())));
        }
    }

    /**
     * Notes the board a read of the tracker found in the project's plan, where what moved since the
     * board noted last is the tracker's own change; outside every lock of the registry.
     *
     * @return the board
     */
    private Board polled(final String project, final Board board) {
        try {
            projects.work(project).allPlans().forEach(plans -> plans.polled(board));
        } catch (final RuntimeException e) {
            LOG.warn(
                    "The plan of project {} did not note a read: {}",
                    LogText.of(project),
                    LogText.of(String.valueOf(e.getMessage())));
        }
        settle(project, null, board);
        return board;
    }

    /**
     * Drops the held window saves the board read already settles and tells the windows the board
     * once more without them; outside every lock of the registry and of the project's changes, as a
     * drop writes the outbox's file and waits for a group the runner holds. A tell itself never
     * writes.
     *
     * @param project the project's checked name
     * @param wrote the store a save wrote to, or null for the project's store now
     * @param read the board just read, or null for the one the store holds, none while it holds
     *     none yet
     */
    private void settle(
            final String project, final @Nullable PlanningStore wrote, final @Nullable Board read) {
        final int dropped;
        final int settled;
        try {
            final PlanningStore store = projects.store(project);
            if (wrote != null && wrote != store) {
                // Given anew since the save began: the new store's own reads judge its saves.
                return;
            }
            if (read == null && store.held().isEmpty()) {
                // A save reads no board for its judgment: the store's first read judges them, and
                // a read here would ask the tracker beside the call that runs, on its time.
                return;
            }
            final Board board = read == null ? store.board() : read;
            final HeldSaves saves = held.of(project);
            final java.util.Optional<java.time.Instant> readAt = store.boardReadAt(board);
            // The looks ask the tracker, so they are made before the judgment's lock.
            HeldSettling.look(saves, readAt, saves.clock());
            // One judgment at a time per project, so a save's and a read's never drop a save twice.
            synchronized (settling.computeIfAbsent(project, name -> new Object())) {
                settled = HeldSettling.settle(project, saves, board, readAt, saves.clock());
            }
            // Outside the judgment's lock: a resend waits for its turn, and in a save's turn
            // a save may tell this registry. The runner sends a group only as it was judged.
            dropped =
                    settled
                            + HeldSettling.resend(
                                    project,
                                    saves,
                                    board,
                                    readAt,
                                    // The lag is measured by the clock the tries are timed by.
                                    saves.clock(),
                                    (group, tried, judged) ->
                                            resentAlone(project, saves, group, tried, judged));
        } catch (final Refusal gone) {
            // The project left meanwhile; its saves are judged no more.
            return;
        } catch (final RuntimeException e) {
            LOG.warn(
                    "The held saves of project {} were not judged against its board: {}",
                    LogText.of(project),
                    LogText.of(String.valueOf(e.getMessage())));
            return;
        }
        if (dropped == 0) {
            return;
        }
        final Followed known;
        synchronized (this) {
            known = followed.get(project);
        }
        if (known == null) {
            return;
        }
        try {
            known.changes().saved();
        } catch (final RuntimeException e) {
            // The read or save that judged them stands; its windows see the drop at the next tell.
            LOG.warn(
                    "Telling project {} after its held saves left failed: {}",
                    LogText.of(project),
                    LogText.of(String.valueOf(e.getMessage())));
        }
    }

    /**
     * Sends a held window's group whose write the tracker did not tell again, as a person's resend
     * is sent: in its turn, after every earlier save of what it touches.
     */
    org.fuin.porelo.planner.store.CommandOutcome resentAlone(
            final String project,
            final HeldSaves saves,
            final CommandOutbox.Group group,
            final java.time.Instant tried,
            final UnknownOutcomes.Judgment judged) {
        final List<org.fuin.porelo.planner.store.Command> left =
                OutboxStates.unwritten(group.commands());
        return projects.given(project)
                .saves()
                .inTurn(
                        board -> org.fuin.porelo.planner.store.Touched.restored(left, board),
                        turn -> turn.free(() -> saves.resendUntold(group.id(), tried, judged)));
    }

    /**
     * Answers how many projects are followed, which is how many are polled.
     *
     * @return their number
     */
    public synchronized int followedProjects() {
        return followed.size();
    }

    /**
     * Answers the names of the projects a window follows.
     *
     * @return their names, a copy
     */
    public synchronized java.util.Set<String> followedNames() {
        return java.util.Set.copyOf(followed.keySet());
    }

    /** Ends every subscription and stops the polling. */
    @Override
    public void close() {
        final Map<String, Followed> all;
        synchronized (this) {
            closed = true;
            all = Map.copyOf(followed);
            followed.clear();
            kept.clear();
        }
        all.forEach(
                (project, each) -> {
                    each.polling().cancel();
                    tell(f -> f.left(project));
                    each.changes().closeAll();
                });
        scheduler.shutdownNow();
        final java.util.List<Thread> running;
        synchronized (polls) {
            running = java.util.List.copyOf(polls.values());
        }
        // The planner stops: a read under way ends as the scheduler's thread did.
        running.forEach(Thread::interrupt);
    }

    private void drop(final String project) {
        final Followed known;
        synchronized (this) {
            known = followed.remove(project);
            failures.remove(project);
        }
        if (known != null) {
            // Its windows reconnect and read the project from its new store, or learn it is gone.
            known.polling().cancel();
            tell(f -> f.left(project));
            known.changes().closeAll();
        }
    }

    private void end(final String project, final Changes changes) {
        final Followed known;
        synchronized (this) {
            known = followed.get(project);
            if (known == null || known.changes() != changes) {
                return;
            }
            followed.remove(project);
        }
        known.polling().cancel();
        tell(f -> f.left(project));
        known.changes().closeAll();
    }

    private synchronized void idle(final String project) {
        final Followed known = followed.get(project);
        // A window that subscribed since the last one left keeps the project followed, as does
        // the planner's own keeping of it.
        if (known != null && known.changes().subscribers() == 0 && !kept.contains(project)) {
            known.polling().cancel();
            followed.remove(project);
            tell(f -> f.left(project));
        }
    }

    /** One project's polls, each scheduled after the one before by the wait its store names. */
    private final class Polling {

        private final String project;

        private final Changes changes;

        private @Nullable ScheduledFuture<?> next;

        private boolean cancelled;

        Polling(final String project, final Changes changes) {
            this.project = project;
            this.changes = changes;
        }

        synchronized void schedule(final Duration delay) {
            if (cancelled) {
                return;
            }
            try {
                next = scheduler.schedule(this::run, delay.toMillis(), TimeUnit.MILLISECONDS);
            } catch (final RejectedExecutionException e) {
                // The scheduler stops with the planner; nothing is polled after.
                cancelled = true;
            }
        }

        synchronized void cancel() {
            cancelled = true;
            final ScheduledFuture<?> pending = next;
            if (pending != null) {
                pending.cancel(false);
            }
            // A poll under way ends by itself and schedules no other.
        }

        private synchronized void run() {
            if (cancelled) {
                return;
            }
            synchronized (polls) {
                final Thread before = polls.get(project);
                final Thread poll =
                        Thread.ofVirtual()
                                .name("poll-" + project)
                                .unstarted(() -> afterThe(before));
                polls.put(project, poll);
                poll.start();
            }
        }

        /** Waits for the poll an earlier following of the project left running, then polls. */
        private void afterThe(final @Nullable Thread before) {
            if (before != null && before != Thread.currentThread()) {
                try {
                    before.join();
                } catch (final InterruptedException stopped) {
                    synchronized (polls) {
                        polls.remove(project, Thread.currentThread());
                    }
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            polled();
        }

        private void polled() {
            try {
                poll(project, changes);
            } finally {
                synchronized (polls) {
                    polls.remove(project, Thread.currentThread());
                }
                final Duration wait = delay();
                // Whatever the poll threw, it stays polled only while followed.
                schedule(wait);
            }
        }

        /**
         * The store's wait, never shorter than a third of the shorter interval, so no poll runs
         * hot.
         */
        private Duration delay() {
            // A store may ask for a third of its interval, as one whose vault is locked does so
            // that
            // an unlock is read within the interval, its read included; never less.
            final Duration least =
                    (interval.compareTo(probed) < 0 ? interval : probed).dividedBy(3);
            try {
                final Duration wait = changes.pollDelay(interval, probed);
                return clamped(wait.compareTo(least) < 0 ? least : wait, longestWait);
            } catch (final RuntimeException e) {
                return clamped(interval, longestWait);
            }
        }
    }

    /**
     * A wait no longer than the longest, so its milliseconds never overflow and no store stops its
     * project's polls for good.
     *
     * @param wait the wait asked for
     * @param longest the longest wait taken
     * @return the wait taken
     */
    static Duration clamped(final Duration wait, final Duration longest) {
        return wait.compareTo(longest) > 0 ? longest : wait;
    }

    private void poll(final String project, final Changes changes) {
        try {
            polled(project, changes.pollOnSchedule());
            readEnded(project, changes, false, null);
        } catch (final StoreException.NoForgeAccess refused) {
            readEnded(project, changes, false, refused);
            LOG.warn(
                    "Fetching project {} was refused, its streams end: {}",
                    LogText.of(project),
                    LogText.of(refused.getMessage()));
            // Its windows open their stream again, are told the refusal and offer a token.
            end(project, changes);
        } catch (final RuntimeException e) {
            readEnded(project, changes, false, e);
            // The store's words are free of secrets and local paths; the next poll tries again.
            LOG.warn(
                    "Fetching project {} failed: {}",
                    LogText.of(project),
                    LogText.of(e.getMessage()));
        }
    }
}
