package org.fuin.porelo.planner.store.git;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.fuin.porelo.planner.store.CallPhases;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.TrackedStores;
import org.fuin.porelo.planner.store.files.FileProjectLock;
import org.fuin.porelo.planner.store.files.ProjectLock;
import org.fuin.porelo.wire.LimitFactors;
import org.jspecify.annotations.Nullable;

/** Opens a project's store from its own repository, over the project's cache directory. */
public final class GitProjects {

    /** The file in a project's cache directory naming the source its clones were fetched for. */
    static final String SOURCE = "source";

    private static final String LOCK = "lock";

    /**
     * How a project's store reaches and reads its repositories.
     *
     * @param connectTimeout how long ssh waits for a host
     * @param callLimit how long one Git call may run
     * @param outputBytes how much one Git call may print
     * @param fileBytes the largest file read
     * @param mostRepositories the most repositories a project may have
     */
    public record Settings(
            Duration connectTimeout,
            Duration callLimit,
            int outputBytes,
            int fileBytes,
            int mostRepositories) {}

    private final Map<String, String> environment;

    private final Settings settings;

    private final TrackedStores tracked;

    private final LimitFactors limits;

    /** The variable holding a GitHub token to use instead of Porelo's login, or null. */
    private final @Nullable String tokenVariable;

    /**
     * Makes an opener.
     *
     * @param environment the planner's own environment, which holds the person's Git login
     * @param settings the bounds of each store
     * @param tracked opens a project whose {@code planner.yml} names a tracker
     */
    public GitProjects(
            final Map<String, String> environment,
            final Settings settings,
            final TrackedStores tracked) {
        this(environment, settings, tracked, LimitFactors.DEFAULT);
    }

    /**
     * Makes an opener whose stores' own limits follow the factors; the settings' durations are
     * given as they are kept.
     *
     * @param environment the planner's own environment, which holds the person's Git login
     * @param settings the bounds of each store
     * @param tracked opens a project whose {@code planner.yml} names a tracker
     * @param limits the factors the stores' waits and tries, Porelo's helper and the platform's
     *     calls follow
     */
    public GitProjects(
            final Map<String, String> environment,
            final Settings settings,
            final TrackedStores tracked,
            final LimitFactors limits) {
        this(environment, settings, tracked, limits, null);
    }

    /**
     * Makes an opener that reads GitHub with a token held in an environment variable instead of
     * Porelo's login; Porelo is never asked, so a refused token is never replaced by another login.
     *
     * @param environment the environment, which holds the variable
     * @param settings the bounds of each store
     * @param tracked opens a project whose {@code planner.yml} names a tracker; it must take its
     *     token from the same variable
     * @param limits the factors the stores' waits and tries follow
     * @param tokenVariable the variable's name, or null for Porelo's login
     */
    public GitProjects(
            final Map<String, String> environment,
            final Settings settings,
            final TrackedStores tracked,
            final LimitFactors limits,
            final @Nullable String tokenVariable) {
        this.environment = Map.copyOf(environment);
        this.settings = settings;
        this.tracked = tracked;
        this.limits = limits;
        this.tokenVariable = tokenVariable;
    }

    /**
     * Opens a project: clears its clones when they were fetched for another source, then reads its
     * repositories from {@code project.yml}.
     *
     * @param project the project's name
     * @param own its own repository's clone URL
     * @param branch the own repository's branch, or null for the remote's default
     * @return the project's store
     * @throws IllegalArgumentException if the URL's last part is no repository name
     */
    public PlanningStore open(
            final String project, final CloneUrl own, final @Nullable String branch) {
        return openBeside(project, own, branch, null).store();
    }

    /**
     * A project's store, and the file read beside the files that shape its board.
     *
     * @param store the project's store
     * @param file answers the file as it was last read, at the store's last look at the project's
     *     files; null when none was asked for
     */
    public record Beside(PlanningStore store, Supplier<@Nullable DefaultFile> file) {}

    /**
     * Opens a project as {@link #open} does and reads one more file of its own repository's default
     * branch, at opening and whenever the store looks whether the project's files moved. A file
     * that cannot be read refuses nothing.
     *
     * @param project the project's name
     * @param own its own repository's clone URL
     * @param branch the own repository's branch, or null for the remote's default
     * @param path the file's path in the own repository, or null for none
     * @return the project's store and the file
     * @throws IllegalArgumentException if the URL's last part is no repository name
     */
    public Beside openBeside(
            final String project,
            final CloneUrl own,
            final @Nullable String branch,
            final @Nullable String path) {
        final String name = ProjectFile.checkedName(own);
        try {
            return opened(project, own, branch, path);
        } catch (final UncheckedIOException | IllegalStateException e) {
            // The cache directory or its lock refused: told as the store's fault, free of paths.
            throw new StoreException.Unreadable(name, GitRunner.scrubbed(e.getMessage()));
        }
    }

    private Beside opened(
            final String project,
            final CloneUrl own,
            final @Nullable String branch,
            final @Nullable String path) {
        final Path directory = CacheDirectory.of(environment, project);
        final FileProjectLock lock = new FileProjectLock(directory);
        final GitRunner runner = new GitRunner(settings.callLimit(), settings.outputBytes());
        final LentLogin login =
                tokenVariable == null
                        ? LentLogin.of(environment, limits)
                        : LentLogin.fromVariable(environment, tokenVariable, limits);
        final GitRemote remote =
                new GitRemote(
                        directory,
                        environment,
                        settings.connectTimeout(),
                        runner,
                        settings.fileBytes(),
                        login);
        final ProjectFile.Opened opened;
        try (ProjectLock.Held held = lock.acquire()) {
            keepOnlyFor(directory, source(own, branch));
            opened =
                    CallPhases.during(
                            CallPhases.Part.FILES,
                            () -> openedHere(remote, login, own, branch, path, name(own)));
        }
        final TrackedProject trackedProject = opened.tracked();
        if (trackedProject != null) {
            final ProjectFile.Again again =
                    new ProjectFile.Again(
                            remote,
                            lock,
                            own,
                            branch,
                            settings.mostRepositories(),
                            path,
                            trackedProject,
                            opened.beside());
            return new Beside(tracked.open(project, trackedProject, again), again::beside);
        }
        throw new StoreException.Unreadable(
                ProjectFile.checkedName(own),
                "planner.yml must name a tracker; available trackers are github, adapter and local"
                        + " (tracker: {kind: local} for a local directory)");
    }

    /**
     * The project's files as its clone here last opened them, so a start shows the board without
     * waiting for the git remote; the store asks the remote whether they moved before its first
     * look and before every save. Without a clone opened before, or with a file beside whose
     * default branch only the remote can check, the remote is asked now.
     */
    private ProjectFile.Opened openedHere(
            final GitRemote remote,
            final LentLogin login,
            final CloneUrl own,
            final @Nullable String branch,
            final @Nullable String path,
            final String name) {
        final StoreException.VaultLocked none = new StoreException.VaultLocked(name);
        try {
            final ProjectFile.Opened here =
                    ProjectFile.read(
                            remote.asLastOpened(none),
                            own,
                            branch,
                            settings.mostRepositories(),
                            path);
            final DefaultFile beside = here.beside();
            if (here.tracked() != null
                    && (beside == null || beside.checked() && beside.failure() == null)) {
                return here;
            }
        } catch (final RuntimeException e) {
            // No clone opened before, or one that cannot be read: the remote decides.
        }
        return openedEvenLocked(remote, login, own, branch, path, name);
    }

    private ProjectFile.Opened openedEvenLocked(
            final GitRemote remote,
            final LentLogin login,
            final CloneUrl own,
            final @Nullable String branch,
            final @Nullable String path,
            final String name) {
        try {
            return ProjectFile.read(remote, own, branch, settings.mostRepositories(), path);
        } catch (final StoreException.CredentialRefused refused) {
            // Git runs Porelo's helper itself and tells a shut vault only as a refused login.
            final StoreException.VaultLocked locked = lockFound(login, own, name);
            if (locked == null) {
                throw refused;
            }
            // The project as it was last opened, so the window can name it while the vault is
            // locked; with no clone opened before, the window is told the vault is locked.
            return ProjectFile.read(
                    remote.asLastOpened(locked), own, branch, settings.mostRepositories(), path);
        }
    }

    /**
     * The vault's refusal as {@link #shut} finds it, told to the stores so they drop what they
     * hold.
     */
    StoreException.@Nullable VaultLocked lockFound(
            final LentLogin login, final CloneUrl own, final String name) {
        final StoreException.VaultLocked locked = shut(login, own, name);
        if (locked != null) {
            tracked.vaultLocked();
        }
        return locked;
    }

    /** The vault's refusal, when Porelo says it is shut; null for any other answer. */
    private static StoreException.@Nullable VaultLocked shut(
            final LentLogin login, final CloneUrl own, final String name) {
        final java.net.URI origin;
        try {
            final java.net.URI url = java.net.URI.create(own.value());
            if (!"https".equals(url.getScheme()) || url.getHost() == null) {
                return null;
            }
            origin =
                    new java.net.URI("https", null, url.getHost(), url.getPort(), null, null, null);
        } catch (final IllegalArgumentException | java.net.URISyntaxException e) {
            return null;
        }
        try {
            login.token(origin.toString(), name, login.limit());
            return null;
        } catch (final StoreException.VaultLocked locked) {
            return locked;
        } catch (final RuntimeException other) {
            return null;
        }
    }

    private static String name(final CloneUrl own) {
        return ProjectFile.checkedName(own);
    }

    /**
     * Answers whether a clone URL's last part is a repository name, as {@link #open} demands.
     *
     * @param own the own repository's clone URL
     * @return whether a project is opened from it
     */
    public static boolean isRepository(final CloneUrl own) {
        try {
            ProjectFile.checkedName(own);
            return true;
        } catch (final IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * Answers whether a text is a branch name the planner takes.
     *
     * @param branch the text
     * @return whether it is one
     */
    public static boolean isBranch(final String branch) {
        return GitRemote.isBranch(branch);
    }

    private static String source(final CloneUrl own, final @Nullable String branch) {
        return own.value() + "\n" + (branch == null ? "" : branch) + "\n";
    }

    /**
     * Deletes everything but the lock from a project's cache directory unless its clones were
     * fetched for this source, so no clone of one source is read for another.
     */
    static void keepOnlyFor(final Path directory, final String source) {
        final Path recorded = directory.resolve(SOURCE);
        try {
            if (Files.isRegularFile(recorded, LinkOption.NOFOLLOW_LINKS)
                    && Files.readString(recorded, StandardCharsets.UTF_8).equals(source)) {
                return;
            }
            // Gone first, so a clearing that fails halfway never leaves the old source recorded.
            Files.deleteIfExists(recorded);
            try (Stream<Path> entries = Files.list(directory)) {
                for (final Path entry : entries.toList()) {
                    if (!entry.getFileName().toString().equals(LOCK)) {
                        delete(entry);
                    }
                }
            }
            Files.writeString(recorded, source, StandardCharsets.UTF_8);
        } catch (final IOException e) {
            throw new UncheckedIOException("the project's old clones could not be removed", e);
        }
    }

    /** Deletes a file or a tree; a link is removed itself, never followed. */
    private static void delete(final Path entry) throws IOException {
        if (!Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
            Files.delete(entry);
            return;
        }
        Files.walkFileTree(
                entry,
                new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult visitFile(
                            final Path file, final BasicFileAttributes attributes)
                            throws IOException {
                        Files.delete(file);
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult postVisitDirectory(
                            final Path visited, final @Nullable IOException failure)
                            throws IOException {
                        if (failure != null) {
                            throw failure;
                        }
                        Files.delete(visited);
                        return FileVisitResult.CONTINUE;
                    }
                });
    }
}
