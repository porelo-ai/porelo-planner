package org.fuin.porelo.planner.app;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.function.Predicate;
import org.fuin.porelo.planner.app.mock.MockMode;
import org.fuin.porelo.planner.app.porelo.PoreloKeyStocks;
import org.fuin.porelo.planner.app.porelo.PoreloTaskLook;
import org.fuin.porelo.planner.app.porelo.PoreloTaskLookup;
import org.fuin.porelo.planner.app.porelo.PoreloTaskResults;
import org.fuin.porelo.planner.app.porelo.PoreloTaskStops;
import org.fuin.porelo.planner.app.porelo.StartsOverCalls;
import org.fuin.porelo.planner.core.ResultTaking;
import org.fuin.porelo.planner.core.RunStops;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.porelo.KeyStocks;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.wire.LimitFactors;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The planner's one way to porelod and what follows it; in the mock mode, none. */
@Configuration(proxyBeanMethods = false)
public class PoreloConfiguration {

    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(PoreloConfiguration.class);

    /** How often the restart watch looks. */
    private static final long RESTART_CHECK = 30_000L;

    /** Calls that reach no Porelo, for the mock mode. */
    static final PoreloCalls NONE =
            new PoreloCalls() {
                @Override
                public Map<String, Object> call(
                        final String method,
                        final Map<String, Object> parameters,
                        final Duration limit) {
                    throw new TaskRecords.Unanswered("The mock mode reaches no Porelo");
                }

                @Override
                public void follow(
                        final String method,
                        final Map<String, Object> parameters,
                        final Predicate<Map<String, Object>> reply) {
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
     * @param reports read after a change
     * @param places read after a change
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
            final ReportReading reports,
            final PlaceWatch places,
            final TaskFollower follower,
            final OfferStarter starter,
            final WorkService work,
            @Value("${planner.state.base:}") final String base,
            final PrivateFiles files,
            final ObjectProvider<LimitFactors> limits) {
        final LimitFactors factors = limits.getIfAvailable(() -> LimitFactors.DEFAULT);
        return new TaskWatch(
                calls,
                new PoreloTaskRecords(calls, factors),
                changes::followedNames,
                projects::known,
                project -> {
                    reports.soon(project);
                    places.reported(project);
                    follower.changed(project);
                    starter.changed(project);
                    work.endStocksAgain();
                },
                new KeptLimits(files, System.getenv(), base)::take,
                factors.polling(TaskWatch.FIRST_PAUSE),
                factors.polling(TaskWatch.LONGEST_PAUSE));
    }

    /**
     * The follow of the planner's own tasks.
     *
     * @param calls the calls to porelod
     * @param projects the projects the planner plans
     * @param work takes each event of a task as the window's report was
     * @param limits the factors
     * @return the follower
     */
    @Bean(destroyMethod = "close")
    TaskFollower taskFollower(
            final PoreloCalls calls,
            final Projects projects,
            final WorkService work,
            final ObjectProvider<LimitFactors> limits) {
        final LimitFactors factors = limits.getIfAvailable(() -> LimitFactors.DEFAULT);
        return new TaskFollower(
                projects,
                work,
                new PoreloTaskLook(new PoreloTaskRecords(calls, factors)),
                new ResultTaking(
                        new PoreloTaskResults(calls),
                        WorkRequests::resultFromBytes,
                        work::takeStageResult));
    }

    /**
     * The start of each offer of a run through Porelo's Start, once, under its key.
     *
     * @param calls the calls to porelod
     * @param projects the projects the planner plans
     * @param work takes the report of a refused start and shares the stock ends
     * @param limits the factors
     * @return the starter
     */
    @Bean(destroyMethod = "close")
    OfferStarter offerStarter(
            final PoreloCalls calls,
            final Projects projects,
            final WorkService work,
            final ObjectProvider<LimitFactors> limits) {
        final LimitFactors factors = limits.getIfAvailable(() -> LimitFactors.DEFAULT);
        final OfferStarter starter =
                new OfferStarter(
                        projects,
                        work,
                        new StartsOverCalls(calls),
                        new PoreloTaskLookup(calls, new PoreloTaskRecords(calls, factors)),
                        work.stockEnds());
        projects.onSaved(starter::changed);
        return starter;
    }

    /**
     * The stop of the tasks a run started, by the key their offers started them with.
     *
     * @param calls the calls to porelod
     * @param limits the factors
     * @return the stop
     */
    @Bean
    RunStops runStops(final PoreloCalls calls, final ObjectProvider<LimitFactors> limits) {
        final LimitFactors factors = limits.getIfAvailable(() -> LimitFactors.DEFAULT);
        return new RunStops(
                new PoreloTaskLookup(calls, new PoreloTaskRecords(calls, factors)),
                new PoreloTaskStops(calls));
    }

    /**
     * The key stocks the person certified ahead, read and ended through porelod.
     *
     * @param calls the calls to porelod
     * @return the stocks
     */
    @Bean
    KeyStocks keyStocks(final PoreloCalls calls) {
        return new PoreloKeyStocks(calls);
    }

    /**
     * Begins the watch once the planner serves, so no read of it delays the start.
     *
     * @param watch the watch
     * @param mode present only in the mock mode, which watches nothing
     * @return the listener
     */
    @Bean
    ApplicationListener<ApplicationReadyEvent> taskWatchStart(
            final TaskWatch watch, final ObjectProvider<MockMode> mode) {
        final boolean mock = mode.getIfAvailable() != null;
        return event -> {
            if (!mock) {
                watch.start();
            }
        };
    }

    /**
     * Ends the planner with the restart exit code once its executable was replaced or the limits
     * line it keeps changed, so its unit starts it anew; asked on a period once the planner serves,
     * never in the mock mode.
     *
     * @param starter the starter of offers, whose pass is never cut off
     * @param files the platform's private files
     * @param base a state directory given instead of the account's
     * @param context the planner's context, closed before it ends
     * @param mode present only in the mock mode
     * @return the listener
     */
    @Bean
    ApplicationListener<ApplicationReadyEvent> restartWatchStart(
            final OfferStarter starter,
            final PrivateFiles files,
            @Value("${planner.state.base:}") final String base,
            final org.springframework.context.ConfigurableApplicationContext context,
            final ObjectProvider<MockMode> mode) {
        final boolean mock = mode.getIfAvailable() != null;
        final KeptLimits kept = new KeptLimits(files, System.getenv(), base);
        final PlannerRestart restart =
                new PlannerRestart(
                        new org.fuin.porelo.planner.core.RestartWatch(
                                PoreloConfiguration::executableStamp,
                                () ->
                                        java.util.Optional.ofNullable(kept.read())
                                                .map(LimitFactors::line),
                                PlannerApplication.limitsFollowKept),
                        starter::idle,
                        () -> {
                            LOG.info("The planner ends to be started anew.");
                            System.exit(
                                    org.springframework.boot.SpringApplication.exit(
                                            context,
                                            () ->
                                                    org.fuin.porelo.planner.core.RestartWatch
                                                            .EXIT_CODE));
                        });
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

    /** The executable's size and time, empty while it cannot be read. */
    private static java.util.Optional<String> executableStamp() {
        try {
            final java.util.Optional<String> command = ProcessHandle.current().info().command();
            if (command.isEmpty()) {
                return java.util.Optional.empty();
            }
            final Path file = Path.of(command.get().replaceFirst(" \\(deleted\\)$", ""));
            return java.util.Optional.of(
                    java.nio.file.Files.size(file)
                            + " "
                            + java.nio.file.Files.getLastModifiedTime(file).toMillis());
        } catch (final java.io.IOException | RuntimeException unreadable) {
            return java.util.Optional.empty();
        }
    }
}
