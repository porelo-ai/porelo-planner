package org.fuin.porelo.planner.app;

import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.UnaryOperator;
import org.fuin.porelo.issues.api.InstalledIssueTrackers;
import org.fuin.porelo.issues.api.IssueTrackers;
import org.fuin.porelo.planner.app.mock.MockMode;
import org.fuin.porelo.planner.app.mock.MockStore;
import org.fuin.porelo.planner.core.ProjectRules;
import org.fuin.porelo.planner.core.VelocitySamples;
import org.fuin.porelo.planner.core.features.FeatureHolder;
import org.fuin.porelo.planner.core.porelo.Installation;
import org.fuin.porelo.planner.store.CallPhases;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.TokenHold;
import org.fuin.porelo.planner.store.TokenSource;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.TrackedStores;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.planner.store.git.CloneUrl;
import org.fuin.porelo.planner.store.git.ForgeTokens;
import org.fuin.porelo.planner.store.git.GitProjects;
import org.fuin.porelo.planner.store.local.ItemsDirectories;
import org.fuin.porelo.planner.store.local.LocalDirectoryStores;
import org.fuin.porelo.planner.store.tracker.IssuesStoreOpener;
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
 * The projects the planner plans, each read from Git with the person's own login, or in the mock
 * mode each served from the mock board.
 */
@Configuration(proxyBeanMethods = false)
@ImportRuntimeHints(BoundTypes.Hints.class)
public class StoreConfiguration {

    /** The most characters of a page the mock answers. */
    private static final int MOCK_PAGE_CHARACTERS = 40000;

    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(StoreConfiguration.class);

    /**
     * This computer's installation, which plan writes, plan routes and the board's reads ask.
     *
     * @param calls the calls to porelod
     * @param mode present only in the mock mode, which reaches no porelod
     * @return the installation as Porelo answers it
     */
    @Bean
    public Installation installation(final PoreloCalls calls, final ObjectProvider<MockMode> mode) {
        return new org.fuin.porelo.planner.app.porelo.InstallationOverCalls(
                calls, () -> mode.getIfAvailable() != null);
    }

    /**
     * Binds the pager of the lists. The mock's board is small enough for one page of the bound the
     * contract names, so the mock keeps to a lower one: the window's tests follow a next page.
     *
     * @param json the HTTP mapper
     * @param mode present in the mock mode
     * @return the pager
     */
    @Bean
    PageReads pageReads(
            final tools.jackson.databind.json.JsonMapper json,
            final ObjectProvider<MockMode> mode) {
        return new PageReads(
                json,
                mode.getIfAvailable() == null
                        ? org.fuin.porelo.planner.core.AgentReads.PAGE_CHARACTERS
                        : MOCK_PAGE_CHARACTERS);
    }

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
     * Holds the reads of the tracker back from a project's running plan while a call that can save
     * writes to it, after the token check.
     *
     * @param projects the planned projects
     * @return its registration
     */
    @Bean
    public org.springframework.boot.web.servlet.FilterRegistrationBean<PlanNoteHolds> planNoteHolds(
            final Projects projects) {
        final org.springframework.boot.web.servlet.FilterRegistrationBean<PlanNoteHolds>
                registration =
                        new org.springframework.boot.web.servlet.FilterRegistrationBean<>(
                                new PlanNoteHolds(projects));
        registration.addUrlPatterns("/projects/*");
        registration.setOrder(org.springframework.core.Ordered.HIGHEST_PRECEDENCE + 2);
        return registration;
    }

    /**
     * Opens projects over the person's cache directory with the planner's own environment, a local
     * project's kept choices in the state directory given instead of the account's where one is.
     *
     * @param limits the planner's factors
     * @param tokens the hold of the person's tokens
     * @param base a state directory given instead of the account's, or blank
     * @return the opener
     */
    @Bean
    @Lazy
    public GitProjects gitProjects(
            final ObjectProvider<LimitFactors> limits,
            final TokenHold tokens,
            @Value("${planner.state.base:}") final String base) {
        return gitProjects(
                System.getenv(),
                limits.getIfAvailable(() -> LimitFactors.DEFAULT),
                null,
                tokens,
                base);
    }

    /**
     * Holds the person's token for each forge across the saves of every project, in memory only,
     * until the planner stops.
     *
     * @param interval how often a tracked project is asked whether it changed
     * @param limits the factors from the command line; the bound follows {@code polling}
     * @return the hold
     */
    @Bean(destroyMethod = "close")
    @Lazy
    public TokenHold tokenHold(
            @Value("${planner.github.poll-interval:3m}") final Duration interval,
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
        return gitProjects(environment, LimitFactors.DEFAULT);
    }

    /**
     * Opens projects with a given environment and the factors every limit follows.
     *
     * @param environment the environment, which holds the person's Git login
     * @param limits the factors
     * @return the opener
     */
    static GitProjects gitProjects(
            final Map<String, String> environment, final LimitFactors limits) {
        return gitProjects(environment, limits, null, commandTokens(environment, limits, null), "");
    }

    /**
     * Opens projects reading their tracker with a token the environment's variable holds instead of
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
                environment, limits, variable, commandTokens(environment, limits, variable), "");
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
            final LimitFactors limits,
            final @Nullable String tokenVariable,
            final TokenHold tokens,
            final String base) {
        return new GitProjects(
                environment,
                new GitProjects.Settings(
                        limits.services(Duration.ofSeconds(10)),
                        limits.services(Duration.ofSeconds(60)),
                        16 << 20,
                        1 << 20,
                        64),
                tracked(environment, limits, tokens, base),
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

    /**
     * Opens a project by its tracker's kind: one an installed adapter's issue trackers serve, with
     * the token Porelo's vault lends for its forge, or one whose items lie in a directory on this
     * computer.
     */
    private static TrackedStores tracked(
            final Map<String, String> environment,
            final LimitFactors limits,
            final TokenHold tokens,
            final String base) {
        return TrackedStores.byKind(
                Map.of(
                        IssuesStoreOpener.KIND,
                        adapters(environment, tokens, limits),
                        LocalDirectoryStores.KIND,
                        new LocalDirectoryStores(
                                PrivateFiles.ofSystem(),
                                environment,
                                Clock.systemUTC(),
                                new ItemsDirectories(PrivateFiles.ofSystem(), environment, base))));
    }

    /** Where Porelo keeps the account's own adapters, below the account's data directory. */
    private static final String PORELO_DATA = "porelo";

    /** github.com's own host, whose API the adapter reaches without an address given. */
    private static final String GITHUB_COM = "github.com";

    /**
     * Opens the projects whose board an adapter's issue trackers serve: the adapter of the name
     * {@code planner.yml} gives is found as Porelo finds it, the account's own before a packaged
     * one, started at its first question on a socket in the planner's owner-only runtime directory,
     * kept for every project that names it, and ended when the planner ends.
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
        final Map<String, AdapterTrackers> started = new ConcurrentHashMap<>();
        // An adapter's process lives as long as the planner, whose every project may ask it; it
        // ends with the planner, its socket with it.
        Runtime.getRuntime()
                .addShutdownHook(
                        Thread.ofPlatform()
                                .name("adapters-close")
                                .unstarted(() -> started.values().forEach(AdapterTrackers::close)));
        return adapters(
                tokens,
                name ->
                        started.computeIfAbsent(
                                name,
                                each ->
                                        new AdapterTrackers(
                                                each,
                                                () -> installed(each, environment, files, limits))),
                limits);
    }

    /**
     * Opens the projects whose board an adapter's issue trackers serve, every time limit of their
     * saves by the factors given.
     *
     * @param tokens holds the person's token for an instance
     * @param trackers the issue trackers of the adapter of a name
     * @param limits the factors every limit follows
     * @return the opener
     */
    static TrackedStores adapters(
            final TokenHold tokens,
            final Function<String, IssueTrackers> trackers,
            final LimitFactors limits) {
        return adapters(
                tokens,
                trackers,
                // A save waits for a whole read under way rather than being refused as busy.
                limits.services(Duration.ofMinutes(2)),
                opener -> opener.writing(limits.services(TrackerStore.WRITE_WITHIN)));
    }

    /**
     * Opens the projects whose board an adapter's issue trackers serve, on a clock given.
     *
     * @param tokens holds the person's token for an instance
     * @param trackers the issue trackers of the adapter of a name
     * @param lockWait how long a save waits for another of the same project
     * @param nanos the stores' monotonic clock, in nanoseconds
     * @return the opener
     */
    static TrackedStores adapters(
            final TokenHold tokens,
            final Function<String, IssueTrackers> trackers,
            final Duration lockWait,
            final LongSupplier nanos) {
        return adapters(tokens, trackers, lockWait, opener -> opener.timed(nanos));
    }

    /**
     * Opens the projects whose board an adapter's issue trackers serve, the trackers of a name
     * given.
     *
     * @param tokens holds the person's token for an instance
     * @param trackers the issue trackers of the adapter of a name
     * @param lockWait how long a save waits for another of the same project
     * @return the opener
     */
    static TrackedStores adapters(
            final TokenHold tokens,
            final Function<String, IssueTrackers> trackers,
            final Duration lockWait) {
        return adapters(tokens, trackers, lockWait, UnaryOperator.identity());
    }

    /**
     * Opens the projects whose board an adapter's issue trackers serve, each adapter's projects
     * through an opener of its own that the shape given finishes.
     *
     * @param tokens holds the person's token for an instance
     * @param trackers the issue trackers of the adapter of a name
     * @param lockWait how long a save waits for another of the same project
     * @param shaped finishes each adapter's opener, as its clock and refreshes
     * @return the opener
     */
    static TrackedStores adapters(
            final TokenHold tokens,
            final Function<String, IssueTrackers> trackers,
            final Duration lockWait,
            final UnaryOperator<IssuesStoreOpener> shaped) {
        final Map<String, IssuesStoreOpener> openers = new ConcurrentHashMap<>();
        return new TrackedStores() {
            @Override
            public PlanningStore open(final TrackedProject project, final Source again) {
                return openers.computeIfAbsent(
                                project.adapter(),
                                name ->
                                        shaped.apply(
                                                new IssuesStoreOpener(
                                                        tokens,
                                                        trackers.apply(name),
                                                        StoreConfiguration::api,
                                                        lockWait)))
                        .open(project, again);
            }

            @Override
            public void vaultLocked() {
                // The hold is every adapter's; a locked vault locks it once, opened or not.
                tokens.locked();
            }
        };
    }

    /**
     * The address of a GitHub instance, as the adapter's access names it: none for github.com,
     * which the adapter knows, and the instance's web root for an Enterprise Server; the adapter
     * derives the API addresses from it.
     *
     * @param instance the instance's web address, as the project's files name it
     * @return the web root, or null for github.com
     */
    static @Nullable URI api(final URI instance) {
        if (GITHUB_COM.equalsIgnoreCase(instance.getHost()) && instance.getPort() == -1) {
            return null;
        }
        final String root = instance.toString();
        return URI.create(root.endsWith("/") ? root : root + "/");
    }

    /** Starts the installed adapter of a name for its issue trackers. */
    private static InstalledIssueTrackers installed(
            final String name,
            final Map<String, String> environment,
            final PrivateFiles files,
            final LimitFactors limits) {
        final AdapterDirectory catalog =
                AdapterDirectory.standard(
                        files.base(PrivateFiles.Kind.DATA, environment).resolve(PORELO_DATA));
        final List<String> steps = new ArrayList<>(files.steps(PrivateFiles.Kind.RUNTIME));
        steps.add("adapters");
        final Path sockets =
                files.directories(
                        files.base(PrivateFiles.Kind.RUNTIME, environment),
                        true,
                        PrivateFiles.Kind.RUNTIME,
                        steps);
        return new InstalledIssueTrackers(name, catalog, sockets.resolve(name + ".sock"), limits);
    }

    /**
     * The projects followed by windows, each polled while one follows it.
     *
     * @param tracker the projects the tracker has open
     * @param interval how often a followed project's repositories are fetched
     * @param probed how often a followed tracked project is asked whether it changed, which costs
     *     no rate limit when it did not
     * @param limits the factors from the command line; both intervals and the longest wait between
     *     two polls follow {@code polling}
     * @param held gives each project the saves its outbox keeps, which its board carries
     * @return the registry
     */
    @Bean(destroyMethod = "close")
    public ChangesRegistry changesRegistry(
            final TrackerProjects tracker,
            @Value("${planner.poll-interval:3m}") final Duration interval,
            @Value("${planner.github.poll-interval:3m}") final Duration probed,
            final ObjectProvider<LimitFactors> limits,
            final HeldSavesOf held) {
        final LimitFactors factors = limits.getIfAvailable(() -> LimitFactors.DEFAULT);
        final ChangesRegistry changes =
                new ChangesRegistry(
                        tracker,
                        factors.polling(positive("planner.poll-interval", interval)),
                        factors.polling(positive("planner.github.poll-interval", probed)),
                        Executors.newSingleThreadScheduledExecutor(
                                Thread.ofVirtual().name("poll-", 0).factory()),
                        factors.polling(ChangesRegistry.LONGEST_WAIT),
                        held);
        return changes;
    }

    /**
     * Reads the reports of the planner's own tasks from porelod; none in the mock mode, which
     * reaches no Porelo.
     *
     * @param mode present only in the mock mode
     * @param projects the projects the planner plans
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
     * @param projects the projects the planner plans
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
        projects.onFollowed(
                (project, by) -> {
                    if (by) {
                        watch.followed(project);
                    } else {
                        watch.left(project);
                    }
                });
        projects.onTaskReported(watch::reported);
        // What the runs and plans made of a save is shown once they did, which no save waits for.
        projects.onReacted(changes::changedAside);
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
     * The questions over the plans and runs.
     *
     * @param projects the projects the planner plans
     * @param helds the held items of the tasks, as the place watch read them
     * @param records Porelo's records of the project's tasks
     * @return the reads
     */
    @Bean
    PlanQueries planQueries(
            final Projects projects, final TaskHelds helds, final QueryRecords records) {
        return new PlanQueries(projects::work, helds, records);
    }

    /**
     * Porelo's records of a project's tasks, which the list of every plan sums each plan's tokens
     * from; in the mock mode none, as its plans are fixed.
     *
     * @param mode present only in the mock mode
     * @param calls the calls to porelod
     * @param limits the factors from the command line
     * @return the records source
     */
    @Bean
    PlanListService.Records planListRecords(
            final ObjectProvider<MockMode> mode,
            final PoreloCalls calls,
            final ObjectProvider<LimitFactors> limits) {
        if (mode.getIfAvailable() != null) {
            return (project, since) -> List.of();
        }
        return new PoreloTaskRecords(calls, limits.getIfAvailable(() -> LimitFactors.DEFAULT))
                ::since;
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
     * The saves each project's outbox keeps for the owner account: a tracked project's, and none of
     * a Git or local project, whose saves go through no outbox; in the mock mode, the held save the
     * mock gives a project on request.
     *
     * @param projects the projects the planner plans
     * @param mode present only in the mock mode
     * @param mock the mock's held saves
     * @return the held saves of each project
     */
    @Bean
    HeldSavesOf heldSaves(
            final TrackerProjects projects,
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
    public MockHeldSaves mockHeldSaves(final TrackerProjects projects) {
        return new MockHeldSaves(projects);
    }

    /**
     * Ends, in this order and before the web server stops, which waits for open requests: the
     * follow of Porelo's list, the opening of the planned projects and the windows' streams, so a
     * list or an open that ends meanwhile finds nothing half closed. First of all the projects are
     * told of the stop, so no queue begins another save while open requests end.
     *
     * @param follow the follow of Porelo's list
     * @param planned opens the planned projects
     * @param changes the projects followed
     * @param projects the projects the planner plans
     * @param plans the plans' changes, whose streams end with the boards'
     * @return the lifecycle that ends them
     */
    @Bean
    public SmartLifecycle streamsEndFirst(
            final ProjectFollow follow,
            final PlannedProjects planned,
            final ChangesRegistry changes,
            final Projects projects,
            final PlanChanges plans) {
        return new SmartLifecycle() {

            private volatile boolean running;

            @Override
            public void start() {
                running = true;
            }

            @Override
            public void stop() {
                running = false;
                projects.stopping();
                follow.close();
                planned.stop();
                changes.close();
                plans.close();
            }

            @Override
            public boolean isRunning() {
                return running;
            }
        };
    }

    /**
     * The directories the person chose for local projects' items, kept in the planner's state
     * directory, the one given instead of the account's where one is; nothing is made or read until
     * a project asks.
     *
     * @param base a state directory given instead of the account's, or blank
     * @return the choices
     */
    @Bean
    public ItemsDirectories itemsDirectories(@Value("${planner.state.base:}") final String base) {
        return new ItemsDirectories(PrivateFiles.ofSystem(), System.getenv(), base);
    }

    /**
     * The queues the calls' saves are handed to: each project's own, the one its work service
     * writes through, naming on each group the task whose call made it.
     *
     * @param projects the projects the planner plans
     * @return the queues
     */
    @Bean
    public CommandQueues commandQueues(final TrackerProjects projects) {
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

    /**
     * Creates private disk records outside mock mode and memory records within it, in the state
     * directory given instead of the account's where one is.
     *
     * @param mode present only in the mock mode
     * @param limits the planner's factors
     * @param base a state directory given instead of the account's, or blank
     * @return the records
     */
    @Bean(destroyMethod = "close")
    public WorkRecord workRecord(
            final ObjectProvider<MockMode> mode,
            final ObjectProvider<LimitFactors> limits,
            @Value("${planner.state.base:}") final String base) {
        final Map<String, String> environment = System.getenv();
        final LimitFactors factors = limits.getIfAvailable(() -> LimitFactors.DEFAULT);
        // The same state directory as the host id's, so the id moves with the plans it marks.
        return new WorkRecord(
                environment, mode.getIfAvailable() != null, PrivateFiles.ofSystem(), factors, base);
    }

    /**
     * The changes of the plans of every project, told by the work record once a plan's event is
     * written, for the stream of {@code GET /plans/events}.
     *
     * @param records the work records
     * @return the changes
     */
    @Bean
    public PlanChanges planChanges(final WorkRecord records) {
        final PlanChanges changes = new PlanChanges();
        records.onPlanWritten(project -> changes.told());
        return changes;
    }

    /**
     * The projects the tracker has open, each opened from a checked source, or in the mock mode
     * each served from the mock board. It needs nothing of the runs and plans.
     *
     * @param mode present only in the mock mode
     * @param gits opens a project from Git, made only outside the mock mode
     * @param mocks the mock store, made only in the mock mode
     * @param limits the factors every time limit follows, a save's wait for the tracker among them
     * @param base a state directory given instead of the account's, or blank
     * @return the registry
     */
    @Bean(destroyMethod = "close")
    public TrackerProjects trackerProjects(
            final ObjectProvider<MockMode> mode,
            final ObjectProvider<GitProjects> gits,
            final ObjectProvider<MockStore> mocks,
            final ObjectProvider<LimitFactors> limits,
            @Value("${planner.state.base:}") final String base) {
        // Decided at run time, not by @Profile: a native image fixes its beans when it is built.
        if (mode.getIfAvailable() != null) {
            final MockStore mock = mocks.getObject();
            // The same refusals as a real start, so the window can test them against the mock.
            final TrackerProjects mocked =
                    new TrackerProjects(
                            (project, repository, branch) -> {
                                checkedSource(project, repository, branch);
                                // A board of its own, so a move in one project leaves another's as
                                // it was.
                                return new TrackerProjects.Opened(mock.copy());
                            },
                            ProjectFiles.inMemory(),
                            new RunnerQueues(),
                            TrackerTells.atOnce());
            mocked.opensUnknown("https://example.org/porelo/porelo.git", "main");
            return mocked;
        }
        final LimitFactors factors = limits.getIfAvailable(() -> LimitFactors.DEFAULT);
        return new TrackerProjects(
                opener(gits.getObject()),
                new ProjectFiles(
                        System.getenv(),
                        false,
                        PrivateFiles.ofSystem(),
                        ProjectFiles.drain(factors),
                        base),
                new RunnerQueues(java.time.Clock.systemUTC(), factors),
                TrackerTells.aside());
    }

    /**
     * The runs and plans of the projects the tracker has open.
     *
     * @param tracker the projects the tracker has open
     * @param mode present only in the mock mode
     * @param mocks the mock store, made only in the mock mode
     * @param records the project's durable or mock work records
     * @param limits the factors every time limit follows; the velocity samples' age follows {@code
     *     polling}
     * @param taskRecords Porelo's records of the projects' tasks, which the plans' velocity reads
     * @param installation the Porelo installation the plans start tasks with
     * @param files the planner's private files
     * @param base a state directory given instead of the account's, or blank
     * @param features holds the features of this computer the plans need
     * @param calls the calls to porelod, which says what functions it offers
     * @return the registry
     * @throws IllegalStateException outside the mock mode, when the planner's kept host id cannot
     *     be read or made, so the planner does not start
     */
    @Bean(destroyMethod = "forgetAll")
    public Projects projects(
            final TrackerProjects tracker,
            final ObjectProvider<MockMode> mode,
            final ObjectProvider<MockStore> mocks,
            final WorkRecord records,
            final ObjectProvider<LimitFactors> limits,
            final QueryRecords taskRecords,
            final Installation installation,
            final PrivateFiles files,
            @Value("${planner.state.base:}") final String base,
            final FeatureHolder features,
            final PoreloCalls calls) {
        if (mode.getIfAvailable() != null) {
            final MockStore mock = mocks.getObject();
            return new Projects(
                    tracker,
                    (project, given) -> mock::work,
                    records,
                    PlanVelocities.NONE,
                    Installation.READY,
                    java.util.UUID.randomUUID().toString(),
                    FeatureHolder.none(),
                    null,
                    Projects.WAIT);
        }
        final LimitFactors factors = limits.getIfAvailable(() -> LimitFactors.DEFAULT);
        final Projects projects =
                new Projects(
                        tracker,
                        StoreConfiguration::rules,
                        records,
                        taskRecords.velocities(factors.polling(VelocitySamples.EVERY)),
                        installation,
                        // The kept id alone: a plan's issues name it, so it never changes between
                        // starts.
                        new KeptHost(files, System.getenv(), base).id(),
                        features,
                        factors.retryPause(Projects.PAUSE),
                        factors.machines(Projects.WAIT));
        projects.offeredFunctions(
                new org.fuin.porelo.planner.app.porelo.OfferedFunctionsOverCalls(calls));
        return projects;
    }

    /**
     * The time the planner last ran, kept in its state directory; in the mock mode nothing is kept.
     *
     * @param mode present only in the mock mode
     * @param limits the factors from the command line; how often the time is kept follows {@code
     *     polling}
     * @param files the planner's private files
     * @param base a state directory given instead of the account's, or blank
     * @return the kept time
     */
    @Bean
    KeptTime keptTime(
            final ObjectProvider<MockMode> mode,
            final ObjectProvider<LimitFactors> limits,
            final PrivateFiles files,
            @Value("${planner.state.base:}") final String base) {
        return new KeptTime(
                mode.getIfAvailable() != null ? null : files,
                System.getenv(),
                base,
                java.time.Clock.systemUTC(),
                limits.getIfAvailable(() -> LimitFactors.DEFAULT).polling(KeptTime.EVERY));
    }

    /**
     * Has the projects tell their plans of the time the planner did not run before this start.
     *
     * @param kept the kept time
     * @param projects the projects the planner plans
     * @return the hook that says it once every bean stands, before a project opens
     */
    @Bean
    org.springframework.beans.factory.SmartInitializingSingleton plannerAbsence(
            final KeptTime kept, final Projects projects) {
        return () -> projects.absence(kept.absence());
    }

    /** The work rules of a project: the file its tracker read beside its own. */
    static ProjectRules rules(final String project, final TrackerProjects.Given given) {
        return new FileRules(given.beside());
    }

    /** Opens a project from Git after its source is checked. */
    static TrackerProjects.Opener opener(final GitProjects git) {
        return (project, repository, branch) -> {
            final CloneUrl url = checkedSource(project, repository, branch);
            try {
                final GitProjects.Beside opened =
                        git.openBeside(project, url, branch, WorkReader.FILE);
                return new TrackerProjects.Opened(opened.store(), opened.file());
            } catch (final IllegalArgumentException e) {
                throw notACloneUrl(project, String.valueOf(e.getMessage()));
            }
        };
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
