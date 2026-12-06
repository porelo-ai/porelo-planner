package org.fuin.porelo.planner.app;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.fuin.porelo.planner.store.tracker.StoreTime;
import org.jspecify.annotations.Nullable;

/**
 * One clock for GitHub's stand-in, the helpers and the write pace, which moves only when something
 * takes time. Lanes side by side run one at a time, always the one that wakes first, so the time
 * they take never depends on the machine.
 */
final class VirtualClock extends Clock implements StandInClock {

    private static final Instant START = Instant.parse("2026-01-05T08:00:00Z");

    /** The lanes of one save, which take turns among themselves alone. */
    private static final class Save {
        private final List<Lane> lanes = new ArrayList<>();
        private @Nullable Lane turn;
    }

    /** A lane of a save, asleep until its time comes. */
    private static final class Lane {
        private final Save save;
        private final int number;
        private long wake;
        private boolean ended;

        private Lane(final Save save, final int number, final long wake) {
            this.save = save;
            this.number = number;
            this.wake = wake;
        }
    }

    private final ThreadLocal<@Nullable Lane> own = new ThreadLocal<>();
    private long now;

    /** The time on the store's parts. */
    StoreTime storeTime() {
        return new StoreTime(this, this::nanos, this::pass, this::lanes);
    }

    @Override
    public synchronized long nanos() {
        return now;
    }

    /** Lets time pass for the thread that asks; another lane whose time comes first runs first. */
    @Override
    public synchronized void pass(final Duration time) {
        final Lane lane = own.get();
        if (lane == null) {
            now += time.toNanos();
            return;
        }
        lane.wake = now + time.toNanos();
        next(lane.save);
        awaitTurn(lane);
    }

    private boolean lanes(final int count, final Runnable work, final Runnable halt) {
        final List<Thread> threads = new ArrayList<>();
        final Save save = new Save();
        synchronized (this) {
            for (int number = 0; number < count; number++) {
                final Lane lane = new Lane(save, number, now);
                save.lanes.add(lane);
                threads.add(Thread.ofVirtual().unstarted(() -> run(lane, work)));
            }
            threads.forEach(Thread::start);
            next(save);
        }
        boolean interrupted = false;
        for (final Thread thread : threads) {
            while (true) {
                try {
                    thread.join();
                    break;
                } catch (final InterruptedException e) {
                    interrupted = true;
                    halt.run();
                    threads.forEach(Thread::interrupt);
                }
            }
        }
        return interrupted;
    }

    private void run(final Lane lane, final Runnable work) {
        own.set(lane);
        synchronized (this) {
            awaitTurn(lane);
        }
        try {
            work.run();
        } finally {
            synchronized (this) {
                lane.ended = true;
                next(lane.save);
            }
        }
    }

    /** Gives the turn to the lane that wakes first, the lowest number among equals. */
    private void next(final Save save) {
        save.turn =
                save.lanes.stream()
                        .filter(lane -> !lane.ended)
                        .min(
                                Comparator.comparingLong((Lane lane) -> lane.wake)
                                        .thenComparingInt(lane -> lane.number))
                        .orElse(null);
        notifyAll();
    }

    private void awaitTurn(final Lane lane) {
        while (lane.save.turn != lane) {
            try {
                wait();
            } catch (final InterruptedException e) {
                // No test interrupts a lane; one that did must not go on out of turn.
                throw new IllegalStateException("A lane was interrupted", e);
            }
        }
        now = Math.max(now, lane.wake);
    }

    @Override
    public synchronized Instant instant() {
        return START.plusNanos(now);
    }

    @Override
    public ZoneId getZone() {
        return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(final ZoneId zone) {
        throw new UnsupportedOperationException("The planner's clock is UTC");
    }
}
