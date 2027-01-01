package org.fuin.porelo.planner.app;

import java.time.Duration;
import org.fuin.porelo.planner.app.mock.MockMode;
import org.fuin.porelo.planner.store.Traces;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.wire.LimitFactors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The analyses' reach to Porelo and their journals, and the poll that follows their tasks. */
@Configuration(proxyBeanMethods = false)
class AnalysisConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(AnalysisConfiguration.class);

    /** How often every running analysis's tasks are read, before the factors scale it. */
    static final Duration POLL = Duration.ofSeconds(15);

    /**
     * Porelo and the journals of the analyses; in the mock mode, which keeps no analysis, none.
     *
     * @param mode present only in the mock mode
     * @param calls the calls to porelod
     * @param work the owner of the planner's one end of key stocks
     * @param records Porelo's task records, which an analysis's usage is summed from
     * @param files the platform's private files
     * @param base a state directory given instead of the account's
     * @return the ports
     */
    @Bean
    AnalysisPorts analysisPorts(
            final ObjectProvider<MockMode> mode,
            final PoreloCalls calls,
            final WorkService work,
            final PlanListService.Records records,
            final PrivateFiles files,
            @Value("${planner.state.base:}") final String base) {
        return AnalysisPorts.of(
                mode.getIfAvailable() != null, calls, work.stockEnds(), records, files, base);
    }

    /**
     * Gives each project's work run the analysis module, so a working state whose rule asks for the
     * story's analysis or estimate makes it there.
     *
     * @param analyses the analyses
     * @param projects the projects the planner plans
     * @param work the project's work, which tells each analysis that waits for the person
     * @param runless the tasks that stand in no run, the analyses' agents among them
     * @return the hook that gives it once every bean stands
     */
    @Bean
    org.springframework.beans.factory.SmartInitializingSingleton storyAnalyses(
            final AnalysisService analyses,
            final Projects projects,
            final WorkService work,
            final RunlessTasks runless) {
        return () -> {
            runless.from(analyses::ran);
            work.analyses(analyses::open);
            projects.storyAnalyses(analyses::ofStory);
        };
    }

    /**
     * Gives each project's work run the analysis module for a plan's draft, so a draft is analyzed
     * where the work rules ask for an analysis.
     *
     * @param analyses the analyses
     * @param projects the projects the planner plans
     * @return the hook that gives it once every bean stands
     */
    @Bean
    org.springframework.beans.factory.SmartInitializingSingleton draftAnalyses(
            final AnalysisService analyses, final Projects projects) {
        return () -> projects.draftAnalyses(analyses::ofDraft);
    }

    /**
     * Polls every analysis of the projects the planner plans once it serves, never in the mock
     * mode.
     *
     * @param analyses the analyses
     * @param projects the projects the planner plans
     * @param mode present only in the mock mode
     * @param limits the factors from the command line
     * @return the listener
     */
    @Bean
    ApplicationListener<ApplicationReadyEvent> analysisPoll(
            final AnalysisService analyses,
            final Projects projects,
            final ObjectProvider<MockMode> mode,
            final ObjectProvider<LimitFactors> limits) {
        final boolean mock = mode.getIfAvailable() != null;
        final Duration every = limits.getIfAvailable(() -> LimitFactors.DEFAULT).polling(POLL);
        return event -> {
            if (!mock) {
                Thread.ofVirtual()
                        .name("analysis-poll")
                        .start(
                                () -> {
                                    while (!Thread.currentThread().isInterrupted()) {
                                        try {
                                            Thread.sleep(every);
                                            Traces.passing(
                                                            "planner.analyses",
                                                            () -> analyses.tick(projects.names()))
                                                    .run();
                                        } catch (final InterruptedException stopped) {
                                            return;
                                        } catch (final RuntimeException failed) {
                                            LOG.warn(
                                                    "The poll of the analyses failed: {}",
                                                    failed.toString());
                                        }
                                    }
                                });
            }
        };
    }
}
