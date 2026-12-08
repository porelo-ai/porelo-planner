package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.Map;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * Gives every planner a test starts in this JVM a state directory of the test run's own, below
 * every property a test sets itself: without it a test planner keeps its work record in, and
 * deletes a projects.json from, the state directory of the account running the tests.
 */
public final class TestStateBase implements EnvironmentPostProcessor {

    /** One private directory for the whole JVM, made on first use. */
    private static final class Holder {
        static final Path BASE = make();

        private static Path make() {
            try {
                return RuntimeDirectories.create();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    @Override
    public void postProcessEnvironment(
            final ConfigurableEnvironment environment, final SpringApplication application) {
        environment
                .getPropertySources()
                .addLast(
                        new MapPropertySource(
                                "testStateBase",
                                Map.of("planner.state.base", Holder.BASE.toString())));
    }
}
