package org.fuin.porelo.planner.store.tracker;

import java.net.URI;
import java.time.Duration;
import java.time.InstantSource;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.fuin.porelo.planner.store.CallPhases;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.TokenSource;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.TrackedStores;
import org.fuin.porelo.planner.store.cache.BoardCopies;
import org.fuin.porelo.planner.store.issues.StoryStates;
import org.fuin.porelo.wire.LimitFactors;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Opens a project whose stories and issues a GitHub project keeps: opening sends GitHub nothing,
 * and a field the project lacks is a fault of the board, never made here; a write sets values and
 * never a field or its options.
 */
public final class GitHubStoreOpener implements TrackedStores {

    private static final Logger LOG = LoggerFactory.getLogger(GitHubStoreOpener.class);

    /** The kind {@code planner.yml} names a GitHub project's tracker by. */
    public static final String KIND = "github";

    /** The one forge a GitHub tracker is kept on; an enterprise host is not taken yet. */
    public static final URI GITHUB = URI.create("https://github.com");

    /** Runs what asks anew beside a project's saves on a thread of its own. */
    public static final Executor REFRESHES = TrackerStore.Holding.REFRESHES;

    private final TokenSource tokens;

    private final Function<StoryStates, BoardReader> readers;

    private final Function<Touched, BoardWriter> writers;

    private final Supplier<ChangeProbe> probes;

    private final Duration lockWait;

    /** How long a reader with no board held waits for a store's whole read. */
    private final Duration loadWait;

    /** How old the project's files a save takes may be. */
    private final Duration holdBound;

    /** Runs what asks anew, beside the saves, for what they use. */
    private final Executor refreshes;

    /** Runs the change probe's look right after a read or save. */
    private final Executor looks;

    /** The monotonic clock of what a save holds, in nanoseconds. */
    private final LongSupplier nanos;

    /** Gives the place a project's board copy is kept, checked as each project is opened. */
    private final @Nullable Supplier<BoardCopies> copies;

    /** Gives each project's look for what changed on its board since the last one. */
    private final Supplier<TrackerChanges> changes;

    /** The pace of the person's token the reads are held by, or null when none is kept. */
    private final @Nullable GitHubPace pace;

    /** The calls on a repository's labels, or null for an opener whose stores keep none. */
    private final RepositoryLabels.@Nullable Forge labels;

    /** Runs a look after a read or save on a thread of its own, so the caller does not wait. */
    private static final Executor SETTLE_LOOKS =
            task -> Thread.ofVirtual().name("github-settle").start(task);

    /**
     * Makes an opener that reads and writes each project's board over GitHub's API.
     *
     * @param tokens gives the person's token for the forge
     * @param queries the GraphQL reads of a project
     * @param writes the calls a write to a project is made of
     * @param lockWait how long a call waits for another on the same project
     */
    public GitHubStoreOpener(
            final TokenSource tokens,
            final ProjectQueries queries,
            final ProjectWrites writes,
            final Duration lockWait) {
        this(
                tokens,
                states ->
                        new ItemsBoardReader(
                                queries,
                                tokens,
                                new ForgeAccessRefusals(GITHUB),
                                states,
                                InstantSource.system(),
                                ItemsBoardReader.DEADLINE,
                                Thread::sleep,
                                null,
                                LimitFactors.DEFAULT,
                                writes::issueFields,
                                // No pace of the token: a rate limit holds only this read.
                                ItemsBoardReader.RateHolds.NONE),
                writers(writes, tokens, StoreTime.SYSTEM, LimitFactors.DEFAULT),
                () -> ChangeProbe.ALWAYS_CHANGED,
                lockWait,
                SETTLE_LOOKS);
    }

    /**
     * Makes an opener that reads and writes each project's board over GitHub's API, and reads it
     * again only once GitHub answers a conditional ask that it changed; one pace of the person's
     * token holds every project while GitHub's rate limit is spent.
     *
     * @param tokens gives the person's token for the forge
     * @param queries the GraphQL reads of a project
     * @param writes the calls a write to a project is made of
     * @param conditional the conditional reads that ask whether a project changed
     * @param issuePages the pages of a repository's open issues, read so the board names those that
     *     are no items of the project
     * @param executor runs a project's conditional reads side by side, and a look after a read or
     *     save beside the caller
     * @param clock tells the time a wait of GitHub's ends by
     * @param lockWait how long a call waits for another on the same project
     */
    public GitHubStoreOpener(
            final TokenSource tokens,
            final ProjectQueries queries,
            final ProjectWrites writes,
            final ConditionalReads conditional,
            final RepositoryIssues.Pages issuePages,
            final Executor executor,
            final InstantSource clock,
            final Duration lockWait) {
        this(
                tokens,
                queries,
                writes,
                conditional,
                issuePages,
                executor,
                clock,
                lockWait,
                ItemsBoardReader.DEADLINE,
                LimitFactors.DEFAULT);
    }

    /**
     * Makes the opener above with its own limit on GitHub's silence during a project's read, its
     * other limits following the factors.
     *
     * @param tokens gives the person's token for the forge
     * @param queries the GraphQL reads of a project
     * @param writes the calls a write to a project is made of
     * @param conditional the conditional reads that ask whether a project changed
     * @param issuePages the pages of a repository's open issues, read so the board names those that
     *     are no items of the project
     * @param executor runs a project's conditional reads side by side, and a look after a read or
     *     save beside the caller
     * @param clock tells the time a wait of GitHub's ends by
     * @param lockWait how long a call waits for another on the same project
     * @param readSilence how long GitHub may leave a project's read without an answer
     * @param limits the factors every other limit of a project's reads, writes and looks follows
     */
    public GitHubStoreOpener(
            final TokenSource tokens,
            final ProjectQueries queries,
            final ProjectWrites writes,
            final ConditionalReads conditional,
            final RepositoryIssues.Pages issuePages,
            final Executor executor,
            final InstantSource clock,
            final Duration lockWait,
            final Duration readSilence,
            final LimitFactors limits) {
        this(
                tokens,
                queries,
                writes,
                conditional,
                issuePages,
                executor,
                new GitHubPace(clock, limits),
                StoreTime.SYSTEM,
                lockWait,
                readSilence,
                limits);
    }

    /**
     * Makes the opener above on a time of its own.
     *
     * @param tokens gives the person's token for the forge
     * @param queries the GraphQL reads of a project
     * @param writes the calls a write to a project is made of
     * @param conditional the conditional reads that ask whether a project changed
     * @param issuePages the pages of a repository's open issues
     * @param executor runs a project's conditional reads side by side, and a look after a read or
     *     save beside the caller
     * @param time the time every read and write runs on
     * @param lockWait how long a call waits for another on the same project
     * @param readSilence how long GitHub may leave a project's read without an answer
     * @param limits the factors every other limit of a project's reads, writes and looks follows
     */
    public GitHubStoreOpener(
            final TokenSource tokens,
            final ProjectQueries queries,
            final ProjectWrites writes,
            final ConditionalReads conditional,
            final RepositoryIssues.Pages issuePages,
            final Executor executor,
            final StoreTime time,
            final Duration lockWait,
            final Duration readSilence,
            final LimitFactors limits) {
        this(
                tokens,
                queries,
                writes,
                conditional,
                issuePages,
                executor,
                new GitHubPace(time.clock(), limits),
                time,
                lockWait,
                readSilence,
                limits);
    }

    private GitHubStoreOpener(
            final TokenSource tokens,
            final ProjectQueries queries,
            final ProjectWrites writes,
            final ConditionalReads conditional,
            final RepositoryIssues.Pages issuePages,
            final Executor executor,
            final GitHubPace pace,
            final StoreTime time,
            final Duration lockWait,
            final Duration readSilence,
            final LimitFactors limits) {
        this(
                tokens,
                states ->
                        new ItemsBoardReader(
                                pace.answering(queries),
                                tokens,
                                new ForgeAccessRefusals(GITHUB),
                                states,
                                time.clock(),
                                readSilence,
                                time.sleeper()::sleep,
                                pace.answering(issuePages),
                                limits,
                                pace.answering(writes::issueFields),
                                pace::spent),
                writers(writes, tokens, time, limits),
                () ->
                        new ConditionalChangeProbe(
                                conditional, tokens, pace, executor, limits, time.nanos()),
                lockWait,
                executor,
                null,
                () -> TrackerChanges.NONE,
                pace,
                null,
                TrackerStore.LOAD_WAIT,
                time.nanos(),
                TrackerStore.HOLD_BOUND,
                REFRESHES);
    }

    /**
     * Makes the opener's writers with one pace per token, retained by the same factory in every
     * opener variant; no token is asked for until a writer needs it.
     */
    private static Function<Touched, BoardWriter> writers(
            final ProjectWrites writes,
            final TokenSource tokens,
            final StoreTime time,
            final LimitFactors limits) {
        final Map<String, WritePace> paces = new ConcurrentHashMap<>();
        final WritePace.Sleeper sleeper = time.sleeper()::sleep;
        return touched ->
                new FieldsBoardWriter(
                        touched.recording(writes),
                        tokens,
                        new ForgeAccessRefusals(GITHUB),
                        time.clock(),
                        sleeper,
                        limits,
                        token ->
                                paces.computeIfAbsent(
                                        token,
                                        key -> new WritePace(time.clock(), sleeper, key, limits)),
                        time.lanes());
    }

    /** Makes an opener with its own reader and waits, sharing writes by their actual token. */
    GitHubStoreOpener(
            final TokenSource tokens,
            final Function<StoryStates, BoardReader> readers,
            final ProjectWrites writes,
            final Duration lockWait,
            final InstantSource clock,
            final WritePace.Sleeper sleeper,
            final LimitFactors limits) {
        this(
                tokens,
                readers,
                writers(
                        writes,
                        tokens,
                        new StoreTime(
                                clock, System::nanoTime, sleeper::sleep, StoreTime.SYSTEM.lanes()),
                        limits),
                () -> ChangeProbe.ALWAYS_CHANGED,
                lockWait,
                Runnable::run);
    }

    /**
     * Makes an opener with its own board reader and writer per project.
     *
     * @param tokens gives the person's token for the forge
     * @param readers makes a project's reader, given how its story states follow the workflow
     * @param writers makes a project's writer
     * @param lockWait how long a call waits for another on the same project
     */
    GitHubStoreOpener(
            final TokenSource tokens,
            final Function<StoryStates, BoardReader> readers,
            final Supplier<BoardWriter> writers,
            final Duration lockWait) {
        this(tokens, readers, writers, () -> ChangeProbe.ALWAYS_CHANGED, lockWait);
    }

    /**
     * Makes an opener with its own board reader, writer and change probe per project.
     *
     * @param tokens gives the person's token for the forge
     * @param readers makes a project's reader, given how its story states follow the workflow
     * @param writers makes a project's writer
     * @param probes makes a project's change probe
     * @param lockWait how long a call waits for another on the same project
     */
    GitHubStoreOpener(
            final TokenSource tokens,
            final Function<StoryStates, BoardReader> readers,
            final Supplier<BoardWriter> writers,
            final Supplier<ChangeProbe> probes,
            final Duration lockWait) {
        this(tokens, readers, touched -> writers.get(), probes, lockWait, SETTLE_LOOKS);
    }

    /**
     * Makes an opener whose writer per project records what its calls touch.
     *
     * @param tokens gives the person's token for the forge
     * @param readers makes a project's reader, given how its story states follow the workflow
     * @param writers makes a project's writer, given what records its calls
     * @param probes makes a project's change probe
     * @param lockWait how long a call waits for another on the same project
     * @param looks runs the change probe's look right after a read or save, beside the caller
     */
    private GitHubStoreOpener(
            final TokenSource tokens,
            final Function<StoryStates, BoardReader> readers,
            final Function<Touched, BoardWriter> writers,
            final Supplier<ChangeProbe> probes,
            final Duration lockWait,
            final Executor looks) {
        this(
                tokens,
                readers,
                writers,
                probes,
                lockWait,
                looks,
                null,
                () -> TrackerChanges.NONE,
                null,
                null,
                TrackerStore.LOAD_WAIT,
                System::nanoTime,
                TrackerStore.HOLD_BOUND,
                REFRESHES);
    }

    private GitHubStoreOpener(
            final TokenSource tokens,
            final Function<StoryStates, BoardReader> readers,
            final Function<Touched, BoardWriter> writers,
            final Supplier<ChangeProbe> probes,
            final Duration lockWait,
            final Executor looks,
            final @Nullable Supplier<BoardCopies> copies,
            final Supplier<TrackerChanges> changes,
            final @Nullable GitHubPace pace,
            final RepositoryLabels.@Nullable Forge labels,
            final Duration loadWait,
            final LongSupplier nanos,
            final Duration holdBound,
            final Executor refreshes) {
        this.nanos = nanos;
        this.holdBound = holdBound;
        this.refreshes = refreshes;
        this.loadWait = loadWait;
        this.labels = labels;
        this.pace = pace;
        this.copies = copies;
        this.changes = changes;
        this.looks = looks;
        this.tokens = tokens;
        this.readers = readers;
        this.writers = writers;
        this.probes = probes;
        this.lockWait = lockWait;
    }

    /**
     * The same opener, keeping each project's board on disk, so a start shows it before GitHub is
     * read.
     *
     * @param copies gives the copies' place; asked as each project is opened, and a place it cannot
     *     give leaves that project without a copy, read whole from GitHub as before
     * @return the opener
     */
    public GitHubStoreOpener keepingCopies(final Supplier<BoardCopies> copies) {
        return new GitHubStoreOpener(
                tokens,
                readers,
                writers,
                probes,
                lockWait,
                looks,
                Objects.requireNonNull(copies),
                changes,
                pace,
                labels,
                loadWait,
                nanos,
                holdBound,
                refreshes);
    }

    /**
     * The same opener, asking GitHub's item list at each poll what changed since the last look, so
     * only those items are read again.
     *
     * @param pages GitHub's REST item list
     * @param queries reads an item missing from the list, or new on it, by its issue
     * @return the opener
     */
    public GitHubStoreOpener lookingForChanges(
            final GitHubChanges.ItemPages pages, final ProjectQueries queries) {
        Objects.requireNonNull(pages, "pages");
        Objects.requireNonNull(queries, "queries");
        // The look goes through the token's pace, so a spent rate limit holds it as other reads.
        final GitHubPace held = pace;
        final GitHubChanges.ItemPages paced = held == null ? pages : held.watching(pages);
        final ProjectQueries watched = held == null ? queries : held.watching(queries);
        return new GitHubStoreOpener(
                tokens,
                readers,
                writers,
                probes,
                lockWait,
                looks,
                copies,
                () -> new GitHubChanges(paced, watched),
                pace,
                labels,
                loadWait,
                nanos,
                holdBound,
                refreshes);
    }

    /**
     * The same opener, keeping each project's repositories' labels: read at the project's first
     * read and at each refresh, compared with the topic labels, and set right by a confirmed
     * correction.
     *
     * @param forge the calls on a repository's labels
     * @return the opener
     */
    public GitHubStoreOpener keepingLabels(final RepositoryLabels.Forge forge) {
        return new GitHubStoreOpener(
                tokens,
                readers,
                writers,
                probes,
                lockWait,
                looks,
                copies,
                changes,
                pace,
                Objects.requireNonNull(forge, "forge"),
                loadWait,
                nanos,
                holdBound,
                refreshes);
    }

    /**
     * The same opener, whose stores answer a reader with no board held within the wait given that
     * the board loads, while the whole read goes on.
     *
     * @param wait how long a reader waits for the whole read
     * @return the opener
     */
    public GitHubStoreOpener answeringLoadWithin(final Duration wait) {
        return new GitHubStoreOpener(
                tokens,
                readers,
                writers,
                probes,
                lockWait,
                looks,
                copies,
                changes,
                pace,
                labels,
                Objects.requireNonNull(wait, "wait"),
                nanos,
                holdBound,
                refreshes);
    }

    /**
     * The same opener, whose stores' saves take the project's files as they were read at most the
     * bound given ago.
     *
     * @param bound how old they may be, counted from the start of the read
     * @param threads runs what asks anew beside the saves, on a thread of its own
     * @return the opener
     */
    public GitHubStoreOpener holdingFilesFor(final Duration bound, final Executor threads) {
        return new GitHubStoreOpener(
                tokens,
                readers,
                writers,
                probes,
                lockWait,
                looks,
                copies,
                changes,
                pace,
                labels,
                loadWait,
                nanos,
                Objects.requireNonNull(bound, "bound"),
                Objects.requireNonNull(threads, "threads"));
    }

    @Override
    public void vaultLocked() {
        tokens.locked();
    }

    @Override
    public PlanningStore open(final TrackedProject project, final Source again) {
        final ProjectConfig first = config(project);
        // The workflow read last decides a story's state, so a changed one counts at once.
        final AtomicReference<TrackedProject> latest = new AtomicReference<>(project);
        final StoryStates states =
                StoryStates.following(() -> Objects.requireNonNull(latest.get()).storyStates());
        final Touched touched = new Touched();
        return new TrackerStore(
                first,
                () -> {
                    final TrackedProject now =
                            CallPhases.during(CallPhases.Part.FILES, again::current);
                    final ProjectConfig config = config(now);
                    latest.set(now);
                    return config;
                },
                TrackerStore.Parts.reading(readers.apply(states), states)
                        .writer(writers.apply(touched))
                        .refusals(new ForgeAccessRefusals(GITHUB))
                        .probe(probes.get())
                        .copies(copies())
                        // A save answers before the board's copy is on disk.
                        .copyWrites(
                                command ->
                                        Thread.ofVirtual()
                                                .name("planner-board-copy")
                                                .start(command))
                        .nanos(nanos)
                        .changes(changes.get())
                        .labels(new RepositoryLabels(labels)),
                tokens,
                lockWait,
                touched,
                looks,
                loadWait,
                new TrackerStore.Holding(holdBound, nanos, refreshes, Thread::sleep));
    }

    /** The copies' place, or null when none is kept or it cannot be given now. */
    private @Nullable BoardCopies copies() {
        if (copies == null) {
            return null;
        }
        try {
            return copies.get();
        } catch (final RuntimeException e) {
            // Without its copy the board is read whole from GitHub, as it was before copies. The
            // failure's words may quote the environment or a path naming the person's account,
            // so only its class is named.
            LOG.warn(
                    "The board's copies cannot be kept ({}); the board is read whole from GitHub",
                    e.getClass().getSimpleName());
            return null;
        }
    }

    /** Checks the tracker the project's files name, and answers what its board is read with. */
    private static ProjectConfig config(final TrackedProject project) {
        final String own = project.repositories().get(0).name();
        if (!KIND.equals(project.kind())) {
            throw new StoreException.Unreadable(
                    own, "planner.yml names a tracker of a kind the planner does not keep");
        }
        if (!GITHUB.equals(project.forge())) {
            throw new StoreException.Unreadable(
                    own, "a GitHub tracker is kept only for repositories on github.com");
        }
        final ProjectRef ref;
        try {
            ref = ProjectRef.parse(project.owner() + "/" + project.project());
        } catch (final IllegalArgumentException e) {
            throw new StoreException.Unreadable(own, "planner.yml names no GitHub project");
        }
        return new ProjectConfig(
                Objects.requireNonNull(project.forge()),
                ref,
                project.filesCommit(),
                project.workflow(),
                project.work(),
                project.repositories(),
                Map.of(),
                Map.of());
    }
}
