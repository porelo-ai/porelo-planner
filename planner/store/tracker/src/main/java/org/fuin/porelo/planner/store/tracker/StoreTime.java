package org.fuin.porelo.planner.store.tracker;

import java.time.Duration;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * The time a project's reads and writes run on.
 *
 * @param clock tells the time
 * @param nanos a monotonic clock in nanoseconds, as {@link System#nanoTime()}
 * @param sleeper waits
 * @param lanes runs a save's calls side by side
 */
public record StoreTime(InstantSource clock, LongSupplier nanos, Sleeper sleeper, Lanes lanes) {

    /** The system's time, each lane a thread of its own. */
    public static final StoreTime SYSTEM =
            new StoreTime(
                    InstantSource.system(), System::nanoTime, Thread::sleep, StoreTime::threads);

    /** Waits. */
    @FunctionalInterface
    public interface Sleeper {

        /**
         * Waits this long.
         *
         * @param wait how long
         * @throws InterruptedException when the thread is stopped while it waits
         */
        void sleep(Duration wait) throws InterruptedException;
    }

    /** Runs the lanes of one save. */
    @FunctionalInterface
    public interface Lanes {

        /**
         * Runs the lane on threads of its own and returns once every one ended, also when the
         * caller is interrupted.
         *
         * @param count how many threads
         * @param lane what each runs
         * @param halt told once the caller is interrupted, before the threads are
         * @return whether the caller was interrupted while it waited
         */
        boolean run(int count, Runnable lane, Runnable halt);
    }

    /** Runs the lane on virtual threads, which an interrupt of the caller interrupts. */
    static boolean threads(final int count, final Runnable lane, final Runnable halt) {
        final List<Thread> lanes = new ArrayList<>();
        boolean interrupted = false;
        try {
            for (int at = 0; at < count; at++) {
                lanes.add(Thread.ofVirtual().name("planner-write-" + at).start(lane));
            }
        } finally {
            for (final Thread each : lanes) {
                while (true) {
                    try {
                        each.join();
                        break;
                    } catch (final InterruptedException e) {
                        // The calls in flight end first; no task starts after them.
                        interrupted = true;
                        halt.run();
                        lanes.forEach(Thread::interrupt);
                    }
                }
            }
        }
        return interrupted;
    }
}
