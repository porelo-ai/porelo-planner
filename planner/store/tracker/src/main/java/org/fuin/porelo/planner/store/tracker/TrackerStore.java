package org.fuin.porelo.planner.store.tracker;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.fuin.porelo.planner.store.AgedHold;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CallHold;
import org.fuin.porelo.planner.store.CallPhases;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.ReadProgress;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.RepositoryWarning;
import org.fuin.porelo.planner.store.StageResult;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.TextFormat;
import org.fuin.porelo.planner.store.TokenSource;
import org.fuin.porelo.planner.store.Traces;
import org.fuin.porelo.planner.store.Tracker;
import org.fuin.porelo.planner.store.TrackerLimits;
import org.fuin.porelo.planner.store.Wait;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.fuin.porelo.planner.store.issues.IssueMapping;
import org.fuin.porelo.planner.store.issues.ItemView;
import org.fuin.porelo.planner.store.issues.NewItemTexts;
import org.fuin.porelo.planner.store.issues.StoryStates;
import org.fuin.porelo.planner.store.issues.Waited;
import org.fuin.porelo.wire.adapter.FunctionNotSupported;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A project's planning store in an issue tracker: one lock, the snapshot every answer comes from,
 * and its parts, each behind its own interface, so they are built and tested apart.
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
     * The start of the board's fault naming items a save wrote and the tracker was not asked for
     * again.
     */
    static final String UNREAD_SAVED = "Saved, not read again from the tracker yet: ";

    /**
     * The polls in a row whose read by name of the items saves left unread may fail before a poll
     * answers the board with them named unread rather than failing: one item the tracker cannot
     * read by name must not keep the board unconfirmed.
     */
    static final int UNREAD_TRIES = 3;

    /**
     * The parts the store is made of; each one left out does nothing or refuses.
     *
     * @param reader reads the project
     * @param probe tells whether it changed
     * @param refusals turns a failure into the store's refusal
     * @param storyStates derives a story's state
     * @param labels the repositories' labels, read right after the project's first board and at
     *     each reload
     * @param nanos the monotonic clock of what a save holds and waits for, in nanoseconds
     * @param within how long the tracker may take for one write
     */
    public record Parts(
            BoardReader reader,
            ChangeProbe probe,
            AccessRefusals refusals,
            StoryStates storyStates,
            RepositoryLabels labels,
            LongSupplier nanos,
            BoardTurns turns,
            Duration within) {

        /**
         * Parts that only read, knowing no change probe.
         *
         * @param reader reads the project
         * @param storyStates derives a story's state
         * @return the parts
         */
        public static Parts reading(final BoardReader reader, final StoryStates storyStates) {
            return new Parts(
                    reader,
                    ChangeProbe.ALWAYS_CHANGED,
                    AccessRefusals.DEFAULT,
                    storyStates,
                    RepositoryLabels.NONE,
                    System::nanoTime,
                    new BoardTurns(),
                    TrackerLimits.WRITE_WITHIN);
        }

        /**
         * The same parts with another change probe.
         *
         * @param other the probe
         * @return the parts
         */
        public Parts probe(final ChangeProbe other) {
            return new Parts(reader, other, refusals, storyStates, labels, nanos, turns, within);
        }

        /**
         * The same parts with other refusals.
         *
         * @param other the refusals
         * @return the parts
         */
        public Parts refusals(final AccessRefusals other) {
            return new Parts(reader, probe, other, storyStates, labels, nanos, turns, within);
        }

        /**
         * The same parts keeping the repositories' labels through another forge.
         *
         * @param other the labels
         * @return the parts
         */
        public Parts labels(final RepositoryLabels other) {
            return new Parts(reader, probe, refusals, storyStates, other, nanos, turns, within);
        }

        /**
         * The same parts with another monotonic clock for what a save holds.
         *
         * @param other the clock, in nanoseconds
         * @return the parts
         */
        public Parts nanos(final LongSupplier other) {
            return new Parts(reader, probe, refusals, storyStates, labels, other, turns, within);
        }

        /**
         * The same parts whose saves and polls take their turns at another place.
         *
         * @param other the board's turns, shared with its reader
         * @return the parts
         */
        Parts turns(final BoardTurns other) {
            return new Parts(reader, probe, refusals, storyStates, labels, nanos, other, within);
        }

        /**
         * The same parts giving the tracker another time for one write.
         *
         * @param time how long the tracker may take, its lookup of a lost answer included
         * @return the parts
         */
        public Parts within(final Duration time) {
            return new Parts(reader, probe, refusals, storyStates, labels, nanos, turns, time);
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

    private final StoryFollows follows = new StoryFollows();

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
    private @Nullable Awaited<Board> loading;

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
     * When the tracker last confirmed the board held, with its revision; null while none is held.
     * One reference keeps a time paired with the board it describes.
     */
    private volatile @Nullable ReadTime readAt;

    /**
     * The time of a confirmation beside the board it describes.
     *
     * @param revision the board's revision
     * @param at when the tracker confirmed the board
     */
    private record ReadTime(org.fuin.porelo.planner.store.Revision revision, Instant at) {}

    private volatile boolean retired;

    /** Guards whose turn it is to read the labels; nothing under it asks the tracker. */
    private final Object labelTurns = new Object();

    /** Whether a read of the labels runs on its own thread, so no second one begins beside it. */
    private boolean labelsReading;

    /** The repositories of the label read a reload asked for while one ran, or null for none. */
    private @Nullable List<String> labelsAsked;

    /** Run when a read of the labels ended, so the board's followers are told it. */
    private volatile Runnable changed = () -> {};

    /** Runs each read of the labels on a thread of its own. */
    static final Executor LABEL_READS =
            task ->
                    Thread.ofVirtual()
                            .name("planner-labels-read")
                            .start(Traces.passing("planner.labels", task));

    /** Runs each read of the labels; another only as a test runs it at a point of its own. */
    private volatile Executor labelReads = LABEL_READS;

    /**
     * When the poll may read the board whole again after a whole read of a board held failed, or
     * null while none failed: the board stays shown, marked unconfirmed, and the tracker is not
     * asked for it whole on every poll.
     */
    private volatile @Nullable Instant wholeAgainAt;

    /** A read others wait for, with its own place in its trace, so none is linked to another. */
    private static final class Awaited<T> extends CompletableFuture<T> {

        /** Links who waits for the read to it. */
        private final Traces.Awaited traced = new Traces.Awaited();
    }

    /** The whole reads of a board held that failed in a row, which the wait grows with. */
    private volatile int wholeFailures;

    /** Guards the wait after failed whole reads and their count. */
    private final Object wholeWait = new Object();

    /**
     * What saves made that the tracker could not be asked for again after them; the board held
     * keeps every other item and names these unread, and each poll reads them by id, until a read
     * lays them on the project: a look may never name an item the planner made itself. Changed
     * under {@code holding}.
     */
    private volatile Touched.@Nullable Ids unread;

    /**
     * The polls in a row whose read by name of what saves left unread failed; changed by the polls,
     * which run one at a time, and set back by a read that gave them.
     */
    private volatile int unreadTries;

    /** Held while the board held is replaced; nothing under it asks the tracker. */
    private final Object holding = new Object();

    /**
     * Held by the one read of the board running for this project, a look or a whole read, so no
     * read lays an older answer over another's; no save takes it.
     */
    private final java.util.concurrent.locks.ReentrantLock reads =
            new java.util.concurrent.locks.ReentrantLock();

    /**
     * The order the reads and the saves' answers began in, so no answer lays an older form of an
     * item over a newer one the board holds.
     */
    private final ReadOrder order = new ReadOrder();

    /** A whole read whose items are read, while it waits to take them in; null otherwise. */
    private volatile @Nullable ReadProgress finishing;

    /** Whether this thread runs a save's part, which waits for a read only as long as allowed. */
    private final ThreadLocal<Boolean> inSave = ThreadLocal.withInitial(() -> false);

    /** Guards the Reloads asked for. */
    private final Object reloads = new Object();

    /** The Reloads asked for whose whole read has not ended, each waiting or reading. */
    private int reloadsAsked;

    /** When the first Reload still asked for was asked, or null while none is. */
    private volatile java.time.@Nullable Instant reloadAskedAt;

    /** Guards the whole read under way and what saves touched while it ran. */
    private final Object fold = new Object();

    /** The whole read under way beside the saves; null while none runs. */
    private @Nullable Awaited<Snapshot> inFlight;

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
     * @param lockWait how long a save waits for the first board, before it is refused as busy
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
     * @param lockWait how long a save waits for the first board, before it is refused as busy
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
     * @param lockWait how long a save waits for the first board, before it is refused as busy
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
     * @param lockWait how long a save waits for the first board, before it is refused as busy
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
        return Objects.requireNonNull(shownAs.get());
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
                            "The tracker did not give every completed story's close time.");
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
        final Awaited<Board> read = firstRead();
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
        return new ReadProgress(since, 0, null, null, "the tracker");
    }

    /**
     * Joins the store's own whole read, or begins it on a thread of the store's own; the caller,
     * who waits for it from here on, is linked to it. A board held meanwhile is answered without a
     * read; a read that ended with a refusal no caller waited for answers it to the next caller
     * once, and only the caller after that begins a read anew.
     */
    private Awaited<Board> firstRead() {
        synchronized (loads) {
            final Snapshot held = snapshot;
            if (held != null) {
                final Awaited<Board> done = new Awaited<>();
                done.complete(served(held.board()));
                return done;
            }
            final Awaited<Board> running = loading;
            if (running != null && !running.isDone()) {
                running.traced.waits();
                return running;
            }
            if (running != null && running.isCompletedExceptionally() && !failureTold) {
                failureTold = true;
                return running;
            }
            refuseRetired();
            final Awaited<Board> mine = new Awaited<>();
            loading = mine;
            failureTold = false;
            loadingSince = Instant.now();
            // Before it starts, since a read may end before its first caller comes to wait for it.
            mine.traced.waits();
            loader =
                    Thread.ofVirtual()
                            .name("planner-board-read")
                            .start(
                                    () -> {
                                        try {
                                            mine.complete(
                                                    Traces.pass(
                                                            "planner.first_board",
                                                            () -> {
                                                                mine.traced.begins();
                                                                return CallHold.outside(
                                                                        this::firstBoard);
                                                            }));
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
        // Its answer begins the first read of the repositories' labels, as every answer does
        // while they were never read.
        return served(wholeBesideSaves(now, true, WholeRead.FIRST).board());
    }

    /**
     * Reads the whole project, never asking first whether it changed: a person's reload sees a
     * field or option made on the tracker, which no change check asks about, and while the
     * tracker's rate limit is spent it asks once and is told the tracker's refusal.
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
        if (why == WholeRead.RELOAD && parts.labels().kept()) {
            // A reload is the one read after the first that checks the labels again, and its answer
            // does not wait for them; the first board's answer begins their first read instead.
            labelsAside(read.names(), true);
        }
        return served(read);
    }

    /**
     * Reads one issue, or one story with its issues, by id onto the board held, beside the saves:
     * laid on the newest board in one step, as a read after a save is, and laid over a whole read
     * begun before it, so that read does not take it back. A whole read under way reads it again
     * before its fold, as it does a save's items. It never reads the board whole: with no board
     * held yet, or project files changed since the board was read, the refresh fails and says so,
     * and a board held anew meanwhile has the item read again onto it once.
     */
    @Override
    public Board refreshItem(final String id) {
        return CallHold.outside(() -> itemRefreshed(id));
    }

    /**
     * Reads the items named again by name in one read, laid on the newest board held, so a save
     * whose outcome the tracker did not tell is looked up as the tracker holds it now and never on
     * the board read before it. An id that is no item of the board held, as the repository a create
     * names, is passed over; with none left the board held is answered.
     */
    @Override
    public Board lookUp(final Set<String> named) {
        return CallHold.outside(
                () -> {
                    final Snapshot held = snapshot;
                    if (held == null) {
                        return board();
                    }
                    final Board shown = held.board();
                    final List<String> items =
                            named.stream()
                                    .filter(
                                            id ->
                                                    held.items().containsKey(id)
                                                            && (shown.story(id).isPresent()
                                                                    || shown.issue(id).isPresent()))
                                    .toList();
                    if (items.isEmpty()) {
                        return served(shown);
                    }
                    // A save asks this while it holds what others wait for, so it is never put off
                    // behind them as a reader's call is. No lock is waited for within the turn.
                    return served(
                            guarded(
                                            () ->
                                                    parts.turns()
                                                            .turn(
                                                                    BoardTurns.Rank.SAVE,
                                                                    () -> itemsRead(held, items)))
                                    .board());
                });
    }

    /** Reads items onto the board given, or once onto the newer one a save held meanwhile. */
    private Snapshot itemsRead(final Snapshot held, final List<String> items) {
        standsUnderFiles(held, items.getFirst());
        final Snapshot fresh = itemRead(held, items);
        if (fresh != null) {
            return fresh;
        }
        final Snapshot newer = snapshot;
        if (newer != null) {
            standsUnderFiles(newer, items.getFirst());
            final Snapshot again = itemRead(newer, items);
            if (again != null) {
                return again;
            }
        }
        throw new StoreException.Unreadable(
                config.own(), "the items saved could not be laid on the board held");
    }

    private Board itemRefreshed(final String id) {
        return served(
                guarded(
                                () -> {
                                    final Snapshot held = snapshot;
                                    if (held == null) {
                                        // One item is never the reason to read the board whole.
                                        throw new StoreException.Unreadable(
                                                config.own(),
                                                "no board is held yet to read the item "
                                                        + id
                                                        + " onto; the board is read first");
                                    }
                                    standsUnderFiles(held, id);
                                    Snapshot fresh = itemRead(held, id);
                                    if (fresh == null) {
                                        // A save held another board meanwhile: the item is read
                                        // again onto it, once, and only under the files that
                                        // board was read with.
                                        final Snapshot newer = snapshot;
                                        if (newer != null) {
                                            standsUnderFiles(newer, id);
                                        }
                                        fresh = newer == null ? null : itemRead(newer, id);
                                    }
                                    if (fresh == null) {
                                        throw new StoreException.Unreadable(
                                                config.own(),
                                                "the item "
                                                        + id
                                                        + " could not be laid on the board held");
                                    }
                                    return onBoard(fresh, id);
                                })
                        .board());
    }

    /**
     * Refuses a refresh of one item onto a board read under project files that changed since: the
     * board answered would mix two versions of the files, and one item never reads it whole.
     */
    private void standsUnderFiles(final Snapshot board, final String id) {
        if (!board.config().standsUnder(configNow())) {
            throw new StoreException.Unreadable(
                    config.own(),
                    "the project's files changed since the board was read; the board is read anew"
                            + " before the item "
                            + id);
        }
    }

    /**
     * Where a save stands before its execute is sent: the board held then, so its answer never lays
     * over what a read held after it.
     *
     * @param board the board held when the save began, or null when none was
     */
    record SaveMark(@Nullable Snapshot board) {}

    /**
     * Marks where a save stands, taken before its execute is sent.
     *
     * @return the mark, for {@link #answered}
     */
    SaveMark beginSave() {
        synchronized (holding) {
            return new SaveMark(snapshot);
        }
    }

    /**
     * How many items a read by id or a save's answer laid are held over the next whole read begun
     * before them; none once a whole read or look begun after them is held.
     *
     * @return their count
     */
    int laidOverWhole() {
        return order.size();
    }

    /**
     * Lays the issues an execute answered on the newest board held, as they come, never reading
     * them again. The answer counts as begun once the execute answered, when the tracker's cache
     * holds the write already: a read begun before it never lays its items back.
     *
     * @param mark where the save stood before its execute was sent
     * @param issues the issues the answer gives, as the tracker holds them after the write
     * @return the board held after them
     */
    Board answered(final SaveMark mark, final List<org.fuin.porelo.issues.api.model.Issue> issues) {
        return answered(mark, issues, Set.of(), "");
    }

    /** Lays an answer as {@link #answered(SaveMark, List)} does, some of its issues made by it. */
    private Board answered(
            final SaveMark mark,
            final List<org.fuin.porelo.issues.api.model.Issue> issues,
            final Set<org.fuin.porelo.issues.api.model.IssueRef> made,
            final String first) {
        final TrackerBoardReader reader = through();
        // Before the answer counts as begun: every read laid over it is then shown by what it made.
        issues.stream()
                .filter(issue -> made.contains(issue.ref()))
                .forEach(issue -> reader.madeAs(issue, first));
        final long began = order.begin();
        final Snapshot before = mark.board();
        if (before != null) {
            for (final org.fuin.porelo.issues.api.model.Issue issue : issues) {
                final BoardModel.ProjectItem then = before.raw().get(issue.ref().value());
                if (then != null && then.version() != null) {
                    reader.savedAs(then.version(), issue);
                }
            }
        }
        try {
            return served(
                    guarded(
                                    () -> {
                                        final Snapshot held = snapshot;
                                        if (held == null) {
                                            throw new StoreException.Unreadable(
                                                    config.own(), "no board is held yet");
                                        }
                                        final List<org.fuin.porelo.issues.api.model.Issue> newer =
                                                unchangedSince(mark, held, issues);
                                        issues.stream()
                                                .filter(issue -> !newer.contains(issue))
                                                .map(org.fuin.porelo.issues.api.model.Issue::ref)
                                                .filter(made::contains)
                                                .forEach(reader::madeNotLaid);
                                        // Laid on the newest board in one step, and over a whole
                                        // read under way, as it comes: never read back.
                                        final Snapshot fresh =
                                                merged(reader.answered(held, newer), began);
                                        if (fresh == null) {
                                            throw new StoreException.Unreadable(
                                                    config.own(),
                                                    "the board was read under other project files meanwhile");
                                        }
                                        return fresh;
                                    })
                            .board());
        } catch (final RuntimeException notLaid) {
            // No window is shown what was not laid: the next read shows the tracker's own version.
            made.forEach(reader::madeNotLaid);
            throw notLaid;
        }
    }

    /**
     * The answered issues the board held still shows as it did when the save began: one a read held
     * after that changed, with a version the save never saw, stays as that read gave it.
     */
    private static List<org.fuin.porelo.issues.api.model.Issue> unchangedSince(
            final SaveMark mark,
            final Snapshot held,
            final List<org.fuin.porelo.issues.api.model.Issue> issues) {
        final Snapshot before = mark.board();
        return issues.stream()
                .filter(
                        issue -> {
                            final String id = issue.ref().value();
                            final BoardModel.ProjectItem now = held.raw().get(id);
                            final BoardModel.ProjectItem then =
                                    before == null ? null : before.raw().get(id);
                            return Objects.equals(
                                    now == null ? null : now.version(),
                                    then == null ? null : then.version());
                        })
                .toList();
    }

    /** Reads one item by name onto a board, or answers null when another board is held now. */
    private @Nullable Snapshot itemRead(final Snapshot held, final String id) {
        return itemRead(held, List.of(id));
    }

    /** Reads items by name in one read onto a board, or answers null when another is held now. */
    private @Nullable Snapshot itemRead(final Snapshot held, final List<String> ids) {
        final Set<String> issues = new LinkedHashSet<>();
        final Set<String> items = new LinkedHashSet<>();
        for (final String id : ids) {
            final Touched.Ids one = itemIds(held, id);
            issues.addAll(one.issues());
            items.addAll(one.items());
        }
        final Touched.Ids asked = new Touched.Ids(issues, items, Set.of(), Set.of());
        final long began = order.begin();
        try {
            final Snapshot fresh = merged(fetchWithChildren(held, asked), began);
            if (fresh != null) {
                forgetLaid(asked, fresh);
            }
            return fresh;
        } finally {
            synchronized (fold) {
                if (inFlight != null) {
                    pending.add(asked);
                }
            }
        }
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
        PROBED("the change check saw a change"),
        RELOAD("a read anew was asked for");

        private final String words;

        WholeRead(final String words) {
            this.words = words;
        }
    }

    private static long millis(final long from, final long to) {
        return (to - from) / 1_000_000L;
    }

    /**
     * Asks the tracker whether the project changed and reads it whole only when it did, unless the
     * tracker's rate limit is spent: then the tracker is not asked until its wait ends, and the
     * board kept is answered with a fault saying when.
     */
    @Override
    public Board poll() {
        // Never answered from what the saves hold, so a lock is seen at once.
        return CallHold.outside(this::polledOrLocked);
    }

    private Board polledOrLocked() {
        if (vaultLocked) {
            // Only the vault is asked while it is known locked: no project files, no tracker.
            final StoreException.VaultLocked still = shut();
            if (still != null) {
                return stillLocked(still);
            }
        }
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
        throw locked;
    }

    /**
     * The board held while the vault stays locked: what the saves hold was dropped when the lock
     * was seen, and nothing is asked of the project's files or the tracker until it opens.
     */
    private Board stillLocked(final StoreException.VaultLocked locked) {
        tokens.locked();
        final Snapshot current = snapshot;
        if (current != null) {
            return served(current.board());
        }
        return lockedBoard(locked);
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
            Traces.polled(Traces.Branch.SERVED);
            try {
                final Board read =
                        readAlone(
                                        () ->
                                                parts.turns()
                                                        .turn(
                                                                BoardTurns.Rank.POLL,
                                                                this::pollBesideSaves))
                                .board();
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
        Traces.polled(Traces.Branch.WAITED);
        final Snapshot current = snapshot;
        if (current == null) {
            throw new StoreException.Unreachable(
                    config.own(),
                    Objects.requireNonNullElse(pace.hold(), "the tracker asked to wait"));
        }
        return served(current.board());
    }

    /** Asks the tracker as often as a project whose changes are probed, as its pace allows. */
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

    /** When the tracker last confirmed this board; empty once another revision is held. */
    @Override
    public java.util.Optional<Instant> boardReadAt(final Board board) {
        final ReadTime read = readAt;
        return read != null && read.revision().equals(board.revision())
                ? java.util.Optional.of(read.at())
                : java.util.Optional.empty();
    }

    /** The board is held between looks, so it is confirmed when the tracker last answered. */
    @Override
    public java.util.Optional<Instant> confirmedAt(final Board board) {
        return boardReadAt(board);
    }

    /** Why the last look at the tracker failed, from the probe that made it. */
    @Override
    public java.util.Optional<org.fuin.porelo.planner.store.LookFailure> lookFailure() {
        return parts.probe().lookFailure();
    }

    /**
     * The probe's pace; while the vault is locked a third of the probe's interval, unless the
     * tracker asked for a longer wait, so an unlock is read within the interval, the read of the
     * project's files and of the tracker included.
     */
    @Override
    public Duration pollDelay(final Duration fetched, final Duration probed) {
        final Duration paced = parts.probe().pace().delay(probed);
        return vaultLocked && paced.compareTo(probed) <= 0 ? probed.dividedBy(3) : paced;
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

    /** Whether the project's board holds the field {@code Plan}, as last read. */
    @Override
    public boolean keepsPlanMarks() {
        return CallHold.noting(() -> current().config().fieldIds().containsKey(FieldNames.PLAN));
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
        final Map<String, List<Wait>> waits = new LinkedHashMap<>();
        for (final Map.Entry<String, ItemView> each : named.entrySet()) {
            final ItemView item = each.getValue();
            final List<Wait> fresh = new ArrayList<>();
            final List<BoardModel.IssueRef> now = read.blockers().get(item.issueId());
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
                        fresh.add(IssueMapping.wait(item, blocker, read.waits()));
                    }
                }
            } else {
                for (final BoardModel.IssueRef ref : now) {
                    final String boardId = boardIds.get(ref.id());
                    final org.fuin.porelo.planner.store.Issue blocking =
                            boardId == null ? null : held.board().issue(boardId).orElse(null);
                    if (blocking == null) {
                        fresh.add(IssueMapping.wait(item, ref.id(), read.waits()));
                    } else if (!item.blockedByIds().contains(ref.id())) {
                        // A blocker of the board added since the board was read, judged by it.
                        fresh.add(
                                IssueMapping.wait(
                                        item,
                                        ref.id(),
                                        Map.of(
                                                ref.id(),
                                                new Waited(
                                                        ref.link(),
                                                        held.board()
                                                                .workflow()
                                                                .closed()
                                                                .contains(blocking.state())))));
                    }
                }
            }
            fresh.addAll(carried);
            waits.put(each.getKey(), fresh);
        }
        return waits;
    }

    @Override
    public boolean addsUnlistedIssues() {
        return true;
    }

    @Override
    public boolean makesStoriesFromIssues() {
        return true;
    }

    /**
     * Judges nothing ahead on a board read through the issues interface: the write makes the one
     * read the rules need and judges them on it, right before its one execute.
     */
    @Override
    public org.fuin.porelo.planner.store.Judgment judgment(final CommandGroup group) {
        through();
        return new org.fuin.porelo.planner.store.Judgment.Held(group);
    }

    /**
     * The board's reader through the issues interface, the one way this store writes.
     *
     * @throws UnsupportedOperationException when the board is read another way, as a test's reader
     *     reads it
     */
    private TrackerBoardReader through() {
        if (parts.reader() instanceof TrackerBoardReader reader) {
            return reader;
        }
        throw new UnsupportedOperationException(PlanningStore.NOT_OFFERED);
    }

    /**
     * Writes the commands through the issues interface: planned into batches on the issues held,
     * the rules judged on the one read they ask, the batches sent in one execute, and the issues
     * the tracker answers laid on the board as they come, never read back. A rate limit that kept
     * every command from being sent refuses the save with the tracker's wait.
     */
    @Override
    public org.fuin.porelo.planner.store.GroupWritten write(
            final org.fuin.porelo.planner.store.Judgment judged, final List<Command> commands) {
        final TrackerBoardReader reader = through();
        return saving(reader, commands, () -> writtenThrough(reader, commands));
    }

    /** A save's batches as planned on the board held, with what the planning saw. */
    private record Planned(Snapshot held, Seen seen, Batches.Plan plan) {}

    /** Plans the commands on the board held now, each one's rule checked again. */
    private Planned planned(final TrackerBoardReader reader, final List<Command> commands) {
        return planned(reader, commands, true);
    }

    /**
     * Plans the commands on the board held now.
     *
     * @param checked whether each one's rule is checked again, as before a write; a look for what
     *     stands checks none, since a rule may refuse what the command itself moved on
     */
    private Planned planned(
            final TrackerBoardReader reader, final List<Command> commands, final boolean checked) {
        final Snapshot held = current();
        final ProjectConfig now = held.config();
        final Seen shown = reader.seenRead(held).following(follows);
        final List<org.fuin.porelo.issues.api.model.Issue> since =
                reader.savedSince(shown, commands);
        final Seen seen = since.isEmpty() ? shown : shown.with(since);
        // Judged as the earlier save left them; the board held stays as the tracker showed it.
        final Board board = since.isEmpty() ? held.board() : reader.laidOn(held, since).board();
        final Map<String, List<String>> planned = new LinkedHashMap<>();
        for (final Command command : commands) {
            if (command instanceof Command.SetBlockers set) {
                planned.put(set.issue(), set.blockedBy());
            }
        }
        final List<Recheck> rechecks = commands.stream().map(Command::recheck).toList();
        final org.fuin.porelo.issues.api.view.IssueSet ruled =
                RuleReads.view(rechecks, seen, planned, board)
                        .map(view -> reader.tracker().read(view))
                        .orElseGet(
                                () ->
                                        new org.fuin.porelo.issues.api.view.IssueSet(
                                                Map.of(), List.of()));
        final ReadDependencies dependencies =
                new ReadDependencies(
                        board, ruled, seen, now.workflow(), parts.storyStates(), now.options());
        Board labelled = board;
        for (final Recheck recheck : rechecks) {
            // Labels are read afresh for a look-up too: no version tells whether held ones stand.
            final boolean labels = recheck.needs().contains(Recheck.Need.LABELS);
            final org.fuin.porelo.planner.store.Dependencies given =
                    labels ? labelsNow(board, recheck.from()) : dependencies;
            if (labels) {
                labelled = given.board();
            }
            if (checked) {
                try {
                    recheck.rule().accept(given);
                } catch (final UnsupportedOperationException broken) {
                    // A store's answer that it does not offer something is never a rule's: it is a
                    // fault of the planner's own, met before anything was sent.
                    throw new StoreException.Fault(config.own(), withoutTokens(broken));
                }
            }
        }
        final Batches batches = batches(held, seen, dependencies);
        // A reason a comment holds already is never posted again, so its issue's comments are read;
        // a save without a reason reads none.
        final Batches.Plan plan =
                batches.plan(
                        missing(commands, labelled),
                        board,
                        comments(reader, batches.commentsNeeded(commands)));
        return new Planned(held, seen, plan);
    }

    /**
     * The commands, each labels correction checked on labels read afresh with the calls still
     * missing alone: one sent again after somebody set a label right makes no call for that label,
     * which the forge would refuse.
     */
    private static List<Command> missing(final List<Command> commands, final Board labelled) {
        return commands.stream()
                .<Command>map(
                        command ->
                                command instanceof Command.CorrectLabels correct
                                                && correct.recheck()
                                                        .needs()
                                                        .contains(Recheck.Need.LABELS)
                                        ? correct.only(
                                                labelled.repositoryWarning(
                                                                correct.repository(),
                                                                RepositoryWarning.TOPIC_LABELS)
                                                        .map(RepositoryWarning::calls)
                                                        .orElse(List.of()))
                                        : command)
                .toList();
    }

    /** The board with the labels of the repositories named, read afresh for a rule. */
    private org.fuin.porelo.planner.store.Dependencies labelsNow(
            final Board board, final Set<String> repositories) {
        final RepositoryLabels labels = parts.labels();
        repositories.forEach(labels::reread);
        return org.fuin.porelo.planner.store.Dependencies.of(
                board.withRepositories(labels.warnings(board.names()), board.faults()));
    }

    /**
     * Reads by name the issues a write would guard a part a save filled in of, which their versions
     * do not hold, and lays each that the tracker now gives with it as its save left it, shown at
     * the version that save answered. One the read still gives without them, or gives otherwise,
     * refuses the write as changed: a person may have changed what the save wrote, and nothing is
     * written unguarded.
     */
    private void confirmFilled(
            final TrackerBoardReader reader, final Snapshot held, final Seen seen) {
        final List<org.fuin.porelo.issues.api.model.IssueRef> refs = List.copyOf(seen.toRead());
        final Map<org.fuin.porelo.issues.api.model.IssueRef, org.fuin.porelo.issues.api.model.Issue>
                read = reader.named(held.config(), refs).issues();
        final List<org.fuin.porelo.issues.api.model.Issue> lay = new ArrayList<>();
        for (final org.fuin.porelo.issues.api.model.IssueRef ref : refs) {
            final org.fuin.porelo.issues.api.model.Issue fresh = read.get(ref);
            if (fresh == null || !reader.asMade(fresh)) {
                throw new StoreException.Changed(ids(Set.copyOf(refs)));
            }
            lay.add(fresh);
        }
        final long began = order.begin();
        merged(reader.answered(current(), lay), began);
    }

    /** The ids of issues. */
    private static List<String> ids(final Set<org.fuin.porelo.issues.api.model.IssueRef> refs) {
        return refs.stream().map(org.fuin.porelo.issues.api.model.IssueRef::value).toList();
    }

    /**
     * Runs what a save reads before it writes: a rate limit met there refuses the save with the
     * tracker's own wait, as one met by the write does, so it is sent again once the wait passed.
     */
    private <T> T read(final TrackerBoardReader reader, final Supplier<T> reading) {
        try {
            return reading.get();
        } catch (final org.fuin.porelo.issues.api.TrackerException e) {
            if (e.failure() instanceof org.fuin.porelo.issues.api.Failure.RateLimited) {
                reader.saveToldToWait(e.failure());
                throw writeRefused(config, e.failure());
            }
            throw e;
        } catch (final StoreException.Unreachable e) {
            // The reader tells a limit met by a read by name as not reachable, its wait beside it.
            if (e.retryAfter() instanceof java.time.Duration wait
                    && !(e instanceof StoreException.RateLimited)) {
                throw reader.limited(config, wait);
            }
            throw e;
        }
    }

    /** Writes the commands as {@link #write} says, under the save's own lock. */
    private org.fuin.porelo.planner.store.GroupWritten writtenThrough(
            final TrackerBoardReader reader, final List<Command> commands) {
        Planned first;
        try {
            first = read(reader, () -> planned(reader, commands));
            if (!first.seen().toRead().isEmpty()) {
                final Planned unconfirmed = first;
                first =
                        read(
                                reader,
                                () -> {
                                    confirmFilled(reader, unconfirmed.held(), unconfirmed.seen());
                                    return planned(reader, commands);
                                });
            }
        } catch (final org.fuin.porelo.issues.api.TrackerException e) {
            if (e.failure() instanceof org.fuin.porelo.issues.api.Failure.Unreachable) {
                // Only read so far: nothing of the save was sent, and all of it may go again.
                final RuntimeException why = writeRefused(config, e.failure());
                return new org.fuin.porelo.planner.store.GroupWritten(
                        commands.stream()
                                .map(
                                        command ->
                                                (org.fuin.porelo.planner.store.CommandWritten)
                                                        new org.fuin.porelo.planner.store
                                                                .CommandWritten.NotSent(
                                                                command.id(), why))
                                .toList(),
                        null);
            }
            throw e;
        }
        if (!first.seen().toRead().isEmpty()) {
            // Fail closed: a column or field is never written unguarded.
            throw new StoreException.Changed(ids(first.seen().toRead()));
        }
        final Snapshot held = first.held();
        final ProjectConfig now = held.config();
        final Batches.Plan plan = first.plan();
        final Seen window = first.seen();
        final SaveMark mark = beginSave();
        StoreException.@Nullable RateLimited limited = null;
        try {
            // From here the batches may be sent: a fault of the planner's own in the run or after
            // it is no refusal before writing.
            final PlanRun.Ran ran =
                    standing(
                            reader,
                            first,
                            commands,
                            told(
                                    now,
                                    new PlanRun(
                                                    reader.tracker(),
                                                    parts.within(),
                                                    now.options().field())
                                            .run(plan)));
            if (ran.limit() != null) {
                reader.saveToldToWait(ran.limit());
            }
            limited = limited(now, ran);
            if (limited != null) {
                throw limited;
            }
            labelsFollow(commands, ran.commands());
            // Read before the ids are told, so a made issue is named as the board names it and laid
            // with its version. The read runs outside `holding`, which only marking unread and
            // laying the answer take after it, never around a call to the tracker.
            final MadeReads.Completed completed =
                    MadeReads.of(reader, now, held, ran, commands, this::madeUnread);
            reader.filledIn(completed.filled());
            final Shown shown =
                    shown(
                            reader,
                            now,
                            window,
                            moves(commands, completed, held.board()),
                            ran.moved(),
                            completed);
            final Map<String, org.fuin.porelo.planner.store.CommandWritten> byId =
                    new LinkedHashMap<>();
            shown.commands().forEach(each -> byId.put(each.command(), told(each)));
            final List<org.fuin.porelo.planner.store.CommandWritten> ordered = new ArrayList<>();
            for (final Command command : commands) {
                final org.fuin.porelo.planner.store.CommandWritten each =
                        withTaken(command, namedByItem(now, command, byId.get(command.id())));
                ordered.add(
                        each != null
                                ? each
                                : new org.fuin.porelo.planner.store.CommandWritten.Unknown(
                                        command.id(),
                                        new IllegalStateException(
                                                "The plan left the command out")));
            }
            final @Nullable Board board =
                    shown.issues().isEmpty()
                            ? held.board()
                            : laid(now, mark, shown.issues(), ran.made().keySet());
            StoryWrites.alone(ran.stories().written(), window, plan, completed.issues())
                    .forEach(follows::wrote);
            return new org.fuin.porelo.planner.store.GroupWritten(
                    ordered, board, storiesLeft(now, ran.stories().left()));
        } catch (final RuntimeException fault) {
            if (limited != null) {
                // The one refusal that says nothing was sent: the limit kept every command back.
                throw limited;
            }
            // The batches were sent: whatever fails after them, a refusal of its own kind too, is
            // no refusal before writing, so every command may stand; the board held stays, and no
            // board is answered.
            final StoreException.PartlySaved told =
                    new StoreException.PartlySaved(
                            now.own(),
                            List.of(),
                            "the save failed after it was sent, and the tracker may have written"
                                    + " it");
            told.initCause(withoutTokens(fault));
            return new org.fuin.porelo.planner.store.GroupWritten(
                    commands.stream()
                            .map(
                                    command ->
                                            (org.fuin.porelo.planner.store.CommandWritten)
                                                    new org.fuin.porelo.planner.store.CommandWritten
                                                            .Unknown(command.id(), told))
                            .toList(),
                    null);
        }
    }

    @Override
    public org.fuin.porelo.planner.store.Basis followed(
            final org.fuin.porelo.planner.store.Basis seen) {
        return follows.of(seen);
    }

    /** Logs each story whose Status the tracker did not write, and tells whether there is one. */
    private static boolean storiesLeft(
            final ProjectConfig now,
            final Map<org.fuin.porelo.issues.api.model.IssueId, String> left) {
        left.forEach(
                (story, why) ->
                        LOG.warn(
                                "A save of project {} stands, but the tracker did not write the"
                                        + " Status of its story {}: {}",
                                now.own(),
                                story,
                                scrubbed(why)));
        return !left.isEmpty();
    }

    /**
     * The run with its conflicts told unchanged when the whole save stands: every other command was
     * written or stood, and the issues the tracker answered hold all that each refused one asks, so
     * nothing is left to write and nobody's change is written over. A save any part of which
     * differs keeps its conflicts, and so does one whose comments would have to be read to tell.
     */
    private PlanRun.Ran standing(
            final TrackerBoardReader reader,
            final Planned planned,
            final List<Command> commands,
            final PlanRun.Ran ran) {
        final Set<String> refused = new LinkedHashSet<>();
        for (final org.fuin.porelo.planner.store.CommandWritten each : ran.commands()) {
            if (each instanceof org.fuin.porelo.planner.store.CommandWritten.Conflict) {
                refused.add(each.command());
            } else if (!each.stands()) {
                return ran;
            }
        }
        if (refused.isEmpty()) {
            return ran;
        }
        final List<Command> asked =
                commands.stream().filter(command -> refused.contains(command.id())).toList();
        final Map<org.fuin.porelo.issues.api.model.IssueRef, org.fuin.porelo.issues.api.model.Issue>
                fresh = new LinkedHashMap<>();
        ran.issues().forEach(issue -> fresh.put(issue.ref(), issue));
        try {
            final Snapshot held = planned.held();
            final ProjectConfig now = held.config();
            final Seen seen = planned.seen().with(ran.issues());
            for (final Command command : asked) {
                final org.fuin.porelo.issues.api.model.@Nullable Issue seenNow =
                        seen.find(org.fuin.porelo.planner.store.Rebasing.target(command));
                if (command instanceof Command.SaveResult
                        || seenNow == null
                        || !fresh.containsKey(seenNow.ref())
                        || seen.filledIn(seenNow)) {
                    // Only what the tracker answered of the very item tells that it stands, and a
                    // stage's result leaves out a part it cannot write.
                    return ran;
                }
            }
            final Board board = reader.laidOn(held, ran.issues()).board();
            final Batches batches =
                    batches(
                            held,
                            seen,
                            new ReadDependencies(
                                    board,
                                    new org.fuin.porelo.issues.api.view.IssueSet(
                                            Map.of(), List.of()),
                                    seen,
                                    now.workflow(),
                                    parts.storyStates(),
                                    now.options()));
            if (!batches.commentsNeeded(asked).isEmpty()
                    || !batches.plan(asked, board, Map.of()).unchanged().containsAll(refused)) {
                return ran;
            }
        } catch (final RuntimeException unjudged) {
            // It could not be written on what stands now, so nothing says that it stands.
            LOG.debug(
                    "A refused save could not be judged on what stands: {}",
                    unjudged.getClass().getSimpleName());
            return ran;
        }
        return new PlanRun.Ran(
                ran.commands().stream()
                        .map(
                                each ->
                                        refused.contains(each.command())
                                                ? new org.fuin.porelo.planner.store.CommandWritten
                                                        .Unchanged(each.command())
                                                : each)
                        .toList(),
                ran.issues(),
                ran.failures(),
                ran.made(),
                ran.moved(),
                ran.limit(),
                ran.stories());
    }

    /**
     * Has the labels kept follow each labels correction sent, so its warning goes with the save:
     * one told written is laid on them, and one that may stand in part or whole has its
     * repository's labels read again.
     */
    private void labelsFollow(
            final List<Command> commands,
            final List<org.fuin.porelo.planner.store.CommandWritten> written) {
        final Map<String, org.fuin.porelo.planner.store.CommandWritten> told =
                new LinkedHashMap<>();
        written.forEach(each -> told.put(each.command(), each));
        for (final Command command : commands) {
            if (!(command instanceof Command.CorrectLabels correct)) {
                continue;
            }
            switch (told.get(correct.id())) {
                case org.fuin.porelo.planner.store.CommandWritten.Done _ ->
                        parts.labels().written(correct.repository(), correct.calls());
                case org.fuin.porelo.planner.store.CommandWritten.Unchanged _ ->
                        parts.labels().written(correct.repository(), correct.calls());
                case org.fuin.porelo.planner.store.CommandWritten.NotSent _ -> {
                    // Nothing was made, so the labels kept still stand.
                }
                case null, default -> labelsReadAgain(correct.repository());
            }
        }
    }

    private void labelsReadAgain(final String repository) {
        try {
            parts.labels().reread(repository);
        } catch (final RuntimeException e) {
            // The fault the read noted stands for the labels; the correction's own refusal is what
            // the person is told.
            LOG.debug(
                    "The labels after a correction could not be read again: {}",
                    e.getClass().getSimpleName());
        }
    }

    /**
     * A write's answer with each move compared with what the tracker shows.
     *
     * @param commands each command's outcome, a move the tracker does not show told unknown
     * @param issues the issues to lay on the board, one read again as that read gives it
     */
    private record Shown(
            List<org.fuin.porelo.planner.store.CommandWritten> commands,
            List<org.fuin.porelo.issues.api.model.Issue> issues) {}

    /**
     * The state each command told written or unchanged leaves an item of its own in; a story's is
     * its issues', and its own only in an open state with no issue left.
     */
    private static Map<String, String> moves(
            final List<Command> commands, final MadeReads.Completed completed, final Board judged) {
        final Set<String> done = new LinkedHashSet<>();
        for (final org.fuin.porelo.planner.store.CommandWritten each : completed.commands()) {
            if (each instanceof org.fuin.porelo.planner.store.CommandWritten.Done
                    || each instanceof org.fuin.porelo.planner.store.CommandWritten.Unchanged) {
                done.add(each.command());
            }
        }
        final Map<String, String> moves = new LinkedHashMap<>();
        for (final Command command : commands) {
            if (command instanceof Command.Write write && done.contains(command.id())) {
                final String own = write.writes().stories().get(write.target());
                final String state =
                        own != null
                                        && !judged.workflow().closed().contains(own)
                                        && judged.noIssueLeft(write.target())
                                ? own
                                : write.writes().issues().get(write.target());
                if (state != null) {
                    moves.put(command.id() + "\u0000" + write.target(), state);
                }
            }
        }
        return moves;
    }

    /**
     * Compares each move told written or unchanged with the state the tracker shows its issue in,
     * and reads once by name those the answer does not show there: a move is saved only once the
     * tracker shows it. A move into a closed state whose column the tracker did not tell written is
     * read too, since only a copy held before the save says that its state stands. One the read
     * does not show is told unknown, so it is looked up and never taken for saved.
     *
     * @param moves the state each move set, by the command's id and the issue's id
     * @param moved the issues whose column the tracker told written
     */
    private Shown shown(
            final TrackerBoardReader reader,
            final ProjectConfig now,
            final Seen seen,
            final Map<String, String> moves,
            final Set<org.fuin.porelo.issues.api.model.IssueRef> moved,
            final MadeReads.Completed completed) {
        final Map<String, org.fuin.porelo.issues.api.model.Issue> issues = new LinkedHashMap<>();
        completed.issues().forEach(issue -> issues.put(issue.ref().value(), issue));
        final Map<String, org.fuin.porelo.issues.api.model.IssueRef> toRead = new LinkedHashMap<>();
        moves.forEach(
                (move, state) -> {
                    final org.fuin.porelo.issues.api.model.IssueRef ref =
                            seen.ref(move.substring(move.indexOf('\u0000') + 1));
                    final org.fuin.porelo.issues.api.model.@Nullable Issue answered =
                            issues.get(ref.value());
                    final boolean heldAlone =
                            now.workflow().closed().contains(state) && !moved.contains(ref);
                    if (answered == null || heldAlone || !standsIn(now, answered, state)) {
                        toRead.put(move, ref);
                    }
                });
        if (toRead.isEmpty()) {
            return new Shown(completed.commands(), completed.issues());
        }
        final Map<String, org.fuin.porelo.issues.api.model.Issue> read = new LinkedHashMap<>();
        try {
            reader.named(now, List.copyOf(new LinkedHashSet<>(toRead.values())))
                    .issues()
                    .forEach((ref, issue) -> read.put(ref.value(), issue));
        } catch (final RuntimeException unread) {
            LOG.info(
                    "The issues a save moved could not be read by name: {}",
                    unread.getClass().getSimpleName());
        }
        issues.putAll(read);
        final Map<String, org.fuin.porelo.planner.store.CommandWritten> unshown =
                new LinkedHashMap<>();
        toRead.forEach(
                (move, ref) -> {
                    final org.fuin.porelo.issues.api.model.@Nullable Issue fresh =
                            read.get(ref.value());
                    if (fresh == null
                            || !standsIn(now, fresh, Objects.requireNonNull(moves.get(move)))) {
                        final org.fuin.porelo.issues.api.model.@Nullable Issue last =
                                issues.get(ref.value());
                        final String command = move.substring(0, move.indexOf('\u0000'));
                        unshown.put(
                                command,
                                new org.fuin.porelo.planner.store.CommandWritten.Unknown(
                                        command,
                                        new StoreException.PartlySaved(
                                                now.own(),
                                                List.of(),
                                                "the tracker took the move of "
                                                        + ref.value()
                                                        + " and does not show it"),
                                        false,
                                        List.of(),
                                        last == null
                                                ? null
                                                : new org.fuin.porelo.planner.store.Version(
                                                        TrackerBoardReader.shown(last.version()))));
                    }
                });
        return new Shown(
                completed.commands().stream()
                        .map(each -> unshown.getOrDefault(each.command(), each))
                        .toList(),
                List.copyOf(issues.values()));
    }

    /**
     * Whether an issue stands as a move into a state leaves it: in its column, and closed with the
     * state's reason for a closed state. Its open or closed state beside an open column is the
     * landing's, which a move between open states leaves alone.
     */
    private static boolean standsIn(
            final ProjectConfig config,
            final org.fuin.porelo.issues.api.model.Issue issue,
            final String state) {
        if (!state.equals(issue.column())) {
            return false;
        }
        final int closed = config.workflow().closed().indexOf(state);
        if (closed < 0) {
            return true;
        }
        final boolean notPlanned =
                issue.closeReason() == org.fuin.porelo.issues.api.model.CloseReason.NOT_PLANNED;
        return !issue.open() && notPlanned == closed > 0;
    }

    /**
     * Reads the items a command names afresh and plans it on them: what the plan leaves out stands,
     * so a save in doubt is told by the same plan that would write it. It is told by the values it
     * wants standing, never by the versions it was judged on, which its own write moved on.
     */
    @Override
    public org.fuin.porelo.planner.store.@Nullable Sought sought(final Command command) {
        final Snapshot held = snapshot;
        if (held == null) {
            return null;
        }
        final TrackerBoardReader reader = through();
        return CallHold.outside(
                () ->
                        guarded(
                                () ->
                                        parts.turns()
                                                .turn(
                                                        BoardTurns.Rank.SAVE,
                                                        () -> soughtOn(reader, held, command))));
    }

    private org.fuin.porelo.planner.store.Sought soughtOn(
            final TrackerBoardReader reader, final Snapshot held, final Command command) {
        if (command instanceof Command.Comment comment) {
            return new org.fuin.porelo.planner.store.Sought(
                    false, false, written(reader, held, comment), Set.of());
        }
        final boolean makes = command instanceof Command.Create;
        final Set<String> alike =
                makes ? alike(reader.seenRead(held), held.config(), command) : Set.of();
        if (makes && alike.isEmpty()) {
            return new org.fuin.porelo.planner.store.Sought(false, false, List.of(), alike);
        }
        Snapshot read = held;
        if (!makes) {
            // A run's figures carry no version, yet their issue's fields tell what is left to add.
            final Set<String> named =
                    command instanceof Command.AddFigures add
                            ? Set.of(add.issue())
                            : command.basis().items().keySet();
            final List<String> items =
                    named.stream()
                            .filter(
                                    id ->
                                            held.items().containsKey(id)
                                                    && (held.board().story(id).isPresent()
                                                            || held.board().issue(id).isPresent()))
                            .toList();
            if (!items.isEmpty()) {
                read = itemsRead(held, items);
            }
        }
        final Map<String, org.fuin.porelo.planner.store.Version> now = new LinkedHashMap<>();
        for (final String id : command.basis().items().keySet()) {
            final org.fuin.porelo.planner.store.@Nullable Version version =
                    org.fuin.porelo.planner.store.Rebasing.left(read.board(), id);
            if (version != null) {
                now.put(id, version);
            }
        }
        final Planned planned;
        try {
            planned =
                    planned(
                            reader,
                            List.of(org.fuin.porelo.planner.store.Rebasing.of(command, now)),
                            false);
        } catch (final StoreException refused) {
            // It could not be written now, so nothing says that it stands.
            return new org.fuin.porelo.planner.store.Sought(false, false, List.of(), alike);
        }
        final boolean nothing = planned.plan().unchanged().contains(command.id());
        if (!makes) {
            return new org.fuin.porelo.planner.store.Sought(
                    nothing, !nothing && moved(read, command), List.of(), Set.of());
        }
        // A create takes what an earlier try of it made and finishes it; it makes a new item only
        // beside ones made before that try.
        final boolean anew =
                planned.plan().batches().stream()
                        .flatMap(each -> each.batch().commands().stream())
                        .filter(
                                org.fuin.porelo.issues.api.command.Command.CreateIssue.class
                                        ::isInstance)
                        .map(org.fuin.porelo.issues.api.command.Command.CreateIssue.class::cast)
                        .anyMatch(
                                create ->
                                        create.title().equals(Batches.title(command))
                                                && (command instanceof Command.CreateIssue
                                                        || create.type() != null));
        return new org.fuin.porelo.planner.store.Sought(
                nothing || anew, !nothing && !anew, List.of(), alike);
    }

    /** Whether the issue a move names stands in its new state already, with something missing. */
    private static boolean moved(final Snapshot read, final Command command) {
        return command instanceof Command.Write write
                && write.writes().issues().get(write.target()) instanceof String state
                && read.board()
                        .issue(write.target())
                        .filter(issue -> state.equals(issue.state()))
                        .isPresent();
    }

    /**
     * When the comments of exactly the text were written; null when the tracker names no author of
     * one, which is never taken for the planner's own.
     */
    private static @Nullable List<Instant> written(
            final TrackerBoardReader reader, final Snapshot held, final Command.Comment comment) {
        final org.fuin.porelo.issues.api.model.@Nullable Issue seen =
                reader.seenRead(held).find(comment.issue());
        if (seen == null) {
            return null;
        }
        final List<Instant> times = new ArrayList<>();
        for (final org.fuin.porelo.issues.api.model.Comment each :
                reader.tracker()
                        .read(new org.fuin.porelo.issues.api.view.View.Comments(seen.ref()))) {
            if (Batches.plain(each.text()).equals(Batches.plain(comment.text()))) {
                if (each.author() == null) {
                    return null;
                }
                times.add(each.written());
            }
        }
        return List.copyOf(times);
    }

    /** The items held that a create of exactly this title and text in its repository made. */
    private static Set<String> alike(
            final Seen seen, final ProjectConfig config, final Command command) {
        final org.fuin.porelo.issues.api.model.ScopeRef scope;
        final String body;
        switch (command) {
            case Command.CreateIssue create -> {
                scope = Scopes.of(config, create.issue().repository());
                body = NewItemTexts.issueBody(create.issue());
            }
            case Command.CreateIdea create -> {
                scope = Scopes.of(config, config.own());
                body = NewItemTexts.storyBody(create.idea(), "");
            }
            case Command.CreateStory create -> {
                scope = Scopes.of(config, config.own());
                body =
                        NewItemTexts.storyBody(
                                new org.fuin.porelo.planner.store.NewIdea(
                                        create.story().title(),
                                        create.story().gain(),
                                        create.story().test(),
                                        create.story().priority(),
                                        List.of()),
                                create.story().marker());
            }
            default -> {
                return Set.of();
            }
        }
        final Set<String> found = new LinkedHashSet<>();
        for (final String id : seen.ids()) {
            final org.fuin.porelo.issues.api.model.Issue item = seen.issue(id);
            if (scope.equals(item.scope())
                    && Batches.title(command).equals(item.title())
                    && Batches.plain(body).equals(Batches.plain(item.body()))) {
                found.add(id);
            }
        }
        return Set.copyOf(found);
    }

    /**
     * Lays a write's answer on the board held, or answers no board when it cannot be laid: what the
     * tracker wrote stands whatever becomes of the board, and the next look shows it.
     */
    private @Nullable Board laid(
            final ProjectConfig now,
            final SaveMark mark,
            final List<org.fuin.porelo.issues.api.model.Issue> issues,
            final Set<org.fuin.porelo.issues.api.model.IssueRef> made) {
        try {
            return answered(mark, issues, made, now.workflow().states().getFirst());
        } catch (final RuntimeException unlaid) {
            LOG.warn(
                    "A save of project {} stands, but its answer could not be laid on the board: {}",
                    now.own(),
                    unlaid.getClass().getSimpleName());
            return null;
        }
    }

    /** The mapping of the planner's commands onto batches, on the issues held. */
    private Batches batches(
            final Snapshot held, final Seen seen, final ReadDependencies dependencies) {
        final ProjectConfig now = held.config();
        return new Batches(
                seen,
                now.workflow(),
                repository -> Scopes.of(now, repository),
                Scopes.of(now, now.own()),
                (story, priority) -> nextRank(dependencies, story, priority),
                now.options(),
                now.fieldIds().containsKey(FieldNames.PLAN),
                now.takes(),
                new StoryColumns(
                        parts.storyStates(),
                        now.optionIds().getOrDefault(FieldNames.STATUS, Map.of()).keySet()));
    }

    /** Reads the comments of the issues named, each with its own read. */
    private static Map<
                    org.fuin.porelo.issues.api.model.IssueRef,
                    List<org.fuin.porelo.issues.api.model.Comment>>
            comments(
                    final TrackerBoardReader reader,
                    final Set<org.fuin.porelo.issues.api.model.IssueRef> needed) {
        final Map<
                        org.fuin.porelo.issues.api.model.IssueRef,
                        List<org.fuin.porelo.issues.api.model.Comment>>
                read = new LinkedHashMap<>();
        for (final org.fuin.porelo.issues.api.model.IssueRef ref : needed) {
            read.put(
                    ref,
                    reader.tracker().read(new org.fuin.porelo.issues.api.view.View.Comments(ref)));
        }
        return read;
    }

    /** The refusal of a run a rate limit kept from sending anything, or null for any other run. */
    private static StoreException.@Nullable RateLimited limited(
            final ProjectConfig config, final PlanRun.Ran ran) {
        final java.util.Optional<Duration> wait = ran.retryAfter();
        if (wait.isPresent()
                && ran.commands().stream()
                        .allMatch(
                                org.fuin.porelo.planner.store.CommandWritten.NotSent.class
                                        ::isInstance)) {
            return new StoreException.RateLimited(
                    config.own(), "the tracker limited its calls", wait.get());
        }
        return null;
    }

    /** The rank after the highest an item of the kind and priority holds, 1 for the first. */
    private static int nextRank(
            final ReadDependencies dependencies, final boolean story, final String priority) {
        return (int)
                        dependencies.ranks(story, priority).stream()
                                .mapToDouble(Double::doubleValue)
                                .max()
                                .orElse(0)
                + 1;
    }

    /**
     * Writes a comment beside every other save; the board shows no comment, so it is not read again
     * and the board kept stays.
     */
    @Override
    public void comment(final String issue, final String text) {
        final TrackerBoardReader reader = through();
        saving(
                reader,
                List.of(new Command.Comment("comment", issue, text)),
                () -> {
                    commented(reader, issue, text);
                    return null;
                });
    }

    /**
     * Writes one comment through the issues interface, as one batch of one {@code AddComment} in
     * one execute; the board shows no comment, so nothing is laid on it.
     */
    private void commented(final TrackerBoardReader reader, final String issue, final String text) {
        final org.fuin.porelo.issues.api.model.@Nullable Issue seen =
                reader.seenRead(current()).find(issue);
        final org.fuin.porelo.issues.api.model.IssueRef ref =
                seen == null ? new org.fuin.porelo.issues.api.model.IssueRef(issue) : seen.ref();
        final org.fuin.porelo.issues.api.command.Batch batch =
                new org.fuin.porelo.issues.api.command.Batch(
                        new org.fuin.porelo.issues.api.model.BatchId("comment"),
                        List.of(
                                new org.fuin.porelo.issues.api.command.Command.AddComment(
                                        new org.fuin.porelo.issues.api.model.CommandId("comment"),
                                        ref,
                                        text)));
        final ProjectConfig now = current().config();
        final List<org.fuin.porelo.issues.api.command.BatchResult> answered;
        try {
            answered = reader.tracker().execute(List.of(batch), parts.within());
        } catch (final org.fuin.porelo.issues.api.TrackerException e) {
            reader.saveToldToWait(e.failure());
            throw writeRefused(now, e.failure());
        }
        for (final org.fuin.porelo.issues.api.command.BatchResult result : answered) {
            switch (result) {
                case org.fuin.porelo.issues.api.command.BatchResult.Written written -> {
                    if (!written.whole()) {
                        final org.fuin.porelo.issues.api.Failure.@Nullable RateLimited limit =
                                PlanRun.limit(answered);
                        if (limit != null) {
                            reader.saveToldToWait(limit);
                        }
                        throw new StoreException.Unreadable(
                                now.own(), "the comment on " + issue + " was not written");
                    }
                }
                case org.fuin.porelo.issues.api.command.BatchResult.NotWritten not -> {
                    reader.saveToldToWait(not.why());
                    throw writeRefused(now, not.why());
                }
                case org.fuin.porelo.issues.api.command.BatchResult.Conflict conflict ->
                        throw new StoreException.Unreadable(
                                now.own(), "the comment on " + issue + " met a conflict");
            }
        }
    }

    @Override
    public java.util.Optional<org.fuin.porelo.planner.store.AttachmentLimits> attachmentLimits() {
        return guarded(
                () -> java.util.Optional.ofNullable(current().config().takes().attachments()));
    }

    @Override
    public String upload(
            final String item,
            final java.nio.file.Path file,
            final String name,
            final String contentType) {
        final TrackerBoardReader reader = through();
        return transferred(
                item,
                (tracker, ref) -> {
                    reader.refuseInsideWait(current().config());
                    try {
                        return tracker.attach(ref, file, name, contentType).toString();
                    } catch (final org.fuin.porelo.issues.api.TrackerException e) {
                        reader.saveToldToWait(e.failure());
                        throw e;
                    }
                });
    }

    @Override
    public org.fuin.porelo.planner.store.@Nullable FetchedAttachment fetch(
            final String item, final String address, final java.nio.file.Path into) {
        return transferred(
                item,
                (tracker, ref) -> {
                    try {
                        final org.fuin.porelo.issues.api.model.FetchedAttachment fetched =
                                tracker.fetch(ref, URI.create(address), into);
                        return new org.fuin.porelo.planner.store.FetchedAttachment(
                                fetched.name(), fetched.contentType());
                    } catch (final org.fuin.porelo.issues.api.TrackerException e) {
                        if (e.failure() instanceof org.fuin.porelo.issues.api.Failure.NotFound) {
                            return null;
                        }
                        throw e;
                    }
                });
    }

    /**
     * Runs a transfer of an item's file beside every save: it changes nothing on the board, so
     * neither the queue nor the board's turn waits for it.
     */
    private <T extends @Nullable Object> T transferred(
            final String item,
            final java.util.function.BiFunction<
                            org.fuin.porelo.issues.api.IssueTracker,
                            org.fuin.porelo.issues.api.model.IssueRef,
                            T>
                    call) {
        final TrackerBoardReader reader = through();
        return guarded(
                () -> {
                    final Snapshot held = current();
                    try {
                        return call.apply(reader.tracker(), reader.seenRead(held).ref(item));
                    } catch (final FunctionNotSupported none) {
                        throw new UnsupportedOperationException(PlanningStore.NOT_OFFERED, none);
                    } catch (final org.fuin.porelo.issues.api.TrackerException e) {
                        throw writeRefused(held.config(), e.failure());
                    }
                });
    }

    /** A tracker's words free of the tokens the call carried. */
    private static String scrubbed(final String words) {
        return Scrubbed.text(words, tokensToScrub());
    }

    /** A tracker's failure of a write as the store refuses it, a rate limit with its wait. */
    private static StoreException writeRefused(
            final ProjectConfig config, final org.fuin.porelo.issues.api.Failure failure) {
        return switch (failure) {
            case org.fuin.porelo.issues.api.Failure.RateLimited limited ->
                    new StoreException.RateLimited(
                            config.own(), scrubbed(limited.message()), limited.retryAfter());
            case org.fuin.porelo.issues.api.Failure.CredentialRefused ignored ->
                    new StoreException.NoForgeAccess(config.forge().toString(), null);
            case org.fuin.porelo.issues.api.Failure.Unreachable unreachable ->
                    new StoreException.Unreachable(config.own(), scrubbed(unreachable.message()));
            case org.fuin.porelo.issues.api.Failure.Internal internal ->
                    new StoreException.Unreachable(config.own(), scrubbed(internal.message()));
            case org.fuin.porelo.issues.api.Failure.NotLoaded notLoaded ->
                    new StoreException.Unreachable(config.own(), scrubbed(notLoaded.message()));
            case org.fuin.porelo.issues.api.Failure.Refused refused ->
                    new StoreException.NotSavable(config.own(), scrubbed(refused.message()));
            case org.fuin.porelo.issues.api.Failure.Invalid invalid ->
                    new StoreException.NotSavable(config.own(), scrubbed(invalid.message()));
            case org.fuin.porelo.issues.api.Failure.NotSupported unsupported ->
                    new StoreException.NotSavable(config.own(), scrubbed(unsupported.message()));
            case org.fuin.porelo.issues.api.Failure.NotFound missing ->
                    new StoreException.NotSavable(config.own(), scrubbed(missing.message()));
        };
    }

    /**
     * A command the tracker refused, named by the item it writes rather than the repository, so the
     * caller tells that item alone refused and the others of the save as they stand.
     */
    private static org.fuin.porelo.planner.store.@Nullable CommandWritten namedByItem(
            final ProjectConfig config,
            final Command command,
            final org.fuin.porelo.planner.store.@Nullable CommandWritten written) {
        final String item = org.fuin.porelo.planner.store.Rebasing.target(command);
        if (item.isEmpty()) {
            return written;
        }
        if (written instanceof org.fuin.porelo.planner.store.CommandWritten.Failed failed
                && failed.why() instanceof StoreException.NotSavable refused
                && config.own().equals(refused.subject())) {
            return new org.fuin.porelo.planner.store.CommandWritten.Failed(
                    failed.command(),
                    new StoreException.NotSavable(item, String.valueOf(refused.getMessage())));
        }
        return written;
    }

    /**
     * A new story's outcome naming the issues it took, in the order the command names them: it made
     * none of them, so what it made names them not.
     */
    private static org.fuin.porelo.planner.store.@Nullable CommandWritten withTaken(
            final Command command,
            final org.fuin.porelo.planner.store.@Nullable CommandWritten written) {
        if (command instanceof Command.CreateStory story
                && written instanceof org.fuin.porelo.planner.store.CommandWritten.Done done
                && done.created() instanceof CommandOutcome.Created made
                && made.issues().isEmpty()) {
            return new org.fuin.porelo.planner.store.CommandWritten.Done(
                    done.command(),
                    new CommandOutcome.Created(made.item(), story.story().existing()));
        }
        return written;
    }

    /** A command's outcome, an issue it made named only by an id a board can hold. */
    private static org.fuin.porelo.planner.store.CommandWritten told(
            final org.fuin.porelo.planner.store.CommandWritten written) {
        if (written instanceof org.fuin.porelo.planner.store.CommandWritten.Partly partly
                && partly.created() != null) {
            // What stands of a create is named as a whole one's is, so nobody makes it again.
            return told(
                                    new org.fuin.porelo.planner.store.CommandWritten.Done(
                                            partly.command(), partly.created()))
                            instanceof org.fuin.porelo.planner.store.CommandWritten.Done named
                    ? new org.fuin.porelo.planner.store.CommandWritten.Partly(
                            partly.command(), partly.why(), named.created())
                    : partly;
        }
        if (written instanceof org.fuin.porelo.planner.store.CommandWritten.Done done
                && done.created() != null
                && !(Ids.isIssue(done.created().item())
                        && done.created().issues().stream().allMatch(Ids::isIssue))) {
            // No id a board can hold: the create stood, so it is told as made with nothing named,
            // which the caller answers as saved without its name, never as failed.
            LOG.info("A create stood and what it made has no id a board can hold");
            return new org.fuin.porelo.planner.store.CommandWritten.Done(done.command(), null);
        }
        return written;
    }

    @Override
    public Map<String, String> callerComments(
            final String caller,
            final Map<String, String> from,
            final List<Command> written,
            final Map<String, CommandOutcome.Created> created) {
        return CallerRecord.texts(caller, from, written, created);
    }

    @Override
    public Map<String, String> stood(final org.fuin.porelo.planner.store.Issue issue) {
        return org.fuin.porelo.planner.store.issues.ResultParts.stood(issue);
    }

    @Override
    public List<String> taken(
            final org.fuin.porelo.planner.store.Issue now,
            final StageResult result,
            final Map<String, String> stood) {
        return org.fuin.porelo.planner.store.issues.ResultParts.taken(now, result, stood);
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
            return java.util.Optional.of(new ReadProgress(asked, 0, null, null, "the tracker"));
        }
        return java.util.Optional.empty();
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
                final long began = order.begin();
                final Reread delta = parts.reader().fetch(configNow(), before, wrote, Map.of());
                final Snapshot fresh = merged(delta, began);
                if (fresh != null) {
                    forgetLaid(wrote, fresh);
                }
            } catch (final RuntimeException e) {
                // The board and what it names unread are kept, never dropped for a failed read:
                // the next look or save reads them again. Once the read failed in a row as often
                // as the bound, the poll goes on and answers the board with them named unread.
                final int tries = ++unreadTries;
                if (tries < UNREAD_TRIES) {
                    throw refused(e);
                }
                LOG.info(
                        "The items saves left unread failed to read by name {} times in a row;"
                                + " the board is answered with them named unread: {}",
                        tries,
                        e.getClass().getSimpleName());
            }
        }
        final ProjectConfig now;
        final Snapshot current = snapshot;
        final boolean same;
        try {
            now = configNow();
            if (current == null) {
                return wholeBesideSaves(now, true, WholeRead.FIRST);
            }
            if (!current.config().standsUnder(now)) {
                // Changed files are read at once, never held back by a failed read's wait.
                return wholeBesideSaves(now, true, WholeRead.CONFIG);
            }
            final long lookBegan = order.begin();
            final Instant lookAt = parts.reader().now();
            final Snapshot looked = parts.probe().look(current);
            same = looked == current;
            if (same) {
                confirmedAt(lookAt, current);
            }
            if (!same) {
                // The board the look answered, with its token beside it: held together or not.
                final Snapshot lists = looked;
                final Snapshot held = lists == null ? null : listsHeld(current, lists, lookBegan);
                if (held != null) {
                    Traces.polled(Traces.Branch.LOOK);
                    Traces.laid(changed(current, held));
                    confirmedAt(lookAt, held);
                    return held;
                }
                final Snapshot newer = snapshot;
                if (lists != null && newer != null && newer != current) {
                    // A save held a newer board while the look was answered; the token stays
                    // where that board's own look left it, so the next look asks from there again
                    // and this change is not lost by leaving out a whole read now.
                    parts.probe().dropped();
                    LOG.info(
                            "A save held a newer board during the look; the board is not read"
                                    + " whole, the next look asks again");
                    return newer;
                }
            }
        } catch (final RuntimeException e) {
            throw refused(e);
        }
        // The probe saw the change and keeps its tags for the board this read gives.
        return same
                ? waitsBesideSaves(now, current)
                : polledWhole(now, false, WholeRead.PROBED, current);
    }

    /** The longest wait before a poll reads a board held whole again after failed whole reads. */
    private static final Duration WHOLE_AGAIN_MOST = Duration.ofMinutes(16);

    /**
     * A poll's whole read of a board held: after a failed one, not again before its wait passed,
     * which doubles from one minute with each failure in a row up to {@link #WHOLE_AGAIN_MOST}.
     * Inside the wait the board held stays shown, marked unconfirmed by the failure. A refusal that
     * is not the tracker's, a locked vault among them, waits for nothing.
     */
    private Snapshot polledWhole(
            final ProjectConfig now,
            final boolean whole,
            final WholeRead why,
            final Snapshot current) {
        final Instant at = parts.reader().now();
        final Instant again = wholeAgainAt;
        if (again != null && at.isBefore(again)) {
            Traces.polled(Traces.Branch.WAITED);
            return current;
        }
        try {
            return wholeBesideSaves(now, whole, why);
        } catch (final StoreException.Unreachable e) {
            // The tracker could not be read, a rate limit among it: the board held stays.
            wholeFailed(at);
            throw e;
        }
    }

    /**
     * Counts a failed whole read that began at the time given, once: polls that joined the same
     * read find the wait it set already standing after that time.
     */
    private void wholeFailed(final Instant began) {
        final Duration bounded;
        synchronized (wholeWait) {
            final Instant again = wholeAgainAt;
            if (again != null && again.isAfter(began)) {
                return;
            }
            final int failures = Math.min(wholeFailures + 1, 5);
            wholeFailures = failures;
            final Duration wait = Duration.ofMinutes(1L << (failures - 1));
            bounded = wait.compareTo(WHOLE_AGAIN_MOST) > 0 ? WHOLE_AGAIN_MOST : wait;
            wholeAgainAt = parts.reader().now().plus(bounded);
        }
        LOG.info(
                "The board held stays shown; it is read whole again after {} s at the earliest",
                bounded.toSeconds());
    }

    private void clearWholeWait() {
        synchronized (wholeWait) {
            wholeAgainAt = null;
            wholeFailures = 0;
        }
    }

    /**
     * Notes the time a look began, as the time the tracker last confirmed the board held, while the
     * board held is the one the look answered. A board a save held meanwhile keeps its time.
     */
    private void confirmedAt(final Instant at, final Snapshot looked) {
        if (!parts.probe().confirmsByLook() || parts.probe().lookFailure().isPresent()) {
            // A look that left part of the board unasked confirms nothing.
            return;
        }
        synchronized (holding) {
            final Snapshot held = snapshot;
            if (held == looked) {
                readAt = new ReadTime(held.board().revision(), at);
            }
        }
    }

    /**
     * Holds the board a look answered (its delta, its lists off the board, or both laid on), when
     * the board the look was made for is still the one held, as the tracker's cache answers it;
     * null when a save held another board meanwhile.
     *
     * @param looked the board the look was made for
     * @param lists the board the look's answer gives
     * @param began when the look began, from {@link ReadOrder#begin()}
     * @return the board held, or null
     */
    private @Nullable Snapshot listsHeld(
            final Snapshot looked, final Snapshot lists, final long began) {
        synchronized (holding) {
            if (snapshot != looked) {
                return null;
            }
            LOG.info("The look's answer is laid on the board held; the board is not read whole");
            Snapshot board = lists;
            if (!lists.config().projectId().isEmpty() && order.takesWhole(began)) {
                // The look's answer stands for the whole board as the tracker held it when the
                // look began; only what was laid after that is laid over it.
                final Reread over = order.over(lists, began);
                if (over != null) {
                    board = parts.reader().apply(lists, over);
                }
            }
            holdNow(board, null);
            // The token is the tracker's answer, under what was laid over it since the look began.
            parts.probe().held(lists);
            return board;
        }
    }

    /**
     * Reads again the state of the issues the board waits on outside the project, and whether the
     * parents outside it are archived, when the probe says one of their repositories changed, so a
     * blocker closed there offers its issue at this look; the board is the one given when nothing
     * lies outside or nothing changed.
     */
    private Snapshot waitsBesideSaves(final ProjectConfig now, final Snapshot board) {
        try {
            if (board.waits().isEmpty() && board.parents().isEmpty()
                    || !parts.probe().waitsChanged(board)) {
                return board;
            }
        } catch (final RuntimeException e) {
            throw refused(e);
        }
        // the tracker is asked before the fold, which only lays the answer on the board in memory.
        final long began = order.begin();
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

    /** The node ids of the sub-issues an issue gained or lost between two reads of it. */
    private static Set<String> movedChildren(
            final BoardModel.@Nullable ProjectItem before,
            final BoardModel.@Nullable ProjectItem after) {
        final Set<String> was = childrenOf(before);
        final Set<String> is = childrenOf(after);
        final Set<String> moved = new LinkedHashSet<>(was);
        moved.addAll(is);
        final Set<String> both = new LinkedHashSet<>(was);
        both.retainAll(is);
        moved.removeAll(both);
        return moved;
    }

    private static @Nullable String parentOf(final BoardModel.@Nullable ProjectItem item) {
        final BoardModel.BoardIssue issue = item == null ? null : item.issue();
        return issue == null ? null : issue.parentId();
    }

    private static Set<String> childrenOf(final BoardModel.@Nullable ProjectItem item) {
        final BoardModel.BoardIssue issue = item == null ? null : item.issue();
        final Set<String> children = new LinkedHashSet<>();
        if (issue != null) {
            issue.subIssues().nodes().forEach(ref -> children.add(ref.id()));
        }
        return children;
    }

    /** One read by id a whole read laid onto its board: what it read, and when it began. */
    private record Round(Reread delta, long began) {}

    /**
     * Lays a read by id or a save's answer onto a board; an item a read or answer begun later laid
     * already keeps that form, and nothing is laid once a whole read begun later is held. A read
     * that fell back to a whole read is taken as a whole read.
     *
     * @param base the board to lay it onto
     * @param delta what was read or answered
     * @param began when the read or answer began, from {@link ReadOrder#begin()}
     * @return the board with it
     */
    private Snapshot laidOn(final Snapshot base, final Reread delta, final long began) {
        final Snapshot whole = delta.whole();
        if (whole != null) {
            if (!order.takesWhole(began)) {
                // A whole read begun after this one is held already and shows all this one could.
                return base;
            }
            return overWhole(whole, List.of(), base, began);
        }
        return order.lay(base, delta, began, parts.reader()::apply);
    }

    /**
     * Takes a whole read: what its reads by id and every read or save's answer begun after it laid
     * is laid over it, and what was laid before it is forgotten, since it shows that as it is now.
     *
     * @param result the board the whole read gives, its own reads by id laid on
     * @param rounds those reads by id, in the order they were laid on
     * @param previous the board held before, whose waits an item laid over keeps
     * @param began when the whole read began, from {@link ReadOrder#begin()}
     * @return the board
     */
    private Snapshot overWhole(
            final Snapshot result,
            final List<Round> rounds,
            final @Nullable Snapshot previous,
            final long began) {
        if (result.config().projectId().isEmpty()) {
            // No project was read: no item can be laid over it.
            order.clear();
        }
        for (final Round round : rounds) {
            order.noted(round.delta(), round.began());
        }
        takenInWhole();
        final Reread over = order.over(result, began);
        if (over == null) {
            return result;
        }
        final Map<String, Waited> waits = new LinkedHashMap<>();
        final Map<String, Boolean> parents = new LinkedHashMap<>();
        if (previous != null) {
            // An item laid over keeps the waits it was read with, which the whole read lacks.
            previous.waits().forEach(waits::put);
            waits.keySet().removeAll(result.waits().keySet());
            // And what is known of its parent.
            previous.parents().forEach(parents::put);
            parents.keySet().removeAll(result.parents().keySet());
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
                                waits,
                                new Reread.Parents(over.parents().read(), parents),
                                over.named()));
    }

    /**
     * Takes a whole read's issues in as the ones a save's expectations come from, in one step as
     * its board is held.
     */
    private void takenInWhole() {
        if (parts.reader() instanceof TrackerBoardReader reader) {
            reader.takeIn();
        }
    }

    /** Takes a whole read and holds its board in one step with what is laid over it. */
    private Snapshot heldWhole(
            final Snapshot result,
            final List<Round> rounds,
            final long newestBegan,
            final Instant wholeReadBegan) {
        synchronized (holding) {
            final Snapshot held = snapshot;
            if (!order.takesWhole(newestBegan) && held != null) {
                // A save's whole read begun after this one is held already and shows all this
                // one could.
                return held;
            }
            final Snapshot fresh = overWhole(result, rounds, snapshot, newestBegan);
            holdNow(fresh, wholeReadBegan);
            final Touched.Ids pending = unread;
            if (pending != null) {
                // Only what the board now holds on the project is read; a list that lacks an item
                // a save made, or carries it off the project, leaves it named.
                unread = notLaid(pending, fresh, null);
                if (unread == null) {
                    unreadTries = 0;
                }
            }
            return fresh;
        }
    }

    /** How many items of a board are other ones than, or not in, the board before it. */
    private static int changed(final Snapshot before, final Snapshot now) {
        int changed = 0;
        for (final var item : now.raw().entrySet()) {
            if (before.raw().get(item.getKey()) != item.getValue()) {
                changed++;
            }
        }
        for (final String item : before.raw().keySet()) {
            if (!now.raw().containsKey(item)) {
                changed++;
            }
        }
        return changed;
    }

    /**
     * Reads the whole project beside the saves, so a save goes to the tracker at once against the
     * board held; what the saves meanwhile touched is read again on top of the result before it
     * becomes the board. A second whole read asked for meanwhile waits for this one.
     *
     * @param now what the project is read with
     * @param whole whether the probe forgets what it learned and takes this read's board after it,
     *     as a whole read outside the probe does
     * @param why why the board is read whole
     */
    private Snapshot wholeBesideSaves(
            final ProjectConfig now, final boolean whole, final WholeRead why) {
        // Its caller's turn is given up: the read may wait for one that needs a turn itself, and
        // the saves made beside it go in between its calls.
        Traces.polled(Traces.Branch.WHOLE);
        return parts.turns().aside(() -> parts.turns().reading(() -> wholeRead(now, whole, why)));
    }

    private Snapshot wholeRead(final ProjectConfig now, final boolean whole, final WholeRead why) {
        final Awaited<Snapshot> running;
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
        final Awaited<Snapshot> mine;
        final boolean began;
        synchronized (fold) {
            final Awaited<Snapshot> running = inFlight;
            began = running == null;
            if (running != null) {
                mine = running;
            } else {
                mine = new Awaited<>();
                inFlight = mine;
                pending.clear();
            }
        }
        if (!began) {
            // A reader waits for the read it joins as long as the tracker keeps answering it.
            return awaitRead(mine, saving());
        }
        return Traces.during(
                Traces.Kind.WHOLE_READ,
                "planner.whole_read",
                step -> {
                    step.says(Traces.Fact.REASON, why.name().toLowerCase(java.util.Locale.ROOT));
                    step.says(Traces.Fact.REPOSITORY, config.own());
                    mine.traced.begins();
                    return ledWhole(now, whole, why, mine);
                });
    }

    private Snapshot ledWhole(
            final ProjectConfig now,
            final boolean whole,
            final WholeRead why,
            final Awaited<Snapshot> mine) {
        final long started = System.nanoTime();
        final java.time.Instant since = java.time.Instant.now();
        LOG.info("Reading the board whole: {}", why.words);
        try {
            if (whole) {
                parts.probe().forget();
            }
            // Beside the saves, so a wait for the tracker's rate limit holds none of them.
            final long listBegan = order.begin();
            final Instant wholeReadBegan = parts.reader().now();
            // Only a person's reload has the tracker throw away what it holds and read anew.
            final Snapshot read =
                    why == WholeRead.RELOAD
                            ? parts.reader().reload(now)
                            : parts.reader().read(now, true);
            parts.probe().readWhole();
            LOG.info(
                    "Read the board whole in {} ms: {}",
                    millis(started, System.nanoTime()),
                    why.words);
            finishing =
                    new ReadProgress(
                            since, read.raw().size(), read.raw().size(), null, "the tracker");
            // The saves made during the read are read again by id before the fold, round after
            // round while more come; only those made after the last round are read in it.
            Snapshot outside = read;
            final List<Round> rounds = new ArrayList<>();
            // When the newest whole answer among the read and its rounds began.
            final long[] newestBegan = {listBegan};
            int fetched = 0;
            for (int round = 0; round < SAVE_ROUNDS; round++) {
                final List<Touched.Ids> saved;
                synchronized (fold) {
                    saved = List.copyOf(pending);
                }
                if (saved.size() == fetched) {
                    break;
                }
                final long readBegan = order.begin();
                final Reread delta =
                        parts.reader()
                                .fetch(
                                        configNow(),
                                        outside,
                                        merged(saved.subList(fetched, saved.size())),
                                        Map.of());
                final Snapshot next = parts.reader().apply(outside, delta);
                if (delta.whole() != null) {
                    newestBegan[0] = readBegan;
                }
                rounds.add(new Round(delta, readBegan));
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
                                    final long readBegan = order.begin();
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
                                    if (delta.whole() != null) {
                                        newestBegan[0] = readBegan;
                                    }
                                    rounds.add(new Round(delta, readBegan));
                                    result = next;
                                }
                                if (!saved.isEmpty()) {
                                    LOG.info(
                                            "Took {} saves made during the whole read into its"
                                                    + " board, {} of them read before the fold",
                                            saved.size(),
                                            readBefore);
                                }
                                result = heldWhole(result, rounds, newestBegan[0], wholeReadBegan);
                                synchronized (fold) {
                                    inFlight = null;
                                }
                                return result;
                            });
            if (whole) {
                // The change check asks the tracker, so it runs after the fold.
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
    private Snapshot awaitRead(final Awaited<Snapshot> read, final boolean save) {
        read.traced.waits();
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
        return parts.turns()
                .aside(
                        () ->
                                parts.turns()
                                        .reading(
                                                () ->
                                                        readAlone(
                                                                () ->
                                                                        wholeLeading(
                                                                                now, true, why))));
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
            if (!parts.probe().looksAfterSaves()) {
                // The tracker lays the save on its own copy: no look after it.
                return;
            }
        } else {
            parts.probe().adoptNext();
            if (parts.probe().readsGiveTheToken()) {
                // The whole read gave the token its board stands at: a look would ask nothing new.
                return;
            }
        }
        if (parts.probe().pace().hold() != null) {
            // the tracker asked to wait; the look waits too, and the next poll's look takes this
            // board.
            return;
        }
        try {
            looks.execute(Traces.passing("planner.look", () -> look(fresh)));
        } catch (final RuntimeException e) {
            LOG.info(
                    "The change check after a read was not started: {}",
                    e.getClass().getSimpleName());
        }
    }

    /** The look itself, on the thread it was handed to. */
    private void look(final Snapshot fresh) {
        try {
            // Its own hold, so a failure's words are scrubbed of the token it took.
            CallHold.noting(
                    () -> {
                        final long began = order.begin();
                        final Snapshot laid = parts.probe().look(fresh);
                        if (laid != null && laid != fresh) {
                            // A delta laid on the board still held moves the token to it, so the
                            // next look asks from there and not from before the save.
                            listsHeld(fresh, laid, began);
                        }
                        return null;
                    });
        } catch (final RuntimeException e) {
            // The next look then sees the change and reads whole, as before.
            LOG.info("The change check after a read failed: {}", e.getClass().getSimpleName());
        }
    }

    /**
     * The board with what the pace says of the tracker's rate limit among its faults; every board
     * the store answers goes through here, so the window is told the pace with each.
     */
    private Board served(final Board board) {
        final RepositoryLabels labels = parts.labels();
        if (labels.kept() && !labels.everRead()) {
            // The project's first board, by whichever way it came, begins its labels' one first
            // read, which this answer does not wait for.
            labelsAside(board.names(), false);
        }
        final List<String> faults = new ArrayList<>(labels.faults(board.names()));
        faults.addAll(parts.probe().pace().faults());
        faults.addAll(unreadFaults());
        if (vaultLocked) {
            faults.add(StoreException.VaultLocked.FAULT);
        }
        return board.withRepositories(labels.warnings(board.names()), faults);
    }

    /**
     * Asks for the token before the labels are read, so a token not at hand is told as such, not as
     * each repository's unanswered read; the labels then count as never read.
     */
    private boolean tokenAtHand(final List<String> repositories) {
        try {
            tokens.token(config.forge());
            return true;
        } catch (final RuntimeException e) {
            parts.labels().unread(repositories, "no token for the tracker is at hand");
            return false;
        }
    }

    /**
     * Begins a read of the labels on a thread of its own, so the answer that begins it carries the
     * warnings and faults last read, none before the first read; once it ended the board's
     * followers are told, so a window that holds the board sees them without its next poll. While
     * one runs, a first read is not begun again, and a read anew is made once after it, however
     * often asked. The read holds none of the store's locks, only the labels' own one that keeps
     * two of their reads apart; with no token at hand it is not begun, and the answer carries that
     * fault.
     *
     * @param repositories the project's repositories
     * @param anew whether labels read before are read again, as a reload asks
     */
    private void labelsAside(final List<String> repositories, final boolean anew) {
        synchronized (labelTurns) {
            if (!anew && parts.labels().everRead()) {
                // The read that ran when the caller found them unread ended meanwhile.
                return;
            }
            if (labelsReading) {
                if (anew) {
                    // The read under way may have passed a repository that changed since.
                    labelsAsked = repositories;
                }
                return;
            }
            labelsReading = true;
        }
        beginLabels(repositories, anew);
    }

    /** Begins the labels' read whose turn it is, or ends its turn when it cannot begin. */
    private void beginLabels(final List<String> repositories, final boolean anew) {
        boolean begun = false;
        try {
            if (!tokenAtHand(repositories)) {
                return;
            }
            labelReads.execute(() -> labelsRead(repositories, anew));
            begun = true;
        } finally {
            if (!begun) {
                labelsEnded();
            }
        }
    }

    /** Ends a label read's turn and begins the one a reload asked for meanwhile. */
    private void labelsEnded() {
        final List<String> next;
        synchronized (labelTurns) {
            // A retired store's tracker is closed, so nothing more is asked of it.
            next = retired ? null : labelsAsked;
            labelsAsked = null;
            labelsReading = next != null;
        }
        if (next != null) {
            beginLabels(next, true);
        }
    }

    private void labelsRead(final List<String> repositories, final boolean anew) {
        boolean read = false;
        try {
            CallHold.outside(
                    () -> {
                        // A store retired meanwhile asks its closed tracker for no further one.
                        if (anew) {
                            parts.labels().read(repositories, () -> retired);
                        } else {
                            parts.labels().readFirst(repositories, () -> retired);
                        }
                        return null;
                    });
            // Noted before the next read begins, which without a token counts them as unread.
            read = parts.labels().everRead();
        } catch (final RuntimeException e) {
            LOG.info("The repositories' labels were not read: {}", e.getClass().getSimpleName());
        } finally {
            labelsEnded();
        }
        if (retired || !read) {
            return;
        }
        try {
            changed.run();
        } catch (final RuntimeException e) {
            LOG.info(
                    "The board's followers were not told the labels read: {}",
                    e.getClass().getSimpleName());
        }
    }

    @Override
    public void whenChanged(final Runnable told) {
        changed = Objects.requireNonNull(told);
    }

    /** The tracker as the window is told it, asked anew each time. */
    private volatile Supplier<Tracker> shownAs = () -> Tracker.adapter("tracker", null);

    /**
     * Names the tracker the window is told, asked at each answer, since an adapter tells its name
     * only once it runs.
     *
     * @param told answers the tracker
     * @return this store
     */
    TrackerStore shownAs(final Supplier<Tracker> told) {
        shownAs = Objects.requireNonNull(told);
        return this;
    }

    /**
     * Runs the labels' reads through another executor, given before the first board is read.
     *
     * @param threads runs each read
     * @return this store
     */
    TrackerStore labelReads(final Executor threads) {
        labelReads = Objects.requireNonNull(threads);
        return this;
    }

    @Override
    public boolean keepsRepositoryLabels() {
        return parts.labels().kept();
    }

    /**
     * Reads one of the project's repositories' labels anew with the person's token for the tracker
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
            parts.labels().reread(repository);
        } catch (final RuntimeException e) {
            // A refusal of the login or its rate limit is answered as any other call's.
            throw refused(e);
        }
        return board();
    }

    /**
     * Makes a correction's calls on one repository's labels beside the saves, with the person's
     * token for the tracker alone; the board held is not read again, since no item changed.
     */
    @Override
    public Board correctLabels(final String repository, final List<RepositoryWarning.Call> calls) {
        if (!parts.labels().kept()) {
            throw new UnsupportedOperationException(NOT_OFFERED);
        }
        final Snapshot now;
        try {
            now =
                    beside(
                            () -> {
                                final Snapshot held = current();
                                parts.labels().correct(repository, calls);
                                return held;
                            });
        } catch (final RuntimeException e) {
            // A refusal of the login or its rate limit is answered as any other call's.
            throw refused(e);
        }
        return served(now.board());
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

    /**
     * Names unread the issues a save made that it could not read by name, beside what other saves
     * named; only a read that lays them on the board forgets them.
     *
     * @param refs the made issues' references
     */
    private void madeUnread(final Set<String> refs) {
        synchronized (holding) {
            unread = joined(unread, new Touched.Ids(refs, Set.of(), Set.of(), Set.of()));
        }
    }

    /**
     * Forgets as unread what a read by id asked for and laid on the board, its failures in a row
     * set back since it was answered: one the read gave off the project, or not at all, stays
     * named, since no look may ever name it.
     *
     * @param read what the read asked for
     * @param fresh the board held with the read laid on
     */
    private void forgetLaid(final Touched.Ids read, final Snapshot fresh) {
        synchronized (holding) {
            unreadTries = 0;
            final Touched.Ids pending = unread;
            if (pending != null) {
                unread = notLaid(pending, fresh, read);
            }
        }
    }

    /**
     * What stays unread of the names given once a board holds some of them on the project, or null
     * when none stays.
     *
     * @param pending the names unread
     * @param board the board held now
     * @param read what a read by id asked for, whose names alone it may forget; null for a whole
     *     read, which may forget any
     */
    private static Touched.@Nullable Ids notLaid(
            final Touched.Ids pending, final Snapshot board, final Touched.@Nullable Ids read) {
        final Set<String> issuesOn = new java.util.HashSet<>();
        final Set<String> itemsOn = new java.util.HashSet<>();
        board.items()
                .values()
                .forEach(
                        item -> {
                            issuesOn.add(item.issueId());
                            itemsOn.add(item.itemId());
                        });
        final Set<String> issues = new LinkedHashSet<>(pending.issues());
        issues.removeIf(
                id -> issuesOn.contains(id) && (read == null || read.issues().contains(id)));
        final Set<String> items = new LinkedHashSet<>(pending.items());
        items.removeIf(id -> itemsOn.contains(id) && (read == null || read.items().contains(id)));
        return issues.isEmpty()
                        && items.isEmpty()
                        && pending.numbered().isEmpty()
                        && pending.databaseIds().isEmpty()
                ? null
                : new Touched.Ids(issues, items, pending.numbered(), pending.databaseIds());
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
        // A made issue the board does not hold yet is named by the tracker's reference, as its
        // save's answer named it.
        final Set<String> onBoard = new java.util.HashSet<>();
        held.items().values().forEach(item -> onBoard.add(item.issueId()));
        pending.issues().stream().filter(ref -> !onBoard.contains(ref)).forEach(names::add);
        if (names.isEmpty()) {
            names.addAll(pending.numbered());
        }
        return List.of(
                UNREAD_SAVED
                        + (names.isEmpty() ? "items of a save" : String.join(", ", names))
                        + "; they are read again at the next look or save");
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
     * alone, and the tracker's write pace spaces the writes.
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

    /** Runs a save's part beside every other save's: the queue keeps those of one item in order. */
    private <T extends @Nullable Object> T beside(final Supplier<T> work) {
        refuseRetired();
        final boolean within = inSave.get();
        inSave.set(true);
        try {
            return guarded(work);
        } finally {
            if (within) {
                inSave.set(true);
            } else {
                inSave.remove();
            }
        }
    }

    /**
     * What decides which saves these commands may have a turn with. One that makes an item goes
     * alone, so a lost answer of it is never taken for another's; so does a stage's result, for its
     * size, and a correction of labels, whose calls are its own.
     */
    private static BoardTurns.Share share(final List<Command> commands, final Board board) {
        return new BoardTurns.Share(
                commands.stream()
                        .anyMatch(
                                each ->
                                        each instanceof Command.Create
                                                || each instanceof Command.SaveResult
                                                || each instanceof Command.CorrectLabels),
                commands.size(),
                org.fuin.porelo.planner.store.Touched.names(commands, board));
    }

    /**
     * Runs a write through the issues interface, as a save: the token and the project's files are
     * taken from what is held across calls and asked once for what is not, a board held under files
     * of another shape is read whole first, and the hold is renewed after. Inside a wait the
     * tracker told it asks nothing in its turn and is refused with the time left.
     */
    private <T extends @Nullable Object> T saving(
            final TrackerBoardReader reader, final List<Command> commands, final Supplier<T> work) {
        final CallHold call = CallHold.open(parts.nanos());
        try {
            return beside(
                    () -> {
                        final ProjectConfig now = configNow();
                        if (!current().config().standsUnder(now)) {
                            reader.refuseInsideWait(now);
                            wholeBesideSaves(now, true, WholeRead.CONFIG);
                        }
                        return parts.turns()
                                .save(
                                        share(commands, current().board()),
                                        () -> {
                                            reader.refuseInsideWait(now);
                                            return work.get();
                                        });
                    });
        } finally {
            refresh.used();
            if (call != null) {
                call.close();
            }
        }
    }

    /**
     * A run's outcome as the store answers it: each failure told as the store's refusal in words
     * free of the tokens the call carried, and a token the tracker refused dropped, so the next
     * call asks anew.
     */
    private PlanRun.Ran told(final ProjectConfig now, final PlanRun.Ran ran) {
        if (ran.failures().values().stream()
                .anyMatch(org.fuin.porelo.issues.api.Failure.CredentialRefused.class::isInstance)) {
            tokens.refused(now.forge());
        }
        final List<org.fuin.porelo.planner.store.CommandWritten> commands = new ArrayList<>();
        // One failure of a whole call is told as one, whatever number of commands it ended.
        final Map<Object, Throwable> told = new java.util.IdentityHashMap<>();
        for (final org.fuin.porelo.planner.store.CommandWritten each : ran.commands()) {
            commands.add(
                    switch (each) {
                        case org.fuin.porelo.planner.store.CommandWritten.Failed failed ->
                                new org.fuin.porelo.planner.store.CommandWritten.Failed(
                                        failed.command(), toldOnce(now, failed.why(), told));
                        case org.fuin.porelo.planner.store.CommandWritten.Partly partly ->
                                new org.fuin.porelo.planner.store.CommandWritten.Partly(
                                        partly.command(),
                                        partlyTold(now, partly, told),
                                        partly.created());
                        case org.fuin.porelo.planner.store.CommandWritten.Unknown unknown ->
                                new org.fuin.porelo.planner.store.CommandWritten.Unknown(
                                        unknown.command(),
                                        unknownTold(now, unknown, told),
                                        unknown.lookedUp(),
                                        unknown.matches().stream()
                                                .map(TrackerStore::scrubbed)
                                                .toList(),
                                        unknown.left());
                        case org.fuin.porelo.planner.store.CommandWritten.NotSent unsent
                                when ran.failures().get(unsent.command())
                                        instanceof org.fuin.porelo.issues.api.Failure why ->
                                new org.fuin.porelo.planner.store.CommandWritten.NotSent(
                                        unsent.command(),
                                        toldOnce(
                                                now,
                                                new org.fuin.porelo.issues.api.TrackerException(
                                                        why),
                                                told));
                        default -> each;
                    });
        }
        return new PlanRun.Ran(
                commands,
                ran.issues(),
                ran.failures(),
                ran.made(),
                ran.moved(),
                ran.limit(),
                ran.stories());
    }

    /**
     * A command whose outcome the tracker did not tell: a refusal before anything was sent, such as
     * a locked vault, stays itself; any other is told as partly saved, since the tracker may have
     * made it, never as not reached, so nobody takes it for unsent.
     */
    private RuntimeException unknownTold(
            final ProjectConfig now,
            final org.fuin.porelo.planner.store.CommandWritten.Unknown unknown,
            final Map<Object, Throwable> once) {
        final RuntimeException why = unknown.why();
        if (!(why instanceof StoreException) && !AccessRefusals.ofTracker(why)) {
            // A fault of the planner's own while the call was out: the tracker may have written,
            // so it is told as partly saved, with the fault as the cause for the log.
            final StoreException.PartlySaved saved =
                    new StoreException.PartlySaved(
                            now.own(),
                            List.of(),
                            "the save failed while "
                                    + unknown.command()
                                    + " was out, and the tracker may have written it");
            saved.initCause(once.computeIfAbsent(why, fault -> withoutTokens(why)));
            return saved;
        }
        final RuntimeException told = toldOnce(now, why, once);
        if (!(why instanceof org.fuin.porelo.issues.api.TrackerException)
                && StoreException.refusedBeforeWriting(told)) {
            return told;
        }
        // What the tracker's side answers for a write it sent is never a refusal before it, even
        // when its lookup ended at a limit or a refused access.
        final StoreException.PartlySaved saved =
                new StoreException.PartlySaved(
                        now.own(),
                        List.of(),
                        "the tracker did not say whether "
                                + unknown.command()
                                + " was written: "
                                + told.getMessage());
        saved.initCause(told);
        return saved;
    }

    /**
     * A command the tracker wrote in part: told as partly saved whatever refused the rest, since a
     * refusal of its own kind says nothing was written.
     */
    private RuntimeException partlyTold(
            final ProjectConfig now,
            final org.fuin.porelo.planner.store.CommandWritten.Partly partly,
            final Map<Object, Throwable> once) {
        final RuntimeException told = toldOnce(now, partly.why(), once);
        final StoreException.PartlySaved saved =
                new StoreException.PartlySaved(
                        now.own(),
                        List.of(),
                        "the tracker wrote part of " + partly.command() + ": " + told.getMessage());
        saved.initCause(told);
        return saved;
    }

    /** A write's failure as the store tells it, one told before as the same one. */
    private RuntimeException toldOnce(
            final ProjectConfig now,
            final RuntimeException why,
            final Map<Object, Throwable> told) {
        final Object failure =
                why instanceof org.fuin.porelo.issues.api.TrackerException tracker
                        ? tracker.failure()
                        : why;
        if (told.get(failure) instanceof RuntimeException before) {
            return before;
        }
        final RuntimeException first = toldFailure(now, why);
        told.put(failure, first);
        return first;
    }

    /** A write's failure as the store tells it, in words free of the tokens the call carried. */
    private RuntimeException toldFailure(final ProjectConfig now, final RuntimeException why) {
        return refused(
                why instanceof org.fuin.porelo.issues.api.TrackerException tracker
                        ? writeRefused(now, tracker.failure())
                        : why);
    }

    /** Whether this thread runs a save, which waits for a read only as long as allowed. */
    private boolean saving() {
        return inSave.get();
    }

    /** A failure as the store refuses it, the tracker's words scrubbed of the token. */
    private RuntimeException refused(final RuntimeException e) {
        if (e instanceof UnsupportedOperationException || e instanceof TextEdit.Refused) {
            // Refused before any call, in fixed words and at most a line of the caller's own text:
            // the caller's to correct, not the tracker's, and no token is in it.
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
        final RuntimeException told =
                e instanceof StoreException known
                        ? known
                        : parts.refusals().refusal(config.own(), e, tokensToScrub());
        // A fault of the planner's own is no refusal of the tracker: the window is told an internal
        // error, and the fault stays the cause for the log.
        final StoreException refusal =
                told instanceof StoreException known
                        ? known
                        : new StoreException.Fault(config.own(), withoutTokens(told));
        refusedToken(refusal);
        if (refusal instanceof StoreException.NoForgeAccess) {
            // Read again next time, so the window is told the refusal, not the board kept.
            drop();
        }
        return refusal;
    }

    /**
     * A fault as the log may keep it: itself when no words of its chain carry a token the call
     * held, else its chain again, each link named by its class in scrubbed words and thrown where
     * it was thrown.
     */
    private Throwable withoutTokens(final Throwable fault) {
        final List<String> tokens = tokensToScrub();
        final List<Throwable> chain = new ArrayList<>();
        final java.util.Set<Throwable> seen =
                java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        boolean carries = false;
        for (Throwable each = fault; each != null && seen.add(each); each = each.getCause()) {
            chain.add(each);
            final String words = String.valueOf(each.getMessage());
            carries |= tokens.stream().anyMatch(token -> !token.isEmpty() && words.contains(token));
        }
        if (!carries) {
            return fault;
        }
        // Each link of the chain again, innermost first, in scrubbed words and thrown where it was.
        Throwable copy = null;
        for (int i = chain.size() - 1; i >= 0; i--) {
            final Throwable each = chain.get(i);
            final IllegalStateException scrubbed =
                    new IllegalStateException(
                            each.getClass().getSimpleName()
                                    + ": "
                                    + Scrubbed.text(String.valueOf(each.getMessage()), tokens),
                            copy);
            scrubbed.setStackTrace(each.getStackTrace());
            copy = scrubbed;
        }
        return java.util.Objects.requireNonNull(copy);
    }

    /**
     * Drops the token held once the tracker refused it, also in a save told as made in part, so the
     * next forge call asks anew.
     */
    private void refusedToken(final StoreException refusal) {
        if (refusal instanceof StoreException.NoForgeAccess
                || refusal.answer().filter(answer -> answer.status() == 401).isPresent()) {
            tokens.refused(config.forge());
        }
    }

    /**
     * Lays what a read by id or a save's answer found onto the newest board held, in one step with
     * holding it, so no merge of other items is lost.
     *
     * @param delta what was read or answered
     * @param began when the read or the save's answer began, from {@link ReadOrder#begin()}
     * @return the board held now, or null when the board was forgotten or read with other project
     *     files meanwhile, which the caller then reads whole
     */
    private @Nullable Snapshot merged(final Reread delta, final long began) {
        synchronized (holding) {
            final Snapshot newest = snapshot;
            if (newest == null || !newest.config().shape().equals(delta.read().shape())) {
                return null;
            }
            final Snapshot fresh = laidOn(newest, delta, began);
            holdNow(fresh, null);
            return fresh;
        }
    }

    /**
     * Holds a board and its last confirmation time.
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
            // Read from the tracker: the vault is open again.
            LOG.info("The Porelo-Vault is open again; project {} is read", config.own());
            vaultLocked = false;
        }
        if (whole) {
            // A whole board held: its issues come in with it.
            takenInWhole();
            if (parts.reader() instanceof TrackerBoardReader reader) {
                reader.wholeHeld();
            }
            // A whole read held, however it was asked: no failed one waits any longer.
            clearWholeWait();
        }
    }

    /** Forgets the board held, so the next read asks the tracker whole. */
    private void drop() {
        files.drop();
        synchronized (holding) {
            snapshot = null;
            readAt = null;
            unread = null;
            unreadTries = 0;
            // The tracker is read whole next: nothing read before is laid over it.
            order.clear();
            clearWholeWait();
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
