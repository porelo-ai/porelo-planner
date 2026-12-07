package org.fuin.porelo.planner.store.tracker;

import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.fuin.porelo.build.api.ForgeAccess;
import org.fuin.porelo.issues.api.IssuesReader;
import org.fuin.porelo.planner.store.CallPhases;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.TokenSource;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.TrackedStores;
import org.fuin.porelo.planner.store.cache.BoardCopies;
import org.fuin.porelo.planner.store.issues.StoryStates;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Opens the tracker store of a project whose {@code planner.yml} names an adapter's issues service:
 * the board is read and written through the adapter it names, with the person's token for the
 * instance lent to each call, never through a forge's own transport.
 */
public final class IssuesStoreOpener implements TrackedStores {

    private static final Logger LOG = LoggerFactory.getLogger(IssuesStoreOpener.class);

    /** The kind of tracker this opener keeps, as {@code planner.yml} names it. */
    public static final String KIND = "adapter";

    /** Makes the board's reader for one project. */
    @FunctionalInterface
    public interface Readers {

        /**
         * Makes the reader.
         *
         * @param issues the adapter's issues service
         * @param access the access lent to one call, asked for at each call
         * @param board the board's address, the scope the service reads
         * @param states how a story's state follows its issues'
         * @return the reader, whose probe tells the store whether the board changed
         */
        IssuesBoardReader reader(
                IssuesReader issues,
                Supplier<ForgeAccess> access,
                String board,
                StoryStates states);
    }

    /** Makes the board's writer for one project. */
    @FunctionalInterface
    public interface Writers {

        /**
         * Makes the writer.
         *
         * @param issues the adapter's issues service
         * @param access the access lent to one call, asked for at each call
         * @param board the board's address, the scope the service writes
         * @param touched what the writer's calls touch, so a save reads again only that
         * @param repositoryScope the scope of a repository of the project, by its name: where an
         *     issue of it is created and listed
         * @return the writer
         */
        BoardWriter writer(
                IssuesReader issues,
                Supplier<ForgeAccess> access,
                String board,
                Touched touched,
                Function<String, String> repositoryScope);
    }

    private final TokenSource tokens;

    private final Function<String, IssuesReader> adapters;

    private final Readers readers;

    private final Writers writers;

    private final Duration lockWait;

    /** Gives the place of the boards' copies, or null to keep none. */
    private final @Nullable Supplier<BoardCopies> copies;

    private final LongSupplier nanos;

    private final Executor refreshes;

    /**
     * Makes the opener.
     *
     * @param tokens the person's token for an instance, as the credential names it
     * @param adapters the issues service of the adapter of a name; refuses with a {@link
     *     StoreException} when none of that name is installed
     * @param readers makes a board's reader
     * @param writers makes a board's writer
     * @param lockWait how long a save waits for another of the same project
     */
    public IssuesStoreOpener(
            final TokenSource tokens,
            final Function<String, IssuesReader> adapters,
            final Readers readers,
            final Writers writers,
            final Duration lockWait) {
        this(
                tokens,
                adapters,
                readers,
                writers,
                lockWait,
                null,
                System::nanoTime,
                TrackerStore.Holding.REFRESHES);
    }

    private IssuesStoreOpener(
            final TokenSource tokens,
            final Function<String, IssuesReader> adapters,
            final Readers readers,
            final Writers writers,
            final Duration lockWait,
            final @Nullable Supplier<BoardCopies> copies,
            final LongSupplier nanos,
            final Executor refreshes) {
        this.tokens = tokens;
        this.adapters = adapters;
        this.readers = readers;
        this.writers = writers;
        this.lockWait = lockWait;
        this.copies = copies;
        this.nanos = nanos;
        this.refreshes = refreshes;
    }

    /**
     * The same opener, keeping each project's board on disk, so a start shows it before the tracker
     * is read, a start while the vault is locked included.
     *
     * @param copies gives the copies' place; asked as each project is opened, and a place it cannot
     *     give leaves that project without a copy, read whole from the tracker
     * @return the opener
     */
    public IssuesStoreOpener keepingCopies(final Supplier<BoardCopies> copies) {
        return new IssuesStoreOpener(
                tokens,
                adapters,
                readers,
                writers,
                lockWait,
                Objects.requireNonNull(copies),
                nanos,
                refreshes);
    }

    /**
     * The same opener whose stores hold and bound their saves on another monotonic clock, as a test
     * runs them on its own.
     *
     * @param clock the clock, in nanoseconds
     * @return the opener
     */
    public IssuesStoreOpener timed(final LongSupplier clock) {
        return new IssuesStoreOpener(
                tokens,
                adapters,
                readers,
                writers,
                lockWait,
                copies,
                Objects.requireNonNull(clock),
                refreshes);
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
                adapters,
                readers,
                writers,
                lockWait,
                copies,
                nanos,
                Objects.requireNonNull(threads));
    }

    @Override
    public PlanningStore open(final TrackedProject project, final Source again) {
        final ProjectConfig first = config(project);
        final URI instance = first.forge();
        final IssuesReader issues = adapters.apply(project.adapter());
        final Supplier<ForgeAccess> access =
                () -> new ForgeAccess(instance.toString(), tokens.token(instance));
        // The workflow read last decides a story's state, so a changed one counts at once.
        final AtomicReference<TrackedProject> latest = new AtomicReference<>(project);
        final StoryStates states =
                StoryStates.following(() -> Objects.requireNonNull(latest.get()).storyStates());
        final Touched touched = new Touched();
        final IssuesBoardReader reader = readers.reader(issues, access, project.board(), states);
        return new TrackerStore(
                first,
                () -> {
                    final TrackedProject now =
                            CallPhases.during(CallPhases.Part.FILES, again::current);
                    if (!now.adapter().equals(project.adapter())
                            || !now.board().equals(project.board())
                            || !Objects.equals(now.forge(), project.forge())
                            || !now.owner().equals(project.owner())
                            || !now.project().equals(project.project())) {
                        // Another adapter, board or project is another store, whose writer
                        // writes another owner's repositories; the window opens it anew.
                        throw new StoreException.Unreadable(
                                now.repositories().get(0).name(),
                                "planner.yml names another adapter, board or project than the one"
                                        + " open");
                    }
                    final ProjectConfig config = config(now);
                    latest.set(now);
                    return config;
                },
                TrackerStore.Parts.reading(reader, states)
                        // A poll asks the board's token and the lists off it, never the whole
                        // board.
                        .probe(reader.probe())
                        .writer(
                                writers.writer(
                                        issues,
                                        access,
                                        project.board(),
                                        touched,
                                        // A repository's scope is its https address, as the
                                        // reader lists its issues not on the board.
                                        repository ->
                                                instance
                                                        + "/"
                                                        + project.owner()
                                                        + "/"
                                                        + repository))
                        .refusals(new IssuesRefusals(instance))
                        .copies(copies())
                        // A save answers before the board's copy is on disk.
                        .copyWrites(
                                command ->
                                        Thread.ofVirtual()
                                                .name("planner-board-copy")
                                                .start(command))
                        .labels(
                                new RepositoryLabels(
                                        new AdapterLabels(issues, instance.toString())))
                        .nanos(nanos),
                tokens,
                lockWait,
                touched,
                Runnable::run,
                TrackerStore.LOAD_WAIT,
                new TrackerStore.Holding(TrackerStore.HOLD_BOUND, nanos, refreshes, Thread::sleep));
    }

    /** The copies' place, or null when none is kept or it cannot be given now. */
    private @Nullable BoardCopies copies() {
        if (copies == null) {
            return null;
        }
        try {
            return copies.get();
        } catch (final RuntimeException e) {
            // The failure's words may quote the environment or a path naming the person's account,
            // so only its class is named.
            LOG.warn(
                    "The board's copies cannot be kept ({}); the board is read whole from the"
                            + " tracker",
                    e.getClass().getSimpleName());
            return null;
        }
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
        final ProjectRef ref;
        try {
            ref = ProjectRef.parse(project.owner() + "/" + project.project());
        } catch (final IllegalArgumentException e) {
            throw new StoreException.Unreadable(own, "planner.yml names no project");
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
