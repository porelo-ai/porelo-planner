package org.fuin.porelo.planner.store.tracker;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.fuin.porelo.forge.github.GitHubGraphQl;
import org.fuin.porelo.planner.store.AgedHold;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CallHold;
import org.fuin.porelo.planner.store.CallPhases;
import org.fuin.porelo.planner.store.CallTimes;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.NewIdea;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.ReadProgress;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.RepositoryWarning;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.StageEntry;
import org.fuin.porelo.planner.store.StageMetrics;
import org.fuin.porelo.planner.store.StageResult;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.StoryFromIssues;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.TextFormat;
import org.fuin.porelo.planner.store.TokenSource;
import org.fuin.porelo.planner.store.Tracker;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.Wait;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.Written;
import org.fuin.porelo.planner.store.WrittenTogether;
import org.fuin.porelo.planner.store.cache.BoardCopies;
import org.fuin.porelo.planner.store.cache.BoardCopy;
import org.fuin.porelo.planner.store.cache.ChangeCursor;
import org.fuin.porelo.planner.store.cache.TrackedItem;
import org.fuin.porelo.planner.store.issues.BodySections;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.fuin.porelo.planner.store.issues.IssueMapping;
import org.fuin.porelo.planner.store.issues.ItemVersions;
import org.fuin.porelo.planner.store.issues.ItemView;
import org.fuin.porelo.planner.store.issues.StoryStates;
import org.fuin.porelo.planner.store.issues.Waited;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A project's planning store in GitHub Issues: one lock, the snapshot every answer comes from, and
 * its parts, each behind its own interface, so they are built and tested apart.
 */
public final class TrackerStore implements PlanningStore {

    private static final Logger LOG = LoggerFactory.getLogger(TrackerStore.class);

    /**
     * The revision a stale refusal names when the board could not be read anew: never one of a
     * board, so the window saves nothing against it and reads the board first.
     */
    static final String UNREAD = "unread";

    /** How many rounds a whole read reads the saves made during it again before its lock. */
    private static final int SAVE_ROUNDS = 3;

    /**
     * The start of the board's fault naming items a save wrote and GitHub was not asked for again.
     */
    static final String UNREAD_SAVED = "Saved, not read again from GitHub yet: ";

    /**
     * The parts the store is made of; each one left out does nothing or refuses.
     *
     * @param reader reads the project
     * @param writer writes to it
     * @param probe tells whether it changed
     * @param refusals turns a failure into the store's refusal
     * @param metrics gives a stage's numbers
     * @param storyStates derives a story's state
     * @param copies keeps the board's copy on disk, which a start serves before GitHub is read, or
     *     null to keep none
     * @param changes tells what changed on the board since its copy's last look
     * @param labels the repositories' labels, read at the project's first read and at each refresh
     * @param copyWrites runs each write of the copy, the newest board waiting the one written
     * @param nanos the monotonic clock of what a save holds and waits for, in nanoseconds
     */
    public record Parts(
            BoardReader reader,
            BoardWriter writer,
            ChangeProbe probe,
            AccessRefusals refusals,
            StageMetrics metrics,
            StoryStates storyStates,
            @Nullable BoardCopies copies,
            TrackerChanges changes,
            RepositoryLabels labels,
            Executor copyWrites,
            LongSupplier nanos) {

        /**
         * Parts that only read, knowing no change probe and no stage numbers.
         *
         * @param reader reads the project
         * @param storyStates derives a story's state
         * @return the parts
         */
        public static Parts reading(final BoardReader reader, final StoryStates storyStates) {
            return new Parts(
                    reader,
                    BoardWriter.NONE,
                    ChangeProbe.ALWAYS_CHANGED,
                    AccessRefusals.DEFAULT,
                    StageMetrics.NONE,
                    storyStates,
                    null,
                    TrackerChanges.NONE,
                    RepositoryLabels.NONE,
                    Runnable::run,
                    System::nanoTime);
        }

        /**
         * The same parts with another writer.
         *
         * @param other the writer
         * @return the parts
         */
        public Parts writer(final BoardWriter other) {
            return new Parts(
                    reader,
                    other,
                    probe,
                    refusals,
                    metrics,
                    storyStates,
                    copies,
                    changes,
                    labels,
                    copyWrites,
                    nanos);
        }

        /**
         * The same parts with another change probe.
         *
         * @param other the probe
         * @return the parts
         */
        public Parts probe(final ChangeProbe other) {
            return new Parts(
                    reader,
                    writer,
                    other,
                    refusals,
                    metrics,
                    storyStates,
                    copies,
                    changes,
                    labels,
                    copyWrites,
                    nanos);
        }

        /**
         * The same parts with other refusals.
         *
         * @param other the refusals
         * @return the parts
         */
        public Parts refusals(final AccessRefusals other) {
            return new Parts(
                    reader,
                    writer,
                    probe,
                    other,
                    metrics,
                    storyStates,
                    copies,
                    changes,
                    labels,
                    copyWrites,
                    nanos);
        }

        /**
         * The same parts with another source of stage numbers.
         *
         * @param other the source
         * @return the parts
         */
        public Parts metrics(final StageMetrics other) {
            return new Parts(
                    reader,
                    writer,
                    probe,
                    refusals,
                    other,
                    storyStates,
                    copies,
                    changes,
                    labels,
                    copyWrites,
                    nanos);
        }

        /**
         * The same parts keeping the board's copy in another place.
         *
         * @param other the copies, or null to keep none
         * @return the parts
         */
        public Parts copies(final @Nullable BoardCopies other) {
            return new Parts(
                    reader,
                    writer,
                    probe,
                    refusals,
                    metrics,
                    storyStates,
                    other,
                    changes,
                    labels,
                    copyWrites,
                    nanos);
        }

        /**
         * The same parts asking another tracker what changed since the copy's last look.
         *
         * @param other the tracker's changes
         * @return the parts
         */
        public Parts changes(final TrackerChanges other) {
            return new Parts(
                    reader,
                    writer,
                    probe,
                    refusals,
                    metrics,
                    storyStates,
                    copies,
                    other,
                    labels,
                    copyWrites,
                    nanos);
        }

        /**
         * The same parts keeping the repositories' labels through another forge.
         *
         * @param other the labels
         * @return the parts
         */
        public Parts labels(final RepositoryLabels other) {
            return new Parts(
                    reader,
                    writer,
                    probe,
                    refusals,
                    metrics,
                    storyStates,
                    copies,
                    changes,
                    other,
                    copyWrites,
                    nanos);
        }

        /**
         * The parts with the board's copy written by [other], so a save never waits for the disk.
         *
         * @param other runs each write of the copy; the newest board waiting is the one written
         * @return the parts
         */
        public Parts copyWrites(final Executor other) {
            return new Parts(
                    reader,
                    writer,
                    probe,
                    refusals,
                    metrics,
                    storyStates,
                    copies,
                    changes,
                    labels,
                    other,
                    nanos);
        }

        /**
         * The same parts with another monotonic clock for what a save holds.
         *
         * @param other the clock, in nanoseconds
         * @return the parts
         */
        public Parts nanos(final LongSupplier other) {
            return new Parts(
                    reader,
                    writer,
                    probe,
                    refusals,
                    metrics,
                    storyStates,
                    copies,
                    changes,
                    labels,
                    copyWrites,
                    other);
        }
    }

    /** The project's files, held across saves. */
    private final AgedHold<ProjectConfig> files;

    /** How old the project's files held may be. */
    private final Duration filesBound;

    /** Asks anew for the token and the project's files beside the saves. */
    private final HoldRefresh refresh;

    /** One project's files since their last drop. */
    private record FilesKey(AgedHold<ProjectConfig> files, long drops) {}

    /**
     * How the store holds across saves what they ask for.
     *
     * @param bound how old a value held may be, counted from the start of its ask
     * @param nanos a monotonic clock in nanoseconds
     * @param threads runs the refresh on a thread of its own
     * @param pause waits for the next refresh
     */
    record Holding(Duration bound, LongSupplier nanos, Executor threads, HoldRefresh.Pause pause) {

        /** Runs a refresh on a thread of its own. */
        static final Executor REFRESHES =
                task -> Thread.ofVirtual().name("planner-hold-refresh").start(task);

        /** The holding for a bound. */
        static Holding of(final Duration bound, final LongSupplier nanos) {
            return new Holding(bound, nanos, REFRESHES, Thread::sleep);
        }
    }

    /** How old a value held may be unless the opener says otherwise. */
    public static final Duration HOLD_BOUND = Duration.ofSeconds(30);

    private final Parts parts;

    private final Duration lockWait;

    /**
     * How long a reader with no board held waits for the store's whole read before it is answered
     * that the board loads, before the factor {@code services}.
     */
    public static final Duration LOAD_WAIT = Duration.ofSeconds(2);

    /** How long a reader with no board held waits for the store's whole read. */
    private final Duration loadWait;

    /** Guards the store's own whole read for a reader with no board held. */
    private final Object loads = new Object();

    /** The store's own whole read for a reader with no board held; null before the first. */
    private @Nullable CompletableFuture<Board> loading;

    /** When that read began, told while its reader tells no progress yet. */
    private Instant loadingSince = Instant.EPOCH;

    /** The thread that runs that read, while it runs. */
    private @Nullable Thread loader;

    /**
     * Whether the failure that read ended with was told to a caller, so the next ask reads anew.
     */
    private boolean failureTold;

    private final TokenSource tokens;

    /** Whether the last poll found the Porelo-Vault locked; every board served says so then. */
    private volatile boolean vaultLocked;

    private final Touched touched;

    private final Executor looks;

    private volatile ProjectConfig config;

    private volatile @Nullable Snapshot snapshot;

    /**
     * When the board held was last read whole from GitHub, or taken in its copy, with the revision
     * of the board it was held with; null while none is held. One reference, so a time is never
     * read with half of another.
     */
    private volatile @Nullable ReadTime readAt;

    /**
     * The time of a whole read beside the board it describes.
     *
     * @param revision the board's revision
     * @param at when its whole read began, or its copy was taken
     */
    private record ReadTime(org.fuin.porelo.planner.store.Revision revision, Instant at) {}

    private volatile boolean retired;

    /** Whether the copy on disk was looked for; it is, once, on the first read of the board. */
    private volatile boolean copyLooked;

    /**
     * Whether the board held was taken from the copy and GitHub has not been read whole since, so
     * the next poll reads it whole rather than asking whether it changed since the copy.
     */
    private volatile boolean fromCopy;

    /**
     * What saves wrote that GitHub could not be asked for again after them; the board held keeps
     * every other item and names these unread until the next look or save reads them by id.
     */
    private volatile Touched.@Nullable Ids unread;

    /**
     * Whether a save was written that named nothing it wrote while the vault was locked, so the
     * board kept may not show it: it is served with a fault, and the next judging or writing reads
     * the board whole first. Cleared by a whole read that began after the save, and by {@link
     * #drop()}.
     */
    private volatile boolean savedUnseen;

    /**
     * When the last save named its writes unread, from {@link OwnSaves#begin()}: a whole read whose
     * list began later read them; one begun earlier did not. Changed under {@code holding}.
     */
    private long unreadFailed;

    /**
     * Held while the board held is replaced, its copy offered with it; nothing under it asks GitHub
     * or writes to disk.
     */
    private final Object holding = new Object();

    /**
     * Held by the one read of the board running for this project, a look or a whole read, so no
     * read lays an older answer over another's; no save takes it.
     */
    private final java.util.concurrent.locks.ReentrantLock reads =
            new java.util.concurrent.locks.ReentrantLock();

    /** Writes the board's copy behind the saves, the newest board waiting the one written. */
    private final CopyWriter copyWriter;

    /** Where the tracker's look for changes stands, kept with the copy. */
    private volatile ChangeCursor cursor = ChangeCursor.NONE;

    /**
     * The items saved or read by id that the board holds over GitHub's last whole list until a list
     * shows them, kept with the copy.
     */
    private final OwnSaves saves = new OwnSaves();

    private final JudgedViews judgedViews = new JudgedViews();

    /** What the call of several saves this thread runs read of its items, unset outside one. */
    private final ScopedValue<CallReads> callReads = ScopedValue.newInstance();

    /**
     * Each item's own last change as the tracker's list showed it at the last look that took it,
     * kept with the copy, so a look sees a change the list shows by the item's time alone.
     */
    private final Map<String, Instant> listedAt = new ConcurrentHashMap<>();

    /** How far the look for changes under way has come, or null while none runs. */
    private volatile @Nullable ReadProgress looking;

    /** A whole read whose items are read, while it waits to take them in; null otherwise. */
    private volatile @Nullable ReadProgress finishing;

    /**
     * Held shared by every save and alone by a stage result's save, the one save that reaches the
     * store past the runner's claim on its issues, so no other save writes beside it.
     */
    private final java.util.concurrent.locks.ReentrantReadWriteLock apart =
            new java.util.concurrent.locks.ReentrantReadWriteLock();

    /** Held while the board's copy is looked for, so only the first board asked for loads it. */
    private final Object copyLoad = new Object();

    /** Guards the Reloads asked for. */
    private final Object reloads = new Object();

    /** The Reloads asked for whose whole read has not ended, each waiting or reading. */
    private int reloadsAsked;

    /** When the first Reload still asked for was asked, or null while none is. */
    private volatile java.time.@Nullable Instant reloadAskedAt;

    /** What the saves since the look under way began touched; null while none runs. */
    private @Nullable List<Touched.Ids> lookSaves;

    /** Guards the whole read under way and what saves touched while it ran. */
    private final Object fold = new Object();

    /** The whole read under way beside the saves; null while none runs. */
    private @Nullable CompletableFuture<Snapshot> inFlight;

    /** What the saves since the whole read under way began touched, read again on its result. */
    private final List<Touched.Ids> pending = new ArrayList<>();

    /**
     * Makes the store; nothing is read until the board is asked for.
     *
     * @param config what the project is read with, as its files named it at opening
     * @param again gives what the project is read with as its files name it now, asked before each
     *     read of the board
     * @param parts its parts
     * @param tokens the person's token, asked for only to scrub it from a refusal's words
     * @param lockWait how long a save waits for the first board, or beside a stage result's save,
     *     before it is refused as busy
     */
    public TrackerStore(
            final ProjectConfig config,
            final Supplier<ProjectConfig> again,
            final Parts parts,
            final TokenSource tokens,
            final Duration lockWait) {
        this(config, again, parts, tokens, lockWait, new Touched());
    }

    /**
     * Makes the store, told what its writer's calls touch, so a save reads again only that.
     *
     * @param config what the project is read with, as its files named it at opening
     * @param again gives what the project is read with as its files name it now
     * @param parts its parts
     * @param tokens the person's token, asked for only to scrub it from a refusal's words
     * @param lockWait how long a save waits for the first board, or beside a stage result's save,
     *     before it is refused as busy
     * @param touched what the writer's calls record they touched
     */
    public TrackerStore(
            final ProjectConfig config,
            final Supplier<ProjectConfig> again,
            final Parts parts,
            final TokenSource tokens,
            final Duration lockWait,
            final Touched touched) {
        this(config, again, parts, tokens, lockWait, touched, Runnable::run);
    }

    /**
     * Makes the store, told what its writer's calls touch and where the change probe's look after a
     * read or save runs.
     *
     * @param config what the project is read with, as its files named it at opening
     * @param again gives what the project is read with as its files name it now
     * @param parts its parts
     * @param tokens the person's token, asked for only to scrub it from a refusal's words
     * @param lockWait how long a save waits for the first board, or beside a stage result's save,
     *     before it is refused as busy
     * @param touched what the writer's calls record they touched
     * @param looks runs the change probe's look right after a read or save
     */
    public TrackerStore(
            final ProjectConfig config,
            final Supplier<ProjectConfig> again,
            final Parts parts,
            final TokenSource tokens,
            final Duration lockWait,
            final Touched touched,
            final Executor looks) {
        this(config, again, parts, tokens, lockWait, touched, looks, LOAD_WAIT);
    }

    /**
     * Makes the store with its own wait of a reader for the first board.
     *
     * @param config what the project is read with, as its files named it at opening
     * @param again gives what the project is read with as its files name it now
     * @param parts its parts
     * @param tokens the person's token, asked for only to scrub it from a refusal's words
     * @param lockWait how long a save waits for the first board, or beside a stage result's save,
     *     before it is refused as busy
     * @param touched what the writer's calls record they touched
     * @param looks runs the change probe's look right after a read or save
     * @param loadWait how long a reader with no board held waits for the whole read before it is
     *     answered that the board loads
     */
    public TrackerStore(
            final ProjectConfig config,
            final Supplier<ProjectConfig> again,
            final Parts parts,
            final TokenSource tokens,
            final Duration lockWait,
            final Touched touched,
            final Executor looks,
            final Duration loadWait) {
        this(
                config,
                again,
                parts,
                tokens,
                lockWait,
                touched,
                looks,
                loadWait,
                Holding.of(HOLD_BOUND, parts.nanos()));
    }

    /** Makes the store with its own holding of what its saves ask for. */
    TrackerStore(
            final ProjectConfig config,
            final Supplier<ProjectConfig> again,
            final Parts parts,
            final TokenSource tokens,
            final Duration lockWait,
            final Touched touched,
            final Executor looks,
            final Duration loadWait,
            final Holding holding) {
        this.loadWait = loadWait;
        this.looks = looks;
        this.config = config;
        this.parts = parts;
        this.tokens = tokens;
        this.lockWait = lockWait;
        this.touched = touched;
        this.copyWriter = new CopyWriter(parts.copyWrites());
        this.filesBound = holding.bound();
        this.files = new AgedHold<>(again, holding.bound(), holding.nanos());
        this.refresh =
                new HoldRefresh(
                        List.of(
                                HoldRefresh.Part.of(
                                        () -> tokens.refreshIn(forge()),
                                        () -> tokens.refresh(forge())),
                                HoldRefresh.Part.of(files::refreshIn, files::refresh)),
                        this::dropHeld,
                        holding.threads(),
                        holding.pause());
    }

    @Override
    public Tracker tracker() {
        return Tracker.GITHUB;
    }

    /** Includes archived completions that the ordinary board deliberately hides. */
    @Override
    public List<org.fuin.porelo.planner.store.FinishedStory> finishedStories(
            final java.time.LocalDate after) {
        final Snapshot read = guarded(this::current);
        final String own = read.config().repositories().getFirst().name();
        final List<org.fuin.porelo.planner.store.FinishedStory> stories = new ArrayList<>();
        for (final Map.Entry<String, ItemView> entry : read.items().entrySet()) {
            final ItemView item = entry.getValue();
            if (item.repository().equals(own)
                    && IssueMapping.isStory(item)
                    && !item.open()
                    && !IssueMapping.rejecting(item.stateReason())) {
                final Instant closedAt = item.closedAt();
                if (closedAt == null) {
                    throw new UnsupportedOperationException(
                            "GitHub did not give every completed story's close time.");
                }
                stories.add(
                        new org.fuin.porelo.planner.store.FinishedStory(
                                entry.getKey(), item.title(), item.link(), closedAt));
            }
        }
        return org.fuin.porelo.planner.store.FinishedStory.after(stories, after);
    }

    @Override
    public Board board() {
        return CallHold.noting(this::boardRead);
    }

    private Board boardRead() {
        final Snapshot current = snapshot;
        if (current != null) {
            return served(current.board());
        }
        final Snapshot copied = fromCopy();
        if (copied != null) {
            return served(copied.board());
        }
        try {
            // A save waits for the read as long as it waits for the store, and is then refused
            // busy.
            if (saving()) {
                return refresh();
            }
            return loaded(
                    PlanningStore.BOARD_WAIT.isBound() ? PlanningStore.BOARD_WAIT.get() : null);
        } catch (final StoreException.VaultLocked locked) {
            return lockedBoard(locked);
        }
    }

    /**
     * The first board: the whole read runs on the store's own thread. A reader waits for it only
     * {@link #loadWait} and is then told how far it has come, a write as long as a save waits for
     * the store and is then refused as busy, and a call bound to neither for the whole read; the
     * read goes on, bounded by its own silence limit, and a call after its end gets the board.
     *
     * @param wait how the call waits, or null for the whole read
     */
    private Board loaded(final PlanningStore.@Nullable BoardWait wait) {
        final CompletableFuture<Board> read = firstRead();
        try (CallPhases.Span under = CallPhases.begin(CallPhases.Part.BOARD)) {
            if (wait == null) {
                return read.get();
            }
            final Duration bound = wait == PlanningStore.BoardWait.READ ? loadWait : lockWait;
            return read.get(bound.toNanos(), TimeUnit.NANOSECONDS);
        } catch (final TimeoutException e) {
            if (wait == PlanningStore.BoardWait.WRITE) {
                throw new StoreException.Busy(config.own());
            }
            throw new StoreException.Loading(config.own(), reading().orElseGet(this::begun));
        } catch (final ExecutionException e) {
            synchronized (loads) {
                if (loading == read) {
                    failureTold = true;
                }
            }
            final Throwable cause = e.getCause();
            if (cause instanceof RuntimeException refused) {
                throw refused;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException(cause);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new StoreException.Busy(config.own());
        }
    }

    /** A read under way that tells no progress yet: begun, nothing read. */
    private ReadProgress begun() {
        final Instant since;
        synchronized (loads) {
            since = loadingSince;
        }
        return new ReadProgress(since, 0, null, null, "GitHub");
    }

    /**
     * Joins the store's own whole read, or begins it on a thread of the store's own. A board held
     * meanwhile is answered without a read; a read that ended with a refusal no caller waited for
     * answers it to the next caller once, and only the caller after that begins a read anew.
     */
    private CompletableFuture<Board> firstRead() {
        synchronized (loads) {
            final Snapshot held = snapshot;
            if (held != null) {
                return CompletableFuture.completedFuture(served(held.board()));
            }
            final CompletableFuture<Board> running = loading;
            if (running != null && !running.isDone()) {
                return running;
            }
            if (running != null && running.isCompletedExceptionally() && !failureTold) {
                failureTold = true;
                return running;
            }
            refuseRetired();
            final CompletableFuture<Board> mine = new CompletableFuture<>();
            loading = mine;
            failureTold = false;
            loadingSince = Instant.now();
            loader =
                    Thread.ofVirtual()
                            .name("planner-board-read")
                            .start(
                                    () -> {
                                        try {
                                            mine.complete(CallHold.outside(this::firstBoard));
                                        } catch (final RuntimeException | Error e) {
                                            mine.completeExceptionally(e);
                                        } finally {
                                            synchronized (loads) {
                                                if (loader == Thread.currentThread()) {
                                                    loader = null;
                                                }
                                            }
                                        }
                                    });
            return mine;
        }
    }

    /**
     * The store's own read of the first board: whole, as a refresh reads it, unless a read beside
     * it, such as a save's, held a board before this one began, which is then answered.
     */
    private Board firstBoard() {
        refuseRetired();
        final ProjectConfig now;
        try {
            now = configNow();
        } catch (final RuntimeException e) {
            throw refused(e);
        }
        final Board read = wholeBesideSaves(now, true, WholeRead.FIRST).board();
        if (parts.labels().kept()) {
            // As a refresh, the first read checks the repositories' labels.
            readLabels(read.names(), false);
        }
        return served(read);
    }

    /**
     * Takes the board from its copy on disk, once per store and under its own monitor, so a start
     * shows the board before GitHub is read; the next poll then reads GitHub whole.
     *
     * @return the board held now, or null when there is none and the copy gave none
     */
    private @Nullable Snapshot fromCopy() {
        final BoardCopies copies = parts.copies();
        if (copies == null || copyLooked) {
            return null;
        }
        refuseRetired();
        synchronized (copyLoad) {
            return copied(copies);
        }
    }

    /** Loads the board's copy, once, while no other first board is asked for. */
    private @Nullable Snapshot copied(final BoardCopies copies) {
        try {
            if (copyLooked) {
                return snapshot;
            }
            if (snapshot != null) {
                copyLooked = true;
                return snapshot;
            }
            final long began = System.nanoTime();
            final ProjectConfig now = configForCopy();
            copyLooked = true;
            final long configured = System.nanoTime();
            final BoardCopy copy =
                    copies.read(BoardCopyMapping.project(now), now.commit()).orElse(null);
            if (copy == null) {
                return null;
            }
            final Snapshot loaded = parts.reader().fromCopy(copy, now);
            final long taken = System.nanoTime();
            if (loaded == null) {
                LOG.info("The board's copy is not of the project as its files name it now");
                return null;
            }
            synchronized (holding) {
                final Snapshot held = snapshot;
                if (held != null) {
                    // A save's first read held a board meanwhile, newer than the copy.
                    return held;
                }
                // Before the board is held, so a copy whose entries are refused leaves nothing
                // behind.
                saves.load(copy.held());
                snapshot = loaded;
                final @Nullable Instant copyTaken = copy.takenAt();
                readAt =
                        copyTaken == null
                                ? null
                                : new ReadTime(loaded.board().revision(), copyTaken);
                fromCopy = true;
                cursor = copy.cursor();
                listedAt.clear();
                for (final TrackedItem item : copy.items()) {
                    final Instant at = item.updatedAt();
                    if (at != null) {
                        listedAt.put(item.id(), at);
                    }
                }
            }
            // The probe knows nothing from before the copy: its first look takes what it sees as
            // this board, while the item look tells what changed on it since.
            parts.probe().adoptNext();
            LOG.info(
                    "Took the board from its copy of {} items held at {} in {} ms ({} ms the"
                            + " project's files, {} ms the copy); GitHub is read next",
                    copy.items().size(),
                    copy.takenAt(),
                    millis(began, taken),
                    millis(began, configured),
                    millis(configured, taken));
            return loaded;
        } catch (final RuntimeException e) {
            // The copy only spares a whole read: one that cannot be used leaves the read to do.
            LOG.warn(
                    "The board's copy could not be taken: {}; GitHub is read whole",
                    e.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * Reads the whole project, never asking first whether it changed: a person's reload sees a
     * field or option made on GitHub, which no change check asks about, and while GitHub's rate
     * limit is spent it asks once and is told GitHub's refusal.
     */
    @Override
    public Board refresh() {
        return CallHold.outside(this::refreshedOrLocked);
    }

    private Board refreshedOrLocked() {
        try {
            return refreshed();
        } catch (final StoreException.VaultLocked locked) {
            // A reload while the vault is locked shows the board last read, saying so.
            return lockedBoard(locked);
        }
    }

    private Board refreshed() {
        refuseRetired();
        final ProjectConfig now;
        try {
            now = configNow();
        } catch (final RuntimeException e) {
            throw refused(e);
        }
        final WholeRead why = snapshot == null ? WholeRead.FIRST : WholeRead.RELOAD;
        final Board read = wholeBesideSaves(now, true, why).board();
        if (parts.labels().kept()) {
            // A refresh is the one read after the first that checks the labels again.
            readLabels(read.names(), false);
        }
        return served(read);
    }

    /**
     * Reads one issue, or one story with its issues, by id onto the board held, beside the saves:
     * laid on the newest board in one step, as a read after a save is, and held over GitHub's lists
     * until they show it, so the next whole read does not take it back. A whole read under way
     * reads it again before its fold, as it does a save's items. With no board held yet, or project
     * files changed since the board was read, the board is read whole instead, which holds the item
     * too.
     */
    @Override
    public Board refreshItem(final String id) {
        return CallHold.outside(() -> itemRefreshed(id));
    }

    private Board itemRefreshed(final String id) {
        return served(
                guarded(
                                () -> {
                                    if (snapshot == null) {
                                        return onBoard(current(), id);
                                    }
                                    final Snapshot held = current();
                                    if (!held.config().standsUnder(configNow())) {
                                        return onBoard(
                                                readWhole(configNow(), WholeRead.CONFIG), id);
                                    }
                                    final Touched.Ids asked = itemIds(held, id);
                                    final long began = saves.begin();
                                    final Snapshot fresh;
                                    try {
                                        fresh = merged(fetchWithChildren(held, asked), began);
                                        if (fresh != null) {
                                            forgetUnread(asked, began);
                                        }
                                    } finally {
                                        synchronized (fold) {
                                            if (inFlight != null) {
                                                pending.add(asked);
                                            }
                                        }
                                    }
                                    return onBoard(
                                            fresh != null
                                                    ? fresh
                                                    : readWhole(configNow(), WholeRead.ITEM),
                                            id);
                                })
                        .board());
    }

    /** The board read, once it is known to hold the item as one story or issue of its own. */
    private static Snapshot onBoard(final Snapshot read, final String id) {
        final Board board = read.board();
        if (board.story(id).isEmpty() && board.issue(id).isEmpty()) {
            throw new StoreException.NoSuchIssue(id);
        }
        return read;
    }

    /** The ids to read for an item: an issue alone, a story with every issue it holds. */
    private static Touched.Ids itemIds(final Snapshot held, final String id) {
        final ItemView item = held.items().get(id);
        if (item == null || held.board().story(id).isEmpty() && held.board().issue(id).isEmpty()) {
            // Archived, outside the project's repositories or an id two items share: no one item.
            throw new StoreException.NoSuchIssue(id);
        }
        final Set<String> issues = new LinkedHashSet<>();
        final Set<String> items = new LinkedHashSet<>();
        issues.add(item.issueId());
        items.add(item.itemId());
        held.board()
                .story(id)
                .ifPresent(
                        story -> {
                            for (final String issue : story.issues()) {
                                final ItemView child = held.items().get(issue);
                                if (child != null) {
                                    issues.add(child.issueId());
                                    items.add(child.itemId());
                                }
                            }
                        });
        return new Touched.Ids(issues, items, Set.of(), Set.of());
    }

    /** Why the board is read whole, named in the log so a read after the first can be explained. */
    private enum WholeRead {
        FIRST("no board is held yet"),
        CONFIG("the project's files changed"),
        UNTOLD("the change look gave no answer"),
        UNLISTED("the change check saw a change the item list does not show"),
        COPY_CUT("the copy's issues outside the project were not all read"),
        PROBED("the change check saw a change"),
        RELOAD("a read anew was asked for"),
        RESULT("a stage result names an issue the board does not hold"),
        WRITTEN("a write completed with no board held"),
        SAVED("a save was written that the board held may not show"),
        ITEM("an item read anew was read under other project files");

        private final String words;

        WholeRead(final String words) {
            this.words = words;
        }
    }

    /** Whether a board's lists of the issues outside the project were read in part. */
    private static boolean listsCutShort(final Snapshot board) {
        return board.board().faults().stream()
                .anyMatch(fault -> fault.startsWith(RepositoryIssues.CUT_SHORT));
    }

    private static long millis(final long from, final long to) {
        return (to - from) / 1_000_000L;
    }

    /**
     * Asks GitHub whether the project changed and reads it whole only when it did, unless GitHub's
     * rate limit is spent: then GitHub is not asked until its wait ends, and the board kept is
     * answered with a fault saying when.
     */
    @Override
    public Board poll() {
        // Never answered from what the saves hold, so a lock is seen at once.
        return CallHold.outside(this::polledOrLocked);
    }

    private Board polledOrLocked() {
        try {
            return polled();
        } catch (final StoreException.VaultLocked locked) {
            return lockedBoard(locked);
        } catch (final StoreException.CredentialRefused refused) {
            // Git runs Porelo's helper itself and tells a shut vault only as a refused login.
            final StoreException.VaultLocked locked = shut();
            if (locked == null) {
                throw refused;
            }
            return lockedBoard(locked);
        }
    }

    /**
     * The board held while the vault is locked, with its fault: the poll after the one that finds
     * it open again drops the fault, so the window is told by the board's change alone.
     */
    private Board lockedBoard(final StoreException.VaultLocked locked) {
        lockSeen(locked);
        final Snapshot current = snapshot;
        if (current != null) {
            return served(current.board());
        }
        final Snapshot copied = fromCopy();
        if (copied != null) {
            return served(copied.board());
        }
        throw locked;
    }

    /** Notes the vault locked, saying so once per lock, and drops what the saves hold. */
    private StoreException.VaultLocked lockSeen(final StoreException.VaultLocked locked) {
        // Each time, also when the vault was known locked: it may have been open in between.
        dropHeld();
        if (!vaultLocked) {
            LOG.info(
                    "The Porelo-Vault is locked; project {} serves the board last read",
                    config.own());
        }
        vaultLocked = true;
        return locked;
    }

    /** Drops every token and the project's files held, so the next save asks for them. */
    private void dropHeld() {
        tokens.locked();
        files.drop();
    }

    private URI forge() {
        return config.forge();
    }

    /**
     * Whether a failure came of the vault being locked, however Git or GitHub told it; a lock found
     * is noted, so the board served says it.
     */
    private boolean lockedBy(final @Nullable Throwable failure) {
        for (Throwable each = failure; each != null; each = each.getCause()) {
            final StoreException.@Nullable VaultLocked locked =
                    each instanceof StoreException.VaultLocked told
                            ? told
                            : each instanceof StoreException.CredentialRefused ? shut() : null;
            if (locked != null) {
                lockSeen(locked);
                return true;
            }
        }
        return false;
    }

    /**
     * The vault's refusal, when Porelo says it is shut; null for any other answer. Porelo is asked
     * past any token held, so a vault locked since is told as locked.
     */
    private StoreException.@Nullable VaultLocked shut() {
        try {
            tokens.fresh(config.forge());
            return null;
        } catch (final StoreException.VaultLocked locked) {
            return locked;
        } catch (final RuntimeException other) {
            return null;
        }
    }

    private Board polled() {
        final Pace pace = parts.probe().pace();
        if (pace.hold() == null) {
            try {
                final Board read = readAlone(this::pollBesideSaves).board();
                if (vaultLocked) {
                    LOG.info("The Porelo-Vault is open again; project {} is read", config.own());
                }
                vaultLocked = false;
                return served(read);
            } catch (final StoreException.Unreachable e) {
                // A rate limit this poll found spent serves the board kept, as the polls after it.
                if (pace.hold() == null) {
                    throw e;
                }
            }
        }
        final Snapshot current = snapshot;
        if (current == null) {
            throw new StoreException.Unreachable(
                    config.own(), Objects.requireNonNullElse(pace.hold(), "GitHub asked to wait"));
        }
        return served(current.board());
    }

    /** Asks GitHub as often as a project whose changes are probed, as its pace allows. */
    /** A whole read of a large board takes minutes, longer than the window waits for a reload. */
    @Override
    public boolean reloadsAlone() {
        return true;
    }

    /** The board held, never read for it, so a reload before the first board does not wait. */
    @Override
    public java.util.Optional<org.fuin.porelo.planner.store.Revision> held() {
        final Snapshot current = snapshot;
        return current != null
                ? java.util.Optional.of(current.board().revision())
                : java.util.Optional.empty();
    }

    /**
     * When the board given was last read whole from GitHub, its copy's time while it is taken from
     * that; empty once the store holds a board of another revision.
     */
    @Override
    public java.util.Optional<Instant> boardReadAt(final Board board) {
        final ReadTime read = readAt;
        return read != null && read.revision().equals(board.revision())
                ? java.util.Optional.of(read.at())
                : java.util.Optional.empty();
    }

    /**
     * The probe's pace; while the vault is locked a third of the probe's interval, unless GitHub
     * asked for a longer wait, so an unlock is read within the interval, the read of the project's
     * files and of GitHub included.
     */
    @Override
    public Duration pollDelay(final Duration fetched, final Duration probed) {
        final Duration paced = parts.probe().pace().delay(probed);
        return vaultLocked && paced.compareTo(probed) <= 0 ? probed.dividedBy(3) : paced;
    }

    @Override
    public Board save(final Revision revision, final Writes writes) {
        return served(
                writing(
                                () -> {
                                    parts.writer().save(current(), revision, writes);
                                    return readAfterWriting();
                                })
                        .board());
    }

    /** Writes the topic labels of an issue or a story and keeps every other label it carries. */
    @Override
    public boolean setsLabels() {
        return true;
    }

    /** Whether an issue's requested state is written during its creation. */
    @Override
    public boolean createsInState() {
        return true;
    }

    /** Whether a move's reason is kept: as a comment on each item it closes. */
    @Override
    public boolean keepsReasons() {
        return true;
    }

    @Override
    public Map<String, List<Wait>> waitsNow(final java.util.Collection<String> issues) {
        return CallHold.noting(() -> waitsRead(issues));
    }

    private Map<String, List<Wait>> waitsRead(final java.util.Collection<String> issues) {
        final Snapshot held = current();
        final Map<String, ItemView> named = new LinkedHashMap<>();
        for (final String id : issues) {
            final ItemView item = held.items().get(id);
            if (item != null && held.board().issue(id).isPresent()) {
                named.put(id, item);
            }
        }
        final BoardReader.StartRead read;
        try {
            read =
                    parts.reader()
                            .waitsOf(
                                    configNow(),
                                    held,
                                    named.values().stream()
                                            .map(ItemView::issueId)
                                            .collect(java.util.stream.Collectors.toSet()));
        } catch (final RuntimeException e) {
            throw refused(e);
        }
        final Map<String, String> boardIds = new LinkedHashMap<>();
        held.items().forEach((id, item) -> boardIds.put(item.issueId(), id));
        final java.net.URI forge = held.config().forge();
        final Map<String, List<Wait>> waits = new LinkedHashMap<>();
        for (final Map.Entry<String, ItemView> each : named.entrySet()) {
            final ItemView item = each.getValue();
            final List<Wait> fresh = new ArrayList<>();
            final List<org.fuin.porelo.forge.github.GitHubGraphQl.IssueRef> now =
                    read.blockers().get(item.issueId());
            // A wait the board holds that the read named none for, such as one not readable, stays.
            final List<Wait> carried =
                    held.board().issue(each.getKey()).orElseThrow().waitsOn().stream()
                            .filter(wait -> wait.reference() == null)
                            .toList();
            if (read.unread().contains(item.issueId()) && carried.isEmpty()) {
                // Its blockers could not be read whole, so it is not known free; a wait not
                // readable carried over says so already.
                fresh.add(Wait.unreadable());
            }
            if (now == null) {
                for (final String blocker : item.blockedByIds()) {
                    if (held.waits().containsKey(blocker)) {
                        fresh.add(IssueMapping.wait(item, blocker, read.waits(), forge));
                    }
                }
            } else {
                for (final org.fuin.porelo.forge.github.GitHubGraphQl.IssueRef ref : now) {
                    final String boardId = boardIds.get(ref.id());
                    final org.fuin.porelo.planner.store.Issue blocking =
                            boardId == null ? null : held.board().issue(boardId).orElse(null);
                    if (blocking == null) {
                        fresh.add(IssueMapping.wait(item, ref.id(), read.waits(), forge));
                    } else if (!item.blockedByIds().contains(ref.id())) {
                        // A blocker of the board added since the board was read, judged by it.
                        fresh.add(
                                IssueMapping.wait(
                                        item,
                                        ref.id(),
                                        Map.of(
                                                ref.id(),
                                                new Waited(
                                                        ref.repository(),
                                                        ref.number(),
                                                        held.board()
                                                                .workflow()
                                                                .closed()
                                                                .contains(blocking.state()))),
                                        forge));
                    }
                }
            }
            fresh.addAll(carried);
            waits.put(each.getKey(), fresh);
        }
        return waits;
    }

    @Override
    public NewIssue.Added createIssue(final Revision revision, final NewIssue issue) {
        final String[] id = new String[1];
        final Snapshot after =
                writing(
                        () -> {
                            id[0] = parts.writer().createIssue(current(), revision, issue);
                            return readAfterMaking(List.of(id[0]));
                        });
        return new NewIssue.Added(Objects.requireNonNull(id[0]), served(after.board()));
    }

    @Override
    public NewIdea.Added createIdea(final Revision revision, final NewIdea idea) {
        final BoardWriter.IdeaIds[] ids = new BoardWriter.IdeaIds[1];
        final Snapshot after =
                writing(
                        () -> {
                            ids[0] = parts.writer().createIdea(current(), revision, idea);
                            final List<String> made = new ArrayList<>();
                            made.add(ids[0].story());
                            made.addAll(ids[0].issues());
                            return readAfterMaking(made);
                        });
        final BoardWriter.IdeaIds saved = Objects.requireNonNull(ids[0]);
        return new NewIdea.Added(saved.story(), saved.issues(), served(after.board()));
    }

    @Override
    public boolean addsUnlistedIssues() {
        return true;
    }

    /**
     * Adds the issue under the save's lock, where the writer checks the revision and the offer
     * again, then reads the board after it as after a made issue.
     */
    @Override
    public Board addUnlistedIssue(final Revision revision, final String issue) {
        final Snapshot after =
                writing(
                        () -> {
                            try {
                                parts.writer().addUnlistedIssue(current(), revision, issue);
                            } catch (final StoreException.NoSuchIssue gone) {
                                // The tracker no longer gives the issue: the board held still
                                // offers it, so only a whole read shows the offer as it is.
                                drop();
                                throw gone;
                            }
                            return readAfterMaking(List.of(issue));
                        });
        return served(after.board());
    }

    @Override
    public boolean makesStoriesFromIssues() {
        return true;
    }

    @Override
    public NewIdea.Added createStoryFromIssues(
            final Revision revision, final StoryFromIssues story) {
        final BoardWriter.IdeaIds[] ids = new BoardWriter.IdeaIds[1];
        final Snapshot after =
                writing(
                        () -> {
                            ids[0] =
                                    parts.writer()
                                            .createStoryFromIssues(current(), revision, story);
                            return readAfterMaking(List.of(ids[0].story()));
                        });
        final BoardWriter.IdeaIds saved = Objects.requireNonNull(ids[0]);
        return new NewIdea.Added(saved.story(), saved.issues(), served(after.board()));
    }

    @Override
    public Board setFields(final Revision revision, final String issue, final Fields fields) {
        return edited(snapshot -> parts.writer().setFields(snapshot, revision, issue, fields));
    }

    @Override
    public Board setStoryIssues(
            final Revision revision, final String story, final List<String> issues) {
        return edited(snapshot -> parts.writer().setStoryIssues(snapshot, revision, story, issues));
    }

    @Override
    public Board setBlockedBy(
            final Revision revision, final String issue, final List<String> blockedBy) {
        return edited(
                snapshot -> parts.writer().setBlockedBy(snapshot, revision, issue, blockedBy));
    }

    @Override
    public Board setText(final Revision revision, final String id, final TextEdit edit) {
        return edited(snapshot -> parts.writer().setText(snapshot, revision, id, edit));
    }

    @Override
    public Board save(final Basis basis, final Writes writes, final Recheck recheck) {
        return served(
                writing(
                                () -> {
                                    final Snapshot held = current();
                                    // The reasons' comments are read before the targets, so the
                                    // targets' read is the last one before the first write.
                                    final Map<String, Boolean> reasons =
                                            parts.writer().reasonsStanding(held, writes);
                                    final BoardWriter.ReadBefore rechecked =
                                            readBefore(held, recheck, targets(held, writes));
                                    final boolean inCall = callReads.isBound();
                                    final BoardWriter.ReadBefore read =
                                            (inCall
                                                            ? beforeWriting(held, basis, writes)
                                                            : rechecked)
                                                    .withReasons(reasons);
                                    CallTimes.phase(
                                            "write",
                                            () -> {
                                                parts.writer().save(held, basis, writes, read);
                                                return held;
                                            });
                                    return inCall ? held : readAfterWriting();
                                })
                        .board());
    }

    /**
     * Judges a group beside the saves, as a save does: one read afresh of what every command's rule
     * needs, every rule run on it; each item a command was judged on is kept as it stands, for a
     * merge should it move before the command is written.
     */
    @Override
    public void judge(final CommandGroup group) {
        apart(
                apart.readLock(),
                () -> {
                    readWholeIfUnseen();
                    final Snapshot held = current();
                    group.commands().forEach(command -> judgedViews.remember(held, command));
                    readBefore(held, CommandWrites.union(group), Set.of());
                    return held;
                });
    }

    /**
     * Writes a window's write alone, as a save writes: its target is read again inside the write
     * and checked on that read right before it, never on the group's judgment; nothing is read
     * after it, and what it touched is told to a read under way. Any other command is written with
     * its own call.
     */
    @Override
    public Written writeAlone(final Command command) {
        if (command instanceof Command.SetBlockers set) {
            return blockersAlone(set);
        }
        if (!(command instanceof Command.Write write)) {
            return PlanningStore.super.writeAlone(command);
        }
        final java.util.concurrent.atomic.AtomicReference<Written> result =
                new java.util.concurrent.atomic.AtomicReference<>();
        writing(
                () -> {
                    result.set(writtenAlone(write));
                    return current();
                });
        return java.util.Objects.requireNonNull(result.get());
    }

    /**
     * Writes an issue's blockers with the store's own call for them. A group's moves written before
     * leave the issue at a version its command was not judged on, which no board answered; the
     * refusal is then merged as a move's is, on the issue as it stands, so the link is removed when
     * nothing but another place changed since, and refused when the blockers changed.
     */
    private Written blockersAlone(final Command.SetBlockers set) {
        try {
            return PlanningStore.super.writeAlone(set);
        } catch (final StoreException.Changed moved) {
            final java.util.concurrent.atomic.AtomicReference<Written> result =
                    new java.util.concurrent.atomic.AtomicReference<>();
            writing(
                    () -> {
                        result.set(mergedBlockers(set, current()));
                        return current();
                    });
            return java.util.Objects.requireNonNull(result.get());
        }
    }

    /**
     * Blockers whose issue moved: written on the issue as it stands when its blockers read whole
     * stand as they were judged, whatever else changed; a conflict when they changed, are not shown
     * whole, or the issue as judged is not kept. The write is checked again right before it.
     */
    private Written mergedBlockers(final Command.SetBlockers set, final Snapshot held) {
        final ItemView before = held.items().get(set.issue());
        if (before == null) {
            return new Written.Conflict(List.of(Place.Kind.ITEM.name()));
        }
        final Snapshot fresh =
                parts.reader()
                        .reread(
                                configNow(),
                                held,
                                new Touched.Ids(
                                        Set.of(before.issueId()), Set.of(), Set.of(), Set.of()));
        final ItemView now = fresh.items().get(set.issue());
        final ItemView judged = judgedViews.judged(set.issue(), set.basis().of(set.issue()));
        if (now == null || judged == null) {
            return new Written.Conflict(List.of(Place.Kind.ITEM.name()));
        }
        final MergeTargets targets =
                new MergeTargets(
                        set.issue(),
                        false,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        Map.of(),
                        Set.of(),
                        Set.of(Place.BLOCKERS));
        if (CommandMerge.merge(targets, judged, now, false, fresh.config().workflow())
                instanceof CommandMerge.Conflict conflict) {
            return new Written.Conflict(CommandWrites.names(conflict.places()));
        }
        parts.writer()
                .setBlockedBy(
                        fresh,
                        Basis.none().with(set.issue(), ItemVersions.of(now)),
                        set.issue(),
                        set.blockedBy());
        return new Written.Done(null, null);
    }

    /**
     * Writes a group's window writes as one save: every target read in one query per hundred and
     * checked on its own command's version before the first write, the field values in batches, and
     * each open or close in its own call. A refusal given before anything was written, such as one
     * target moved, writes each command alone instead, so a moved target is merged or refused for
     * the owner account by itself and the commands before it still stand. A failure after a write
     * began concerns every command, each of which may then stand.
     */
    @Override
    public WrittenTogether writeTogether(final List<Command.Write> commands) {
        if (commands.size() < 2) {
            return PlanningStore.super.writeTogether(commands);
        }
        Basis basis = Basis.none();
        final List<Writes> writes = new ArrayList<>();
        for (final Command.Write write : commands) {
            final Version version = write.basis().of(write.target());
            if (version != null) {
                // Each target is judged on its own command's version alone.
                basis = basis.with(write.target(), version);
            }
            writes.add(write.writes());
        }
        final Basis judged = basis;
        final Writes all = joined(writes);
        try {
            writing(
                    () -> {
                        final Snapshot held = current();
                        parts.writer().save(held, judged, all, beforeWriting(held, judged, all));
                        return held;
                    });
        } catch (final StoreException.Busy busy) {
            return new WrittenTogether(List.of(), busy, 1);
        } catch (final RuntimeException failed) {
            if (StoreException.refusedBeforeWriting(failed)) {
                // Nothing stands: each alone, so a moved one is merged or refused by itself.
                return PlanningStore.super.writeTogether(commands);
            }
            return new WrittenTogether(List.of(), failed, commands.size());
        }
        return WrittenTogether.answered(
                commands.stream().<Written>map(write -> new Written.Done(null, null)).toList());
    }

    /**
     * Writes a group's blockers as one save: every rule run on one read of what it needs, every
     * issue read in one query and checked on its own command's version, then one call per link. A
     * refusal given before anything was written writes each command alone instead. A failure after
     * a write began concerns every command, each of which may then stand.
     */
    @Override
    public WrittenTogether blockTogether(final List<Command.SetBlockers> commands) {
        if (commands.size() < 2) {
            return blockEach(commands);
        }
        Basis basis = Basis.none();
        final Map<String, List<String>> blockers = new LinkedHashMap<>();
        for (final Command.SetBlockers set : commands) {
            final Version version = set.basis().of(set.issue());
            if (version != null) {
                basis = basis.with(set.issue(), version);
            }
            blockers.put(set.issue(), set.blockedBy());
        }
        final Basis judged = basis;
        final Recheck rules =
                CommandWrites.union(new CommandGroup("blockers", List.copyOf(commands)));
        final boolean[] ruled = new boolean[1];
        try {
            writing(
                    () -> {
                        final Snapshot held = rechecked(rules);
                        ruled[0] = true;
                        parts.writer().setBlockedBy(held, judged, blockers);
                        return held;
                    });
        } catch (final StoreException.Busy busy) {
            return new WrittenTogether(List.of(), busy, 1);
        } catch (final RuntimeException failed) {
            if (unwritten(failed, ruled[0])) {
                return failed instanceof StoreException.Unreachable
                        ? new WrittenTogether(List.of(), failed, 0)
                        : blockEach(commands);
            }
            return new WrittenTogether(List.of(), failed, commands.size());
        }
        return WrittenTogether.answered(
                commands.stream().<Written>map(set -> new Written.Done(null, null)).toList());
    }

    /** Writes each command alone, up to the first refused or failed. */
    private WrittenTogether blockEach(final List<Command.SetBlockers> commands) {
        final List<Written> written = new ArrayList<>();
        for (final Command.SetBlockers set : commands) {
            final boolean[] ruled = new boolean[1];
            final Recheck rules = set.recheck();
            final Command.SetBlockers told =
                    new Command.SetBlockers(
                            set.id(),
                            set.issue(),
                            set.blockedBy(),
                            set.basis(),
                            new Recheck(
                                    rules.needs(),
                                    rules.from(),
                                    found -> {
                                        rules.rule().accept(found);
                                        ruled[0] = true;
                                    }));
            final Written one;
            try {
                one = writeAlone(told);
            } catch (final RuntimeException failed) {
                return new WrittenTogether(written, failed, unwritten(failed, ruled[0]) ? 0 : 1);
            }
            written.add(one);
            if (one instanceof Written.Conflict) {
                break;
            }
        }
        return WrittenTogether.answered(written);
    }

    /**
     * Whether blockers that failed wrote nothing: refused before writing, by a rule run before the
     * write, or for an issue the write's plan does not find.
     */
    private static boolean unwritten(final RuntimeException failed, final boolean ruled) {
        return !ruled
                || StoreException.refusedBeforeWriting(failed)
                || failed instanceof StoreException.NoSuchIssue;
    }

    /** The writes of several targets as one, each map in the commands' order. */
    private static Writes joined(final List<Writes> each) {
        final Map<String, String> issues = new LinkedHashMap<>();
        final Map<String, String> stories = new LinkedHashMap<>();
        final Map<String, Worker> workers = new LinkedHashMap<>();
        final Map<String, String> priorities = new LinkedHashMap<>();
        final Map<String, Writes.Reason> issueReasons = new LinkedHashMap<>();
        final Map<String, Writes.Reason> storyReasons = new LinkedHashMap<>();
        for (final Writes part : each) {
            issues.putAll(part.issues());
            stories.putAll(part.stories());
            workers.putAll(part.workers());
            priorities.putAll(part.priorities());
            issueReasons.putAll(part.issueReasons());
            storyReasons.putAll(part.storyReasons());
        }
        return new Writes(issues, stories, workers, priorities, issueReasons, storyReasons);
    }

    /**
     * Reads the items a group wrote again, once, after its last write, by the items' own ids, so no
     * save between the group's writes and this read narrows it.
     */
    @Override
    public Board readAfter(final Set<String> written) {
        final Board read =
                served(
                        writing(
                                        () -> {
                                            touched.add(writtenIds(written));
                                            if (callReads.isBound()) {
                                                touched.add(callReads.get().unread());
                                            }
                                            return readAfterWriting();
                                        })
                                .board());
        if (callReads.isBound()) {
            callReads.get().readAgain();
        }
        return read;
    }

    /**
     * Runs the call with one read of its items for all its saves; what they wrote that the call did
     * not read again is named unread, so the next save or look reads it.
     */
    @Override
    public <T extends @Nullable Object> T together(
            final java.util.function.Function<Reads, T> call) {
        final CallReads reads = new CallReads(parts.nanos());
        return ScopedValue.where(callReads, reads)
                .call(
                        () -> {
                            // The call's reads and saves share one token and one read of the files.
                            final CallHold hold = CallHold.open(parts.nanos());
                            try {
                                return call.apply(ids -> readInCall(reads, ids));
                            } finally {
                                try {
                                    if (hold != null) {
                                        hold.close();
                                    }
                                } finally {
                                    leave(reads);
                                }
                            }
                        });
    }

    private void readInCall(final CallReads reads, final Set<String> ids) {
        final CallHold hold = CallHold.open(parts.nanos());
        try {
            apart(
                    apart.readLock(),
                    () -> {
                        readWholeIfUnseen();
                        final Snapshot held = current();
                        CallTimes.phase(
                                "recheck",
                                () -> {
                                    reads.read(held, writtenIds(ids).issues(), this::rereadNow);
                                    return held;
                                });
                        return held;
                    });
        } finally {
            if (hold != null) {
                hold.close();
            }
        }
    }

    private void leave(final CallReads reads) {
        final Touched.Ids left = reads.unread();
        if (left.none()) {
            return;
        }
        synchronized (holding) {
            if (snapshot != null) {
                unread = joined(unread, left);
                unreadFailed = saves.begin();
            }
        }
    }

    private Snapshot rereadNow(final Snapshot base, final Touched.Ids ids) {
        return parts.reader().reread(configNow(), base, ids);
    }

    private Snapshot rereadInCall(final Snapshot base, final Touched.Ids ids) {
        return callReads.isBound()
                ? callReads.get().reread(base, ids, this::rereadNow)
                : rereadNow(base, ids);
    }

    /** What the call read of a save's items already, nothing outside such a call. */
    private BoardWriter.ReadBefore beforeWriting(
            final Snapshot held, final Basis basis, final Writes writes) {
        final BoardWriter.ReadBefore read = before(held, basis, targets(writes));
        if (callReads.isBound()) {
            writes.workers()
                    .keySet()
                    .forEach(
                            id ->
                                    callReads
                                            .get()
                                            .writes(held, id, CallReads.FIELD + FieldNames.WORKER));
            writes.priorities()
                    .keySet()
                    .forEach(
                            id ->
                                    callReads
                                            .get()
                                            .writes(
                                                    held,
                                                    id,
                                                    CallReads.FIELD + FieldNames.PRIORITY));
        }
        return read;
    }

    private BoardWriter.ReadBefore beforeFields(
            final Snapshot held, final Basis basis, final String issue, final Fields fields) {
        final BoardWriter.ReadBefore read = before(held, basis, Set.of(issue));
        if (callReads.isBound()) {
            for (final Fields.Field field : fields.named()) {
                final String name =
                        switch (field) {
                            case SIZE -> FieldNames.SIZE;
                            case ESTIMATE -> FieldNames.ESTIMATE;
                            case PRIORITY -> FieldNames.PRIORITY;
                            case RANK -> FieldNames.RANK;
                        };
                callReads.get().writes(held, issue, CallReads.FIELD + name);
            }
        }
        return read;
    }

    private BoardWriter.ReadBefore beforeBlockers(
            final Snapshot held, final Basis basis, final String issue) {
        final BoardWriter.ReadBefore read = before(held, basis, Set.of(issue));
        if (callReads.isBound()) {
            callReads.get().writes(held, issue, CallReads.BLOCKERS);
        }
        return read;
    }

    /** A story's list changes each issue that joins or leaves and the story an issue comes from. */
    private BoardWriter.ReadBefore beforeStory(
            final Snapshot held, final Basis basis, final String story, final List<String> issues) {
        final Set<String> holders = new LinkedHashSet<>(Set.of(story));
        final Set<String> moved = new LinkedHashSet<>();
        for (final org.fuin.porelo.planner.store.Story each : held.board().stories()) {
            if (each.id().equals(story)) {
                each.issues().stream().filter(id -> !issues.contains(id)).forEach(moved::add);
            } else if (each.issues().stream().anyMatch(issues::contains)) {
                holders.add(each.id());
            }
        }
        final List<String> had =
                held.board()
                        .story(story)
                        .map(org.fuin.porelo.planner.store.Story::issues)
                        .orElse(List.of());
        issues.stream().filter(id -> !had.contains(id)).forEach(moved::add);
        final Set<String> targets = new LinkedHashSet<>(holders);
        targets.addAll(moved);
        final BoardWriter.ReadBefore read = before(held, basis, targets);
        if (callReads.isBound()) {
            holders.forEach(id -> callReads.get().writes(held, id, CallReads.SUB_ISSUES));
            moved.forEach(id -> callReads.get().writes(held, id, CallReads.PARENT));
        }
        return read;
    }

    private BoardWriter.ReadBefore before(
            final Snapshot held, final Basis basis, final Set<String> targets) {
        return callReads.isBound()
                ? callReads.get().before(held, basis, targets, this::rereadNow)
                : BoardWriter.ReadBefore.none(held);
    }

    /** Judged on the text held: an edit that cannot be told is left to its write. */
    @Override
    public boolean textChanges(final String id, final TextEdit edit) {
        final Snapshot held = snapshot;
        final ItemView item = held == null ? null : held.items().get(id);
        if (item == null || edit.labels() != null) {
            return true;
        }
        final String title = edit.title();
        try {
            return title != null && !title.strip().equals(item.title())
                    || !BodySections.edited(id, item.body(), edit).equals(item.body());
        } catch (final RuntimeException refused) {
            return true;
        }
    }

    private Touched.Ids writtenIds(final Set<String> written) {
        final Snapshot held = current();
        final Set<String> issues = new LinkedHashSet<>();
        final Set<String> items = new LinkedHashSet<>();
        for (final String id : written) {
            final ItemView item = held.items().get(id);
            if (item != null) {
                issues.add(item.issueId());
                items.add(item.itemId());
            }
        }
        return new Touched.Ids(issues, items, Set.of(), Set.of());
    }

    private Written writtenAlone(final Command.Write write) {
        final Snapshot held = current();
        try {
            parts.writer()
                    .save(
                            held,
                            write.basis(),
                            write.writes(),
                            beforeWriting(held, write.basis(), write.writes()));
            return new Written.Done(null, null);
        } catch (final StoreException.Changed moved) {
            return mergedAlone(write, held);
        }
    }

    /** A write whose target moved: done, merged onto the target as it stands, or a conflict. */
    private Written mergedAlone(final Command.Write write, final Snapshot held) {
        final ItemView before = held.items().get(write.target());
        if (before == null) {
            return new Written.Conflict(List.of(Place.Kind.ITEM.name()));
        }
        final Snapshot fresh =
                parts.reader()
                        .reread(
                                configNow(),
                                held,
                                new Touched.Ids(
                                        Set.of(before.issueId()), Set.of(), Set.of(), Set.of()));
        final ItemView now = fresh.items().get(write.target());
        if (now == null) {
            return new Written.Conflict(List.of(Place.Kind.ITEM.name()));
        }
        return switch (CommandWrites.decide(
                write,
                judgedViews.judged(write.target(), write.basis().of(write.target())),
                now,
                fresh.board(),
                fresh.config().workflow())) {
            case CommandWrites.Done done -> new Written.Done(null, null);
            case CommandWrites.Conflict conflict -> new Written.Conflict(conflict.places());
            case CommandWrites.Rebased rebased -> {
                parts.writer()
                        .save(
                                fresh,
                                rebased.basis(),
                                rebased.writes(),
                                BoardWriter.ReadBefore.none(fresh));
                yield new Written.Done(null, null);
            }
        };
    }

    @Override
    public NewIssue.Added createIssue(
            final Basis basis, final NewIssue issue, final Recheck recheck) {
        final String[] id = new String[1];
        final Snapshot after =
                writing(
                        () -> {
                            final Snapshot now = rechecked(recheck);
                            id[0] = parts.writer().createIssue(now, basis, issue);
                            return readAfterMaking(List.of(id[0]));
                        });
        return new NewIssue.Added(Objects.requireNonNull(id[0]), served(after.board()));
    }

    @Override
    public NewIdea.Added createIdea(final Basis basis, final NewIdea idea, final Recheck recheck) {
        final BoardWriter.IdeaIds[] ids = new BoardWriter.IdeaIds[1];
        final Snapshot after =
                writing(
                        () -> {
                            final Snapshot now = rechecked(recheck);
                            ids[0] = parts.writer().createIdea(now, basis, idea);
                            final List<String> made = new ArrayList<>();
                            made.add(ids[0].story());
                            made.addAll(ids[0].issues());
                            return readAfterMaking(made);
                        });
        final BoardWriter.IdeaIds saved = Objects.requireNonNull(ids[0]);
        return new NewIdea.Added(saved.story(), saved.issues(), served(after.board()));
    }

    @Override
    public Board addUnlistedIssue(final Basis basis, final String issue, final Recheck recheck) {
        final Snapshot after =
                writing(
                        () -> {
                            final Snapshot now = rechecked(recheck);
                            try {
                                parts.writer().addUnlistedIssue(now, basis, issue);
                            } catch (final StoreException.NoSuchIssue gone) {
                                // The tracker no longer gives the issue: the board held still
                                // offers it, so only a whole read shows the offer as it is.
                                drop();
                                throw gone;
                            }
                            return readAfterMaking(List.of(issue));
                        });
        return served(after.board());
    }

    @Override
    public NewIdea.Added createStoryFromIssues(
            final Basis basis, final StoryFromIssues story, final Recheck recheck) {
        final BoardWriter.IdeaIds[] ids = new BoardWriter.IdeaIds[1];
        final Snapshot after =
                writing(
                        () -> {
                            final Snapshot now = rechecked(recheck);
                            ids[0] = parts.writer().createStoryFromIssues(now, basis, story);
                            return readAfterMaking(List.of(ids[0].story()));
                        });
        final BoardWriter.IdeaIds saved = Objects.requireNonNull(ids[0]);
        return new NewIdea.Added(saved.story(), saved.issues(), served(after.board()));
    }

    @Override
    public Board setFields(
            final Basis basis, final String issue, final Fields fields, final Recheck recheck) {
        return edited(
                recheck,
                snapshot ->
                        parts.writer()
                                .setFields(
                                        snapshot,
                                        basis,
                                        issue,
                                        fields,
                                        beforeFields(snapshot, basis, issue, fields)));
    }

    @Override
    public Board setStoryIssues(
            final Basis basis,
            final String story,
            final List<String> issues,
            final Recheck recheck) {
        return edited(
                recheck,
                snapshot ->
                        parts.writer()
                                .setStoryIssues(
                                        snapshot,
                                        basis,
                                        story,
                                        issues,
                                        beforeStory(snapshot, basis, story, issues)));
    }

    @Override
    public Board setBlockedBy(
            final Basis basis,
            final String issue,
            final List<String> blockedBy,
            final Recheck recheck) {
        return edited(
                recheck,
                snapshot ->
                        parts.writer()
                                .setBlockedBy(
                                        snapshot,
                                        basis,
                                        issue,
                                        blockedBy,
                                        beforeBlockers(snapshot, basis, issue)));
    }

    @Override
    public Board setText(
            final Basis basis, final String id, final TextEdit edit, final Recheck recheck) {
        return edited(
                recheck,
                snapshot -> {
                    if (callReads.isBound()) {
                        callReads
                                .get()
                                .writes(
                                        snapshot,
                                        id,
                                        CallReads.TITLE,
                                        CallReads.BODY,
                                        CallReads.LABELS);
                    }
                    return parts.writer().setText(snapshot, basis, id, edit);
                });
    }

    /** Runs an edit after its rules; the board is read again only when the edit wrote anything. */
    private Board edited(final Recheck recheck, final Predicate<Snapshot> edit) {
        return served(
                writing(
                                () -> {
                                    final Snapshot now = rechecked(recheck);
                                    final boolean wrote =
                                            CallTimes.phase("write", () -> edit.test(now));
                                    return wrote && !callReads.isBound() ? readAfterWriting() : now;
                                })
                        .board());
    }

    /**
     * Runs a write's rules, within the save, on the dependencies they need read afresh from GitHub,
     * and answers the board held, which the write is planned on; a rule that refuses ends the write
     * before anything is written.
     */
    private Snapshot rechecked(final Recheck recheck) {
        final Snapshot now = current();
        readBefore(now, recheck, Set.of());
        return now;
    }

    /**
     * Runs the recheck on what it reads afresh, reading the write's targets in its first read, and
     * answers what it read for the write to judge them by.
     */
    private BoardWriter.ReadBefore readBefore(
            final Snapshot now, final Recheck recheck, final Set<String> targets) {
        return CallTimes.phase(
                "recheck",
                () -> {
                    final FreshDependencies fresh =
                            new FreshDependencies(
                                    now, recheck, this::rereadInCall, parts.writer(), targets);
                    recheck.rule().accept(fresh);
                    return fresh.readBefore();
                });
    }

    /** The ids of the items a save writes. */
    private static Set<String> targets(final Writes writes) {
        final Set<String> ids = new LinkedHashSet<>();
        ids.addAll(writes.issues().keySet());
        ids.addAll(writes.workers().keySet());
        ids.addAll(writes.stories().keySet());
        ids.addAll(writes.priorities().keySet());
        ids.addAll(writes.issueReasons().keySet());
        ids.addAll(writes.storyReasons().keySet());
        return ids;
    }

    /** The node ids of the items a save writes, as the snapshot holds them. */
    private static Set<String> targets(final Snapshot now, final Writes writes) {
        final Set<String> nodes = new LinkedHashSet<>();
        for (final String id : targets(writes)) {
            final ItemView item = now.items().get(id);
            if (item != null) {
                nodes.add(item.issueId());
            }
        }
        return nodes;
    }

    /**
     * Writes a comment beside every other save; the board shows no comment, so it is not read again
     * and the board kept stays.
     */
    @Override
    public void comment(final String issue, final String text) {
        writing(
                () -> {
                    final Snapshot now = current();
                    parts.writer().comment(now, issue, text);
                    return now;
                });
    }

    /**
     * Writes one comment on each item a task's save changed, naming the task and what changed, with
     * the comment call and beside the saves as {@link #comment} writes; the board shows no comment,
     * so the board kept stays. A comment that fails is logged and the next item's is written: the
     * save stands either way.
     */
    @Override
    public void recordCaller(
            final String caller,
            final Map<String, String> from,
            final List<Command> written,
            final Map<String, CommandOutcome.Created> created) {
        final Map<String, String> texts;
        try {
            texts = CallerRecord.texts(caller, from, written, created);
        } catch (final RuntimeException failed) {
            LOG.warn(
                    "The comments naming the task were not made: {}",
                    failed.getClass().getSimpleName());
            return;
        }
        for (final Map.Entry<String, String> text : texts.entrySet()) {
            try {
                writing(
                        () -> {
                            final Snapshot now = current();
                            parts.writer().record(now, text.getKey(), text.getValue());
                            return now;
                        });
            } catch (final RuntimeException failed) {
                // The kind alone, as every failure here: a forge's words may carry what no log
                // may hold. The item's id is checked and safe to name.
                LOG.warn(
                        "The comment naming the task on {} was not written: {}",
                        text.getKey(),
                        failed.getClass().getSimpleName());
            }
        }
    }

    /** Runs an edit; the board is read again only when the edit wrote anything. */
    private Board edited(final Predicate<Snapshot> edit) {
        return served(
                writing(
                                () -> {
                                    final Snapshot now = current();
                                    return edit.test(now) ? readAfterWriting() : now;
                                })
                        .board());
    }

    @Override
    public Board saveResult(final StageResult result) {
        // A run hands its result to the store itself, past the runner's claim on the issues, so
        // no other save writes beside it.
        return served(
                writing(
                                apart.writeLock(),
                                () -> {
                                    // A stage runs for minutes, so its issues are read as they
                                    // stand now before the result is written into them.
                                    final Snapshot now =
                                            CallTimes.phase(
                                                    "recheck", () -> withResultsIssues(result));
                                    for (final String id : result.ids()) {
                                        now.board()
                                                .issue(id)
                                                .orElseThrow(
                                                        () -> new StoreException.NoSuchIssue(id));
                                    }
                                    final StageEntry stage =
                                            result.ids().size() == 1
                                                    ? parts.metrics()
                                                            .stage(result.ids().getFirst(), result)
                                                            .orElse(null)
                                                    : null;
                                    CallTimes.phase(
                                            "write",
                                            () -> {
                                                parts.writer().saveResult(now, result, stage);
                                                return now;
                                            });
                                    return readAfterWriting();
                                })
                        .board());
    }

    @Override
    public @Nullable String storyState(final List<String> issueStates) {
        return parts.storyStates().storyState(issueStates);
    }

    @Override
    public TextFormat textFormat() {
        return TextFormat.MARKDOWN;
    }

    @Override
    public void retire() {
        retired = true;
        refresh.close();
        files.close();
        tokens.dropped();
        // The store's own read is of the project as it was given, which no caller waits for now.
        synchronized (loads) {
            final Thread reading = loader;
            if (reading != null) {
                reading.interrupt();
            }
        }
        // The next start shows the last board held, not one a write still waiting would replace.
        copyWriter.finish();
    }

    @Override
    public java.util.Optional<ReadProgress> reading() {
        // A whole read, a Reload's among them, wins over a look running beside it.
        final java.util.Optional<ReadProgress> whole = parts.reader().progress();
        if (whole.isPresent()) {
            return whole;
        }
        final ReadProgress done = finishing;
        if (done != null) {
            return java.util.Optional.of(done);
        }
        final java.time.Instant asked = reloadAskedAt;
        if (asked != null) {
            // A Reload asked for waits behind a look the planner's own poll runs: told as the
            // whole read it is, before it reads anything.
            return java.util.Optional.of(new ReadProgress(asked, 0, null, null, "GitHub"));
        }
        final ReadProgress look = looking;
        return look == null ? java.util.Optional.empty() : java.util.Optional.of(look);
    }

    @Override
    public void reloadAsked() {
        synchronized (reloads) {
            if (reloadsAsked++ == 0) {
                reloadAskedAt = java.time.Instant.now();
            }
        }
    }

    @Override
    public void reloadEnded() {
        synchronized (reloads) {
            if (reloadsAsked > 0 && --reloadsAsked == 0) {
                reloadAskedAt = null;
            }
        }
    }

    /**
     * A poll: asks whether the project changed and reads it whole only when it did, beside the
     * saves, never holding them for the whole read.
     */
    private Snapshot pollBesideSaves() {
        refuseRetired();
        final Snapshot before = snapshot;
        final Touched.Ids wrote = unread;
        if (wrote != null && before != null) {
            // Read by id before any lock, laid onto the newest board; a failed read forgets the
            // board, which this poll then reads whole.
            try {
                final long began = saves.begin();
                final Reread delta = parts.reader().fetch(configNow(), before, wrote, Map.of());
                if (merged(delta, began) != null) {
                    clearUnread(wrote);
                }
            } catch (final RuntimeException e) {
                final RuntimeException why = refused(e);
                if (why instanceof StoreException.VaultLocked) {
                    // The board and what it names unread are kept until the vault is open.
                    throw why;
                }
                LOG.info(
                        "The items a save wrote could not be read again, the board is read whole:"
                                + " {}",
                        why.getMessage());
                drop();
            }
        }
        final ProjectConfig now;
        final Snapshot current = snapshot;
        final boolean same;
        try {
            now = configNow();
            if (current == null || !current.config().standsUnder(now)) {
                return wholeBesideSaves(
                        now, true, current == null ? WholeRead.FIRST : WholeRead.CONFIG);
            }
            if (savedUnseen) {
                return wholeBesideSaves(now, true, WholeRead.SAVED);
            }
            if (fromCopy && listsCutShort(current)) {
                // The copy holds lists a read before it cut short: no look tells what they lack,
                // so they are read anew at once, never shown with the fault of a past read.
                return wholeBesideSaves(now, true, WholeRead.COPY_CUT);
            }
            if (fromCopy || parts.changes() != TrackerChanges.NONE) {
                final Looked looked = lookBesideSaves(now, current);
                if (looked != null) {
                    if (looked.named()) {
                        // The look read again what it named; the probe takes what it sees as this
                        // board, so the next poll asks it from here.
                        parts.probe().adoptNext();
                        parts.probe().unchanged(looked.board());
                        return waitsBesideSaves(now, looked.board());
                    }
                    // The item list carries only the board's items: an issue of the project's
                    // repositories it lacks changes only the probe's answer, and is read whole.
                    return parts.probe().unlistedUnchanged(looked.board())
                            ? waitsBesideSaves(now, looked.board())
                            : wholeBesideSaves(now, false, WholeRead.UNLISTED);
                }
                // A tracker that cannot tell what changed has the board read whole, never the probe
                // alone: within its wait after a save, the probe takes another's change for the
                // save's own.
                return wholeBesideSaves(now, true, WholeRead.UNTOLD);
            }
            same = parts.probe().unchanged(current);
        } catch (final RuntimeException e) {
            throw refused(e);
        }
        // The probe saw the change and keeps its tags for the board this read gives.
        return same
                ? waitsBesideSaves(now, current)
                : wholeBesideSaves(now, false, WholeRead.PROBED);
    }

    /**
     * Reads again the state of the issues the board waits on outside the project when the probe
     * says one of their repositories changed, so a blocker closed there offers its issue at this
     * look; the board is the one given when nothing waits or nothing changed.
     */
    private Snapshot waitsBesideSaves(final ProjectConfig now, final Snapshot board) {
        try {
            if (board.waits().isEmpty() || !parts.probe().waitsChanged(board)) {
                return board;
            }
        } catch (final RuntimeException e) {
            throw refused(e);
        }
        // GitHub is asked before the fold, which only lays the answer on the board in memory.
        final long began = saves.begin();
        final Reread delta;
        try {
            delta = parts.reader().fetchWaits(now, board);
        } catch (final RuntimeException e) {
            throw refused(e);
        }
        final boolean[] reread = new boolean[1];
        final Snapshot read =
                guarded(
                        () -> {
                            // Checked and laid on in one step, so no save lands in between.
                            synchronized (holding) {
                                final Snapshot base = snapshot;
                                if (base == null || base != board) {
                                    // A save or a read replaced the board meanwhile: the change
                                    // the probe saw stays unread until a look reads the waits
                                    // again.
                                    return base == null ? board : base;
                                }
                                reread[0] = true;
                                if (delta == null) {
                                    return base;
                                }
                                final Snapshot fresh = laidOn(base, delta, began);
                                holdNow(fresh, null);
                                return fresh;
                            }
                        });
        if (reread[0]) {
            parts.probe().waitsRead();
        }
        return read;
    }

    /**
     * The items of a board, as the copy holds them, by their ids; the items held over GitHub's list
     * are on the board already.
     */
    private Map<String, TrackedItem> known(final Snapshot current) {
        final Map<String, TrackedItem> known = new LinkedHashMap<>();
        current.raw()
                .forEach(
                        (id, item) ->
                                known.put(id, BoardCopyMapping.tracked(item, listedAt.get(id))));
        return known;
    }

    /**
     * A look's board and whether the look named any item changed, new or gone.
     *
     * @param board the board with the look's answer folded in
     * @param named whether the answer named any item
     */
    private record Looked(Snapshot board, boolean named) {}

    /**
     * Asks the tracker what changed since the last look, beside the saves: they go on against the
     * board held while the look runs, and what they touched is laid onto its answer.
     *
     * @return the board with the answer folded in, or null when the tracker cannot tell, the answer
     *     names an item new on the board that cannot be read by its issue, or a failed save dropped
     *     the board meanwhile
     */
    private @Nullable Looked lookBesideSaves(final ProjectConfig now, final Snapshot base) {
        final List<Touched.Ids> during = new ArrayList<>();
        synchronized (fold) {
            lookSaves = during;
        }
        final java.time.Instant began = java.time.Instant.now();
        final int held = base.raw().size();
        looking = new ReadProgress(began, 0, held, null, "GitHub", ReadProgress.Kind.LOOK, null);
        final java.util.function.IntConsumer pageRead =
                listedSoFar ->
                        looking =
                                new ReadProgress(
                                        began,
                                        listedSoFar,
                                        Math.max(held, listedSoFar),
                                        null,
                                        "GitHub",
                                        ReadProgress.Kind.LOOK,
                                        null);
        try {
            final String token = tokens.token(now.forge());
            final Map<String, TrackedItem> known = known(base);
            // The board's own read names the project's node id and fields, which its files do
            // not; the commit is the files' own, checked before the look.
            final ProjectConfig read = base.config();
            final TrackerChanges.Changed changed =
                    (parts.changes() instanceof GitHubChanges github
                                    ? github.since(
                                            read,
                                            token,
                                            cursor,
                                            known,
                                            GitHubChanges.plannersFields(base),
                                            pageRead)
                                    : parts.changes().since(read, token, cursor, known))
                            .orElse(null);
            if (changed == null) {
                return null;
            }
            final Map<String, String> added = new LinkedHashMap<>();
            for (final String item : changed.added()) {
                final String issue =
                        parts.changes() instanceof ItemIssues issues ? issues.issueOf(item) : null;
                if (issue == null) {
                    // An item the look cannot name the issue of is read with the whole board.
                    return null;
                }
                added.put(item, issue);
            }
            final Snapshot board = folded(now, changed, added, during);
            return board == null
                    ? null
                    : new Looked(
                            board,
                            !changed.changed().isEmpty()
                                    || !changed.added().isEmpty()
                                    || !changed.gone().isEmpty());
        } finally {
            synchronized (fold) {
                lookSaves = null;
            }
            looking = null;
        }
    }

    /**
     * Folds what changed since the last look into the board held now, under the reads: the gone
     * items dropped, the changed ones read again by id, the new ones by their issues, the saves
     * made during the look that touched any of them read again too, and the sub-issues a parent
     * gained or lost read again, so their parent is right. A board a failed save dropped meanwhile
     * drops the look, and the board is read whole.
     *
     * @param added the new items' issues' node ids by the items' ids
     * @param during what the saves since the look began touched; taken with what the saves still in
     *     flight sent, so no save falls between them and the fold
     */
    private @Nullable Snapshot folded(
            final ProjectConfig now,
            final TrackerChanges.Changed changed,
            final Map<String, String> added,
            final List<Touched.Ids> during) {
        final java.util.function.Function<String, ItemIssues.@Nullable Listed> listed =
                parts.changes() instanceof ItemIssues issues ? issues::listed : id -> null;
        final Snapshot start = snapshot;
        if (start == null) {
            return null;
        }
        final boolean nothing =
                changed.changed().isEmpty()
                        && changed.added().isEmpty()
                        && changed.gone().isEmpty();
        // GitHub is asked for what changed before the fold, which only works in memory.
        final long began = saves.begin();
        final Reread first;
        final @Nullable Reread second;
        if (nothing) {
            first = null;
            second = null;
        } else {
            final Snapshot without = without(start, changed.gone());
            final Set<String> items = new LinkedHashSet<>(changed.changed());
            final Set<String> issues = new LinkedHashSet<>(added.values());
            issues.addAll(issuesOf(start, items));
            // A read by id does not tell whether an item is archived; the list does.
            final Map<String, Boolean> archived = new LinkedHashMap<>();
            final Set<String> named = new LinkedHashSet<>(changed.changed());
            named.addAll(added.keySet());
            for (final String id : named) {
                final ItemIssues.Listed shown = listed.apply(id);
                if (shown != null) {
                    archived.put(id, shown.archived());
                }
            }
            first =
                    parts.reader()
                            .fetch(
                                    now,
                                    without,
                                    new Touched.Ids(issues, items, Set.of(), Set.of()),
                                    archived);
            if (first.whole() != null) {
                // A reader that cannot read by id reads the board whole instead of the look.
                return null;
            }
            final Snapshot read = parts.reader().apply(without, first);
            // A parent gone, new or changed may have gained or lost a sub-issue, whose own item
            // the list shows unchanged.
            final Set<String> children = new LinkedHashSet<>();
            final Set<String> moved = new LinkedHashSet<>(named);
            moved.addAll(changed.gone());
            for (final String id : moved) {
                children.addAll(movedChildren(start.raw().get(id), read.raw().get(id)));
            }
            second =
                    children.isEmpty()
                            ? null
                            : parts.reader()
                                    .fetch(
                                            now,
                                            read,
                                            new Touched.Ids(children, Set.of(), Set.of(), Set.of()),
                                            archived);
            if (second != null && second.whole() != null) {
                return null;
            }
        }
        final @Nullable Snapshot result =
                this.<@Nullable Snapshot>guarded(
                        () -> {
                            // The saves that ended during the look. One still in flight reads its
                            // items after its write; the reads' order decides whose answer stands,
                            // as between any two reads by id.
                            final List<Touched.Ids> saved;
                            synchronized (fold) {
                                lookSaves = null;
                                saved = List.copyOf(during);
                            }
                            // The look's answer is computed on this board, GitHub asked outside the
                            // swap, and laid onto the newest board held only at the end.
                            final Snapshot base = snapshot;
                            if (base == null) {
                                return null;
                            }
                            if (!base.config().commit().equals(start.config().commit())) {
                                // GitHub was asked under other project files: never laid on, the
                                // board is read whole instead.
                                return null;
                            }
                            if (first == null) {
                                // Nothing changed: the board stays, and its copy is written only
                                // for a look that moved.
                                boolean moves = !changed.next().equals(cursor);
                                cursor = changed.next();
                                moves |= tookTimes(base, listed);
                                final Snapshot read = readUnshown(now, base, saved, began);
                                return laidOver(base, read, moves);
                            }
                            // An item a save wrote during the look keeps the board's value: the
                            // save read it after its own write, as did any read by id begun later.
                            final Set<String> kept = touchedIssues(base, saved);
                            kept.addAll(saves.readSince(began));
                            final Set<String> gone = new LinkedHashSet<>(changed.gone());
                            gone.removeIf(
                                    id ->
                                            issuesOf(base, List.of(id)).stream()
                                                    .anyMatch(kept::contains));
                            final Reread firstKept = withoutIssues(first, kept);
                            Snapshot folded = parts.reader().apply(without(base, gone), firstKept);
                            // The look's reads by id are current: they update the items held
                            // over GitHub's lists and release none.
                            final Set<String> readIds = affected(base, firstKept);
                            readIds.addAll(gone);
                            saves.readById(base, folded, readIds, began);
                            if (second != null) {
                                final Reread secondKept = withoutIssues(second, kept);
                                final Snapshot next = parts.reader().apply(folded, secondKept);
                                saves.readById(folded, next, affected(folded, secondKept), began);
                                folded = next;
                            }
                            final boolean keptAny =
                                    first.issues().stream().anyMatch(kept::contains)
                                            || second != null
                                                    && second.issues().stream()
                                                            .anyMatch(kept::contains);
                            if (keptAny) {
                                // The cursor stays, so the next look covers the same range again
                                // and an edit made outside after the save is never hidden.
                                LOG.info(
                                        "The look kept items saves wrote during it; the next look"
                                                + " covers the same range again");
                            } else {
                                cursor = changed.next();
                                tookTimes(folded, listed);
                            }
                            folded = readUnshown(now, folded, saved, began);
                            final @Nullable Snapshot laid = laidOver(base, folded, true);
                            LOG.info(
                                    "Took {} changed, {} new and {} gone items since the last look into"
                                            + " the board, beside {} saves made during it",
                                    changed.changed().size(),
                                    added.size(),
                                    changed.gone().size(),
                                    saved.size());
                            return laid;
                        });
        if (result == null) {
            // A failed save dropped the board, or the project's files moved, while the look ran.
            LOG.info(
                    "The look's answer is dropped, since the board was dropped or read under other"
                            + " files meanwhile");
        }
        return result;
    }

    /**
     * Lays a look's board onto the newest board held, in one step with holding it: an item a save
     * or a read laid on since the look's board was taken keeps that value, every other item the
     * look read takes the look's.
     *
     * @param base the board the look's answer was computed on
     * @param looked that board with the look's answer
     * @param moved whether the look moved its cursor or its times, which the copy then takes
     * @return the board held now, or null when a failed save dropped the board meanwhile
     */
    private @Nullable Snapshot laidOver(
            final Snapshot base, final Snapshot looked, final boolean moved) {
        synchronized (holding) {
            final Snapshot newest = snapshot;
            if (newest == null) {
                return null;
            }
            if (newest == base) {
                if (moved || looked != base) {
                    holdNow(looked, null);
                }
                return looked;
            }
            if (!newest.config().commit().equals(base.config().commit())) {
                // Read with other project files meanwhile: the look's answer describes another
                // board.
                return newest;
            }
            final Map<String, GitHubGraphQl.ProjectItem> put = new LinkedHashMap<>();
            final Map<String, Boolean> archived = new LinkedHashMap<>();
            looked.raw()
                    .forEach(
                            (id, item) -> {
                                final GitHubGraphQl.ProjectItem was = base.raw().get(id);
                                if (!item.equals(was)
                                        && Objects.equals(was, newest.raw().get(id))) {
                                    put.put(id, item);
                                    archived.put(id, item.archived());
                                }
                            });
            final Set<String> gone = new LinkedHashSet<>();
            base.raw()
                    .forEach(
                            (id, item) -> {
                                final GitHubGraphQl.BoardIssue issue = item.issue();
                                if (issue != null
                                        && !looked.raw().containsKey(id)
                                        && item.equals(newest.raw().get(id))) {
                                    gone.add(issue.id());
                                }
                            });
            final Map<String, Waited> waits = new LinkedHashMap<>(looked.waits());
            waits.entrySet()
                    .removeIf(wait -> wait.getValue().equals(base.waits().get(wait.getKey())));
            if (put.isEmpty() && gone.isEmpty() && waits.isEmpty()) {
                if (moved) {
                    holdNow(newest, null);
                }
                return newest;
            }
            final Snapshot fresh =
                    parts.reader()
                            .apply(
                                    newest,
                                    new Reread(newest.config(), null, put, gone, archived, waits));
            holdNow(fresh, null);
            return fresh;
        }
    }

    /** The board without the items gone, as the look's list says. */
    private static Snapshot without(final Snapshot base, final Set<String> gone) {
        if (gone.isEmpty()) {
            return base;
        }
        final Map<String, GitHubGraphQl.ProjectItem> kept = new LinkedHashMap<>(base.raw());
        gone.forEach(kept::remove);
        return new Snapshot(
                base.board(),
                base.items(),
                base.config(),
                kept,
                base.fieldFaults(),
                base.fieldNames(),
                base.restFieldIds(),
                base.waits(),
                base.unlisted());
    }

    /** The node ids of the issues the saves touched, by any of the names GitHub's calls gave. */
    private static Set<String> touchedIssues(final Snapshot base, final List<Touched.Ids> saves) {
        final Set<String> issues = new LinkedHashSet<>();
        for (final Touched.Ids save : saves) {
            issues.addAll(save.issues());
            for (final GitHubGraphQl.ProjectItem item : base.raw().values()) {
                final GitHubGraphQl.BoardIssue issue = item.issue();
                if (issue == null) {
                    continue;
                }
                final String name = issue.repository();
                final String numbered =
                        name.substring(name.indexOf('/') + 1).toLowerCase(Locale.ROOT)
                                + "#"
                                + issue.number();
                if (save.items().contains(item.id())
                        || save.numbered().contains(numbered)
                        || save.databaseIds().contains(issue.databaseId())) {
                    issues.add(issue.id());
                }
            }
        }
        return issues;
    }

    /** What a read by id found, less the issues given, which keep the board's value. */
    private static Reread withoutIssues(final Reread delta, final Set<String> kept) {
        if (kept.isEmpty()) {
            return delta;
        }
        final Map<String, GitHubGraphQl.ProjectItem> put = new LinkedHashMap<>();
        delta.put()
                .forEach(
                        (id, item) -> {
                            final GitHubGraphQl.BoardIssue issue = item.issue();
                            if (issue == null || !kept.contains(issue.id())) {
                                put.put(id, item);
                            }
                        });
        final Set<String> issues = new LinkedHashSet<>(delta.issues());
        issues.removeAll(kept);
        return new Reread(delta.read(), null, put, issues, delta.archived(), delta.waits());
    }

    /**
     * Takes each item's own time as the look's list showed it, for a board that holds the item as
     * it is now: read again by id when the list named it, or unchanged when it did not.
     *
     * @return whether any time changed
     */
    private boolean tookTimes(
            final Snapshot board,
            final java.util.function.Function<String, ItemIssues.@Nullable Listed> listed) {
        boolean changed = false;
        for (final String id : board.raw().keySet()) {
            final ItemIssues.Listed shown = listed.apply(id);
            if (shown != null && !shown.updatedAt().equals(listedAt.put(id, shown.updatedAt()))) {
                changed = true;
            }
        }
        return changed;
    }

    /** The node ids of the sub-issues an issue gained or lost between two reads of it. */
    private static Set<String> movedChildren(
            final GitHubGraphQl.@Nullable ProjectItem before,
            final GitHubGraphQl.@Nullable ProjectItem after) {
        final Set<String> was = childrenOf(before);
        final Set<String> is = childrenOf(after);
        final Set<String> moved = new LinkedHashSet<>(was);
        moved.addAll(is);
        final Set<String> both = new LinkedHashSet<>(was);
        both.retainAll(is);
        moved.removeAll(both);
        return moved;
    }

    private static @Nullable String parentOf(final GitHubGraphQl.@Nullable ProjectItem item) {
        final GitHubGraphQl.BoardIssue issue = item == null ? null : item.issue();
        return issue == null ? null : issue.parentId();
    }

    private static Set<String> childrenOf(final GitHubGraphQl.@Nullable ProjectItem item) {
        final GitHubGraphQl.BoardIssue issue = item == null ? null : item.issue();
        final Set<String> children = new LinkedHashSet<>();
        if (issue != null) {
            issue.subIssues().nodes().forEach(ref -> children.add(ref.id()));
        }
        return children;
    }

    /**
     * Reads again by id the items held over GitHub's lists that no page of a look's list carries
     * yet, such as one just made, so the board takes GitHub's later changes to them at the look
     * instead of at the next whole read; runs under the reads.
     */
    private Snapshot readUnshown(
            final ProjectConfig now,
            final Snapshot board,
            final List<Touched.Ids> during,
            final long looked) {
        final Map<String, String> unshown = saves.unlisted(cursor, during, looked);
        if (unshown.isEmpty()) {
            return board;
        }
        final long began = saves.begin();
        final Reread delta;
        try {
            delta =
                    parts.reader()
                            .fetch(
                                    now,
                                    board,
                                    new Touched.Ids(
                                            new LinkedHashSet<>(unshown.keySet()),
                                            Set.of(),
                                            Set.of(),
                                            Set.of()),
                                    Map.of());
        } catch (final RuntimeException e) {
            // The look's own changes are folded and its cursor taken; only these items wait.
            LOG.warn(
                    "Could not read {} items held over GitHub's list again by id: {}",
                    unshown.size(),
                    refused(e).getMessage());
            return board;
        }
        final Snapshot read = laidOn(board, delta, began);
        LOG.info(
                "Read {} items held over GitHub's list again by id, which its pages do not carry"
                        + " yet",
                unshown.size());
        return read;
    }

    /**
     * One read by id a whole read laid onto its board: the board before and after it, the items it
     * put on or took off, and when it began.
     */
    private record Round(Snapshot before, Snapshot after, Set<String> items, long began) {}

    /** The items a read by id puts onto a board or takes off it, by their ids. */
    private static Set<String> affected(final Snapshot base, final Reread delta) {
        final Set<String> items = new LinkedHashSet<>(delta.put().keySet());
        base.raw()
                .forEach(
                        (id, item) -> {
                            final GitHubGraphQl.BoardIssue issue = item.issue();
                            if (issue != null && delta.issues().contains(issue.id())) {
                                items.add(id);
                            }
                        });
        return items;
    }

    /**
     * Lays a read by id onto a board and takes it into the items held over GitHub's lists; an item
     * a read begun later answered already keeps that answer. A read that fell back to a whole read
     * is taken as a whole read's list.
     *
     * @param base the board to lay it onto
     * @param delta what was read
     * @param began when the read began, from {@link OwnSaves#begin()}
     * @return the board with it
     */
    private Snapshot laidOn(final Snapshot base, final Reread delta, final long began) {
        final Snapshot whole = delta.whole();
        if (whole != null) {
            return overList(whole, whole, List.of(), base, began);
        }
        final Reread kept = withoutIssues(delta, saves.readSince(began));
        final Snapshot fresh = parts.reader().apply(base, kept);
        saves.readById(base, fresh, affected(base, kept), began);
        return fresh;
    }

    /**
     * Takes a whole read: its list releases the items held over it that it shows caught up or
     * changed since, its reads by id update them, and those still held are laid over it.
     *
     * @param list the board as GitHub's whole list gave it
     * @param result the board with the whole read's reads by id laid on
     * @param rounds those reads by id, in the order they were laid on
     * @param previous the board held before, whose waits an item laid over keeps
     * @param listBegan when the read of the list began, from {@link OwnSaves#begin()}
     * @return the board
     */
    private Snapshot overList(
            final Snapshot list,
            final Snapshot result,
            final List<Round> rounds,
            final @Nullable Snapshot previous,
            final long listBegan) {
        final int had = saves.size();
        if (list.config().projectId().isEmpty()) {
            // Not read from GitHub's project, as the copy also tells: no item to lay over it.
            saves.clear();
        } else {
            saves.listed(list, listBegan, touched.inFlight());
        }
        final int kept = saves.size();
        for (final Round round : rounds) {
            saves.readById(round.before(), round.after(), round.items(), round.began());
        }
        if (had > 0) {
            // A list that never catches up shows here as entries kept read after read.
            LOG.info(
                    "The whole read's list showed {} of {} items held over it; {} stay while it"
                            + " lags",
                    had - kept,
                    had,
                    kept);
        }
        final Reread over = saves.over(result);
        if (over == null) {
            return result;
        }
        final Map<String, Waited> waits = new LinkedHashMap<>();
        if (previous != null) {
            // An item laid over keeps the waits it was read with, which the lagging list lacks.
            previous.waits().forEach(waits::put);
            waits.keySet().removeAll(result.waits().keySet());
        }
        return parts.reader()
                .apply(
                        result,
                        new Reread(
                                over.read(),
                                null,
                                over.put(),
                                over.issues(),
                                over.archived(),
                                waits));
    }

    /**
     * Takes a whole read and holds the board it gives, in one step with the items held over it and
     * the copy offered.
     */
    private Snapshot heldWhole(
            final Snapshot list,
            final Snapshot result,
            final List<Round> rounds,
            final long listBegan,
            final Instant wholeReadBegan) {
        synchronized (holding) {
            final Snapshot fresh = overList(list, result, rounds, snapshot, listBegan);
            holdNow(fresh, wholeReadBegan);
            if (unreadFailed < listBegan) {
                // Every save that named its writes unread failed before the list was read.
                unread = null;
                savedUnseen = false;
            }
            return fresh;
        }
    }

    /** The issues' node ids of items a board holds, for a read of them by id. */
    private static Set<String> issuesOf(final Snapshot board, final Iterable<String> itemIds) {
        final Set<String> issues = new LinkedHashSet<>();
        for (final String id : itemIds) {
            final GitHubGraphQl.ProjectItem item = board.raw().get(id);
            final GitHubGraphQl.BoardIssue issue = item == null ? null : item.issue();
            if (issue != null) {
                issues.add(issue.id());
            }
        }
        return issues;
    }

    /**
     * Reads the whole project beside the saves, so a save goes to GitHub at once against the board
     * held; what the saves meanwhile touched is read again on top of the result before it becomes
     * the board. A second whole read asked for meanwhile waits for this one.
     *
     * @param now what the project is read with
     * @param whole whether the probe forgets what it learned and takes this read's board after it,
     *     as a whole read outside the probe does
     * @param why why the board is read whole
     */
    private Snapshot wholeBesideSaves(
            final ProjectConfig now, final boolean whole, final WholeRead why) {
        final CompletableFuture<Snapshot> running;
        synchronized (fold) {
            running = inFlight;
        }
        if (running != null && !reads.isHeldByCurrentThread()) {
            // The read under way holds the reads, so joining it never waits for the lock.
            return awaitRead(running, saving());
        }
        return readAlone(
                () -> {
                    // A first board another read held while this one waited for the reads is the
                    // board asked for; reading it whole again only doubles the wait.
                    final Snapshot held = snapshot;
                    return why == WholeRead.FIRST && held != null
                            ? held
                            : wholeLeading(now, whole, why);
                });
    }

    /**
     * Runs one read of the board while no other read runs for this project; a save waits for the
     * read under way only as long as the store allows, and is then refused as busy.
     */
    private Snapshot readAlone(final java.util.function.Supplier<Snapshot> read) {
        if (saving()) {
            final boolean taken;
            try (CallPhases.Span wait = CallPhases.begin(CallPhases.Part.BOARD)) {
                taken = reads.tryLock(lockWait.toMillis(), TimeUnit.MILLISECONDS);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new StoreException.Busy(config.own());
            }
            if (!taken) {
                throw new StoreException.Busy(config.own());
            }
        } else {
            try (CallPhases.Span wait = CallPhases.begin(CallPhases.Part.BOARD)) {
                reads.lockInterruptibly();
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new StoreException.Busy(config.own());
            }
        }
        try {
            return read.get();
        } finally {
            reads.unlock();
        }
    }

    /** The whole read itself, run by the read that leads it while it holds the reads. */
    private Snapshot wholeLeading(
            final ProjectConfig now, final boolean whole, final WholeRead why) {
        final CompletableFuture<Snapshot> mine;
        final boolean began;
        synchronized (fold) {
            final CompletableFuture<Snapshot> running = inFlight;
            began = running == null;
            if (running != null) {
                mine = running;
            } else {
                mine = new CompletableFuture<>();
                inFlight = mine;
                pending.clear();
            }
        }
        if (!began) {
            // A reader waits for the read it joins as long as GitHub keeps answering it.
            return awaitRead(mine, saving());
        }
        final long started = System.nanoTime();
        final java.time.Instant since = java.time.Instant.now();
        LOG.info("Reading the board whole: {}", why.words);
        try {
            if (whole) {
                parts.probe().forget();
            }
            // Beside the saves, so a wait for GitHub's rate limit holds none of them.
            final long listBegan = saves.begin();
            final Instant wholeReadBegan = parts.reader().now();
            final Snapshot read = parts.reader().read(now, true);
            parts.probe().readWhole();
            LOG.info(
                    "Read the board whole in {} ms: {}",
                    millis(started, System.nanoTime()),
                    why.words);
            finishing =
                    new ReadProgress(since, read.raw().size(), read.raw().size(), null, "GitHub");
            // The saves made during the read are read again by id before the fold, round after
            // round while more come; only those made after the last round are read in it.
            Snapshot outside = read;
            final List<Round> rounds = new ArrayList<>();
            int fetched = 0;
            for (int round = 0; round < SAVE_ROUNDS; round++) {
                final List<Touched.Ids> saved;
                synchronized (fold) {
                    saved = List.copyOf(pending);
                }
                if (saved.size() == fetched) {
                    break;
                }
                final long readBegan = saves.begin();
                final Reread delta =
                        parts.reader()
                                .fetch(
                                        configNow(),
                                        outside,
                                        merged(saved.subList(fetched, saved.size())),
                                        Map.of());
                final Snapshot next = parts.reader().apply(outside, delta);
                rounds.add(new Round(outside, next, affected(outside, delta), readBegan));
                outside = next;
                fetched = saved.size();
            }
            final Snapshot before = outside;
            final int readBefore = fetched;
            final Snapshot fresh =
                    guarded(
                            () -> {
                                final List<Touched.Ids> saved;
                                synchronized (fold) {
                                    saved = List.copyOf(pending);
                                    pending.clear();
                                }
                                Snapshot result = before;
                                if (saved.size() > readBefore) {
                                    final long readBegan = saves.begin();
                                    final Reread delta =
                                            parts.reader()
                                                    .fetch(
                                                            configNow(),
                                                            result,
                                                            merged(
                                                                    saved.subList(
                                                                            readBefore,
                                                                            saved.size())),
                                                            Map.of());
                                    final Snapshot next = parts.reader().apply(result, delta);
                                    rounds.add(
                                            new Round(
                                                    result,
                                                    next,
                                                    affected(result, delta),
                                                    readBegan));
                                    result = next;
                                }
                                if (!saved.isEmpty()) {
                                    LOG.info(
                                            "Took {} saves made during the whole read into its"
                                                    + " board, {} of them read before the fold",
                                            saved.size(),
                                            readBefore);
                                }
                                result = heldWhole(read, result, rounds, listBegan, wholeReadBegan);
                                synchronized (fold) {
                                    inFlight = null;
                                }
                                return result;
                            });
            if (whole) {
                // The change check asks GitHub, so it runs after the fold.
                settle(fresh, false);
            }
            finishing = null;
            mine.complete(fresh);
            return fresh;
        } catch (final RuntimeException e) {
            finishing = null;
            synchronized (fold) {
                if (inFlight == mine) {
                    inFlight = null;
                }
            }
            final RuntimeException refusal = refused(e);
            mine.completeExceptionally(refusal);
            throw refusal;
        } catch (final Error e) {
            // Readers wait for this read without a bound, so it ends for them however it ends.
            finishing = null;
            synchronized (fold) {
                if (inFlight == mine) {
                    inFlight = null;
                }
            }
            mine.completeExceptionally(e);
            throw e;
        }
    }

    /**
     * Waits for the whole read under way: a save as long as it waits for the store, a reader until
     * the read ends, which its own silence limit bounds.
     */
    private Snapshot awaitRead(final CompletableFuture<Snapshot> read, final boolean save) {
        try (CallPhases.Span wait = CallPhases.begin(CallPhases.Part.BOARD)) {
            return save ? read.get(lockWait.toMillis(), TimeUnit.MILLISECONDS) : read.get();
        } catch (final TimeoutException e) {
            throw new StoreException.Busy(config.own());
        } catch (final ExecutionException e) {
            if (e.getCause() instanceof RuntimeException refused) {
                throw refused;
            }
            throw new IllegalStateException(e.getCause());
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new StoreException.Busy(config.own());
        }
    }

    private static Touched.Ids merged(final List<Touched.Ids> all) {
        final Set<String> issues = new LinkedHashSet<>();
        final Set<String> items = new LinkedHashSet<>();
        final Set<String> numbered = new LinkedHashSet<>();
        final Set<Long> databaseIds = new LinkedHashSet<>();
        for (final Touched.Ids one : all) {
            issues.addAll(one.issues());
            items.addAll(one.items());
            numbered.addAll(one.numbered());
            databaseIds.addAll(one.databaseIds());
        }
        return new Touched.Ids(issues, items, numbered, databaseIds);
    }

    /**
     * Reads the whole project outside the probe, which forgets what it learned, so its next look
     * never takes tags from before this read for the board it gives.
     */
    private Snapshot readWhole(final ProjectConfig now, final WholeRead why) {
        // On the read path, after any read under way, so its list begins after this call's writes.
        return readAlone(() -> wholeLeading(now, true, why));
    }

    /**
     * Has the change probe look at once and take what it sees as the board just read or saved: the
     * probe holds no tags after a whole read, and a save's own change is in the board already, so
     * its next look would otherwise read the whole project for them. Taken at once, a change
     * another makes after it is seen at the next look.
     */
    private void settle(final Snapshot fresh, final boolean saved) {
        if (saved) {
            parts.probe().adoptSave();
        } else {
            parts.probe().adoptNext();
        }
        if (parts.probe().pace().hold() != null) {
            // GitHub asked to wait; the look waits too, and the next poll's look takes this board.
            return;
        }
        try {
            looks.execute(
                    () -> {
                        try {
                            parts.probe().unchanged(fresh);
                        } catch (final RuntimeException e) {
                            // The next look then sees the change and reads whole, as before.
                            LOG.info(
                                    "The change check after a read failed: {}",
                                    e.getClass().getSimpleName());
                        }
                    });
        } catch (final RuntimeException e) {
            LOG.info(
                    "The change check after a read was not started: {}",
                    e.getClass().getSimpleName());
        }
    }

    /**
     * The board with what the pace says of GitHub's rate limit among its faults; every board the
     * store answers goes through here, so the window is told the pace with each.
     */
    private Board served(final Board board) {
        final RepositoryLabels labels = parts.labels();
        if (labels.kept() && !labels.everRead()) {
            // The project's first read, by whichever way the board came, checks its labels once.
            readLabels(board.names(), true);
        }
        final List<String> faults = new ArrayList<>(labels.faults(board.names()));
        faults.addAll(parts.probe().pace().faults());
        faults.addAll(unreadFaults());
        if (savedUnseen) {
            faults.add(
                    UNREAD_SAVED
                            + "a save whose read-back was refused; the board is read again at the"
                            + " next look or save");
        }
        if (vaultLocked) {
            faults.add(StoreException.VaultLocked.FAULT);
        }
        return board.withRepositories(labels.warnings(board.names()), faults);
    }

    /**
     * Reads every repository's labels anew with the person's token for GitHub alone; a read that
     * cannot be made leaves each repository a fault until the next.
     */
    private void readLabels(final List<String> repositories, final boolean first) {
        final String token;
        try {
            token = tokens.token(config.forge());
        } catch (final RuntimeException e) {
            parts.labels().unread(repositories, "no token for GitHub is at hand");
            return;
        }
        if (first) {
            parts.labels().readFirst(token, config.project().owner(), repositories);
        } else {
            parts.labels().read(token, config.project().owner(), repositories);
        }
    }

    @Override
    public boolean keepsRepositoryLabels() {
        return parts.labels().kept();
    }

    /**
     * Reads one of the project's repositories' labels anew with the person's token for GitHub
     * alone, and answers the board with them; a repository the board does not name is read nothing
     * for.
     */
    @Override
    public Board rereadLabels(final String repository) {
        return CallHold.outside(() -> labelsReread(repository));
    }

    private Board labelsReread(final String repository) {
        if (!parts.labels().kept()) {
            throw new UnsupportedOperationException(NOT_OFFERED);
        }
        final Board board = board();
        if (!board.names().contains(repository)) {
            return board;
        }
        try {
            parts.labels()
                    .reread(tokens.token(config.forge()), config.project().owner(), repository);
        } catch (final RuntimeException e) {
            // A refusal of the login or its rate limit is answered as any other call's.
            throw refused(e);
        }
        return board();
    }

    /**
     * Makes a correction's calls on one repository's labels beside the saves, with the person's
     * token for GitHub alone; the board held is not read again, since no item changed.
     */
    @Override
    public Board correctLabels(final String repository, final List<RepositoryWarning.Call> calls) {
        if (!parts.labels().kept()) {
            throw new UnsupportedOperationException(NOT_OFFERED);
        }
        final Snapshot now;
        try {
            now =
                    apart(
                            apart.readLock(),
                            () -> {
                                final Snapshot held = current();
                                parts.labels()
                                        .correct(
                                                tokens.token(config.forge()),
                                                config.project().owner(),
                                                repository,
                                                calls);
                                return held;
                            });
        } catch (final RuntimeException e) {
            // A refusal of the login or its rate limit is answered as any other call's.
            throw refused(e);
        }
        return served(now.board());
    }

    /**
     * Reads again the issues a stage result names onto the board held, so the result is written
     * into each as it stands now; a store that holds no board, or one without such an issue, reads
     * the board whole.
     */
    private Snapshot withResultsIssues(final StageResult result) {
        final Snapshot held = snapshot;
        if (held == null) {
            return readWhole(configNow(), WholeRead.FIRST);
        }
        final Set<String> issues = new LinkedHashSet<>();
        for (final String id : result.ids()) {
            final ItemView item = held.items().get(id);
            if (item == null) {
                // An issue the board held does not know may be new on GitHub: read it all.
                return readWhole(configNow(), WholeRead.RESULT);
            }
            issues.add(item.issueId());
        }
        final long began = saves.begin();
        final Snapshot fresh =
                merged(
                        parts.reader()
                                .fetch(
                                        configNow(),
                                        held,
                                        new Touched.Ids(issues, Set.of(), Set.of(), Set.of()),
                                        Map.of()),
                        began);
        return fresh != null ? fresh : readWhole(configNow(), WholeRead.RESULT);
    }

    /**
     * Reads the whole board after a write that completed, never asking whether it changed: a change
     * check may not see a field value written. A failure here says a part was written, so the
     * window is never told nothing was and a stage result is never handed in and saved twice.
     */
    private Snapshot readAfterWriting() {
        return CallTimes.phase("reread", this::readAfterWritingTimed);
    }

    /**
     * Reads the items given by id, and with them, at one moment, every sub-issue a parent among
     * them gained or lost since the board held, which the board may not hold yet: a child's place
     * comes from its own item, so a parent read alone would stand without it. A read child that has
     * another parent than the board held has its held parent read too, which lists it still.
     */
    private Reread fetchWithChildren(final Snapshot held, final Touched.Ids ids) {
        final Reread delta = parts.reader().fetch(configNow(), held, ids, Map.of());
        final Set<String> children = new LinkedHashSet<>();
        delta.put()
                .forEach(
                        (id, item) -> {
                            children.addAll(movedChildren(held.raw().get(id), item));
                            // A child moved to another parent also leaves the parent held, whose
                            // sub-issues the board lists it under until that parent is read.
                            final @Nullable String was = parentOf(held.raw().get(id));
                            final @Nullable String now = parentOf(item);
                            if (was != null && !was.equals(now)) {
                                children.add(was);
                            }
                            // And the parent it has now lists it, which the board may not hold yet.
                            if (now != null && !now.equals(was)) {
                                children.add(now);
                            }
                        });
        children.removeAll(delta.issues());
        if (children.isEmpty()) {
            return delta;
        }
        final Set<String> withChildren = new LinkedHashSet<>(ids.issues());
        withChildren.addAll(delta.issues());
        withChildren.addAll(children);
        return parts.reader()
                .fetch(
                        configNow(),
                        held,
                        new Touched.Ids(
                                withChildren, ids.items(), ids.numbered(), ids.databaseIds()),
                        Map.of());
    }

    private Snapshot readAfterWritingTimed() {
        try {
            final Snapshot held = snapshot;
            if (held == null) {
                return readWhole(configNow(), WholeRead.WRITTEN);
            }
            final Touched.Ids written = touched.ids();
            // GitHub's lists show the save a moment after it; until then it is held over them.
            final long began = saves.begin();
            final Snapshot fresh = merged(fetchWithChildren(held, written), began);
            if (fresh == null) {
                return readWhole(configNow(), WholeRead.WRITTEN);
            }
            settle(fresh, true);
            return fresh;
        } catch (final RuntimeException e) {
            throw new BoardWriter.AfterWriting(e);
        }
    }

    /**
     * Reads the whole board after new issues were made; a failure is refused as partly saved,
     * naming each repository written and, in its words, each reference made, so the window never
     * takes the items for unmade and hands them in again.
     *
     * @param made the references of the issues made, in order
     */
    private Snapshot readAfterMaking(final List<String> made) {
        try {
            return readAfterWriting();
        } catch (final BoardWriter.AfterWriting after) {
            final StoreException refusal =
                    parts.refusals().refusal(config.own(), after, tokensToScrub());
            refusedToken(refusal);
            final Set<String> repositories = new LinkedHashSet<>();
            for (final String reference : made) {
                repositories.add(reference.substring(0, reference.lastIndexOf('#')));
            }
            throw new StoreException.PartlySaved(
                    config.own(),
                    List.copyOf(repositories),
                    refusal.getMessage()
                            + "; GitHub holds "
                            + String.join(", ", made)
                            + " from this save");
        }
    }

    /**
     * Runs a write beside the other saves, which write other items: the runner's claim keeps two
     * saves of one item apart. A write that fails or comes back stale keeps the board held: what it
     * touched, and the item a stale refusal names, is read again by id onto it, so no call waits
     * behind a whole read; only a board that cannot be read again so is forgotten.
     */
    private Snapshot writing(final Supplier<Snapshot> work) {
        return writing(apart.readLock(), work);
    }

    /**
     * Runs a write as {@link #writing(Supplier)} does, holding the lock given while it runs.
     *
     * @param hold the shared hold of every save, or the sole one of a save that no claim covers
     * @param work the write
     * @return the board after it
     */
    private Snapshot writing(
            final java.util.concurrent.locks.Lock hold, final Supplier<Snapshot> work) {
        // A save takes the token and the project's files from what is held across calls, and asks
        // once for what is not, unless the call it runs in did.
        final CallHold call = CallHold.open(parts.nanos());
        try {
            return writingHeld(hold, work);
        } finally {
            refresh.used();
            if (call != null) {
                call.close();
            }
        }
    }

    private Snapshot writingHeld(
            final java.util.concurrent.locks.Lock hold, final Supplier<Snapshot> work) {
        final CompletableFuture<Snapshot> running;
        synchronized (fold) {
            running = inFlight;
        }
        if (snapshot == null && running != null) {
            // No board to save against yet: the whole read under way gives it, not a second one.
            awaitRead(running, true);
        }
        return apart(
                hold,
                () -> {
                    final Touched.Scope scope;
                    synchronized (fold) {
                        // Opened under the fold, so a read taking the saves ended meanwhile and
                        // those in flight never misses one in between.
                        scope = touched.open();
                    }
                    try {
                        readUnread();
                        readWholeIfUnseen();
                        return work.get();
                    } catch (final StoreException.StaleRevision e) {
                        final Touched.Ids written = touched.ids();
                        final String changed = e.changed();
                        final Snapshot held = snapshot;
                        if (changed != null && held != null && !held.items().containsKey(changed)) {
                            // An item the board held does not name: only a whole read shows it.
                            drop();
                            throw staleNamingTheBoardNow(changed);
                        }
                        final Snapshot kept =
                                readAgainById(
                                        written, changed == null ? List.of() : List.of(changed));
                        if (changed == null) {
                            throw e;
                        }
                        // The writer named the board the window showed: the board read again is
                        // named instead, and a board not read again names none to save against.
                        throw new StoreException.StaleRevision(
                                kept == null ? UNREAD : kept.board().revision().value(), changed);
                    } catch (final StoreException.Changed e) {
                        // The board shows the changed targets as GitHub holds them now.
                        readAgainById(touched.ids(), e.ids());
                        throw e;
                    } catch (final BoardWriter.AfterWriting e) {
                        // The read after the writes failed: the board held keeps every other item
                        // and names what was written unread until the next look or save reads it.
                        final Touched.Ids written = touched.ids();
                        saves.forget(written);
                        final boolean locked = lockedBy(e.failure());
                        if (written.none() && !locked) {
                            // Nothing says what was written, so only a whole read shows it; while
                            // the vault is locked the board and its copy are kept instead.
                            drop();
                        } else if (written.none() && snapshot != null) {
                            // Kept for reads, but it may not show the save: the next judging or
                            // writing reads the board whole first.
                            synchronized (holding) {
                                savedUnseen = true;
                                unreadFailed = saves.begin();
                            }
                        } else if (!written.none() && snapshot != null) {
                            synchronized (holding) {
                                unread = joined(unread, written);
                                unreadFailed = saves.begin();
                            }
                        }
                        throw e;
                    } catch (final RuntimeException e) {
                        readAgainById(touched.ids(), List.of());
                        throw e;
                    } finally {
                        synchronized (fold) {
                            final Touched.Ids wrote = touched.ids();
                            if (callReads.isBound()) {
                                callReads.get().wrote(wrote);
                            }
                            if (inFlight != null) {
                                pending.add(wrote);
                            }
                            final List<Touched.Ids> during = lookSaves;
                            if (during != null) {
                                during.add(wrote);
                            }
                            scope.close();
                        }
                    }
                });
    }

    /** Forgets as unread what a read by id gave, keeping what saves wrote unread meanwhile. */
    private void clearUnread(final Touched.Ids read) {
        synchronized (holding) {
            if (unread == read) {
                unread = null;
            }
        }
    }

    /**
     * Forgets as unread the items a read by id gave, once it is held; what a save named unread
     * after the read began stays, since that read may not show it.
     */
    private void forgetUnread(final Touched.Ids read, final long began) {
        synchronized (holding) {
            final Touched.Ids pending = unread;
            if (pending == null || unreadFailed >= began) {
                return;
            }
            final Set<String> issues = new LinkedHashSet<>(pending.issues());
            issues.removeAll(read.issues());
            final Set<String> items = new LinkedHashSet<>(pending.items());
            items.removeAll(read.items());
            unread =
                    issues.isEmpty()
                                    && items.isEmpty()
                                    && pending.numbered().isEmpty()
                                    && pending.databaseIds().isEmpty()
                            ? null
                            : new Touched.Ids(
                                    issues, items, pending.numbered(), pending.databaseIds());
        }
    }

    /**
     * Reads the board whole when a save was written that the board kept may not show, so a held
     * save sent again is never judged on a board without it. Refused while the vault is still
     * locked, with the board kept.
     */
    private void readWholeIfUnseen() {
        if (savedUnseen) {
            wholeBesideSaves(configNow(), true, WholeRead.SAVED);
        }
    }

    /** Reads by id what earlier saves wrote and GitHub was not asked for again after them. */
    private void readUnread() {
        final Touched.Ids pending;
        synchronized (holding) {
            // Taken in one step, so two saves at once never both read it, nor lose a later one.
            pending = unread;
            unread = null;
        }
        if (pending != null) {
            readAgainById(pending, List.of());
        }
    }

    static Touched.Ids joined(final Touched.@Nullable Ids one, final Touched.Ids two) {
        if (one == null) {
            return two;
        }
        final Set<String> issues = new LinkedHashSet<>(one.issues());
        issues.addAll(two.issues());
        final Set<String> items = new LinkedHashSet<>(one.items());
        items.addAll(two.items());
        final Set<String> numbered = new LinkedHashSet<>(one.numbered());
        numbered.addAll(two.numbered());
        final Set<Long> databaseIds = new LinkedHashSet<>(one.databaseIds());
        databaseIds.addAll(two.databaseIds());
        return new Touched.Ids(issues, items, numbered, databaseIds);
    }

    /** The board's fault naming the items saved and not read again, by the board's ids. */
    private List<String> unreadFaults() {
        final Touched.Ids pending = unread;
        final Snapshot held = snapshot;
        if (pending == null || held == null) {
            return List.of();
        }
        final List<String> names = new ArrayList<>();
        held.items()
                .forEach(
                        (id, item) -> {
                            if (pending.issues().contains(item.issueId())
                                    || pending.items().contains(item.itemId())) {
                                names.add(id);
                            }
                        });
        if (names.isEmpty()) {
            names.addAll(pending.numbered());
        }
        return List.of(
                UNREAD_SAVED
                        + (names.isEmpty() ? "items of a save" : String.join(", ", names))
                        + "; they are read again at the next look or save");
    }

    /**
     * Answers a refusal for an item the board held does not name with the revision GitHub holds
     * now, read anew, so the window is never told the revision it showed is current.
     */
    private StoreException.StaleRevision staleNamingTheBoardNow(final String changed) {
        try {
            return new StoreException.StaleRevision(current().board().revision().value(), changed);
        } catch (final RuntimeException e) {
            // The board read next tells the window; the refusal names no board to save against.
            return new StoreException.StaleRevision(UNREAD, changed);
        }
    }

    /**
     * The project's files for reading the copy: as they stand now, or while the vault is locked as
     * last read, since only the copy can be served then.
     */
    private ProjectConfig configForCopy() {
        try {
            return configNow();
        } catch (final RuntimeException e) {
            if (refused(e) instanceof StoreException.VaultLocked) {
                return config;
            }
            throw e;
        }
    }

    /**
     * Reads again by id, onto the board held, what a failed or stale save touched and the item a
     * stale refusal names, so the board shows what GitHub holds of them; a save that touched
     * nothing leaves the board as it is. A read that fails forgets the board, which is then read
     * whole.
     *
     * @param written what the save's writes touched
     * @param changed the board's ids of the items a person changed
     * @return the board held afterwards, or null when it was forgotten
     */
    private @Nullable Snapshot readAgainById(
            final Touched.Ids written, final List<String> changed) {
        final Snapshot held = snapshot;
        if (held == null) {
            return null;
        }
        final Set<String> issues = new LinkedHashSet<>(written.issues());
        final Set<String> items = new LinkedHashSet<>(written.items());
        for (final String id : changed) {
            final ItemView item = held.items().get(id);
            if (item != null) {
                issues.add(item.issueId());
                items.add(item.itemId());
            }
        }
        if (issues.isEmpty()
                && items.isEmpty()
                && written.numbered().isEmpty()
                && written.databaseIds().isEmpty()) {
            return held;
        }
        final Touched.Ids asked =
                new Touched.Ids(issues, items, written.numbered(), written.databaseIds());
        try {
            final boolean wrote = !written.none();
            // What the read finds is held over GitHub's lists until they show it, as after a save
            // that ended.
            final long began = saves.begin();
            final Snapshot fresh = merged(fetchWithChildren(held, asked), began);
            if (fresh == null) {
                // Not laid on, as read under other project files: what it asked for stays unread
                // until a read that covers it is held.
                synchronized (holding) {
                    if (snapshot != null) {
                        unread = joined(unread, asked);
                        unreadFailed = saves.begin();
                    }
                }
                return null;
            }
            if (wrote) {
                settle(fresh, true);
            }
            return fresh;
        } catch (final RuntimeException e) {
            final RuntimeException why = refused(e);
            if (why instanceof StoreException.VaultLocked) {
                // Kept with what it asked for unread, read once the vault is open.
                synchronized (holding) {
                    if (snapshot != null) {
                        unread = joined(unread, asked);
                        unreadFailed = saves.begin();
                    }
                }
                return snapshot;
            }
            LOG.info(
                    "The items a failed save touched could not be read again, the board is read"
                            + " whole: {}",
                    why.getMessage());
            drop();
            return null;
        }
    }

    /**
     * The project's files: a save takes them as held, at most as old as the bound, and asks once
     * within its call when none are; a poll, a look and a read ask for them as they stand now and
     * renew what is held. A failure is the read's refusal.
     */
    private ProjectConfig configNow() {
        final ProjectConfig held = CallHold.isOpen() ? files.current() : null;
        final ProjectConfig now =
                held != null
                        ? held
                        : CallHold.held(new FilesKey(files, files.drops()), filesBound, files::ask);
        config = now;
        return now;
    }

    private Snapshot current() {
        final Snapshot current = snapshot;
        // The first board comes from the read path, so it never runs beside another read.
        return current != null ? current : wholeBesideSaves(configNow(), true, WholeRead.FIRST);
    }

    /**
     * Runs a save's or a read's part beside every other: the board is swapped under {@code holding}
     * alone, and GitHub's write pace spaces the writes.
     */
    private <T extends @Nullable Object> T guarded(final Supplier<T> work) {
        refuseRetired();
        return CallHold.noting(
                () -> {
                    try {
                        return work.get();
                    } catch (final RuntimeException e) {
                        throw refused(e);
                    }
                });
    }

    /**
     * Runs a save's part holding the lock given, which a save waits for only as long as allowed.
     */
    private <T extends @Nullable Object> T apart(
            final java.util.concurrent.locks.Lock held, final Supplier<T> work) {
        refuseRetired();
        final boolean taken;
        final long waiting = parts.nanos().getAsLong();
        try {
            taken = held.tryLock(lockWait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new StoreException.Busy(config.own());
        }
        CallTimes.waited("the project", parts.nanos().getAsLong() - waiting);
        if (!taken) {
            throw new StoreException.Busy(config.own());
        }
        try {
            return guarded(work);
        } finally {
            held.unlock();
        }
    }

    /** Whether this thread runs a save, which waits for a read only as long as allowed. */
    private boolean saving() {
        return apart.getReadHoldCount() > 0 || apart.isWriteLockedByCurrentThread();
    }

    /** A failure as the store refuses it, GitHub's words scrubbed of the token. */
    private RuntimeException refused(final RuntimeException e) {
        if (e instanceof UnsupportedOperationException || e instanceof TextEdit.Refused) {
            // Refused before any call, in fixed words and at most a line of the caller's own text:
            // the caller's to correct, not GitHub's, and no token is in it.
            return e;
        }
        if (e instanceof StoreException.VaultLocked locked) {
            return lockSeen(locked);
        }
        if (e instanceof StoreException.CredentialRefused) {
            // Git runs Porelo's helper itself and tells a shut vault only as a refused login. The
            // vault is asked past the token the call held, which the answer replaces.
            final StoreException.VaultLocked locked = shut();
            if (locked != null) {
                return lockSeen(locked);
            }
        }
        final StoreException refusal =
                e instanceof StoreException known
                        ? known
                        : parts.refusals().refusal(config.own(), e, tokensToScrub());
        refusedToken(refusal);
        if (refusal instanceof StoreException.NoForgeAccess) {
            // Read again next time, so the window is told the refusal, not the board kept.
            drop();
        }
        return refusal;
    }

    /**
     * Drops the token held once GitHub refused it, also in a save told as made in part, so the next
     * forge call asks anew.
     */
    private void refusedToken(final StoreException refusal) {
        if (refusal instanceof StoreException.NoForgeAccess
                || refusal.answer().filter(answer -> answer.status() == 401).isPresent()) {
            tokens.refused(config.forge());
        }
    }

    /**
     * Lays what a read by id found onto the newest board held, in one step with holding it, the
     * items held over GitHub's lists and the copy offered, so neither a merge of other items nor a
     * copy is lost.
     *
     * @param delta what was read
     * @param began when the read began, from {@link OwnSaves#begin()}
     * @return the board held now, or null when the board was forgotten or read with other project
     *     files meanwhile, which the caller then reads whole
     */
    private @Nullable Snapshot merged(final Reread delta, final long began) {
        synchronized (holding) {
            final Snapshot newest = snapshot;
            if (newest == null || !newest.config().commit().equals(delta.read().commit())) {
                return null;
            }
            final Snapshot fresh = laidOn(newest, delta, began);
            holdNow(fresh, null);
            return fresh;
        }
    }

    /**
     * Holds a board and offers its copy.
     *
     * @param fresh the board
     * @param wholeReadBegan when the whole read it comes from began, or null for a read of some
     *     items or waits, which leaves the time of the last whole read: the items it did not read
     *     are no newer
     */
    private void holdNow(final Snapshot fresh, final @Nullable Instant wholeReadBegan) {
        final boolean whole = wholeReadBegan != null;
        final ReadTime before = readAt;
        final @Nullable Instant readTime =
                whole ? wholeReadBegan : before == null ? null : before.at();
        snapshot = fresh;
        readAt = readTime == null ? null : new ReadTime(fresh.board().revision(), readTime);
        if (vaultLocked) {
            // Read from GitHub: the vault is open again.
            LOG.info("The Porelo-Vault is open again; project {} is read", config.own());
            vaultLocked = false;
        }
        // Only the items held keep their times; one gone and back is compared anew.
        listedAt.keySet().retainAll(fresh.raw().keySet());
        if (whole) {
            // A look's cursor from before a whole read does not describe its board.
            fromCopy = false;
            cursor = ChangeCursor.NONE;
        }
        final BoardCopies copies = parts.copies();
        if (copies == null) {
            return;
        }
        // Taken now, so the copy describes this board even when it is written after the next.
        final ChangeCursor at = cursor;
        final List<org.fuin.porelo.planner.store.cache.OverlaidItem> held = saves.copied();
        final Map<String, Instant> listed = Map.copyOf(listedAt);
        final boolean taken =
                copyWriter.offer(
                        () -> {
                            try {
                                final BoardCopy copy =
                                        parts.reader().toCopy(fresh, at, held, listed);
                                if (copy == null) {
                                    copies.remove(BoardCopyMapping.project(fresh.config()));
                                } else {
                                    copies.write(copy);
                                }
                            } catch (final RuntimeException e) {
                                // A copy that may be older than the board held is never shown at
                                // the next
                                // start.
                                LOG.warn(
                                        "The board's copy could not be written: {}",
                                        e.getClass().getSimpleName());
                                removeCopyNow(copies);
                            }
                        });
        if (!taken) {
            LOG.info("The board's copy is not written, since the store was retired");
        }
    }

    /** Forgets the board held and removes its copy, so neither comes back at the next read. */
    private void drop() {
        files.drop();
        synchronized (holding) {
            snapshot = null;
            readAt = null;
            unread = null;
            savedUnseen = false;
            // GitHub is read whole next: nothing read before is laid over it.
            saves.clear();
            listedAt.clear();
            fromCopy = false;
            cursor = ChangeCursor.NONE;
        }
        removeCopy();
    }

    private void removeCopy() {
        final BoardCopies copies = parts.copies();
        if (copies == null) {
            return;
        }
        // Ordered with the writes, so a copy removed never comes back from one waiting before it.
        copyWriter.offer(() -> removeCopyNow(copies));
    }

    private void removeCopyNow(final BoardCopies copies) {
        try {
            copies.remove(BoardCopyMapping.project(config));
        } catch (final RuntimeException e) {
            LOG.warn("The board's copy could not be removed: {}", e.getClass().getSimpleName());
        }
    }

    /**
     * The tokens the failed call carried, or the work outside one; with none taken, none can stand
     * in the words, and none is asked for.
     */
    private static List<String> tokensToScrub() {
        return CallHold.handedOut();
    }

    private void refuseRetired() {
        if (retired) {
            throw new StoreException.Unreadable(
                    config.own(), "the project was given anew while this read waited");
        }
    }
}
