package org.fuin.porelo.forge.github;

import java.time.Duration;
import java.time.Instant;

/** Makes the forge client's failures in a test, whose constructors only its package reaches. */
public final class GitHubExceptions {

    /** The wait the client takes after a rate limit whose answer names none. */
    public static final Duration WITHOUT_A_WORD = Duration.ofMinutes(1);

    private GitHubExceptions() {}

    /**
     * A refusal GitHub marks as rate limited, with the wait it names.
     *
     * @param status the HTTP status
     * @param message its words
     * @param wait how long GitHub asks to wait
     * @return the failure
     */
    public static GitHubException rateLimited(
            final int status, final String message, final Duration wait) {
        return new GitHubException(
                status,
                message,
                Delivery.ANSWERED,
                new RateLimit(5000L, 0L, Instant.now().plus(wait), wait),
                true,
                null,
                false,
                WITHOUT_A_WORD);
    }

    /**
     * A refusal GitHub does not mark as rate limited.
     *
     * @param status the HTTP status
     * @param message its words
     * @return the failure
     */
    public static GitHubException refused(final int status, final String message) {
        return new GitHubException(
                status,
                message,
                Delivery.ANSWERED,
                new RateLimit(5000L, 4000L, Instant.now().plusSeconds(3600), null),
                false,
                null,
                false,
                null);
    }

    /**
     * A call sent to GitHub that gave no answer, so whether GitHub took it is unknown.
     *
     * @param message its words
     * @return the failure
     */
    public static GitHubException unanswered(final String message) {
        return new GitHubException(
                0, message, Delivery.SENT_UNANSWERED, null, false, null, false, null);
    }

    /**
     * A call that never reached GitHub.
     *
     * @param message its words
     * @return the failure
     */
    public static GitHubException notSent(final String message) {
        return new GitHubException(0, message, Delivery.NOT_SENT, null, false, null, false, null);
    }

    /**
     * A failure on GitHub's side marked as rate limited, which asks for a wait.
     *
     * @param wait the wait asked for
     * @return the failure
     */
    public static GitHubException resting(final java.time.Duration wait) {
        return new GitHubException(
                503,
                "unavailable",
                Delivery.ANSWERED,
                new RateLimit(5000L, 4000L, Instant.now().plus(wait), wait),
                true,
                null,
                false,
                wait);
    }
}
