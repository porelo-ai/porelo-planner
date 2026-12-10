package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** The timer that sends a waiting save again cancels only a task that has not begun. */
class RunnerQueuesLaterTest {

    @Test
    void aCancelOnceTheTaskBeganLeavesItsThreadUninterrupted() throws Exception {
        // Harm: a group put back to wait while the timer's own task runs interrupts that task,
        // so the next group's tracker call or the outbox write fails half done.
        final AtomicReference<Runnable> cancel = new AtomicReference<>();
        final AtomicBoolean interrupted = new AtomicBoolean(true);
        final CountDownLatch armed = new CountDownLatch(1);
        final CountDownLatch ran = new CountDownLatch(1);
        cancel.set(
                RunnerQueues.later(
                        Duration.ofMillis(50),
                        () -> {
                            try {
                                armed.await(5, TimeUnit.SECONDS);
                            } catch (final InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                            cancel.get().run();
                            interrupted.set(Thread.currentThread().isInterrupted());
                            ran.countDown();
                        }));
        armed.countDown();

        assertThat(ran.await(5, TimeUnit.SECONDS)).as("the task ran").isTrue();
        assertThat(interrupted).as("its thread after the cancel").isFalse();
    }

    @Test
    void aCancelBeforeTheTaskBeganKeepsItFromRunning() throws Exception {
        // Harm: a wait replaced by a shorter one still runs, so the group is taken twice.
        final CountDownLatch ran = new CountDownLatch(1);
        final Runnable cancel = RunnerQueues.later(Duration.ofMillis(200), ran::countDown);

        cancel.run();

        assertThat(ran.await(500, TimeUnit.MILLISECONDS)).as("the task ran").isFalse();
    }
}
