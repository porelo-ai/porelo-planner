package org.fuin.porelo.planner.app;

import org.springframework.boot.SpringBootExceptionReporter;

/**
 * Takes a start refused because a planner already runs for the account, or for a folder that is not
 * safe to use, as reported, so Spring writes no failure and no stack trace for it; {@link
 * PlannerApplication#main} says it in one line and ends with its own exit code. Any other failure
 * is left to Spring.
 */
public final class RefusedStartReporter implements SpringBootExceptionReporter {

    @Override
    public boolean reportException(final Throwable failure) {
        return PlannerApplication.alreadyRuns(failure) != null
                || PlannerApplication.unsafeFolder(failure) != null;
    }
}
