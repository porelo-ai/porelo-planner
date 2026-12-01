package org.fuin.porelo.planner.app;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttribute;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import org.fuin.porelo.forge.github.GitHubClient;
import org.fuin.porelo.forge.github.GitHubGraphQl;
import org.fuin.porelo.planner.app.mock.MockMode;
import org.fuin.porelo.planner.app.mock.MockStore;
import org.fuin.porelo.planner.store.CallHold;
import org.fuin.porelo.planner.store.TrackedStores;
import org.fuin.porelo.planner.store.cache.BoardCopies;
import org.fuin.porelo.planner.store.cache.CopyFiles;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.planner.store.git.CloneUrl;
import org.fuin.porelo.planner.store.git.ForgeTokens;
import org.fuin.porelo.planner.store.git.GitProjects;
import org.fuin.porelo.planner.store.git.LogText;
import org.fuin.porelo.planner.store.git.PoreloProgram;
import org.fuin.porelo.planner.store.github.ConditionalReads;
import org.fuin.porelo.planner.store.github.GitHubChanges;
import org.fuin.porelo.planner.store.github.GitHubStore;
import org.fuin.porelo.planner.store.github.GitHubStoreOpener;
import org.fuin.porelo.planner.store.github.ProjectQueries;
import org.fuin.porelo.planner.store.github.ProjectWrites;
import org.fuin.porelo.planner.store.github.RepositoryIssues;
import org.fuin.porelo.planner.store.github.RepositoryLabels;
import org.fuin.porelo.planner.store.local.ItemsDirectories;
import org.fuin.porelo.planner.store.local.LocalDirectoryStores;
import org.fuin.porelo.wire.LimitFactors;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.ImportRuntimeHints;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.HttpStatus;

/**
 * The projects the window gives the planner, each read from Git with the person's own login, or in
 * the mock mode each served from the mock board.
 */
@Configuration(proxyBeanMethods = false)
@ImportRuntimeHints(BoundTypes.Hints.class)
public class StoreConfiguration {

    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(StoreConfiguration.class);

    /**
     * Answers a refused item of a batch as the call alone would answer it, for the board's service.
     *
     * @return the answers
     */
    @Bean
    public BoardService.ItemProblems itemProblems() {
        return Problems.ITEMS;
    }

    /**
     * Binds how each call waits for a board its store still reads whole, after the token check: a
     * read is told the board loads, a write waits as a save does and is then refused as busy.
     *
     * @return its registration
     */
    @Bean
    public org.springframework.boot.web.servlet.FilterRegistrationBean<BoardWaits> boardWaits() {
        final org.springframework.boot.web.servlet.FilterRegistrationBean<BoardWaits> registration =
                new org.springframework.boot.web.servlet.FilterRegistrationBean<>(new BoardWaits());
        registration.addUrlPatterns("/projects/*");
        registration.setOrder(org.springframework.core.Ordered.HIGHEST_PRECEDENCE + 1);
        return registration;
    }

    /**
     * Opens projects over the person's cache directory with the planner's own environment.
     *
     * @return the opener
     */
    @Bean
    @Lazy
    public GitProjects gitProjects(
            @Value("${planner.github.read-silence:60s}") final Duration readSilence,
            final ObjectProvider<LimitFactors> limits) {
        return gitProjects(
                System.getenv(),
                positive("planner.github.read-silence", readSilence),
                limits.getIfAvailable(() -> LimitFactors.DEFAULT));
    }

    /**
     * Opens projects with a given environment, as the planner does with its own.
     *
     * @param environment the environment, which holds the person's Git login
     * @return the opener
     */
    static GitProjects gitProjects(final Map<String, String> environment) {
        return gitProjects(environment, Duration.ofSeconds(60), LimitFactors.DEFAULT);
    }

    /**
     * Opens projects with a given environment, limit on GitHub's silence during a read, and the
     * factors every limit follows.
     *
     * @param environment the environment, which holds the person's Git login
     * @param readSilence how long GitHub may leave a tracked project's read without an answer,
     *     before the factor {@code services}
     * @param limits the factors
     * @return the opener
     */
    static GitProjects gitProjects(
            final Map<String, String> environment,
            final Duration readSilence,
            final LimitFactors limits) {
        return gitProjects(environment, readSilence, limits, null);
    }

    /**
     * Opens projects reading GitHub with a token the environment's variable holds instead of
     * Porelo's login, for one command that runs where Porelo is not.
     *
     * @param environment the environment, which holds the variable
     * @param variable the variable's name
     * @return the opener
     */
    static GitProjects gitProjectsWithToken(
            final Map<String, String> environment, final String variable) {
        return gitProjects(environment, Duration.ofSeconds(60), LimitFactors.DEFAULT, variable);
    }

    private static GitProjects gitProjects(
            final Map<String, String> environment,
            final Duration readSilence,
            final LimitFactors limits,
            final @Nullable String tokenVariable) {
        return new GitProjects(
                environment,
                new GitProjects.Settings(
                        limits.services(Duration.ofSeconds(10)),
                        limits.services(Duration.ofSeconds(60)),
                        16 << 20,
                        1 << 20,
                        64),
                tracked(environment, limits.services(readSilence), limits, tokenVariable),
                limits,
                tokenVariable);
    }

    /**
     * Answers a duration property, refused at start when it is zero or less, which would poll
     * without a pause or refuse every read at once.
     *
     * @param name the property's name
     * @param value its value
     * @return the value
     * @throws IllegalStateException when it is zero or less
     */
    static Duration positive(final String name, final Duration value) {
        if (value.isNegative() || value.isZero()) {
            throw new IllegalStateException(name + " must be longer than zero, not " + value);
        }
        return value;
    }

    /** GitHub's API, to which the client adds each call's path. */
    private static final URI GITHUB_API = URI.create("https://api.github.com");

    /**
     * Opens a project by its tracker's kind: one a GitHub project keeps, with the token Porelo's
     * vault lends for its forge, or one whose items lie in a directory on this computer.
     */
    private static TrackedStores tracked(
            final Map<String, String> environment,
            final Duration readSilence,
            final LimitFactors limits,
            final @Nullable String tokenVariable) {
        final ForgeTokens tokens =
                tokenVariable == null
                        ? ForgeTokens.of(environment, limits)
                        : ForgeTokens.fromVariable(environment, tokenVariable, limits);
        // GitHub's answers are never followed elsewhere, so the token goes to GitHub's API alone.
        final HttpClient http =
                new TimedHttpClient(
                        HttpClient.newBuilder()
                                .followRedirects(HttpClient.Redirect.NEVER)
                                .connectTimeout(limits.services(Duration.ofSeconds(10)))
                                .build());
        final GitHubGraphQl graphQl = new GitHubGraphQl(GITHUB_API, http);
        final GitHubClient rest = new GitHubClient(GITHUB_API, http);
        final TrackedStores github =
                new GitHubStoreOpener(
                                // Asked once per forge within a call, and anew by the next.
                                CallHold.tokens(origin -> tokens.token(origin, origin.getHost())),
                                ProjectQueries.over(graphQl),
                                ProjectWrites.over(graphQl, rest),
                                ConditionalReads.over(rest),
                                RepositoryIssues.Pages.over(rest),
                                task -> Thread.ofVirtual().name("github-probe").start(task),
                                Clock.systemUTC(),
                                // A save waits for a whole read under way rather than being refused
                                // as busy.
                                limits.services(Duration.ofMinutes(2)),
                                readSilence,
                                limits)
                        .keepingCopies(() -> boardCopies(environment, limits))
                        .lookingForChanges(
                                GitHubChanges.ItemPages.over(rest), ProjectQueries.over(graphQl))
                        .keepingLabels(RepositoryLabels.Forge.over(rest))
                        // A reader is told the board loads rather than waiting for a whole read.
                        .answeringLoadWithin(limits.services(GitHubStore.LOAD_WAIT));
        return TrackedStores.byKind(
                Map.of(
                        GitHubStoreOpener.KIND,
                        github,
                        LocalDirectoryStores.KIND,
                        new LocalDirectoryStores(
                                PrivateFiles.of(environment, limits),
                                environment,
                                Clock.systemUTC(),
                                itemsDirectories(environment, limits))));
    }

    /**
     * The directory below the planner's cache the tracked boards' copies lie in, beside the
     * projects' clones; no project's name starts with an underscore, so none of their directories
     * is it, even where names are compared without case.
     */
    static final String BOARDS = "_boards";

    /**
     * The tracked boards' copies, under {@code $XDG_CACHE_HOME/porelo-planner/_boards/} on Linux
     * and {@code %LOCALAPPDATA%\porelo-planner\cache\_boards\} on Windows, the directory made or
     * checked as the person's alone each time a project is opened.
     *
     * @param environment the planner's environment
     * @return the copies
     * @throws IllegalStateException when the directory, or one on its way, is not the person's own
     */
    static BoardCopies boardCopies(final Map<String, String> environment) {
        return boardCopies(environment, LimitFactors.DEFAULT);
    }

    /**
     * The tracked boards' copies as above, a Windows PowerShell call given as long as the factor
     * {@code machines} says.
     *
     * @param environment the planner's environment
     * @param limits the factors
     * @return the copies
     * @throws IllegalStateException when the directory, or one on its way, is not the person's own
     */
    static BoardCopies boardCopies(
            final Map<String, String> environment, final LimitFactors limits) {
        final PrivateFiles files = PrivateFiles.of(environment, limits);
        final List<String> steps = new ArrayList<>(files.steps(PrivateFiles.Kind.CACHE));
        steps.add(BOARDS);
        final Path directory =
                files.directories(
                        files.base(PrivateFiles.Kind.CACHE, environment),
                        true,
                        PrivateFiles.Kind.CACHE,
                        steps);
        return new BoardCopies(
                directory,
                new CopyFiles() {
                    @Override
                    public FileAttribute<?>[] ownerOnlyFile() {
                        return files.ownerOnlyFile();
                    }

                    @Override
                    public void requireOwnFile(final Path file, final boolean alone) {
                        files.requireOwnFile(file, alone);
                    }
                });
    }

    /**
     * The projects followed by windows, each polled while one follows it.
     *
     * @param projects the projects the window has given
     * @param interval how often a followed project's repositories are fetched
     * @param probed how often a followed GitHub project is asked whether it changed, which costs no
     *     rate limit when it did not
     * @param limits the factors from the command line; both intervals and the longest wait between
     *     two polls follow {@code polling}
     * @param held gives each project the saves its outbox keeps, which its board carries
     * @return the registry
     */
    @Bean(destroyMethod = "close")
    public ChangesRegistry changesRegistry(
            final Projects projects,
            @Value("${planner.poll-interval:3m}") final Duration interval,
            @Value("${planner.github.poll-interval:30s}") final Duration probed,
            final ObjectProvider<LimitFactors> limits,
            final HeldSavesOf held) {
        final LimitFactors factors = limits.getIfAvailable(() -> LimitFactors.DEFAULT);
        return new ChangesRegistry(
                projects,
                factors.polling(positive("planner.poll-interval", interval)),
                factors.polling(positive("planner.github.poll-interval", probed)),
                Executors.newSingleThreadScheduledExecutor(
                        Thread.ofVirtual().name("poll-", 0).factory()),
                factors.polling(ChangesRegistry.LONGEST_WAIT),
                held);
    }

    /**
     * Reads the reports of the planner's own tasks through Porelo's executable, the one {@code
     * PORELO_EXECUTABLE} names once its check passes it; none in the mock mode, which reaches no
     * Porelo, and none without the variable or when the check refuses it, said once at start.
     *
     * @param mode present only in the mock mode
     * @param projects the projects the window has given
     * @param changes names the followed projects and is told of a save
     * @param limits the factors from the command line; the read's interval follows {@code polling}
     * @return the reading, idle when none is done
     */
    @Bean(destroyMethod = "close")
    public ReportReading reportReading(
            final ObjectProvider<MockMode> mode,
            final Projects projects,
            final ChangesRegistry changes,
            final ObjectProvider<LimitFactors> limits) {
        final LimitFactors factors = limits.getIfAvailable(() -> LimitFactors.DEFAULT);
        return reading(
                mode.getIfAvailable() != null,
                () -> PoreloProgram.of(System.getenv(), factors),
                projects,
                changes,
                factors);
    }

    /** The reading for an executable the program gives; idle in the mock mode and without one. */
    static ReportReading reading(
            final boolean mock,
            final java.util.function.Supplier<java.nio.file.@Nullable Path> program,
            final Projects projects,
            final ChangesRegistry changes,
            final LimitFactors factors) {
        if (mock) {
            return ReportReading.idle();
        }
        final java.nio.file.Path executable;
        try {
            executable = program.get();
        } catch (final IllegalStateException refused) {
            LOG.warn(
                    "No task's reports are read, so no reported idea is saved: {}",
                    LogText.of(refused.getMessage()));
            return ReportReading.idle();
        }
        if (executable == null) {
            LOG.warn(
                    "No task's reports are read, so no reported idea is saved: PORELO_EXECUTABLE"
                            + " names no Porelo executable");
            return ReportReading.idle();
        }
        return new ReportReading(
                projects,
                changes,
                new PoreloTaskRecords(executable, factors),
                new PoreloTaskReports(executable, factors),
                factors.polling(ReportReading.EVERY));
    }

    /**
     * Reads from Porelo where each issue's work waits, on each task event and every minute while a
     * window follows the project; in the mock mode, which reaches no Porelo, nothing. Without a
     * Porelo executable {@code PORELO_EXECUTABLE} names and its check passes, every place where
     * work waits reads as unreadable, saying why.
     *
     * @param mode present only in the mock mode
     * @param projects the projects the window has given
     * @param changes the projects followed, which start and stop the reads
     * @param limits the factors from the command line
     * @param helds the held items of the tasks, which the reads fill
     * @return the watch
     */
    @Bean(destroyMethod = "close")
    public PlaceWatch placeWatch(
            final ObjectProvider<MockMode> mode,
            final Projects projects,
            final ChangesRegistry changes,
            final ObjectProvider<LimitFactors> limits,
            final TaskHelds helds) {
        final PlaceWatch watch;
        if (mode.getIfAvailable() != null) {
            watch = PlaceWatch.none();
        } else {
            final LimitFactors factors = limits.getIfAvailable(() -> LimitFactors.DEFAULT);
            final var scheduler =
                    Executors.newSingleThreadScheduledExecutor(
                            Thread.ofVirtual().name("place-poll-", 0).factory());
            PlaceWatch made;
            try {
                final Path porelo = PoreloProgram.checked(System.getenv(), factors);
                made =
                        new PlaceWatch(
                                project -> PlaceWatch.Places.of(projects.work(project)),
                                new PoreloTaskRecords(porelo, factors),
                                new PoreloReviewOpen(porelo, factors),
                                changes::saved,
                                helds,
                                scheduler,
                                factors.polling(PlaceWatch.INTERVAL));
            } catch (final IllegalStateException refused) {
                org.slf4j.LoggerFactory.getLogger(PlaceWatch.class)
                        .warn(
                                "Where work waits cannot be read from Porelo: {}",
                                org.fuin.porelo.planner.store.git.LogText.of(
                                        PoreloProgram.scrubbed(refused.getMessage())));
                made =
                        new PlaceWatch(
                                project -> PlaceWatch.Places.of(projects.work(project)),
                                "Porelo's executable is missing or refused",
                                changes::saved,
                                helds,
                                scheduler,
                                factors.polling(PlaceWatch.INTERVAL));
            }
            watch = made;
        }
        changes.addFollower(watch);
        return watch;
    }

    /**
     * Porelo's records of a project's tasks for the durations view, read by Porelo's executable
     * when one is named; in the mock mode and without one, none, so the view answers no rows.
     *
     * @param mode present only in the mock mode
     * @param limits the factors from the command line
     * @return the records source
     */
    @Bean
    QueryRecords queryRecords(
            final ObjectProvider<MockMode> mode, final ObjectProvider<LimitFactors> limits) {
        if (mode.getIfAvailable() != null) {
            return QueryRecords.none();
        }
        final LimitFactors factors = limits.getIfAvailable(() -> LimitFactors.DEFAULT);
        try {
            final java.nio.file.Path executable = PoreloProgram.of(System.getenv(), factors);
            return executable == null
                    ? QueryRecords.none()
                    : new QueryRecords(new PoreloTaskRecords(executable, factors));
        } catch (final IllegalStateException refused) {
            return QueryRecords.none();
        }
    }

    /**
     * The held items of each task Porelo's records gave, which the place watch reads and the
     * answers show: one for the application.
     *
     * @return the counts, none read yet
     */
    @Bean
    TaskHelds taskHelds() {
        return new TaskHelds();
    }

    /**
     * The saves each project's outbox keeps for the owner account: a GitHub project's, and none of
     * a Git or local project, whose saves go through no outbox; in the mock mode, the held save the
     * mock gives a project on request.
     *
     * @param projects the projects the window has given
     * @param mode present only in the mock mode
     * @param mock the mock's held saves
     * @return the held saves of each project
     */
    @Bean
    HeldSavesOf heldSaves(
            final Projects projects,
            final ObjectProvider<MockMode> mode,
            final MockHeldSaves mock) {
        // Decided at run time, not by @Profile: a native image fixes its beans when it is built.
        return mode.getIfAvailable() != null ? mock::of : projects::held;
    }

    /**
     * The held save the mock mode gives a project on request; none outside the mock mode, whose
     * path for it answers as one that does not exist.
     *
     * @param projects the projects given
     * @return the mock's held saves
     */
    @Bean
    public MockHeldSaves mockHeldSaves(final Projects projects) {
        return new MockHeldSaves(projects);
    }

    /**
     * Ends the windows' streams before the web server stops, which waits for open requests.
     *
     * @param changes the projects followed
     * @return the lifecycle that ends them
     */
    @Bean
    public SmartLifecycle streamsEndFirst(final ChangesRegistry changes) {
        return new SmartLifecycle() {

            private volatile boolean running;

            @Override
            public void start() {
                running = true;
            }

            @Override
            public void stop() {
                running = false;
                changes.close();
            }

            @Override
            public boolean isRunning() {
                return running;
            }
        };
    }

    /**
     * The directories the person chose for local projects' items, kept in the planner's state
     * directory; nothing is made or read until a project asks.
     *
     * @param limits the factors from the command line
     * @return the choices
     */
    @Bean
    public ItemsDirectories itemsDirectories(final ObjectProvider<LimitFactors> limits) {
        return itemsDirectories(System.getenv(), limits.getIfAvailable(() -> LimitFactors.DEFAULT));
    }

    /**
     * The directories the person chose, kept under the environment's state directory.
     *
     * @param environment the planner's environment
     * @param limits the factors
     * @return the choices
     */
    static ItemsDirectories itemsDirectories(
            final Map<String, String> environment, final LimitFactors limits) {
        return new ItemsDirectories(PrivateFiles.of(environment, limits), environment);
    }

    /**
     * The queues the calls' saves are handed to: each project's own, the one its work service
     * writes through, naming on each group the task whose call made it.
     *
     * @param projects the projects the window has given
     * @return the queues
     */
    @Bean
    public CommandQueues commandQueues(final Projects projects) {
        return (project, store) -> new CallerQueue(project, projects.queue(project, store));
    }

    /**
     * The mock board, read only when the mock mode asks for it.
     *
     * @return the store serving it
     */
    @Bean
    @Lazy
    public MockStore mockStore() {
        return MockStore.fromClassPath();
    }

    /** Creates private disk records outside mock mode and memory records within it. */
    @Bean(destroyMethod = "close")
    public WorkRecord workRecord(
            final ObjectProvider<MockMode> mode, final ObjectProvider<LimitFactors> limits) {
        final Map<String, String> environment = System.getenv();
        final LimitFactors factors = limits.getIfAvailable(() -> LimitFactors.DEFAULT);
        return new WorkRecord(
                environment,
                mode.getIfAvailable() != null,
                PrivateFiles.of(environment, factors),
                factors);
    }

    /**
     * The registry of projects, each opened from a checked source, or in the mock mode each served
     * from the mock board.
     *
     * @param mode present only in the mock mode
     * @param gits opens a project from Git, made only outside the mock mode
     * @param mocks the mock store, made only in the mock mode
     * @param records the project's durable or mock work records
     * @param readSilence how long a read of GitHub may wait for an answer, refused at start in the
     *     mock mode too, which makes no Git opener to check it
     * @return the registry
     */
    @Bean(destroyMethod = "forgetAll")
    public Projects projects(
            final ObjectProvider<MockMode> mode,
            final ObjectProvider<GitProjects> gits,
            final ObjectProvider<MockStore> mocks,
            final WorkRecord records,
            @Value("${planner.github.read-silence:60s}") final Duration readSilence) {
        // Decided at run time, not by @Profile: a native image fixes its beans when it is built.
        if (mode.getIfAvailable() != null) {
            positive("planner.github.read-silence", readSilence);
            final MockStore mock = mocks.getObject();
            // The same refusals as a real start, so the window can test them against the mock.
            return new Projects(
                    (project, repository, branch) -> {
                        checkedSource(project, repository, branch);
                        // A board of its own, so a move in one project leaves another's as it was.
                        return mock.copy();
                    },
                    records);
        }
        return fromGit(gits.getObject(), records);
    }

    /**
     * The registry of projects, each opened from Git after its source is checked.
     *
     * @param git opens a project from Git
     * @return the registry
     */
    static Projects fromGit(final GitProjects git) {
        return fromGit(git, new WorkRecord(Map.of(), true));
    }

    private static Projects fromGit(final GitProjects git, final WorkRecord records) {
        return new Projects(
                (project, repository, branch) -> {
                    final CloneUrl url = checkedSource(project, repository, branch);
                    try {
                        return git.open(project, url, branch);
                    } catch (final IllegalArgumentException e) {
                        throw notACloneUrl(project, String.valueOf(e.getMessage()));
                    }
                },
                records);
    }

    private static CloneUrl checkedSource(
            final String project, final String repository, final @Nullable String branch) {
        final CloneUrl url = cloneUrl(project, repository);
        if (branch != null && !GitProjects.isBranch(branch)) {
            throw Refusal.invalidName(
                    "Not a branch name the planner takes", Map.of("project", project));
        }
        return url;
    }

    private static CloneUrl cloneUrl(final String project, final String repository) {
        try {
            return new CloneUrl(repository);
        } catch (final IllegalArgumentException e) {
            throw notACloneUrl(project, String.valueOf(e.getMessage()));
        }
    }

    private static Refusal notACloneUrl(final String project, final String text) {
        return new Refusal(
                "NotACloneUrl", HttpStatus.BAD_REQUEST, text, Map.of("project", project));
    }
}
