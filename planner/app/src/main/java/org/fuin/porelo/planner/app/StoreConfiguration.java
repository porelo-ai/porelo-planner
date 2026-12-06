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
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.fuin.porelo.build.api.BuildReaderException;
import org.fuin.porelo.build.api.InstalledIssuesReader;
import org.fuin.porelo.build.api.IssuesReader;
import org.fuin.porelo.forge.github.GitHubClient;
import org.fuin.porelo.forge.github.GitHubGraphQl;
import org.fuin.porelo.planner.app.mock.MockMode;
import org.fuin.porelo.planner.app.mock.MockStore;
import org.fuin.porelo.planner.store.CallPhases;
import org.fuin.porelo.planner.store.TokenHold;
import org.fuin.porelo.planner.store.TokenSource;
import org.fuin.porelo.planner.store.TrackedStores;
import org.fuin.porelo.planner.store.cache.BoardCopies;
import org.fuin.porelo.planner.store.cache.CopyFiles;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.planner.store.git.CloneUrl;
import org.fuin.porelo.planner.store.git.ForgeTokens;
import org.fuin.porelo.planner.store.git.GitProjects;
import org.fuin.porelo.planner.store.local.ItemsDirectories;
import org.fuin.porelo.planner.store.local.LocalDirectoryStores;
import org.fuin.porelo.planner.store.tracker.AdapterIssues;
import org.fuin.porelo.planner.store.tracker.ConditionalReads;
import org.fuin.porelo.planner.store.tracker.GitHubChanges;
import org.fuin.porelo.planner.store.tracker.GitHubStoreOpener;
import org.fuin.porelo.planner.store.tracker.IssuesBoardReader;
import org.fuin.porelo.planner.store.tracker.IssuesBoardWriter;
import org.fuin.porelo.planner.store.tracker.IssuesStoreOpener;
import org.fuin.porelo.planner.store.tracker.ProjectQueries;
import org.fuin.porelo.planner.store.tracker.ProjectWrites;
import org.fuin.porelo.planner.store.tracker.RepositoryIssues;
import org.fuin.porelo.planner.store.tracker.RepositoryLabels;
import org.fuin.porelo.planner.store.tracker.StoreTime;
import org.fuin.porelo.planner.store.tracker.TrackerStore;
import org.fuin.porelo.wire.LimitFactors;
import org.fuin.porelo.wire.adapter.AdapterDirectory;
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

    /** How long GitHub may leave a tracked project's read without an answer, by default. */
    static final Duration READ_SILENCE = Duration.ofSeconds(60);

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
        registration.setOrder(org.springframework.core.Ordered.HIGHEST_PRECEDENCE + 2);
        return registration;
    }

    /**
     * Logs where the time of each call went, inside the token check, so a call it refuses writes no
     * line.
     *
     * @return its registration
     */
    @Bean
    public org.springframework.boot.web.servlet.FilterRegistrationBean<CallLog> callLog() {
        final org.springframework.boot.web.servlet.FilterRegistrationBean<CallLog> registration =
                new org.springframework.boot.web.servlet.FilterRegistrationBean<>(
                        new CallLog(System::nanoTime));
        registration.addUrlPatterns("/*");
        registration.setOrder(org.springframework.core.Ordered.HIGHEST_PRECEDENCE + 1);
        return registration;
    }

    /**
     * Opens the hold of every call that can save, after the token check and the board's wait.
     *
     * @return its registration
     */
    @Bean
    public org.springframework.boot.web.servlet.FilterRegistrationBean<SaveHolds> saveHolds() {
        final org.springframework.boot.web.servlet.FilterRegistrationBean<SaveHolds> registration =
                new org.springframework.boot.web.servlet.FilterRegistrationBean<>(
                        new SaveHolds(System::nanoTime));
        registration.addUrlPatterns("/projects/*");
        registration.setOrder(org.springframework.core.Ordered.HIGHEST_PRECEDENCE + 2);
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
            final ObjectProvider<LimitFactors> limits,
            final TokenHold tokens) {
        return gitProjects(
                System.getenv(),
                positive("planner.github.read-silence", readSilence),
                limits.getIfAvailable(() -> LimitFactors.DEFAULT),
                null,
                tokens);
    }

    /**
     * Holds the person's token for each forge across the saves of every project, in memory only,
     * until the planner stops.
     *
     * @param interval how often a GitHub project is asked whether it changed
     * @param limits the factors from the command line; the bound follows {@code polling}
     * @return the hold
     */
    @Bean(destroyMethod = "close")
    @Lazy
    public TokenHold tokenHold(
            @Value("${planner.github.poll-interval:30s}") final Duration interval,
            final ObjectProvider<LimitFactors> limits) {
        final LimitFactors factors = limits.getIfAvailable(() -> LimitFactors.DEFAULT);
        return tokenHold(
                ForgeTokens.of(System.getenv(), factors),
                factors.polling(positive("planner.github.poll-interval", interval)));
    }

    private static TokenHold tokenHold(final ForgeTokens tokens, final Duration bound) {
        return tokenHold(origin -> tokens.token(origin, origin.getHost()), bound, System::nanoTime);
    }

    /**
     * Holds a source's tokens, the time of each ask of it counted as the token helper's.
     *
     * @param source where the tokens come from
     * @param bound how old a token held may be
     * @param nanos a monotonic clock in nanoseconds
     * @return the hold
     */
    static TokenHold tokenHold(
            final TokenSource source, final Duration bound, final LongSupplier nanos) {
        return new TokenHold(
                origin -> CallPhases.during(CallPhases.Part.TOKEN, () -> source.token(origin)),
                bound,
                nanos);
    }

    /**
     * Opens projects with a given environment, as the planner does with its own, at the default
     * factors: for tests, since every command and the server pass the factors they were given.
     *
     * @param environment the environment, which holds the person's Git login
     * @return the opener
     */
    static GitProjects gitProjects(final Map<String, String> environment) {
        return gitProjects(environment, READ_SILENCE, LimitFactors.DEFAULT);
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
        return gitProjects(
                environment, readSilence, limits, null, commandTokens(environment, limits, null));
    }

    /**
     * Opens projects reading GitHub with a token the environment's variable holds instead of
     * Porelo's login, for one command that runs where Porelo is not.
     *
     * @param environment the environment, which holds the variable
     * @param variable the variable's name
     * @param limits the factors every limit follows
     * @return the opener
     */
    static GitProjects gitProjectsWithToken(
            final Map<String, String> environment,
            final String variable,
            final LimitFactors limits) {
        return gitProjects(
                environment,
                READ_SILENCE,
                limits,
                variable,
                commandTokens(environment, limits, variable));
    }

    /** The tokens of a planner without the bean's hold, under the interval's default. */
    private static TokenHold commandTokens(
            final Map<String, String> environment,
            final LimitFactors limits,
            final @Nullable String variable) {
        return tokenHold(
                variable == null
                        ? ForgeTokens.of(environment, limits)
                        : ForgeTokens.fromVariable(environment, variable, limits),
                limits.polling(TrackerStore.HOLD_BOUND));
    }

    private static GitProjects gitProjects(
            final Map<String, String> environment,
            final Duration readSilence,
            final LimitFactors limits,
            final @Nullable String tokenVariable,
            final TokenHold tokens) {
        return new GitProjects(
                environment,
                new GitProjects.Settings(
                        limits.services(Duration.ofSeconds(10)),
                        limits.services(Duration.ofSeconds(60)),
                        16 << 20,
                        1 << 20,
                        64),
                tracked(environment, limits.services(readSilence), limits, tokens),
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
            final TokenHold tokens) {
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
                github(
                        new Forge(
                                ProjectQueries.over(graphQl),
                                ProjectWrites.over(graphQl, rest),
                                ConditionalReads.over(rest),
                                RepositoryIssues.Pages.over(rest),
                                GitHubChanges.ItemPages.over(rest),
                                RepositoryLabels.Forge.over(rest)),
                        tokens,
                        task -> Thread.ofVirtual().name("github-probe").start(task),
                        StoreTime.SYSTEM,
                        readSilence,
                        limits,
                        () -> boardCopies(environment),
                        GitHubStoreOpener.REFRESHES);
        return TrackedStores.byKind(
                Map.of(
                        GitHubStoreOpener.KIND,
                        github,
                        IssuesStoreOpener.KIND,
                        adapters(environment, tokens, limits),
                        LocalDirectoryStores.KIND,
                        new LocalDirectoryStores(
                                PrivateFiles.ofSystem(),
                                environment,
                                Clock.systemUTC(),
                                itemsDirectories(environment))));
    }

    /** Where Porelo keeps the account's own adapters, below the account's data directory. */
    private static final String PORELO_DATA = "porelo";

    /**
     * Opens the projects whose board an adapter's issues service serves: the adapter of the name
     * {@code planner.yml} gives is found as Porelo finds it, the account's own before a packaged
     * one, started at its first question on a socket in the planner's owner-only runtime directory,
     * and kept for every project that names it.
     *
     * @param environment the process's environment, for the account's directories
     * @param tokens holds the person's token for an instance
     * @param limits the factors every limit follows
     * @return the opener
     */
    static TrackedStores adapters(
            final Map<String, String> environment,
            final TokenHold tokens,
            final LimitFactors limits) {
        final PrivateFiles files = PrivateFiles.ofSystem();
        final Map<String, AdapterIssues> started = new java.util.concurrent.ConcurrentHashMap<>();
        // An adapter's process lives as long as the planner, whose every project may ask it; it
        // ends with the planner, its socket with it.
        Runtime.getRuntime()
                .addShutdownHook(
                        Thread.ofPlatform()
                                .name("adapters-close")
                                .unstarted(() -> started.values().forEach(AdapterIssues::close)));
        return adapters(
                tokens,
                name ->
                        started.computeIfAbsent(
                                name,
                                each ->
                                        new AdapterIssues(
                                                () -> installed(each, environment, files, limits))),
                // A save waits for a whole read under way rather than being refused as busy.
                limits.services(Duration.ofMinutes(2)));
    }

    /**
     * Opens the projects whose board an issues service serves, the service of a name given.
     *
     * @param tokens holds the person's token for an instance
     * @param issues the issues service of the adapter of a name
     * @param lockWait how long a save waits for another of the same project
     * @return the opener
     */
    static TrackedStores adapters(
            final TokenHold tokens,
            final Function<String, IssuesReader> issues,
            final Duration lockWait) {
        return new IssuesStoreOpener(
                tokens,
                issues,
                (service, access, board, states) ->
                        new IssuesBoardReader(service, access, board, states),
                (service, access, board, touched, repositoryScope) ->
                        new IssuesBoardWriter(service, access, board, touched, repositoryScope),
                lockWait);
    }

    /** Starts the installed adapter of a name for its issues service. */
    private static InstalledIssuesReader installed(
            final String name,
            final Map<String, String> environment,
            final PrivateFiles files,
            final LimitFactors limits) {
        final Path executable =
                AdapterDirectory.standard(
                                files.base(PrivateFiles.Kind.DATA, environment)
                                        .resolve(PORELO_DATA))
                        .executable(name)
                        .orElseThrow(
                                () ->
                                        new BuildReaderException(
                                                "No usable adapter named "
                                                        + name
                                                        + " is installed for this account"));
        final List<String> steps = new ArrayList<>(files.steps(PrivateFiles.Kind.RUNTIME));
        steps.add("adapters");
        final Path sockets =
                files.directories(
                        files.base(PrivateFiles.Kind.RUNTIME, environment),
                        true,
                        PrivateFiles.Kind.RUNTIME,
                        steps);
        return new InstalledIssuesReader(executable, name, sockets.resolve(name + ".sock"), limits);
    }

    /** The calls to GitHub a project's reads and writes are made of. */
    record Forge(
            ProjectQueries queries,
            ProjectWrites writes,
            ConditionalReads conditional,
            RepositoryIssues.Pages issues,
            GitHubChanges.ItemPages items,
            RepositoryLabels.Forge labels) {}

    /**
     * Opens the projects GitHub keeps.
     *
     * @param forge the calls to GitHub
     * @param tokens holds the person's token across saves
     * @param executor runs what goes beside a call
     * @param time the time the reads and writes run on
     * @param readSilence how long GitHub may leave a read without an answer
     * @param limits the factors every limit follows
     * @param copies gives the place of the boards' copies, or null to keep none
     * @param refreshes runs what asks anew, beside the saves, for what they use
     * @return the opener
     */
    static TrackedStores github(
            final Forge forge,
            final TokenHold tokens,
            final Executor executor,
            final StoreTime time,
            final Duration readSilence,
            final LimitFactors limits,
            final @Nullable Supplier<BoardCopies> copies,
            final Executor refreshes) {
        final GitHubStoreOpener opener =
                new GitHubStoreOpener(
                                // Held across the saves of every project, never for a poll.
                                tokens,
                                forge.queries(),
                                forge.writes(),
                                forge.conditional(),
                                forge.issues(),
                                executor,
                                time,
                                // A save waits for a whole read under way rather than being refused
                                // as busy.
                                limits.services(Duration.ofMinutes(2)),
                                readSilence,
                                limits)
                        .lookingForChanges(forge.items(), forge.queries())
                        .keepingLabels(forge.labels())
                        .holdingFilesFor(tokens.bound(), refreshes)
                        // A reader is told the board loads rather than waiting for a whole read.
                        .answeringLoadWithin(limits.services(TrackerStore.LOAD_WAIT));
        return copies == null ? opener : opener.keepingCopies(copies);
    }

    /**
     * The directory below the planner's cache the tracked boards' copies lie in, beside the
     * projects' clones; no project's name starts with an underscore, so none of their directories
     * is it, even where names are compared without case.
     */
    static final String BOARDS = "_boards";

    /**
     * The tracked boards' copies, under {@code $XDG_CACHE_HOME/porelo-planner/_boards/}, the
     * directory made or checked as the person's alone each time a project is opened.
     *
     * @param environment the planner's environment
     * @return the copies
     * @throws IllegalStateException when the directory, or one on its way, is not the person's own
     */
    static BoardCopies boardCopies(final Map<String, String> environment) {
        final PrivateFiles files = PrivateFiles.ofSystem();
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
     * Reads the reports of the planner's own tasks from porelod; none in the mock mode, which
     * reaches no Porelo.
     *
     * @param mode present only in the mock mode
     * @param projects the projects the window has given
     * @param changes names the followed projects and is told of a save
     * @param calls the calls to porelod
     * @param limits the factors from the command line; the read's interval follows {@code polling}
     * @return the reading, idle when none is done
     */
    @Bean(destroyMethod = "close")
    public ReportReading reportReading(
            final ObjectProvider<MockMode> mode,
            final Projects projects,
            final ChangesRegistry changes,
            final PoreloCalls calls,
            final ObjectProvider<LimitFactors> limits) {
        if (mode.getIfAvailable() != null) {
            return ReportReading.idle();
        }
        final LimitFactors factors = limits.getIfAvailable(() -> LimitFactors.DEFAULT);
        return new ReportReading(
                projects,
                changes,
                new PoreloTaskRecords(calls, factors),
                new PoreloTaskReports(calls),
                factors.polling(ReportReading.EVERY));
    }

    /**
     * Reads from Porelo where each issue's work waits, on each task event and every minute while a
     * window follows the project; in the mock mode, which reaches no Porelo, nothing. While porelod
     * does not answer, every place where work waits reads as unreadable.
     *
     * @param mode present only in the mock mode
     * @param projects the projects the window has given
     * @param changes the projects followed, which start and stop the reads
     * @param limits the factors from the command line
     * @param helds the held items of the tasks, which the reads fill
     * @param calls the calls to porelod
     * @return the watch
     */
    @Bean(destroyMethod = "close")
    public PlaceWatch placeWatch(
            final ObjectProvider<MockMode> mode,
            final Projects projects,
            final ChangesRegistry changes,
            final ObjectProvider<LimitFactors> limits,
            final TaskHelds helds,
            final PoreloCalls calls) {
        final PlaceWatch watch;
        if (mode.getIfAvailable() != null) {
            watch = PlaceWatch.none();
        } else {
            final LimitFactors factors = limits.getIfAvailable(() -> LimitFactors.DEFAULT);
            final var scheduler =
                    Executors.newSingleThreadScheduledExecutor(
                            Thread.ofVirtual().name("place-poll-", 0).factory());
            watch =
                    new PlaceWatch(
                            project -> PlaceWatch.Places.of(projects.work(project)),
                            new PoreloTaskRecords(calls, factors),
                            new PoreloReviewOpen(calls),
                            changes::saved,
                            helds,
                            scheduler,
                            factors.polling(PlaceWatch.INTERVAL));
        }
        changes.addFollower(watch);
        return watch;
    }

    /**
     * Porelo's records of a project's tasks for the durations view; in the mock mode none, so the
     * view answers no rows.
     *
     * @param mode present only in the mock mode
     * @param calls the calls to porelod
     * @param limits the factors from the command line
     * @return the records source
     */
    @Bean
    QueryRecords queryRecords(
            final ObjectProvider<MockMode> mode,
            final PoreloCalls calls,
            final ObjectProvider<LimitFactors> limits) {
        return mode.getIfAvailable() != null
                ? QueryRecords.none()
                : new QueryRecords(
                        new PoreloTaskRecords(
                                calls, limits.getIfAvailable(() -> LimitFactors.DEFAULT)));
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
     * @return the choices
     */
    @Bean
    public ItemsDirectories itemsDirectories() {
        return itemsDirectories(System.getenv());
    }

    /**
     * The directories the person chose, kept under the environment's state directory.
     *
     * @param environment the planner's environment
     * @return the choices
     */
    static ItemsDirectories itemsDirectories(final Map<String, String> environment) {
        return new ItemsDirectories(PrivateFiles.ofSystem(), environment);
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
                environment, mode.getIfAvailable() != null, PrivateFiles.ofSystem(), factors);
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
