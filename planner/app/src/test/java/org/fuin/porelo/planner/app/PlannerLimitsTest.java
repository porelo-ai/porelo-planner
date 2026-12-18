package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Path;
import org.fuin.porelo.wire.LimitFactors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * The factors a planner was started with, reaching the limits of its own beans and none other's.
 */
class PlannerLimitsTest {

    private static final LimitFactors SLOW = LimitFactors.parse("retries=0.5,services=2.0");

    private static final LimitFactors FAST = LimitFactors.parse("services=0.5");

    private Path first;

    private Path second;

    @BeforeEach
    void runtimeDirectories() throws IOException {
        first = RuntimeDirectories.create();
        second = RuntimeDirectories.create();
    }

    @AfterEach
    void deleteRuntimeDirectories() throws IOException {
        RuntimeDirectories.delete(first);
        RuntimeDirectories.delete(second);
    }

    @Test
    void theFactorsOfTheCommandLineReachThePlannersLimits() {
        // Harm: a running planner whose factors never left its command line, so it keeps every
        // limit at its default though the person set another.
        try (ConfigurableApplicationContext planner = start(SLOW, first)) {
            assertThat(planner.getBean(LimitFactors.class))
                    .as("the factors the beans are given")
                    .isEqualTo(SLOW);
            // Harm: a slow machine's planner waits past systemd's fixed bound and is killed.
            assertThat(planner.getBean(WorkRecord.class).drainBound())
                    .as("no factor has a close wait longer than systemd allows for")
                    .isEqualTo(WorkRecord.DRAIN);
        }
        try (ConfigurableApplicationContext planner = start(FAST, second)) {
            assertThat(planner.getBean(WorkRecord.class).drainBound())
                    .as("how long a close waits for its save in flight")
                    .isEqualTo(FAST.services(WorkRecord.DRAIN))
                    .isLessThan(WorkRecord.DRAIN);
        }
    }

    @Test
    void aStopTellsTheProjectsThatItBegins() {
        // Harm: the queues go on writing while the web server waits for open requests, and that
        // wait and the one for saves add up past systemd's bound.
        final WorkRecord records;
        try (ConfigurableApplicationContext planner = start(LimitFactors.DEFAULT, first)) {
            records = planner.getBean(WorkRecord.class);
            assertThat(records.drainBound()).as("while it runs").isEqualTo(WorkRecord.DRAIN);
        }

        assertThat(records.drainBound())
                .as("what the stop left of its time")
                .isLessThan(WorkRecord.DRAIN);
    }

    private static ConfigurableApplicationContext start(
            final LimitFactors limits, final Path runtime) {
        return PlannerApplication.run(
                limits,
                "--mock",
                "--server.port=0",
                "--planner.runtime-directory=" + runtime,
                "--planner.log.base=" + runtime);
    }
}
