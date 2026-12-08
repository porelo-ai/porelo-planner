package org.fuin.porelo.planner.app;

import org.fuin.porelo.planner.app.answers.Health;
import org.jspecify.annotations.Nullable;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.ImportRuntimeHints;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Says that the planner is up, so its starter knows when to call it, and which planner it is, so
 * the window can name it.
 */
@RestController
@ImportRuntimeHints(HealthController.BuildHints.class)
public class HealthController {

    /** Takes the build resource into a native image, which holds no resource it is not told of. */
    static final class BuildHints implements RuntimeHintsRegistrar {

        @Override
        public void registerHints(final RuntimeHints hints, final @Nullable ClassLoader loader) {
            hints.resources().registerPattern(PlannerBuild.RESOURCE);
        }
    }

    /** The build the planner runs, read once at the start, which fails when it cannot be read. */
    @Configuration(proxyBeanMethods = false)
    static class BuildConfiguration {

        /**
         * The build the planner runs.
         *
         * @return what the build resource states
         */
        @Bean
        PlannerBuild plannerBuild() {
            return PlannerBuild.read(
                    HealthController.class.getClassLoader(), PlannerBuild.RESOURCE);
        }
    }

    private final PlannerBuild build;

    private final TaskWatch watch;

    private final LogFile log;

    /**
     * Answers for the given build.
     *
     * @param build the build the planner runs
     * @param watch the watch of porelod, whose state is told
     * @param log the planner's log file, whose path is told
     */
    HealthController(final PlannerBuild build, final TaskWatch watch, final LogFile log) {
        this.build = build;
        this.watch = watch;
        this.log = log;
    }

    /**
     * Answers that the planner is up, its version and commit, whether porelod answers it and where
     * its log lies.
     *
     * @return the health answer
     */
    @GetMapping("/health")
    public Health health() {
        final java.nio.file.Path path = log.path();
        return new Health(
                Health.StatusEnum.UP,
                build.version(),
                build.commit(),
                watch.answers(),
                path == null ? null : path.toString());
    }
}
