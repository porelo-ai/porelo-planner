package org.fuin.porelo.planner.app;

import java.time.Duration;
import org.fuin.porelo.planner.app.mock.MockMode;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.wire.LimitFactors;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Keeps the projects the window gives and opens them again when the planner starts; the mock mode,
 * which reaches no store, keeps none.
 */
@Configuration(proxyBeanMethods = false)
public class GivenProjectsConfiguration {

    /**
     * The kept projects: under the planner's state directory, or nowhere in the mock mode. Each
     * project given is kept from then on.
     *
     * @param mode present only in the mock mode
     * @param projects the projects the window gives
     * @param base a base for the state directory instead of the platform's, or blank
     * @param files the planner's private files
     * @param limits the factors from the command line
     * @return the kept projects
     */
    @Bean
    public GivenProjects givenProjects(
            final ObjectProvider<MockMode> mode,
            final Projects projects,
            @Value("${planner.state.base:}") final String base,
            final PrivateFiles files,
            final ObjectProvider<LimitFactors> limits) {
        if (mode.getIfAvailable() != null) {
            return GivenProjects.none(files);
        }
        final GivenProjects kept =
                GivenProjects.kept(
                        files,
                        System.getenv(),
                        base,
                        limits.getIfAvailable(() -> LimitFactors.DEFAULT));
        kept.keepEachGiven(projects);
        return kept;
    }

    /**
     * What opens the kept projects, trying one again after the GitHub poll interval.
     *
     * @param kept the kept projects
     * @param projects the registry they are given to
     * @param changes follows each one opened
     * @param interval the pause before a project not opened yet is tried again
     * @param limits the factors from the command line
     * @return the opening, not started
     */
    @Bean
    GivenProjectsStart givenProjectsOpening(
            final GivenProjects kept,
            final Projects projects,
            final ChangesRegistry changes,
            @Value("${planner.github.poll-interval:30s}") final Duration interval,
            final ObjectProvider<LimitFactors> limits) {
        return new GivenProjectsStart(
                kept,
                projects,
                changes,
                StoreConfiguration.positive("planner.github.poll-interval", interval),
                limits.getIfAvailable(() -> LimitFactors.DEFAULT)
                        .machines(GivenProjectsStart.STOP_WAIT));
    }

    /**
     * Opens the kept projects once the planner is ready; none in the mock mode.
     *
     * @param mode present only in the mock mode
     * @param opening opens the kept projects
     * @return the listener
     */
    @Bean
    public ApplicationListener<ApplicationReadyEvent> givenProjectsStart(
            final ObjectProvider<MockMode> mode, final GivenProjectsStart opening) {
        return ready -> {
            if (mode.getIfAvailable() == null) {
                opening.start();
            }
        };
    }

    /**
     * Ends the opening of the kept projects when the planner stops, before the registry and the
     * work record close, which a project opened after them would outlast.
     *
     * @param opening opens the kept projects
     * @return the lifecycle that ends it
     */
    @Bean
    public SmartLifecycle givenProjectsEndFirst(final GivenProjectsStart opening) {
        return new SmartLifecycle() {

            private volatile boolean running;

            @Override
            public void start() {
                running = true;
            }

            @Override
            public void stop() {
                running = false;
                opening.stop();
            }

            @Override
            public boolean isRunning() {
                return running;
            }
        };
    }
}
