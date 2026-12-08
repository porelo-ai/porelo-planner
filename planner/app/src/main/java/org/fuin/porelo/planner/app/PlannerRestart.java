package org.fuin.porelo.planner.app;

import java.util.function.BooleanSupplier;
import org.fuin.porelo.planner.core.RestartWatch;

/**
 * Ends the planner with the restart exit code once its executable was replaced or the kept limits
 * line changed, between two steps of its work: never while a step that writes runs, which is asked
 * again at the next check.
 */
final class PlannerRestart {

    private final RestartWatch watch;
    private final BooleanSupplier closeIfIdle;
    private final Runnable end;
    private boolean ended;

    /**
     * @param watch what judges the executable and the limits line
     * @param closeIfIdle whether no step of the planner's own work that writes runs now; when it
     *     does not, it closes what must not begin another step, in the same step as the check
     * @param end ends the planner with {@link RestartWatch#EXIT_CODE}
     */
    PlannerRestart(
            final RestartWatch watch, final BooleanSupplier closeIfIdle, final Runnable end) {
        this.watch = watch;
        this.closeIfIdle = closeIfIdle;
        this.end = end;
    }

    /** One check; called on a period. */
    synchronized void check() {
        if (ended
                || !(watch.check() instanceof RestartWatch.Decision.Restart)
                || !closeIfIdle.getAsBoolean()) {
            return;
        }
        ended = true;
        end.run();
    }
}
