package org.fuin.porelo.planner.app;

import java.time.Duration;
import org.fuin.porelo.planner.app.mock.MockMode;
import org.fuin.porelo.planner.app.porelo.ProjectsOverCalls;
import org.fuin.porelo.planner.core.porelo.PoreloProjects;
import org.fuin.porelo.planner.core.porelo.ProjectRule;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.wire.LimitFactors;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Plans the projects Porelo lists on this machine and follows the list; the mock mode, which
 * reaches no Porelo, plans none.
 */
@Configuration(proxyBeanMethods = false)
public class PlannedProjectsConfiguration {

    /**
     * Porelo's list of projects.
     *
     * @param calls the calls to porelod
     * @return the list
     */
    @Bean
    PoreloProjects poreloProjects(final PoreloCalls calls) {
        return new ProjectsOverCalls(calls);
    }

    /**
     * What opens the projects the rule plans, trying one again after the tracker's poll interval.
     *
     * @param projects the registry the planned projects are given to
     * @param changes follows each one opened
     * @param interval the pause before a project not opened yet is tried again
     * @param limits the factors from the command line
     * @return the opening
     */
    @Bean
    PlannedProjects plannedProjects(
            final Projects projects,
            final ChangesRegistry changes,
            @Value("${planner.tracker.poll-interval:30s}") final Duration interval,
            final ObjectProvider<LimitFactors> limits) {
        return new PlannedProjects(
                projects,
                changes,
                StoreConfiguration.positive("planner.tracker.poll-interval", interval),
                limits.getIfAvailable(() -> LimitFactors.DEFAULT)
                        .machines(PlannedProjects.STOP_WAIT));
    }

    /**
     * The rule that decides which of Porelo's projects this planner plans.
     *
     * @param planned opens what it plans
     * @return the rule
     */
    @Bean
    ProjectRule projectRule(final PlannedProjects planned) {
        return new ProjectRule(planned);
    }

    /**
     * The follow of Porelo's list, which feeds the rule.
     *
     * @param porelo Porelo's list
     * @param rule the rule
     * @param limits the factors from the command line
     * @return the follow, not started
     */
    @Bean(destroyMethod = "close")
    ProjectFollow projectFollow(
            final PoreloProjects porelo,
            final ProjectRule rule,
            final ObjectProvider<LimitFactors> limits) {
        final LimitFactors factors = limits.getIfAvailable(() -> LimitFactors.DEFAULT);
        return new ProjectFollow(
                porelo,
                rule,
                factors.polling(TaskWatch.FIRST_PAUSE),
                factors.polling(TaskWatch.LONGEST_PAUSE));
    }

    /**
     * Follows the list once the planner is ready; none in the mock mode.
     *
     * @param mode present only in the mock mode
     * @param follow the follow
     * @param files the planner's private files
     * @param base a base for the state directory instead of the platform's, or blank
     * @return the listener
     */
    @Bean
    ApplicationListener<ApplicationReadyEvent> projectFollowStart(
            final ObjectProvider<MockMode> mode,
            final ProjectFollow follow,
            final PrivateFiles files,
            @Value("${planner.state.base:}") final String base) {
        return ready -> {
            if (mode.getIfAvailable() == null) {
                LeftoverProjects.remove(files, System.getenv(), base);
                follow.start();
            }
        };
    }
}
