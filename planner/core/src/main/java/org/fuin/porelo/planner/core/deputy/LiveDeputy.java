package org.fuin.porelo.planner.core.deputy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.fuin.porelo.planner.core.DeputyRules;
import org.fuin.porelo.planner.core.watch.ObservedTime;
import org.fuin.porelo.planner.core.work.PlanDeputy;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.jspecify.annotations.Nullable;

/**
 * Whether a plan's deputy lives: its task called the planner at least once and is not silent. It is
 * silent once its last call, or its start where it never called, is more than two intervals old, so
 * one late call holds nothing. Only time in which the planner saw Porelo's tasks counts, so a
 * suspend, a jump of the clock and the planner's own restart begin it anew.
 */
public final class LiveDeputy {

    private static final int SILENT_AFTER = 2;

    private final ObservedTime observed;

    private final Clock clock;

    /**
     * Judges by the time given.
     *
     * @param observed since when Porelo's tasks are seen without a gap
     * @param clock the time source
     */
    public LiveDeputy(final ObservedTime observed, final Clock clock) {
        this.observed = observed;
        this.clock = clock;
    }

    /**
     * Whether a plan's deputy lives.
     *
     * @param work the work record
     * @param plan the plan's id
     * @param rules what the work rules say of a deputy
     * @return whether it does; false for a plan whose deputy was not started, never called or is
     *     being stopped
     */
    public boolean lives(final Snapshot work, final String plan, final DeputyRules rules) {
        final PlanDeputy.@Nullable Current current = DeputyRecord.of(work, plan).current();
        return current != null && lives(current, rules.interval());
    }

    /** Whether a plan's task lives that is to call once in each interval. */
    boolean lives(final PlanDeputy.Current current, final Duration interval) {
        return current.called() != null
                && current.stopAsked() == null
                && !silent(current, interval);
    }

    /** Whether a task that runs made no call for two intervals. */
    boolean silent(final PlanDeputy.Current current, final Duration interval) {
        Instant last = current.sent();
        for (final Instant later :
                new @Nullable Instant[] {current.started(), current.called(), observed.since()}) {
            if (later != null && later.isAfter(last)) {
                last = later;
            }
        }
        return Duration.between(last, clock.instant())
                        .compareTo(interval.multipliedBy(SILENT_AFTER))
                > 0;
    }
}
