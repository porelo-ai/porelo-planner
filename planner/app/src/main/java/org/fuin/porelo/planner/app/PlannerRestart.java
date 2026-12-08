package org.fuin.porelo.planner.app;

import java.util.function.BooleanSupplier;
import org.fuin.porelo.planner.core.RestartWatch;

/**
 * Ends the planner with the restart exit code once its executable was replaced or the kept limits
 * line changed, between two steps of its work: never while a pass that starts offers runs, which is
 * asked again at the next check.
 */
final class PlannerRestart {

    private final RestartWatch watch;
    private final BooleanSupplier idle;
    private final Runnable end;
    private boolean ended;

    /**
     * @param watch what judges the executable and the limits line
     * @param idle whether no step of the planner's own work runs now
     * @param end ends the planner with {@link RestartWatch#EXIT_CODE}
     */
    PlannerRestart(final RestartWatch watch, final BooleanSupplier idle, final Runnable end) {
        this.watch = watch;
        this.idle = idle;
        this.end = end;
    }

    /** One check; called on a period. */
    synchronized void check() {
        if (ended
                || !(watch.check() instanceof RestartWatch.Decision.Restart)
                || !idle.getAsBoolean()) {
            return;
        }
        ended = true;
        end.run();
    }
}
