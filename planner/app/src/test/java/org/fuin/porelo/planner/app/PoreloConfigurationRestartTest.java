package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.fuin.porelo.planner.core.RestartWatch;
import org.fuin.porelo.wire.LimitFactors;
import org.junit.jupiter.api.Test;

/** How the planner ends for a restart and which limits line its watch compares. */
class PoreloConfigurationRestartTest {

    private static final LimitFactors SLOW =
            LimitFactors.parse("services=2.0,machines=1.0,polling=2.5,retries=1.0");

    // Harm: a restart after an update halts the planner in the middle of the save it is writing,
    // which the close waits for; or a fast machine's factor shortens the bound below that wait.
    @Test
    void theEndForARestartOutlastsTheWaitForTheSaveBeingWrittenOnEveryMachine() {
        for (final String line :
                java.util.List.of("machines=1.0", "machines=0.5", "machines=3.0")) {
            assertThat(PoreloConfiguration.restartEndLimit(LimitFactors.parse(line)))
                    .as(line)
                    .isGreaterThanOrEqualTo(WorkRecord.DRAIN.plusSeconds(15))
                    .isLessThanOrEqualTo(Duration.ofMinutes(5));
        }
    }

    // Harm: an update put in place during a start of an analysis cuts that start off, so its
    // agents are stopped and their keys are spent.
    @Test
    void theRestartWaitsForAStartOfAnAnalysisAndComesAfterIt() {
        final AtomicBoolean starting = new AtomicBoolean(true);
        final AtomicInteger closed = new AtomicInteger();
        final AtomicInteger ends = new AtomicInteger();
        final PlannerRestart restart =
                new PlannerRestart(
                        new RestartWatch(
                                () -> Optional.of("exe"), () -> Optional.of("new"), "old", true),
                        () ->
                                PoreloConfiguration.closeIfIdle(
                                        () -> true,
                                        () -> true,
                                        () -> !starting.get(),
                                        () -> closed.incrementAndGet() > 0),
                        ends::incrementAndGet);

        restart.check();
        assertThat(ends).as("no restart while the agents are started").hasValue(0);
        assertThat(closed).as("the starter of offers goes on meanwhile").hasValue(0);

        starting.set(false);
        restart.check();
        assertThat(ends).as("one restart after the start").hasValue(1);
    }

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
                                        () -> {},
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
                () -> {},
                () -> RestartWatch.EXIT_CODE,
                Duration.ofMillis(200),
                c -> halts.incrementAndGet(),
                exited::set);
        Thread.sleep(600);

        assertThat(exited).as("the code the close answered").hasValue(RestartWatch.EXIT_CODE);
        assertThat(halts).as("no halt after the exit").hasValue(0);
    }

    // Harm: a close that throws ends the end before its exit; the process then ends with 0 and
    // its unit keeps the planner down after an update.
    @Test
    void aCloseThatThrowsStillExitsWithTheRestartCode() {
        final AtomicInteger exited = new AtomicInteger(-1);

        PoreloConfiguration.endForRestart(
                () -> {},
                () -> {
                    throw new IllegalStateException("a bean's destroy failed");
                },
                Duration.ofSeconds(10),
                c -> {},
                exited::set);

        assertThat(exited).as("the restart code after a close that threw").hasValue(3);
    }

    // Harm: the close stops the last thread that keeps the process alive; when the restart's end
    // runs on the watch's daemon thread, the process ends with 0 before the exit with the restart
    // code is reached, and its unit keeps the planner down after an update.
    @Test
    void theEndForARestartKeepsTheProcessAliveUntilItsExit() throws Exception {
        final AtomicInteger closedOnDaemon = new AtomicInteger(-1);
        final AtomicInteger exitedOnDaemon = new AtomicInteger(-1);
        final CountDownLatch ended = new CountDownLatch(1);
        final Thread watch =
                new Thread(
                        () -> {
                            PoreloConfiguration.endForRestart(
                                    () -> {},
                                    () -> {
                                        closedOnDaemon.set(
                                                Thread.currentThread().isDaemon() ? 1 : 0);
                                        return RestartWatch.EXIT_CODE;
                                    },
                                    Duration.ofSeconds(10),
                                    c -> {},
                                    c ->
                                            exitedOnDaemon.set(
                                                    Thread.currentThread().isDaemon() ? 1 : 0));
                            ended.countDown();
                        },
                        "restart-watch");
        watch.setDaemon(true);
        watch.start();

        assertThat(ended.await(10, TimeUnit.SECONDS)).as("the end returned").isTrue();
        assertThat(closedOnDaemon)
                .as("the close runs on a thread that keeps the process alive")
                .hasValue(0);
        assertThat(exitedOnDaemon)
                .as("the exit runs on a thread that keeps the process alive")
                .hasValue(0);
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
