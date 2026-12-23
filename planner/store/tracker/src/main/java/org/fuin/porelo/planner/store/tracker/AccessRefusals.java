package org.fuin.porelo.planner.store.tracker;

import java.io.UncheckedIOException;
import java.util.Collection;
import java.util.List;
import org.fuin.porelo.build.api.BuildReaderException;
import org.fuin.porelo.issues.api.TrackerException;
import org.fuin.porelo.planner.store.StoreException;

/**
 * Turns a failure of a tracker's call into the store's refusal, scrubbed of the token; a fault of
 * the planner's own is no refusal and is answered as it is.
 */
@FunctionalInterface
public interface AccessRefusals {

    /**
     * Keeps a store refusal as it is, answers a failure of the tracker or of the connection to it
     * as the tracker unreachable, in words free of the token and with the failure as its cause, and
     * answers any other failure, a fault of the planner's own, as it is.
     */
    AccessRefusals DEFAULT = AccessRefusals::plain;

    /**
     * Answers the refusal for a failure.
     *
     * @param repository the repository the call was about, the project's own for a project-wide
     *     call
     * @param failure what the call threw
     * @param tokens the tokens the call carried, to be scrubbed from every word; empty when none
     *     was taken
     * @return the store's refusal, or the failure itself when it is no failure of the tracker
     */
    RuntimeException refusal(
            String repository, RuntimeException failure, Collection<String> tokens);

    /**
     * Answers the refusal for a failure of a call that carried one token.
     *
     * @param repository the repository the call was about
     * @param failure what the call threw
     * @param token the token, to be scrubbed from every word; empty when none was taken
     * @return the store's refusal, or the failure itself when it is no failure of the tracker
     */
    default RuntimeException refusal(
            final String repository, final RuntimeException failure, final String token) {
        return refusal(repository, failure, List.of(token));
    }

    /**
     * Tells whether a failure is the tracker's or its connection's: what the tracker answered as a
     * failure, an adapter that broke off or answered out of shape, or a connection that failed.
     *
     * @param failure what a call threw
     * @return true for such a failure, false for a fault of the planner's own
     */
    static boolean ofTracker(final RuntimeException failure) {
        return failure instanceof TrackerException
                || failure instanceof BuildReaderException
                || failure instanceof UncheckedIOException;
    }

    /** The refusal {@link #DEFAULT} answers, before the tracker's answer is kept on it. */
    private static RuntimeException plain(
            final String repository,
            final RuntimeException failure,
            final Collection<String> tokens) {
        if (failure instanceof StoreException refusal) {
            return refusal;
        }
        if (!ofTracker(failure)) {
            return failure;
        }
        final StoreException.Unreachable unreachable =
                new StoreException.Unreachable(
                        repository, Scrubbed.text(String.valueOf(failure.getMessage()), tokens));
        unreachable.initCause(failure);
        return unreachable;
    }
}
