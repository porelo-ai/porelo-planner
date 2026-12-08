package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.fuin.porelo.planner.core.RestartWatch;
import org.junit.jupiter.api.Test;

/** When the planner ends for a restart, and when it waits. */
class PlannerRestartTest {

    private final AtomicInteger ends = new AtomicInteger();
    private final AtomicBoolean idle = new AtomicBoolean(true);
    private Optional<String> limits = Optional.of("a");

    private PlannerRestart restart() {
        return new PlannerRestart(
                new RestartWatch(() -> Optional.of("exe"), () -> limits, "a", true),
                idle::get,
                ends::incrementAndGet);
    }

    // Harm: a planner that goes on with limits its operator changed.
    @Test
    void aChangedLimitsLineEndsThePlannerOnce() {
        final PlannerRestart restart = restart();
        restart.check();
        assertThat(ends).as("nothing changed").hasValue(0);

        limits = Optional.of("b");
        restart.check();
        restart.check();

        assertThat(ends).as("ended once, never twice").hasValue(1);
    }

    // Harm: a restart in the middle of a step that starts tasks.
    @Test
    void aStepThatRunsIsWaitedForAndTheChangeIsJudgedAgainAfterIt() {
        final PlannerRestart restart = restart();
        limits = Optional.of("b");
        idle.set(false);
        restart.check();
        assertThat(ends).as("a step runs: wait").hasValue(0);

        idle.set(true);
        restart.check();
        assertThat(ends).as("between two steps: end").hasValue(1);
    }
}
