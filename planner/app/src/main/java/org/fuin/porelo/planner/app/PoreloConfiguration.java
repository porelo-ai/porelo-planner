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
}
