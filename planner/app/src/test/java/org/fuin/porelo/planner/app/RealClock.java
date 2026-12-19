package org.fuin.porelo.planner.app;

import java.time.Duration;
import java.time.Instant;

/**
 * The time GitHub's stand-in takes in a measurement: each request waits for the time of its kind
 * times a factor, in real time, so a rehearsal runs at a fraction of it and a factor of zero waits
 * for nothing.
 */
final class RealClock implements StandInClock {

    private final double factor;

    RealClock(final double factor) {
        this.factor = factor;
    }

    double factor() {
        return factor;
    }

    @Override
    public Instant instant() {
        return Instant.now();
    }

    @Override
    public long nanos() {
        return System.nanoTime();
    }

    /**
     * A monotonic time in nanoseconds that runs as fast as what this clock lets pass: at a factor
     * of a tenth, ten seconds of it go by in one. At a factor of zero it is the real one.
     */
    long planned() {
        return factor > 0 ? (long) (System.nanoTime() / factor) : System.nanoTime();
    }

    @Override
    public void pass(final Duration time) {
        final long scaled = (long) (time.toNanos() * factor);
        if (scaled <= 0) {
            return;
        }
        try {
            Thread.sleep(Duration.ofNanos(scaled));
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while a request took its time", e);
        }
    }
}
