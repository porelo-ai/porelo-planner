package org.fuin.porelo.planner.core.watch;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * Since when the planner has seen Porelo's tasks without a gap. Its own start begins that time, and
 * so does the end of each gap: a suspend of the computer, a jump of its clock or a while in which
 * porelod's list was not followed. What happened in a gap was not seen, so nothing counts as silent
 * for longer than this.
 */
public final class ObservedTime {

    /** The longest pause between two looks that is no gap. */
    public static final Duration GAP = Duration.ofMinutes(2);

    private final Clock clock;

    private Instant since;

    private Instant last;

    /**
     * Begins now.
     *
     * @param clock the time source
     */
    public ObservedTime(final Clock clock) {
        this.clock = clock;
        this.since = clock.instant();
        this.last = since;
    }

    /** Notes that the tasks are seen now; called more often than {@link #GAP}. */
    public synchronized void seen() {
        final Instant now = clock.instant();
        since = without(now);
        last = now;
    }

    /**
     * Since when the tasks are seen without a gap.
     *
     * @return the time, now while a gap lasts
     */
    public synchronized Instant since() {
        return without(clock.instant());
    }

    private Instant without(final Instant now) {
        return Duration.between(last, now).abs().compareTo(GAP) > 0 ? now : since;
    }
}
