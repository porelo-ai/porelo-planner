package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.fuin.porelo.planner.core.RestartWatch;
import org.fuin.porelo.wire.LimitFactors;
import org.junit.jupiter.api.Test;

/** How the planner ends for a restart and which limits line its watch compares. */
class PoreloConfigurationRestartTest {

    private static final LimitFactors SLOW =
            LimitFactors.parse("services=2.0,machines=1.0,polling=2.5,retries=1.0");

    // Harm: a close that never ends leaves the planner down until a person restarts it.
    @Test
    void aCloseThatNeverEndsIsHaltedWithTheRestartCodeAfterTheLimit() throws Exception {
        final CountDownLatch halted = new CountDownLatch(1);
        final AtomicInteger code = new AtomicInteger(-1);
        final CountDownLatch never = new CountDownLatch(1);
        final Thread ending =
                new Thread(
                        () ->
                                PoreloConfiguration.endForRestart(
                                        () -> {
                                            try {
                                                if (!never.await(
                                                        30,
                                                        java.util.concurrent.TimeUnit.SECONDS)) {
                                                    throw new IllegalStateException(
                                                            "never was not counted down within 30 s");
                                                }
                                            } catch (final InterruptedException stopped) {
                                                Thread.currentThread().interrupt();
                                            }
                                            return RestartWatch.EXIT_CODE;
                                        },
                                        Duration.ofMillis(200),
                                        c -> {
                                            code.set(c);
                                            halted.countDown();
                                        },
                                        c -> {}));
        ending.setDaemon(true);
        ending.start();

        assertThat(halted.await(10, TimeUnit.SECONDS)).as("halted within the limit").isTrue();
        assertThat(code).as("the restart code").hasValue(RestartWatch.EXIT_CODE);
        never.countDown();
    }

    // Harm: a close that ends in time halted anyway, losing what the shutdown still writes.
    @Test
    void aCloseThatEndsInTimeExitsWithItsCodeAndIsNotHalted() throws Exception {
        final AtomicInteger halts = new AtomicInteger();
        final AtomicInteger exited = new AtomicInteger(-1);

        PoreloConfiguration.endForRestart(
                () -> RestartWatch.EXIT_CODE,
                Duration.ofMillis(200),
                c -> halts.incrementAndGet(),
                exited::set);
        Thread.sleep(600);

        assertThat(exited).as("the code the close answered").hasValue(RestartWatch.EXIT_CODE);
        assertThat(halts).as("no halt after the exit").hasValue(0);
    }

    // Harm: the watch compares the kept line with the default, so a planner running on its kept
    // line ends at once, in a loop.
    @Test
    void theWatchComparesTheKeptLineWithTheLineThePlannerRunsOn() {
        final RestartWatch watch =
                PoreloConfiguration.restartWatch(() -> Optional.of(SLOW.line()), SLOW, true);

        assertThat(watch.check())
                .as("the kept line is the running one")
                .isInstanceOf(RestartWatch.Decision.Stay.class);
    }
}
