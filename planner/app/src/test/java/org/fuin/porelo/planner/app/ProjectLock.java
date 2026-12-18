package org.fuin.porelo.planner.app;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Tells a use case's test whether the project's lock is held while a fake store is written. */
final class ProjectLock {

    /** How long another caller waits for the lock before it counts as held. */
    private static final long WAIT_MILLIS = 500;

    private ProjectLock() {}

    /**
     * Whether another thread is kept from the project's lock now: called from inside a fake store's
     * write, it answers whether that write runs under the lock.
     *
     * @param projects the projects
     * @param project the project's name
     * @return true when another caller cannot take the lock now
     */
    static boolean held(final Projects projects, final String project) {
        final FutureTask<Boolean> other =
                new FutureTask<>(
                        () ->
                                projects.given(project)
                                        .work()
                                        .gate()
                                        .aloneAfter(_ -> java.util.Set.of(), () -> true));
        final Thread thread = new Thread(other, "project-lock-probe");
        thread.setDaemon(true);
        thread.start();
        try {
            other.get(WAIT_MILLIS, TimeUnit.MILLISECONDS);
            return false;
        } catch (final TimeoutException waiting) {
            return true;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (final ExecutionException e) {
            throw new IllegalStateException(e);
        }
    }
}
