package org.fuin.porelo.planner.store;

import java.time.Duration;

/** The limits of a tracker's calls that more than the store of a tracker reckons with. */
public final class TrackerLimits {

    /**
     * How long the tracker may take for one write unless the opener says otherwise, its lookup of a
     * lost answer included: below the two minutes the adapter's own line gives up after.
     */
    public static final Duration WRITE_WITHIN = Duration.ofSeconds(90);

    private TrackerLimits() {}
}
