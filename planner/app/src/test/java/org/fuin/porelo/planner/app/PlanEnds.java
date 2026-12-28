package org.fuin.porelo.planner.app;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

/** Ends a plan may be given, from the time the tests run, as the planner bounds them by its own. */
final class PlanEnds {

    /** An end within the most hours a plan may run. */
    static final Instant END =
            Instant.now().plus(Duration.ofDays(2)).truncatedTo(ChronoUnit.SECONDS);

    /** Another one, after {@link #END}. */
    static final Instant LATER = END.plus(Duration.ofDays(1));

    private PlanEnds() {}
}
