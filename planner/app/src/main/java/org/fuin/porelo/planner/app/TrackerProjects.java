package org.fuin.porelo.planner.app;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.ItemSaves;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.DefaultFile;
import org.fuin.porelo.planner.store.DirectQueue;
import org.fuin.porelo.planner.store.LogText;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Tracker;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;

/**
 * The projects the tracker serves, each with its store, its queue and the ways it is written, while
 * the planner runs. It knows nothing of runs and plans: who wants to hear of the saves and reads
 * listens, and nothing here waits for it.
 */
public final class TrackerProjects implements BoardProjects, AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(TrackerProjects.class);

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
        Opened open(String project, String repository, @Nullable String branch);
    }

    /**
     * An opened project.
     *
     * @param store the project's store
     * @param beside answers the file read with the project's own files that the tracker itself does
     *     not read, or null for none
     * @param projectFile says what the project's {@code project.yml} lacks, read anew
     */
    public record Opened(
            PlanningStore store,
            Supplier<@Nullable DefaultFile> beside,
            ProjectFileLacks projectFile) {

        /** A store whose project file nobody reads. */
        public Opened(final PlanningStore store, final Supplier<@Nullable DefaultFile> beside) {
            this(
                    store,
                    beside,
                    (service, tools) -> {
                        throw new IllegalStateException("This store reads no project file.");
                    });
        }

        /** A store with no file beside it. */
        public Opened(final PlanningStore store) {
            this(store, () -> null);
        }
    }

    private record Source(String repository, @Nullable String branch) {}

    /**
     * One given project as one entry, read together, so a call that reads its parts never mixes a
     * project given anew with the one before.
     *
     * @param repository its own repository's clone URL
     * @param branch its branch, or null for the remote's default
     * @param store its store
     * @param saves the ways its board is written
     * @param queue the queue its saves are handed to
     * @param left the groups a stop left whose maker settles them
     * @param beside answers the file read with the project's own files that the tracker does not
     *     read, or null for none
     * @param projectFile says what the project's {@code project.yml} lacks, read anew
     */
    record Given(
            String repository,
            @Nullable String branch,
            PlanningStore store,
            ItemSaves saves,
            CommandQueue queue,
            LeftGroups left,
            Supplier<@Nullable DefaultFile> beside,
            ProjectFileLacks projectFile)
            implements BoardProjects.Given {}

    /** A given project and the queue that keeps its saves in an outbox, or null for none. */
    private record Entry(Source source, Given given, @Nullable ProjectQueue kept) {}

    private final Map<String, Entry> projects = new ConcurrentHashMap<>();

    private final ReadingStates readings = new ReadingStates();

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

    private final Opener opener;

    private final ProjectFiles files;

    private final ProjectQueues queues;

    private final TrackerTells tells;

    private volatile @Nullable Source opensUnknown;

    /**
     * Makes a registry.
     *
     * @param opener opens a project's store
     * @param files where the saves of each project are kept
     * @param queues makes the queue of a project whose saves are kept in an outbox
     * @param tells tells the listeners what happened
     */
    TrackerProjects(
            final Opener opener,
            final ProjectFiles files,
            final ProjectQueues queues,
            final TrackerTells tells) {
        this.opener = opener;
        this.files = files;
        this.queues = queues;
        this.tells = tells;
    }

    /**
     * Gives the tracker a project; the same source again changes nothing, another replaces it,
     * retiring the old one first once its saves in flight ended, so a failure leaves the project
     * unknown. Projects are given one at a time each, never waiting on another.
     *
     * @param project the project's name, already checked
     * @param repository its own repository's clone URL
     * @param branch the own repository's branch, or null
     */
    void put(final String project, final String repository, final @Nullable String branch) {
        final Source source = new Source(repository, branch);
        synchronized (lock(project)) {
            final Entry known = projects.get(project);
            if (known == null || !known.source().equals(source)) {
                replace(project, source, known);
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
    boolean openKept(
            final String project,
            final String repository,
            final @Nullable String branch,
            final BooleanSupplier wanted,
            final Runnable opened) {
        final Source source = new Source(repository, branch);
        synchronized (lock(project)) {
            if (!wanted.getAsBoolean()) {
                return false;
            }
            final Entry known = projects.get(project);
            if (known == null) {
                replace(project, source, null);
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
     * Answers whether the project is given.
     *
     * @param project the project's name
     * @return true when it is
     */
    boolean known(final String project) {
        return projects.containsKey(project);
    }

    /**
     * The names of every project given, sorted.
     *
     * @return the names
     */
    List<String> names() {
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
     * @throws Refusal {@code NoSuchProject} when the project is not given
     */
    @Override
    public void reopen(final String project, final Runnable change) {
        synchronized (lock(project)) {
            final Entry known = projects.get(project);
            if (known == null) {
                store(project);
                throw new IllegalStateException("The project was retired");
            }
            change.run();
            replace(project, known.source(), known);
        }
    }

    private Object lock(final String project) {
        return locks.computeIfAbsent(project, any -> new Object());
    }

    /**
     * Ends the old queue's saves, retires the old store, if any, and opens the project from the
     * source; held under the project's lock alone. The old queue first: its groups end, or are
     * refused, before a new outbox of the project can open, and before the source's clones are
     * touched.
     *
     * @throws WorkRefusal {@code SavesUnavailable} when a save did not end in time; the project is
     *     then unknown, as after any failure
     */
    private void replace(final String project, final Source source, final @Nullable Entry known) {
        try {
            drained(project, known, files.drainBound());
        } finally {
            if (known != null) {
                retired(project, known);
            }
        }
        boolean opened = false;
        try {
            // The lock first: a second planner on the same state directory is refused here, before
            // anything reads or writes the saves kept there.
            final ProjectQueues.@Nullable Place place =
                    files.durable()
                            ? files.hold(project, source.repository(), source.branch())
                            : null;
            final Entry entry = opened(project, source, place);
            projects.put(project, entry);
            opened = true;
            sends(entry);
            tells.openedOrLeft(project);
        } finally {
            if (!opened && !draining.containsKey(project)) {
                files.letGo(project);
            }
        }
    }

    private Entry opened(
            final String project, final Source source, final ProjectQueues.@Nullable Place place) {
        final Opened given = opener.open(project, source.repository(), source.branch());
        final PlanningStore store =
                new LoggedStore(project, Objects.requireNonNull(given.store(), "store"));
        // Before its first read: the labels that read begins are told when read.
        store.whenChanged(() -> changed.forEach(listener -> listener.accept(project)));
        @Nullable ProjectQueue kept = null;
        try {
            final CommandQueue queue;
            if (place != null && store.tracker().kind() == Tracker.Kind.ADAPTER) {
                kept = queues.queue(place, store, () -> told(project));
                kept.onTried(() -> tells.savesEnded(project));
                kept.open(
                        named -> {
                            // The board is read from the adapter's cache, then the named items
                            // are read afresh over it: a command written before the stop shows
                            // only on the tracker.
                            final Board held = store.board();
                            return named.isEmpty() ? held : store.lookUp(named);
                        });
                queue = kept;
            } else {
                // The Git and the local store write a group under their own lock, all or none,
                // on the call; how each ended is kept for the save's state.
                queue =
                        new DirectSaves(
                                project, new DirectQueue(store), Clock.systemUTC(), store::board);
            }
            return new Entry(
                    source,
                    new Given(
                            source.repository(),
                            source.branch(),
                            store,
                            new ItemSaves(store, new CallerQueue(project, queue)),
                            queue,
                            kept == null ? LeftGroups.NONE : kept,
                            given.beside(),
                            given.projectFile()),
                    kept);
        } catch (final RuntimeException | Error failed) {
            try {
                if (kept != null) {
                    // Its directory stays held while a command of it may be at the store.
                    drainedOrKept(project, kept, Duration.ZERO);
                }
            } catch (final RuntimeException notDrained) {
                failed.addSuppressed(notDrained);
            } finally {
                // The store is kept nowhere, so it is retired here or never.
                store.retire();
            }
            throw failed;
        }
    }

    /** Sends what a stop left and whatever is saved from now on, in the project just given. */
    private void sends(final Entry entry) {
        final @Nullable ProjectQueue kept = entry.kept();
        if (kept == null) {
            return;
        }
        kept.given();
        if (stopping) {
            // Opened while the stop began, which may have passed it by.
            kept.takeNoMore();
        }
        kept.resumeAside();
    }

    /**
     * Begins the planner's stop, before any project is drained and while requests still end: no
     * queue begins another save, so what waits stays in its outbox for the next start, and the
     * saves being written share the one time a stop has.
     */
    void stopping() {
        stopping = true;
        files.ending(ProjectFiles.DRAIN);
        for (final Entry entry : projects.values()) {
            final @Nullable ProjectQueue kept = entry.kept();
            if (kept != null) {
                kept.takeNoMore();
            }
        }
    }

    /** Drains the project's queue left from before, then the one of the project as given. */
    private void drained(final String project, final @Nullable Entry known, final Duration within) {
        final long end = System.nanoTime() + within.toNanos();
        final @Nullable ProjectQueue left = draining.get(project);
        if (left != null) {
            drainedOrKept(project, left, until(end));
            draining.remove(project, left);
        }
        final @Nullable ProjectQueue kept = known == null ? null : known.kept();
        if (kept != null) {
            drainedOrKept(project, kept, until(end));
        }
    }

    private static Duration until(final long end) {
        return Duration.ofNanos(Math.max(0, end - System.nanoTime()));
    }

    /**
     * Drains a queue; one whose groups did not end in time is kept to drain again before the
     * project's next outbox opens, since a command of it may still be at the store.
     */
    private void drainedOrKept(
            final String project, final ProjectQueue queue, final Duration within) {
        if (!queue.drain(within)) {
            draining.put(project, queue);
            throw WorkRefusal.savesUnavailable(
                    project,
                    "A save of "
                            + project
                            + " did not end in time; the project was not given anew.",
                    false);
        }
    }

    /** Tells the listeners a save of the project's queue that no window's call answers. */
    private void told(final String project) {
        saved.forEach(listener -> listener.accept(project));
    }

    /** Makes a given project unknown, retires its store and tells the listeners. */
    private void retired(final String project, final Entry known) {
        projects.remove(project, known);
        tells.left(project);
        known.given().store().retire();
        retired.forEach(listener -> listener.accept(project));
        tells.openedOrLeft(project);
    }

    /**
     * Forgets every project, retiring its store, each under its own lock as a project given anew
     * is; the mock mode's reset and the planner's shutdown. A project whose queue did not drain is
     * forgotten all the same, its directory held until the planner ends, since a command of it may
     * still be at the store.
     */
    @Override
    public void close() {
        for (final String project : List.copyOf(projects.keySet())) {
            synchronized (lock(project)) {
                final Entry known = projects.get(project);
                if (known == null) {
                    continue;
                }
                try {
                    closed(project, known);
                } catch (final WorkRefusal refused) {
                    LOG.warn(
                            "Project {} is forgotten while its queue still writes; its saves stay"
                                    + " held until the planner ends: {}",
                            LogText.of(project),
                            LogText.of(String.valueOf(refused.getMessage())));
                }
            }
        }
    }

    /**
     * Removes one given project under its lock, as a project given anew retires the old one. A save
     * that does not end in time leaves the project removed all the same, its directory held until
     * the planner ends, and is answered as a refusal.
     *
     * @param project the project's name, already checked
     * @param removed run first under the project's lock, so no give of it comes between; told
     *     whether the project is open; when it fails, the project stays as it is
     * @return false when the project is neither open nor known to {@code removed}
     * @throws WorkRefusal {@code SavesUnavailable} when its save did not end in time; the project
     *     is removed
     */
    boolean remove(final String project, final Predicate<Boolean> removed) {
        synchronized (lock(project)) {
            final Entry known = projects.get(project);
            final boolean keptElsewhere = removed.test(known != null);
            if (known == null) {
                return keptElsewhere;
            }
            closed(project, known);
            return true;
        }
    }

    /**
     * Drains a given project's queue, retires its store and lets go of its directory; held under
     * the project's lock. The project is unknown afterwards also when it throws.
     */
    private void closed(final String project, final Entry known) {
        try {
            drained(project, known, files.drainBound());
        } catch (final WorkRefusal refused) {
            files.keep(project);
            final WorkRefusal removed =
                    WorkRefusal.savesUnavailable(
                            project,
                            "A save of "
                                    + project
                                    + " did not end in time; the project is removed and the save"
                                    + " goes on alone.",
                            false);
            removed.addSuppressed(refused);
            throw removed;
        } finally {
            retired(project, known);
        }
        files.letGo(project);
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
     * Tells a listener what happens in the projects, each tell on a thread of the tells' own.
     *
     * @param listener is told
     */
    void tells(final TrackerListener listener) {
        tells.to(listener);
    }

    @Override
    public void savesEnded(final String project) {
        tells.savesEnded(project);
    }

    @Override
    public void boardRead(final String project, final Board board) {
        tells.boardRead(project, board);
    }

    @Override
    public void followed(final String project, final boolean by) {
        tells.followed(project, by);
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
            return kept.held();
        }
        return entry.given().queue() instanceof DirectSaves direct ? direct : HeldSaves.NONE;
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
     * Answers the queue a project's saves are handed to.
     *
     * @param project the project's name
     * @param store the store the caller read the project's board from
     * @return the queue
     * @throws Refusal {@code NoSuchProject} when the project is not given
     * @throws StoreException.Busy when the project was given anew since the caller read its store,
     *     so the caller's judgment is not handed to the new project's queue
     */
    CommandQueue queue(final String project, final PlanningStore store) {
        final @Nullable Entry entry = projects.get(project);
        if (entry == null) {
            store(project);
            throw new IllegalStateException("The project was retired");
        }
        if (entry.given().store() != store) {
            throw new StoreException.Busy("");
        }
        return entry.given().queue();
    }

    /**
     * Makes the registry open a project it is asked for and does not know, from one source: the
     * mock mode, where any name has a board and no Porelo lists projects.
     *
     * @param repository the clone URL every such project is opened from
     * @param branch its branch
     */
    void opensUnknown(final String repository, final String branch) {
        opensUnknown = new Source(repository, branch);
    }

    private @Nullable Entry entry(final String project) {
        final @Nullable Entry entry = projects.get(project);
        final @Nullable Source from = opensUnknown;
        if (entry != null || from == null) {
            return entry;
        }
        put(project, from.repository(), from.branch());
        return projects.get(project);
    }

    /**
     * Answers a given project without opening one.
     *
     * @param project the project's name
     * @return the project, or null when it is not given
     */
    @Nullable Given open(final String project) {
        final @Nullable Entry entry = projects.get(project);
        return entry == null ? null : entry.given();
    }

    /**
     * Answers a known project's reading states, as the planner side last told them for the rules
     * file the project holds now.
     *
     * @param project the project's name
     * @return the states, or null while they are not known or the project is not given
     */
    @Override
    public @Nullable Set<String> readingStates(final String project) {
        final @Nullable Entry entry = entry(project);
        return entry == null ? null : readings.of(project, entry.given().beside().get());
    }

    /**
     * The projects' reading states, which the planner side tells and the tracker side judges by.
     *
     * @return the holder
     */
    public ReadingStates readings() {
        return readings;
    }

    /**
     * Answers a known project's parts from one entry.
     *
     * @param project the project's name
     * @return the project as given
     * @throws Refusal {@code NoSuchProject} when the project is not given
     */
    @Override
    public Given given(final String project) {
        final @Nullable Entry entry = entry(project);
        if (entry == null) {
            throw new Refusal(
                    "NoSuchProject",
                    HttpStatus.NOT_FOUND,
                    "The planner does not plan project " + project,
                    Map.of("project", project));
        }
        return entry.given();
    }

    /**
     * Answers a known project's store.
     *
     * @param project the project's name
     * @return its store
     */
    @Override
    public PlanningStore store(final String project) {
        return given(project).store();
    }
}
