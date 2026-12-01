package org.fuin.porelo.planner.app;

import org.springframework.boot.SpringBootExceptionReporter;

/**
 * Takes a start refused because a planner already runs for the account as reported, so Spring
 * writes no failure and no stack trace for it; {@link PlannerApplication#main} says it in one line
 * and ends with {@value PlannerApplication#ALREADY_RUNS}. Any other failure is left to Spring.
 */
public final class AlreadyRunsReporter implements SpringBootExceptionReporter {

    @Override
    public boolean reportException(final Throwable failure) {
        return PlannerApplication.alreadyRuns(failure) != null;
    }
}
