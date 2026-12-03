package org.fuin.porelo.planner.app;

import java.time.Duration;
import java.time.Instant;

/** The time GitHub's stand-in takes: its requests move it, on a virtual clock or in real time. */
interface StandInClock {

    /** The time now. */
    Instant instant();

    /** A monotonic time in nanoseconds. */
    long nanos();

    /** Lets this much time pass for the caller. */
    void pass(Duration time);
}
