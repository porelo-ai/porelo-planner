package org.fuin.porelo.planner.store.tracker;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.LongSupplier;
import org.fuin.porelo.issues.api.Access;
import org.fuin.porelo.issues.api.IssueTracker;
import org.fuin.porelo.issues.api.IssueTrackers;
import org.fuin.porelo.issues.api.Progress;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.model.BoardRef;
import org.fuin.porelo.issues.api.model.FetchedAttachment;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.CallPhases;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.TokenHold;
import org.fuin.porelo.planner.store.TokenSource;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.TrackedStores;
import org.fuin.porelo.planner.store.Tracker;
import org.fuin.porelo.planner.store.TrackerLimits;
import org.fuin.porelo.planner.store.issues.StoryStates;
import org.jspecify.annotations.Nullable;

/**
 * Opens the tracker store of a project whose {@code planner.yml} names an adapter's issues service:
 * the board is read and written through the adapter it names, with the person's token for the
 * instance lent to each call, never through a forge's own transport.
 */
public final class IssuesStoreOpener implements TrackedStores {

    /** The kind of tracker this opener keeps, as {@code planner.yml} names it. */
    public static final String KIND = "adapter";

    private final TokenSource tokens;

    private final Duration lockWait;

    /** How long the tracker may take for one write. */
    private final Duration within;

    private final LongSupplier nanos;

    private final Executor refreshes;

    /** Runs each store's first read of its repositories' labels. */
    private final Executor labelReads;

    /** Opens the board's tracker through the issues interface. */
    private final IssueTrackers trackers;

    /** Tells the time a tracker's wait is counted from. */
    private final java.time.InstantSource clock;

    /** The turns of each board, one for every store that opens it, kept as long as the opener. */
    private final Boards boards;

    private record Boards(Map<BoardRef, BoardTurns> turns) {

        BoardTurns of(final BoardRef board) {
            return turns.computeIfAbsent(board, each -> new BoardTurns());
        }
    }

    /**
     * Makes the opener whose stores read and write their board through the issues interface alone:
     * each read and execute opens the board with the person's token as it is lent at that moment.
     *
     * @param tokens the person's token for an instance, held for a bound time
     * @param trackers opens a board of the tracker
     * @param lockWait how long a save waits for another of the same project
     */
    public IssuesStoreOpener(
            final TokenHold tokens, final IssueTrackers trackers, final Duration lockWait) {
        this(
                tokens,
                lockWait,
                TrackerLimits.WRITE_WITHIN,
                System::nanoTime,
                TrackerStore.Holding.REFRESHES,
                TrackerStore.LABEL_READS,
                Objects.requireNonNull(trackers),
                java.time.InstantSource.system(),
                new Boards(new java.util.concurrent.ConcurrentHashMap<>()));
    }

    private IssuesStoreOpener(
            final TokenSource tokens,
            final Duration lockWait,
            final Duration within,
            final LongSupplier nanos,
            final Executor refreshes,
            final Executor labelReads,
            final IssueTrackers trackers,
            final java.time.InstantSource clock,
            final Boards boards) {
        this.clock = clock;
        this.boards = boards;
        this.tokens = tokens;
        this.lockWait = lockWait;
        this.within = within;
        this.nanos = nanos;
        this.refreshes = refreshes;
        this.labelReads = labelReads;
        this.trackers = trackers;
    }

    /**
     * The same opener whose stores give the tracker another time for one write.
     *
     * @param time how long the tracker may take for one write, its lookup of a lost answer included
     * @return the opener
     */
    public IssuesStoreOpener writing(final Duration time) {
        return new IssuesStoreOpener(
                tokens,
                lockWait,
                Objects.requireNonNull(time),
                nanos,
                refreshes,
                labelReads,
                trackers,
                clock,
                boards);
    }

    /**
     * The same opener whose stores hold and bound their saves on another monotonic clock, as a test
     * runs them on its own.
     *
     * @param monotonic the clock, in nanoseconds
     * @return the opener
     */
    public IssuesStoreOpener timed(final LongSupplier monotonic) {
        return new IssuesStoreOpener(
                tokens,
                lockWait,
                within,
                Objects.requireNonNull(monotonic),
                refreshes,
                labelReads,
                trackers,
                clock,
                boards);
    }

    /**
     * The same opener whose stores ask the token and the files again, while a save is held, on
     * other threads, as a test runs them on its own or not at all.
     *
     * @param threads runs each refresh
     * @return the opener
     */
    public IssuesStoreOpener refreshing(final Executor threads) {
        return new IssuesStoreOpener(
                tokens,
                lockWait,
                within,
                nanos,
                Objects.requireNonNull(threads),
                labelReads,
                trackers,
                clock,
                boards);
    }

    /**
     * The same opener whose stores run their reads of the repositories' labels, which the first
     * board's answer and each reload begin, through another executor, as a test runs them at a
     * point of its own.
     *
     * @param threads runs each such read
     * @return the opener
     */
    public IssuesStoreOpener labelling(final Executor threads) {
        return new IssuesStoreOpener(
                tokens,
                lockWait,
                within,
                nanos,
                refreshes,
                Objects.requireNonNull(threads),
                trackers,
                clock,
                boards);
    }

    /**
     * The same opener whose stores count a tracker's wait on another clock, as a test runs them on
     * its own.
     *
     * @param time tells the time
     * @return the opener
     */
    public IssuesStoreOpener clocked(final java.time.InstantSource time) {
        return new IssuesStoreOpener(
                tokens,
                lockWait,
                within,
                nanos,
                refreshes,
                labelReads,
                trackers,
                Objects.requireNonNull(time),
                boards);
    }

    @Override
    public PlanningStore open(final TrackedProject project, final Source again) {
        final ProjectConfig first = config(project);
        final URI instance = first.forge();
        // The workflow read last decides a story's state, so a changed one counts at once.
        final AtomicReference<TrackedProject> latest = new AtomicReference<>(project);
        final StoryStates states =
                StoryStates.following(() -> Objects.requireNonNull(latest.get()).storyStates());
        final BoardRef board = new BoardRef(project.board());
        final BoardTurns turns = boards.of(board);
        final IssueTracker lent =
                new FilledCache(
                        new JoinedCalls(new Lent(trackers, instance, board, turns), turns), turns);
        final TrackerBoardReader reader =
                new TrackerBoardReader(
                        lent,
                        project.board(),
                        states,
                        clock,
                        () -> Objects.requireNonNullElse(displayName(), project.adapter()));
        final RepositoryLabels labels =
                new RepositoryLabels(
                        lent,
                        repository -> reader.scope(first, repository),
                        within,
                        reader::defaultLabels);
        return new TrackerStore(
                        first,
                        () -> {
                            final TrackedProject now =
                                    CallPhases.during(CallPhases.Part.FILES, again::current);
                            if (!now.adapter().equals(project.adapter())
                                    || !now.board().equals(project.board())
                                    || !Objects.equals(now.forge(), project.forge())
                                    || !now.owner().equals(project.owner())) {
                                // Another adapter, board or owner is another store, whose writer
                                // writes another owner's repositories; the window opens it anew.
                                throw new StoreException.Unreadable(
                                        now.repositories().get(0).name(),
                                        "planner.yml names another adapter or board than the one open");
                            }
                            final ProjectConfig config = config(now);
                            latest.set(now);
                            return config;
                        },
                        TrackerStore.Parts.reading(reader, states)
                                // A poll asks the board's token and the lists off it, never
                                // the whole board.
                                .probe(reader.probe())
                                .labels(labels)
                                .within(within)
                                .nanos(nanos)
                                .turns(turns),
                        tokens,
                        lockWait,
                        new Touched(),
                        Runnable::run,
                        TrackerStore.LOAD_WAIT,
                        new TrackerStore.Holding(
                                TrackerStore.HOLD_BOUND, nanos, refreshes, Thread::sleep))
                .shownAs(() -> Tracker.adapter(project.adapter(), displayName()))
                .labelReads(labelReads);
    }

    /**
     * A board's tracker opened anew for each read and call with the token lent at that moment, so a
     * token the person changes or locks away is never held past one call.
     */
    private final class Lent implements IssueTracker {

        private final IssueTrackers through;

        private final URI instance;

        private final BoardRef board;

        private final BoardTurns turns;

        Lent(
                final IssueTrackers through,
                final URI instance,
                final BoardRef board,
                final BoardTurns turns) {
            this.turns = turns;
            this.through = through;
            this.instance = instance;
            this.board = board;
        }

        private IssueTracker opened() {
            return through.open(new Access(root(instance), tokens.token(instance)), board);
        }

        @Override
        public <R> R read(final View<R> view, final Progress progress) {
            // A read in no save's or poll's turn has one of its own.
            return turns.turn(
                    BoardTurns.Rank.CALLER,
                    () -> {
                        final IssueTracker tracker = opened();
                        final String name = view.getClass().getSimpleName();
                        return CallPhases.tracker(
                                name,
                                () ->
                                        AdapterCalls.read(
                                                name,
                                                instance.getHost(),
                                                () -> tracker.read(view, progress)));
                    });
        }

        @Override
        public List<BatchResult> execute(final List<Batch> batches, final Duration within) {
            return turns.turn(
                    BoardTurns.Rank.SAVE,
                    () -> {
                        final IssueTracker tracker = opened();
                        return CallPhases.tracker(
                                "execute",
                                () ->
                                        AdapterCalls.execute(
                                                instance.getHost(),
                                                batches,
                                                () -> tracker.execute(batches, within)));
                    });
        }

        /** Outside the board's turn, so no save and no poll waits while a file goes up. */
        @Override
        public URI attach(
                final IssueRef issue,
                final Path file,
                final String name,
                final String contentType) {
            return transfer("attach", tracker -> tracker.attach(issue, file, name, contentType));
        }

        /** Outside the board's turn, as an upload. */
        @Override
        public FetchedAttachment fetch(final IssueRef issue, final URI address, final Path into) {
            return transfer("fetch", tracker -> tracker.fetch(issue, address, into));
        }

        private <T> T transfer(final String name, final Function<IssueTracker, T> call) {
            final IssueTracker tracker = opened();
            return CallPhases.tracker(
                    name,
                    () ->
                            AdapterCalls.transfer(
                                    name, instance.getHost(), () -> call.apply(tracker)));
        }
    }

    /**
     * The web root of an instance, which every adapter is given, the one it knows itself among
     * them; the adapter derives its API's addresses from it.
     */
    private static URI root(final URI instance) {
        final String root = instance.toString();
        return URI.create(root.endsWith("/") ? root : root + "/");
    }

    /** The name the product shows a person, or null when the adapter gives none. */
    private @Nullable String displayName() {
        return trackers instanceof NamedTrackers named ? named.displayName() : null;
    }

    @Override
    public void vaultLocked() {
        tokens.locked();
    }

    /** Answers whether an address lies on the forge's own scheme, host and port. */
    private static boolean sameOrigin(final URI address, final URI forge) {
        return "https".equalsIgnoreCase(address.getScheme())
                && address.getHost() != null
                && address.getHost().equalsIgnoreCase(forge.getHost())
                && address.getPort() == forge.getPort()
                && address.getPath() != null
                && address.getPath().length() > 1;
    }

    /** Checks the tracker the project's files name, and answers what its board is read with. */
    private static ProjectConfig config(final TrackedProject project) {
        final String own = project.repositories().get(0).name();
        if (!KIND.equals(project.kind())) {
            throw new StoreException.Unreadable(
                    own, "planner.yml names a tracker of a kind the planner does not keep");
        }
        if (!sameOrigin(URI.create(project.board()), Objects.requireNonNull(project.forge()))) {
            // The person's token for the forge goes with every call; a board elsewhere would be
            // asked with it.
            throw new StoreException.Unreadable(
                    own, "planner.yml names a board on another host than the project's forge");
        }
        return new ProjectConfig(
                Objects.requireNonNull(project.forge()),
                project.owner(),
                project.filesCommit(),
                project.workflow(),
                project.repositories(),
                Map.of(),
                Map.of());
    }
}
