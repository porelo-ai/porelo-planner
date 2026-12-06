package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Guards the lanes the planner runs a save's calls on when no test gives others. */
class StoreTimeTest {

    @Test
    void theLanesRunSideBySideEachOnAVirtualThreadOfItsOwn() {
        // Harm: a save's calls one after the other, or on a platform thread each, once the lanes
        // can be given.
        final List<String> names = Collections.synchronizedList(new ArrayList<>());
        final CyclicBarrier together = new CyclicBarrier(3);

        final boolean interrupted =
                StoreTime.SYSTEM
                        .lanes()
                        .run(
                                3,
                                () -> {
                                    try {
                                        together.await(10, TimeUnit.SECONDS);
                                    } catch (final Exception e) {
                                        throw new IllegalStateException(e);
                                    }
                                    names.add(
                                            Thread.currentThread().getName()
                                                    + " "
                                                    + Thread.currentThread().isVirtual());
                                },
                                () -> {});

        assertThat(names)
                .as("each lane reached the others")
                .containsExactlyInAnyOrder(
                        "planner-write-0 true", "planner-write-1 true", "planner-write-2 true");
        assertThat(interrupted).as("the caller was not interrupted").isFalse();
    }

    @Test
    void anInterruptedCallerHaltsAndInterruptsTheLanesAndWaitsForThem() throws Exception {
        // Harm: a save's calls going on after its caller was told it ended.
        final CountDownLatch begun = new CountDownLatch(2);
        final AtomicInteger stopped = new AtomicInteger();
        final AtomicBoolean halted = new AtomicBoolean();
        final AtomicBoolean answered = new AtomicBoolean();
        final AtomicInteger stoppedAtAnswer = new AtomicInteger();
        final Thread caller =
                new Thread(
                        () -> {
                            answered.set(
                                    StoreTime.SYSTEM
                                            .lanes()
                                            .run(
                                                    2,
                                                    () -> {
                                                        begun.countDown();
                                                        try {
                                                            Thread.sleep(60_000);
                                                        } catch (final InterruptedException e) {
                                                            stopped.incrementAndGet();
                                                        }
                                                    },
                                                    () -> halted.set(true)));
                            stoppedAtAnswer.set(stopped.get());
                        });
        caller.start();
        assertThat(begun.await(10, TimeUnit.SECONDS)).as("both lanes run").isTrue();

        caller.interrupt();
        caller.join(10_000);

        assertThat(answered.get()).as("the interrupt is told").isTrue();
        assertThat(halted.get()).as("the save is halted").isTrue();
        assertThat(stoppedAtAnswer.get()).as("both lanes ended before the answer").isEqualTo(2);
    }

    @Test
    void theStandardTimeIsTheSystems() {
        // Harm: the planner's pace, limits or stamps on a clock that stands still.
        final long before = System.nanoTime();
        final long told = StoreTime.SYSTEM.nanos().getAsLong();

        assertThat(told).as("the monotonic clock").isBetween(before, System.nanoTime());
        assertThat(StoreTime.SYSTEM.clock().instant())
                .as("the time of day")
                .isCloseTo(
                        java.time.Instant.now(),
                        org.assertj.core.api.Assertions.within(
                                1, java.time.temporal.ChronoUnit.MINUTES));
    }
}
