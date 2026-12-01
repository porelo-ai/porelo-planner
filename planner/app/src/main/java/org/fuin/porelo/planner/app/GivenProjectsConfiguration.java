package org.fuin.porelo.planner.app;

import java.time.Duration;
import org.fuin.porelo.planner.app.mock.MockMode;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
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
     * @return the kept projects
     */
    @Bean
    public GivenProjects givenProjects(
            final ObjectProvider<MockMode> mode,
            final Projects projects,
            @Value("${planner.state.base:}") final String base,
            final PrivateFiles files) {
        if (mode.getIfAvailable() != null) {
            return GivenProjects.none(files);
        }
        final GivenProjects kept = GivenProjects.kept(files, System.getenv(), base);
        kept.keepEachGiven(projects);
        return kept;
    }

    /**
     * Opens the kept projects once the planner is ready; none in the mock mode.
     *
     * @param mode present only in the mock mode
     * @param kept the kept projects
     * @param projects the registry they are given to
     * @param changes follows each one opened
     * @param interval the pause before a project not opened yet is tried again
     * @return the listener
     */
    @Bean
    public ApplicationListener<ApplicationReadyEvent> givenProjectsStart(
            final ObjectProvider<MockMode> mode,
            final GivenProjects kept,
            final Projects projects,
            final ChangesRegistry changes,
            @Value("${planner.github.poll-interval:30s}") final Duration interval) {
        final Duration pause =
                StoreConfiguration.positive("planner.github.poll-interval", interval);
        return ready -> {
            if (mode.getIfAvailable() == null) {
                new GivenProjectsStart(kept, projects, changes, pause).start();
            }
        };
    }
}
