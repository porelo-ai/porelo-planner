package org.fuin.porelo.planner.app;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.fuin.porelo.contracts.base.WireRecord;
import org.fuin.porelo.contracts.http.ContractOperation;
import org.fuin.porelo.planner.app.mock.MockMode;
import org.fuin.porelo.planner.app.porelo.ListedDeputies;
import org.fuin.porelo.planner.app.porelo.ListedKeys;
import org.fuin.porelo.planner.app.porelo.ListedSigns;
import org.fuin.porelo.planner.app.porelo.MemoryLooksOverCalls;
import org.fuin.porelo.planner.app.porelo.PoreloAgents;
import org.fuin.porelo.planner.app.porelo.PoreloKeyStocks;
import org.fuin.porelo.planner.app.porelo.PoreloLiveTasks;
import org.fuin.porelo.planner.app.porelo.PoreloTaskLook;
import org.fuin.porelo.planner.app.porelo.PoreloTaskLookup;
import org.fuin.porelo.planner.app.porelo.PoreloTaskResults;
import org.fuin.porelo.planner.app.porelo.PoreloTaskStops;
import org.fuin.porelo.planner.app.porelo.PoreloUnpushedWork;
import org.fuin.porelo.planner.app.porelo.SignInLooksOverCalls;
import org.fuin.porelo.planner.app.porelo.StartsHoldsOverCalls;
import org.fuin.porelo.planner.app.porelo.StartsOverCalls;
import org.fuin.porelo.planner.app.porelo.ToolStarts;
import org.fuin.porelo.planner.app.porelo.ToolSupport;
import org.fuin.porelo.planner.core.RestartWatch;
import org.fuin.porelo.planner.core.ResultTaking;
import org.fuin.porelo.planner.core.ReworkPlaces;
import org.fuin.porelo.planner.core.RunStops;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.TaskRuns;
import org.fuin.porelo.planner.core.deputy.DeputyTools;
import org.fuin.porelo.planner.core.deputy.LiveDeputy;
import org.fuin.porelo.planner.core.deputy.PlanDeputies;
import org.fuin.porelo.planner.core.features.FeatureHolder;
import org.fuin.porelo.planner.core.porelo.KeyStocks;
import org.fuin.porelo.planner.core.porelo.RepositoryKeys;
import org.fuin.porelo.planner.core.porelo.SignInAsks;
import org.fuin.porelo.planner.core.porelo.StartPlaces;
import org.fuin.porelo.planner.core.watch.LastSigns;
import org.fuin.porelo.planner.core.watch.ObservedTime;
import org.fuin.porelo.planner.core.watch.TaskSigns;
import org.fuin.porelo.planner.store.LogText;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.wire.LimitFactors;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The planner's one way to porelod and what follows it; in the mock mode, none. */
@Configuration(proxyBeanMethods = false)
public class PoreloConfiguration {

    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(PoreloConfiguration.class);

    /** How often the restart watch looks. */
    private static final long RESTART_CHECK = 30_000L;

    /**
     * How long the close for a restart may take: longer than the close waits for the save being
     * written, so it cuts off only a close that hangs. The factor {@code machines} lengthens it and
     * never shortens it, since that wait does not shorten with it.
     */
    static final Duration RESTART_END_LIMIT = WorkRecord.DRAIN.plusSeconds(15);

    /** How long systemd's reload of the unit files may take, before the factor {@code machines}. */
    static final Duration UNIT_RELOAD_LIMIT = Duration.ofSeconds(10);

    /** Calls that reach no Porelo, for the mock mode. */
    static final PoreloCalls NONE =
            new PoreloCalls() {
                @Override
                public <A extends WireRecord> A call(
                        final ContractOperation operation, final Duration limit, final Ask<A> ask) {
                    throw new TaskRecords.Unanswered("The mock mode reaches no Porelo");
                }

                @Override
                public <A extends WireRecord> void follow(
                        final ContractOperation operation,
                        final Follow<A> follow,
                        final Predicate<A> reply) {
                    throw new TaskRecords.Unanswered("The mock mode reaches no Porelo");
                }
            };

    /**
     * The calls to porelod; made before any of it answers, and never frozen to a failure.
     *
     * @param runtimeDirectory the account's runtime directory
     * @param mode present only in the mock mode
     * @param files the start's files
     * @param limits the factors
     * @return the calls
     */
    @Bean
    PoreloCalls poreloCalls(
            @Value("${planner.runtime-directory:${XDG_RUNTIME_DIR:}}")
                    final String runtimeDirectory,
            final ObjectProvider<MockMode> mode,
            final PrivateFiles files,
            final ObjectProvider<LimitFactors> limits) {
        return mode.getIfAvailable() != null
                ? NONE
                : new PoreloConnection(
                        SocketFolder.runtime(runtimeDirectory, Path.of("/run/user")),
                        files,
                        limits.getIfAvailable(() -> LimitFactors.DEFAULT));
    }

    /**
     * The watch of porelod's tasks, begun once the planner serves.
     *
     * @param calls the calls to porelod
     * @param projects the projects the planner plans
     * @param changes the projects windows follow
     * @param places read after a change
     * @param features told which tasks are there, which tells whether a plan's task is gone
     * @param signs takes what each list says of the tasks, for the plans' watch
     * @param listed takes the same for the plans' deputies
     * @param deputies looks after the deputies of a project after a change
     * @param base a state directory given instead of the account's
     * @param files the start's files
     * @param limits the factors
     * @return the watch
     */
    @Bean(destroyMethod = "close")
    TaskWatch taskWatch(
            final PoreloCalls calls,
            final Projects projects,
            final ChangesRegistry changes,
            final PlaceWatch places,
            final TaskFollower follower,
            final OfferStarter starter,
            final FeatureHolder features,
            final TaskSigns signs,
            final ListedDeputies listed,
            final PlanDeputyService deputies,
            @Value("${planner.state.base:}") final String base,
            final PrivateFiles files,
            final ObjectProvider<LimitFactors> limits) {
        final LimitFactors factors = limits.getIfAvailable(() -> LimitFactors.DEFAULT);
        final TaskWatch watch =
                new TaskWatch(
                        calls,
                        new PoreloTaskRecords(calls, factors),
                        changes::followedNames,
                        projects::known,
                        project -> {
                            places.reported(project);
                            follower.changed(project);
                            starter.changed(project);
                            deputies.soon(project);
                        },
                        features::listed,
                        new KeptLimits(files, System.getenv(), base)::take,
                        factors.polling(TaskWatch.FIRST_PAUSE),
                        factors.polling(TaskWatch.LONGEST_PAUSE),
                        answer -> {
                            signs.listed(ListedSigns.rows(answer));
                            listed.listed(answer);
                        });
        projects.onOpened(watch::opened);
        return watch;
    }

    /**
     * What became of the starts of the stories' pre-analyses, for the reads of the board.
     *
     * @param work the use cases that keep the starts
     * @return tells them
     */
    @Bean
    BoardItemReads.PreAnalyses preAnalyses(final WorkService work) {
        return work::preAnalysisStarts;
    }

    /**
     * What porelod's list last said of the plans' deputies.
     *
     * @return the deputies' tasks, none before the first list
     */
    @Bean
    ListedDeputies listedDeputies() {
        return new ListedDeputies(Clock.systemUTC());
    }

    /**
     * Keeps a deputy alive for each running plan it is switched on for; the mock mode starts none.
     *
     * @param calls the calls to porelod
     * @param projects the projects the planner plans
     * @param changes names the projects that go on
     * @param plans told that a plan's deputy stands otherwise
     * @param starter keeps a key of a plan's stock for its deputy
     * @param stops stops a deputy's task
     * @param stocks the stocks of certified keys
     * @param listed what the list last said of the deputies' tasks
     * @param observed since when the tasks are seen without a gap
     * @param limits the factors
     * @param mode present only in the mock mode
     * @return the service, begun with the watch
     */
    @Bean(destroyMethod = "close")
    PlanDeputyService planDeputyService(
            final PoreloCalls calls,
            final Projects projects,
            final ChangesRegistry changes,
            final PlanChanges plans,
            final OfferStarter starter,
            final RunStops stops,
            final KeyStocks stocks,
            final ListedDeputies listed,
            final ObservedTime observed,
            @Value("${planner.poll-interval:3m}") final Duration pollInterval,
            final ObjectProvider<LimitFactors> limits,
            final ObjectProvider<MockMode> mode) {
        final LimitFactors factors = limits.getIfAvailable(() -> LimitFactors.DEFAULT);
        final PlanDeputyService service =
                new PlanDeputyService(
                        projects,
                        () ->
                                new PlanDeputies.Porelo(
                                        starts(calls, projects, factors),
                                        lookup(calls, projects, factors),
                                        stops,
                                        stocks,
                                        new StartsHoldsOverCalls(calls),
                                        listed,
                                        DeputyTools.over(projects::tools),
                                        signIns(calls, factors)),
                        changes::followedNames,
                        project -> {
                            starter.changed(project);
                            // A deputy may have started, whose record is not read yet.
                            projects.taskReported(project);
                        },
                        plans::told,
                        starter::placed,
                        new LiveDeputy(observed, Clock.systemUTC()),
                        factors.polling(
                                StoreConfiguration.positive("planner.poll-interval", pollInterval)),
                        Clock.systemUTC());
        if (mode.getIfAvailable() == null) {
            starter.deputies(service::of);
            starter.measured(service::soon);
            projects.onReacted(service::soon);
        }
        return service;
    }

    /**
     * What a plan's assistant may call.
     *
     * @param calls the calls to porelod
     * @param projects the projects the planner plans
     * @param listed what the list last said of the tasks
     * @param deputies told of each call of an assistant below its plan, which is its life
     * @return the judge
     */
    @Bean
    AssistantCalls assistantCalls(
            final PoreloCalls calls,
            final Projects projects,
            final ListedDeputies listed,
            final PlanDeputyService deputies) {
        return new AssistantCalls(
                project -> projects.work(project).snapshot(),
                new ListedKeys(calls)::key,
                listed::key,
                deputies::assistantCalled);
    }

    /**
     * What porelod's list last said of the tasks, for the plans' watch.
     *
     * @return the signs, none before the first list
     */
    @Bean
    TaskSigns taskSigns() {
        return new TaskSigns(Clock.systemUTC());
    }

    /**
     * Since when the tasks are seen without a gap, beginning with the planner's own start.
     *
     * @return the time
     */
    @Bean
    ObservedTime observedTime() {
        return new ObservedTime(Clock.systemUTC());
    }

    /**
     * Notes that the tasks are seen, on a fixed pace, as a longer one would read as a gap.
     *
     * @param watch the watch that follows them
     * @param observed where it is noted
     * @return the beats, begun with the watch
     */
    @Bean(destroyMethod = "close")
    WatchBeats watchBeats(final TaskWatch watch, final ObservedTime observed) {
        return new WatchBeats(watch::answers, observed, WatchBeats.EVERY);
    }

    /**
     * The watch of each plan.
     *
     * @param calls the calls to porelod
     * @param projects the projects the planner plans
     * @param signs what the list last said of the tasks
     * @param observed since when it is seen without a gap
     * @param deputies told of each task that calls, which is a deputy's life
     * @return the service
     */
    @Bean
    PlanWatchService planWatchService(
            final PoreloCalls calls,
            final Projects projects,
            final TaskSigns signs,
            final ObservedTime observed,
            final PlanDeputyService deputies) {
        return new PlanWatchService(
                projects,
                new PlanCallers(new ListedKeys(calls), deputies::called),
                new LastSigns(
                        signs,
                        observed,
                        new PoreloTaskReports(calls),
                        why ->
                                LOG.warn(
                                        "A task is not judged as stalled, as its last report"
                                                + " cannot be read: {}",
                                        LogText.of(why))),
                Clock.systemUTC());
    }

    /**
     * The reports of the plans' deputies on tasks of their plans.
     *
     * @param calls the calls to porelod
     * @param projects the projects the planner plans
     * @param changes told of a project whose work changed
     * @param watch sees how a plan's tasks stand
     * @param observed since when Porelo's tasks are seen without a gap
     * @param signs takes Porelo's list as it stands at a report
     * @param stops stops a task
     * @param starter says whether a project's plans are held
     * @param follower follows a stop Porelo has not answered
     * @param deputies told of each task that calls, which is a deputy's life
     * @return the use case
     */
    @Bean
    TaskReports deputyTaskReports(
            final PoreloCalls calls,
            final Projects projects,
            final ChangesRegistry changes,
            final PlanWatchService watch,
            final ObservedTime observed,
            final TaskSigns signs,
            final RunStops stops,
            final OfferStarter starter,
            final TaskFollower follower,
            final PlanDeputyService deputies) {
        return new TaskReports(
                projects,
                changes,
                new PlanCallers(new ListedKeys(calls), deputies::called),
                watch,
                new LiveDeputy(observed, Clock.systemUTC()),
                () -> signs.listed(ListedSigns.now(calls)),
                stops,
                starter::placed,
                follower::changed);
    }

    /**
     * The running work of each plan.
     *
     * @param calls the calls to porelod
     * @param projects the projects the planner plans
     * @param helds the held items of the tasks
     * @param starter tells what the plans decided at the last pass
     * @param deputies told of each task that calls, which is a deputy's life
     * @return the service
     */
    @Bean
    PlanWorkService planWorkService(
            final PoreloCalls calls,
            final Projects projects,
            final TaskHelds helds,
            final OfferStarter starter,
            final PlanDeputyService deputies) {
        return new PlanWorkService(
                projects,
                new PlanCallers(new ListedKeys(calls), deputies::called),
                helds,
                starter::placed);
    }

    /**
     * The answers to what the issues of a plan ask.
     *
     * @param calls the calls to porelod
     * @param projects the projects the planner plans
     * @param changes told of a project whose work changed
     * @param starter tells what the plans decided at the last pass
     * @param deputies told of each task that calls, which is a deputy's life
     * @return the use case
     */
    @Bean
    NeedsYouAnswers needsYouAnswers(
            final PoreloCalls calls,
            final Projects projects,
            final ChangesRegistry changes,
            final OfferStarter starter,
            final PlanDeputyService deputies) {
        return new NeedsYouAnswers(
                projects,
                changes,
                new PlanCallers(new ListedKeys(calls), deputies::called),
                starter::placed);
    }

    /**
     * Takes the changes the plans' assistants make to their plans' inputs.
     *
     * @param calls the calls to porelod
     * @param projects the projects the planner plans
     * @param changes told of a project whose work changed
     * @param starter tells what the plans decided at the last pass
     * @param deputies told of each task that calls
     * @return the use case
     */
    @Bean
    AssistantInputs assistantInputs(
            final PoreloCalls calls,
            final Projects projects,
            final ChangesRegistry changes,
            final OfferStarter starter,
            final PlanDeputyService deputies) {
        return new AssistantInputs(
                projects,
                changes,
                new PlanCallers(new ListedKeys(calls), deputies::assistantCalled),
                starter::placed);
    }

    /**
     * Gives each project what makes the issues of a split of a story.
     *
     * @param projects the projects the planner plans
     * @param tracker the projects the tracker has open
     * @param creation makes an issue
     * @param queues gives the queue that knows the saves
     * @param problems answers a refused issue as the call alone would
     * @return the hook that gives it once every bean stands
     */
    @Bean
    org.springframework.beans.factory.SmartInitializingSingleton splitSaves(
            final Projects projects,
            final TrackerProjects tracker,
            final IssueCreation creation,
            final CommandQueues queues,
            final BoardService.ItemProblems problems) {
        return () ->
                projects.splitSaves(
                        project -> new SplitIssues(project, tracker, creation, queues, problems));
    }

    /**
     * Keeps how far each project's ended runs are added to their issues.
     *
     * @param base a state directory given instead of the account's; empty for none
     * @param files the start's files
     * @return the times, in a file of the state directory
     */
    @Bean
    RunAccounts.Since accounted(
            @Value("${planner.state.base:}") final String base, final PrivateFiles files) {
        return new KeptSince(files, System.getenv(), base);
    }

    /**
     * The follow of the planner's own tasks.
     *
     * @param calls the calls to porelod
     * @param projects the projects the planner plans
     * @param work takes each event of a task as a report
     * @param limits the factors
     * @param accounted keeps how far each project's ended runs are added to their issues
     * @return the follower
     */
    @Bean(destroyMethod = "close")
    TaskFollower taskFollower(
            final PoreloCalls calls,
            final Projects projects,
            final WorkService work,
            final ObjectProvider<LimitFactors> limits,
            final RunAccounts.Since accounted) {
        final LimitFactors factors = limits.getIfAvailable(() -> LimitFactors.DEFAULT);
        final TaskFollower follower =
                new TaskFollower(
                        projects,
                        work,
                        new PoreloTaskLook(new PoreloTaskRecords(calls, factors)),
                        new ResultTaking(
                                new PoreloTaskResults(calls),
                                AgentTexts::resultFromBytes,
                                work::takeStageResult),
                        factors);
        follower.gate(new PoreloReviewOpen(calls));
        follower.leftovers(new PoreloUnpushedWork(calls));
        work.owingStops(follower::changed);
        follower.accounting(
                new RunAccounts(
                                new PoreloTaskRecords(calls, factors),
                                new ProjectAccounts(projects),
                                accounted,
                                Clock.systemUTC())
                        ::pass);
        return follower;
    }

    /**
     * The start of each offer of a run through Porelo's Start, once, under its key.
     *
     * @param calls the calls to porelod
     * @param projects the projects the planner plans
     * @param work takes the report of a refused start and shares the stock ends
     * @param changes announces each save of a project, with a window or none
     * @param pollInterval the polling period, which an offer without a certified key waits before
     *     its issues ask the person
     * @param limits the factors
     * @param watch the watch whose first answer reads the account's task records, taken when a pass
     *     asks, as it takes the starter itself
     * @param mode present only in the mock mode, which watches nothing and starts nothing
     * @return the starter
     */
    @Bean(destroyMethod = "close")
    OfferStarter offerStarter(
            final PoreloCalls calls,
            final Projects projects,
            final WorkService work,
            final ChangesRegistry changes,
            @Value("${planner.poll-interval:3m}") final Duration pollInterval,
            final ObjectProvider<LimitFactors> limits,
            final ObjectProvider<TaskWatch> watch,
            final ObjectProvider<MockMode> mode,
            final PlanListService.Records records) {
        final LimitFactors factors = limits.getIfAvailable(() -> LimitFactors.DEFAULT);
        final Duration keyWait =
                factors.polling(StoreConfiguration.positive("planner.poll-interval", pollInterval));
        // The mock mode reaches no Porelo, so its offers start as they stand.
        final Function<String, ReworkPlaces> reworks =
                project ->
                        new ReworkPlaces(
                                project,
                                () -> projects.work(project),
                                new PoreloReviewOpen(calls),
                                new PoreloLiveTasks(calls),
                                Clock.systemUTC(),
                                keyWait);
        final Function<String, StartPlaces> places =
                project ->
                        mode.getIfAvailable() != null
                                ? StartPlaces.NONE
                                : new ToldPlaces(
                                        reworks.apply(project),
                                        () -> projects.work(project).snapshot().generation(),
                                        () -> changes.saved(project));
        final OfferStarter starter =
                new OfferStarter(
                        projects,
                        work,
                        starts(calls, projects, factors),
                        lookup(calls, projects, factors),
                        work.stockEnds(),
                        new StartsHoldsOverCalls(calls, () -> mode.getIfAvailable() != null),
                        keyWait,
                        () -> recordsRead(watch, mode),
                        records,
                        places);
        starter.talks(PoreloTaskLookup.ofTalks(calls, taskRuns(calls, projects, factors)));
        starter.memory(new MemoryLooksOverCalls(calls, repositories(projects)));
        starter.signIns(signIns(calls, factors));
        starter.keyLooks(
                factors.retryPause(OfferStarter.KEY_LOOK),
                factors.retryPause(OfferStarter.KEY_LOOKS));
        // Every save that can add offers is taken by the runs first, a task's event too.
        projects.onReacted(starter::changed);
        work.handingOver(starter);
        starter.assistantsMoved(changes::changedAside);
        work.takingNoModel(new PoreloAgents(calls)::takingNoModelOrNone);
        work.goingOnIn(
                new ReworkTasks(
                        (project, story, repository, issues) ->
                                mode.getIfAvailable() != null
                                        ? List.of()
                                        : reworks.apply(project)
                                                .goesOnIn(story, repository, issues),
                        factors.services(ReworkTasks.LIMIT)));
        return starter;
    }

    /**
     * Moves the stories back whose pre-analysis has no assistant any more.
     *
     * @param calls the calls to porelod
     * @param projects the projects the planner plans
     * @param work tells what became of each start
     * @param starter tells each change of a project's tasks, its starts and its board
     * @param boards writes the moves
     * @param changes tells the windows a refused start before its story leaves
     * @param pollInterval the polling period, for which a start without a task is looked for
     * @param limits the factors
     * @return the settling
     */
    @Bean(destroyMethod = "close")
    PreAnalysisSettling preAnalysisSettling(
            final PoreloCalls calls,
            final Projects projects,
            final WorkService work,
            final OfferStarter starter,
            final BoardService boards,
            final ChangesRegistry changes,
            @Value("${planner.poll-interval:3m}") final Duration pollInterval,
            final ObjectProvider<LimitFactors> limits) {
        final LimitFactors factors = limits.getIfAvailable(() -> LimitFactors.DEFAULT);
        final PreAnalysisSettling settling =
                new PreAnalysisSettling(
                        projects,
                        work,
                        new PreAnalysisMoves(boards),
                        PoreloTaskLookup.ofTalks(calls, taskRuns(calls, projects, factors)),
                        changes::changedAside,
                        Clock.systemUTC(),
                        PreAnalysisSettling.SAID,
                        factors.polling(
                                StoreConfiguration.positive(
                                        "planner.poll-interval", pollInterval)));
        starter.settling(settling::changed);
        return settling;
    }

    /**
     * Whether porelod has answered the watch's read of the account's task records; not read while
     * the watch cannot be had yet, and read in the mock mode, which watches nothing.
     */
    private static boolean recordsRead(
            final ObjectProvider<TaskWatch> watch, final ObjectProvider<MockMode> mode) {
        if (mode.getIfAvailable() != null) {
            return true;
        }
        try {
            final @Nullable TaskWatch read = watch.getIfAvailable();
            return read != null && read.answeredOnce();
        } catch (final org.springframework.beans.BeansException starting) {
            // Asked while the context is still made: not read, and the pass comes back.
            return false;
        }
    }

    /**
     * The stop of the tasks a run started, by the key their offers started them with.
     *
     * @param calls the calls to porelod
     * @param projects the projects the planner plans
     * @param limits the factors
     * @return the stop
     */
    @Bean
    RunStops runStops(
            final PoreloCalls calls,
            final Projects projects,
            final ObjectProvider<LimitFactors> limits) {
        final LimitFactors factors = limits.getIfAvailable(() -> LimitFactors.DEFAULT);
        return new RunStops(lookup(calls, projects, factors), new PoreloTaskStops(calls));
    }

    /** How the agents are signed in, and how often a start that waits for a sign-in is tried. */
    private static SignInAsks signIns(final PoreloCalls calls, final LimitFactors factors) {
        return new SignInAsks(
                new SignInLooksOverCalls(calls),
                factors.retryPause(OfferStarter.RETRY),
                factors.retryPause(SignInAsks.MOST));
    }

    /** Finds the task of an offer, one that stands already and runs again for it too. */
    private static PoreloTaskLookup lookup(
            final PoreloCalls calls, final Projects projects, final LimitFactors factors) {
        return new PoreloTaskLookup(calls, taskRuns(calls, projects, factors));
    }

    /** Porelo's records, each naming the offer its task's last run works for. */
    static TaskRuns taskRuns(
            final PoreloCalls calls, final Projects projects, final LimitFactors factors) {
        return new TaskRuns(
                new PoreloTaskRecords(calls, factors),
                project -> projects.work(project).snapshot());
    }

    /**
     * The key stocks the person certified ahead, read and ended through porelod.
     *
     * @param calls the calls to porelod
     * @param projects the projects the planner plans, whose boards name the repositories
     * @return the stocks
     */
    @Bean
    KeyStocks keyStocks(final PoreloCalls calls, final Projects projects) {
        return new PoreloKeyStocks(calls, repositories(projects));
    }

    /** What Porelo calls the repositories of each project, as its board was read with them. */
    private static Function<String, RepositoryKeys> repositories(final Projects projects) {
        return project -> RepositoryKeys.of(projects.store(project).board());
    }

    /**
     * Begins the watch once the planner serves, so no read of it delays the start.
     *
     * @param watch the watch
     * @param beats note that the watch goes on
     * @param deputies look after the plans' deputies
     * @param mode present only in the mock mode, which watches nothing
     * @return the listener
     */
    @Bean
    ApplicationListener<ApplicationReadyEvent> taskWatchStart(
            final TaskWatch watch,
            final WatchBeats beats,
            final PlanDeputyService deputies,
            final ObjectProvider<MockMode> mode) {
        final boolean mock = mode.getIfAvailable() != null;
        return event -> {
            if (!mock) {
                watch.start();
                beats.start();
                deputies.start();
            }
        };
    }

    /**
     * Ends the planner with the restart exit code once its executable was replaced or the limits
     * line it keeps changed, so its unit starts it anew; asked on a period once the planner serves,
     * never in the mock mode.
     *
     * @param starter the starter of offers, whose pass is never cut off
     * @param follower the follower of tasks, whose pass is never cut off
     * @param places the reading of places, whose read is never cut off
     * @param analyses the analyses, whose start of agents is never cut off
     * @param files the platform's private files
     * @param base a state directory given instead of the account's
     * @param context the planner's context, closed before it ends
     * @param mode present only in the mock mode
     * @return the listener
     */
    @Bean
    ApplicationListener<ApplicationReadyEvent> restartWatchStart(
            final OfferStarter starter,
            final TaskFollower follower,
            final PlaceWatch places,
            final AnalysisService analyses,
            final PrivateFiles files,
            @Value("${planner.state.base:}") final String base,
            final ConfigurableApplicationContext context,
            final ObjectProvider<MockMode> mode,
            final ObjectProvider<LimitFactors> limits) {
        final boolean mock = mode.getIfAvailable() != null;
        final KeptLimits kept = new KeptLimits(files, System.getenv(), base);
        final LimitFactors factors = limits.getIfAvailable(() -> LimitFactors.DEFAULT);
        final PlannerRestart restart =
                new PlannerRestart(
                        restartWatch(
                                () -> Optional.ofNullable(kept.read()).map(LimitFactors::line),
                                factors,
                                PlannerApplication.limitsFollowKept),
                        () ->
                                closeIfIdle(
                                        follower::idle,
                                        places::quiet,
                                        analyses::idle,
                                        starter::closeIfIdle),
                        () ->
                                endForRestart(
                                        () ->
                                                UnitReload.ask(
                                                        System.getenv(),
                                                        UnitReload::process,
                                                        factors.machines(UNIT_RELOAD_LIMIT)),
                                        () ->
                                                SpringApplication.exit(
                                                        context, () -> RestartWatch.EXIT_CODE),
                                        restartEndLimit(factors),
                                        code -> Runtime.getRuntime().halt(code),
                                        System::exit));
        return event -> {
            if (!mock) {
                final Thread watcher =
                        new Thread(
                                () -> {
                                    while (!Thread.currentThread().isInterrupted()) {
                                        try {
                                            Thread.sleep(RESTART_CHECK);
                                            restart.check();
                                        } catch (final InterruptedException stopped) {
                                            return;
                                        } catch (final RuntimeException failed) {
                                            LOG.warn(
                                                    "The restart check failed: {}",
                                                    failed.toString());
                                        }
                                    }
                                },
                                "restart-watch");
                watcher.setDaemon(true);
                watcher.start();
            }
        };
    }

    /**
     * Whether no step that writes runs now. The starter, which calls Start, is closed last and in
     * the step of its own check; a step another begins after its check ends in the shutdown the
     * exit asks for, as at a stop.
     */
    static boolean closeIfIdle(
            final BooleanSupplier follower,
            final BooleanSupplier places,
            final BooleanSupplier analyses,
            final BooleanSupplier starter) {
        return follower.getAsBoolean()
                && places.getAsBoolean()
                && analyses.getAsBoolean()
                && starter.getAsBoolean();
    }

    /**
     * How long the close for a restart may take on this machine.
     *
     * @param factors the factors the planner runs on
     * @return the limit
     */
    static Duration restartEndLimit(final LimitFactors factors) {
        final Duration scaled = factors.machines(RESTART_END_LIMIT);
        return scaled.compareTo(RESTART_END_LIMIT) > 0 ? scaled : RESTART_END_LIMIT;
    }

    /**
     * Makes the watch of the restart, on the limits line the planner runs on.
     *
     * @param kept the kept limits line, empty while none is kept
     * @param factors the factors the planner runs on
     * @param followsKept whether the planner runs on the kept line
     * @return the watch
     */
    static RestartWatch restartWatch(
            final Supplier<Optional<String>> kept,
            final LimitFactors factors,
            final boolean followsKept) {
        return new RestartWatch(ExecutableStamp::ofThisProcess, kept, factors.line(), followsKept);
    }

    /**
     * Ends the planner for a restart: has the unit files read again, closes its context, then exits
     * with what the close answers. A close that outlasts the limit is cut off, so the planner never
     * stays down for a close that hangs. Close and exit run on a thread that keeps the process
     * alive: the close stops the server's threads, and with no other such thread left the process
     * would end with 0 before the exit with the restart code is reached.
     *
     * @param reload has systemd read the unit files again, so the restart runs under the unit an
     *     update put in place
     * @param close closes the context and answers the exit code
     * @param limit how long the close may take
     * @param halt ends the process without waiting for anything
     * @param exit ends the process after its shutdown
     */
    static void endForRestart(
            final Runnable reload,
            final IntSupplier close,
            final Duration limit,
            final IntConsumer halt,
            final IntConsumer exit) {
        LOG.info("The planner ends to be started anew.");
        reload.run();
        final Thread ending = new Thread(() -> end(close, limit, halt, exit), "restart-end");
        ending.setDaemon(false);
        ending.start();
        try {
            ending.join();
        } catch (final InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    private static void end(
            final IntSupplier close,
            final Duration limit,
            final IntConsumer halt,
            final IntConsumer exit) {
        final Thread cutOff =
                new Thread(
                        () -> {
                            try {
                                Thread.sleep(limit);
                            } catch (final InterruptedException done) {
                                return;
                            }
                            LOG.error(
                                    "The close for a restart took longer than {}, so the planner"
                                            + " is halted with the restart code.",
                                    limit);
                            halt.accept(RestartWatch.EXIT_CODE);
                        },
                        "restart-cut-off");
        cutOff.setDaemon(true);
        cutOff.start();
        int code = RestartWatch.EXIT_CODE;
        try {
            code = close.getAsInt();
        } catch (final RuntimeException | Error failed) {
            LOG.error(
                    "The close for a restart failed; the planner exits with the restart code.",
                    failed);
        }
        try {
            // The exit runs the shutdown hooks and does not return; a return ends the cut-off.
            exit.accept(code);
        } catch (final RuntimeException | Error failed) {
            LOG.error(
                    "The exit for a restart failed; the planner is halted with the restart code.",
                    failed);
            halt.accept(RestartWatch.EXIT_CODE);
        }
        cutOff.interrupt();
    }

    /** Every start, a deputy's too, guarded where its role names tools. */
    private static ToolStarts starts(
            final PoreloCalls calls, final Projects projects, final LimitFactors factors) {
        return new ToolStarts(
                new StartsOverCalls(
                        calls,
                        lookup(calls, projects, factors),
                        factors.polling(StartsOverCalls.PAUSE),
                        taskRuns(calls, projects, factors),
                        repositories(projects)),
                new ToolSupport(calls));
    }
}
