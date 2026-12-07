package org.fuin.porelo.planner.app;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

/**
 * One clock for the tracker's stand-in and the helpers, which moves only when something takes time,
 * so the time a path takes never depends on the machine.
 */
final class VirtualClock extends Clock implements StandInClock {

    private static final Instant START = Instant.parse("2026-01-05T08:00:00Z");

    private long now;

    @Override
    public synchronized long nanos() {
        return now;
    }

    /** Lets time pass. */
    @Override
    public synchronized void pass(final Duration time) {
        now += time.toNanos();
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
