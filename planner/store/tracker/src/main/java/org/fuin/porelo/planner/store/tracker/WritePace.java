package org.fuin.porelo.planner.store.tracker;

import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Supplier;
import org.fuin.porelo.forge.github.Delivery;
import org.fuin.porelo.forge.github.GitHubException;
import org.fuin.porelo.planner.store.CallPhases;
import org.fuin.porelo.wire.LimitFactors;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Keeps the writes of every save sharing one token under GitHub's limits on writes made in a burst:
 * the first {@link #BURST} go at once, so a move is written without a wait, and each later one
 * stands {@link #SPACING} after the last, whichever save makes it, the burst filling again by one
 * for each {@link #SPACING} the pace stands idle. A call that writes the same however often it is
 * made is made again after a failure on GitHub's side, a lost answer or a refusal as rate limited,
 * after the wait GitHub asked for or a backoff, at most {@link #TRIES} times in all; the tries, the
 * backoff and the longest wait follow the factor {@code retries}. A wait GitHub asks for holds
 * every save's next write. Every failure is logged with GitHub's status and words, scrubbed of the
 * token. Saves on many threads share the pace: each takes its turn in memory and waits for it
 * outside, so no save waits for another save's call to GitHub. A request that closes, reopens or
 * writes field values takes one turn, however many parts it carries; a request that writes comments
 * or makes links takes a turn for each comment or link, since GitHub counts what creates content by
 * each thing it creates, and the comments of every save sharing the token stay at most {@link
 * #COMMENTS} in any {@link #COMMENT_WINDOW}, the limit GitHub keeps on them. Requests a save sends
 * side by side take their turns in the order they start.
 */
final class WritePace {

    private static final Logger LOG = LoggerFactory.getLogger(WritePace.class);

    /** The most comments GitHub takes in any {@link #COMMENT_WINDOW}, counted by each comment. */
    static final int COMMENTS = 80;

    /** The sliding time GitHub counts the comments written in. */
    static final Duration COMMENT_WINDOW = Duration.ofSeconds(60);

    /** The writes that go at once after the pace stood idle. */
    static final int BURST = 5;

    /** The least time between two later writes, whichever save makes them. */
    static final Duration SPACING = Duration.ofSeconds(1);

    /** How often a call that may be made again is made in all, before its factor. */
    static final int TRIES = 3;

    /**
     * The longest wait before a call is made again, before its factor; a longer one GitHub asks for
     * is refused.
     */
    static final Duration MOST_WAIT = Duration.ofSeconds(60);

    /**
     * The waits before the second and the third try, when GitHub names none, before their factor;
     * each later try waits as long as the last.
     */
    private static final List<Duration> BACKOFF =
            List.of(Duration.ofSeconds(2), Duration.ofSeconds(5));

    /** Waits; a test's waits nothing. */
    @FunctionalInterface
    interface Sleeper {
        /**
         * Waits this long.
         *
         * @param wait how long
         * @throws InterruptedException when the save is stopped while it waits
         */
        void sleep(Duration wait) throws InterruptedException;
    }

    private final InstantSource clock;

    private final Sleeper sleeper;

    private final String token;

    /** How often a call that may be made again is made in all. */
    private final int tries;

    /** The longest wait before a call is made again. */
    private final Duration mostWait;

    /** The waits before each try after the first, the last standing for every later one. */
    private final List<Duration> backoff;

    /**
     * The turn the next write would take once the burst is spent, or null before the first; a turn
     * up to {@link #BURST} less one spacings before it is taken at once.
     */
    private @Nullable Instant next;

    /** Until when GitHub asked every write to wait, or null when it asked for no wait. */
    private @Nullable Instant held;

    /**
     * When each comment sent within the last {@link #COMMENT_WINDOW} went, or will go, in the order
     * taken, which is the order of time.
     */
    private final List<Instant> comments = new ArrayList<>();

    /** Until when no comment goes, after GitHub refused comments for its rate limit. */
    private @Nullable Instant commentsHeld;

    /** The least time between two later writes. */
    private final Duration spacing;

    /**
     * Makes the pace of saves with one token.
     *
     * @param clock tells the time
     * @param sleeper waits
     * @param token the person's token, scrubbed from every line logged
     * @param limits the factors the tries and their waits follow
     */
    WritePace(
            final InstantSource clock,
            final Sleeper sleeper,
            final String token,
            final LimitFactors limits) {
        this(clock, sleeper, token, limits, SPACING);
    }

    /**
     * Makes the pace of saves with one token and a spacing of its own, as a test of the limits the
     * spacing alone does not keep makes it.
     *
     * @param clock tells the time
     * @param sleeper waits
     * @param token the person's token, scrubbed from every line logged
     * @param limits the factors the tries and their waits follow
     * @param spacing the least time between two later writes
     */
    WritePace(
            final InstantSource clock,
            final Sleeper sleeper,
            final String token,
            final LimitFactors limits,
            final Duration spacing) {
        this.spacing = spacing;
        this.clock = clock;
        this.sleeper = sleeper;
        this.token = token;
        this.tries = limits.tries(TRIES);
        this.mostWait = limits.retryPause(MOST_WAIT);
        this.backoff = BACKOFF.stream().map(limits::retryPause).toList();
    }

    /**
     * Answers whether the pace serves the writes made with a token.
     *
     * @param other the token
     * @return whether it is the pace's own
     */
    boolean serves(final String other) {
        return token.equals(other);
    }

    /**
     * Makes a write at the pace, once.
     *
     * @param what the call, by its kind and the issue or project it writes
     * @param call the call
     * @param <T> its answer
     * @return its answer
     */
    <T> T once(final String what, final Supplier<T> call) {
        spaced(null, 1);
        try {
            return call.get();
        } catch (final GitHubException e) {
            heard(e);
            logged(what, e, 1, false);
            throw e;
        }
    }

    /**
     * Makes a write that writes the same however often it is made, at the pace, and again after a
     * failure that may pass.
     *
     * @param what the call, by its kind and the issue or project it writes
     * @param call the call
     * @param <T> its answer
     * @return its answer
     */
    <T> T again(final String what, final Supplier<T> call) {
        return tried(what, 1, 0, call, true);
    }

    /**
     * Makes a write GitHub may apply in part before it fails, at the pace, and again only after a
     * refusal as rate limited, which applied nothing; a failure on GitHub's side or a lost answer
     * goes to the caller at once, which reads back what was applied before it sends the rest.
     *
     * @param what the call, by its kind and the issue or project it writes
     * @param call the call
     * @param <T> its answer
     * @return its answer
     */
    <T> T limited(final String what, final Supplier<T> call) {
        return tried(what, 1, 0, call, false);
    }

    /**
     * Makes a request that links issues at the pace, taking a turn per link it makes and at least
     * one; it is made again as {@link #limited} makes one again.
     *
     * @param what the call, by its kind and the issues it writes
     * @param made the links it makes
     * @param call the call
     * @param <T> its answer
     * @return its answer
     */
    <T> T links(final String what, final int made, final Supplier<T> call) {
        return tried(what, made, 0, call, false);
    }

    /**
     * Makes a request of comments at the pace, taking a turn per comment and going only once the
     * comments sent within the last {@link #COMMENT_WINDOW} leave room for its own. It is never
     * made again here, not even after a refusal as rate limited, as GitHub may have written a part
     * of it: the caller reads back and sends only what is missing.
     *
     * @param what the call, by its kind and the issues it writes
     * @param count the comments it carries
     * @param call the call
     * @param <T> its answer
     * @return its answer
     */
    <T> T comments(final String what, final int count, final Supplier<T> call) {
        return tried(what, count, count, call, false);
    }

    /**
     * Holds every save's next comments a whole {@link #COMMENT_WINDOW} from now after GitHub
     * refused comments for its rate limit, among them as sent too quickly, which it did not write:
     * GitHub counts the comments of every writer with the token, which the pace never saw, so only
     * a whole window is sure to leave room.
     *
     * @return whether the pace holds for it; false when a window is longer than a write waits
     *     before it is made again, so the comments are refused
     */
    synchronized boolean holdComments() {
        if (COMMENT_WINDOW.compareTo(mostWait) > 0) {
            return false;
        }
        final Instant until = clock.instant().plus(COMMENT_WINDOW);
        final Instant before = commentsHeld;
        if (before == null || until.isAfter(before)) {
            commentsHeld = until;
        }
        return true;
    }

    /**
     * Waits as a write made again does after a failure that may pass, so a caller that reads back
     * what stands before it sends the rest goes at the same pace.
     *
     * @param failure the failure
     * @param attempt which try failed, from 1
     * @return false without a wait when the write is not made again
     */
    boolean pause(final GitHubException failure, final int attempt) {
        final @Nullable Duration wait = attempt < tries ? waitBefore(failure, attempt, true) : null;
        if (wait == null) {
            return false;
        }
        sleep(wait, failure);
        return true;
    }

    /**
     * Answers how often a write is made in all, after its factor; a caller that sends again what
     * GitHub did not apply sends it in at most as many rounds.
     *
     * @return the tries
     */
    int tries() {
        return tries;
    }

    /**
     * Answers the pace's time, which its waits move on.
     *
     * @return now
     */
    Instant now() {
        return clock.instant();
    }

    /**
     * Holds every save's next write for the wait GitHub asked for when it refused a part of a
     * request for its rate limit.
     *
     * @param asked the wait GitHub asked for
     * @return whether the pace holds for it; false for a wait longer than a write is made again
     *     after, so the part is refused
     */
    boolean hold(final Duration asked) {
        if (!asked.isPositive()) {
            return true;
        }
        if (asked.compareTo(mostWait) > 0) {
            return false;
        }
        holdUntil(clock.instant().plus(asked));
        return true;
    }

    /**
     * Waits until a moment, as a caller does before it reads back what GitHub may still apply.
     *
     * @param until the moment
     * @param failure what made the caller wait, thrown when the save is stopped while it waits
     */
    void waitUntil(final Instant until, final GitHubException failure) {
        final Duration wait = Duration.between(clock.instant(), until);
        if (wait.isPositive()) {
            sleep(wait, failure);
        }
    }

    private <T> T tried(
            final String what,
            final int turns,
            final int comments,
            final Supplier<T> call,
            final boolean passingAgain) {
        @Nullable GitHubException failed = null;
        for (int attempt = 1; ; attempt++) {
            spaced(failed, Math.max(1, turns));
            if (comments > 0) {
                // Counted when they go, after their turns, as GitHub counts them.
                final Duration wait = commentTurn(comments);
                if (wait.isPositive()) {
                    sleep(wait, failed);
                }
            }
            try {
                return call.get();
            } catch (final GitHubException e) {
                final boolean asked = heard(e);
                // A request of comments GitHub may have written a part of before it refused it is
                // never sent whole again; its caller reads back and sends what is missing.
                final @Nullable Duration wait =
                        attempt < tries && comments == 0
                                ? waitBefore(e, attempt, passingAgain)
                                : null;
                logged(what, e, attempt, wait != null);
                if (wait == null) {
                    throw e;
                }
                if (!asked) {
                    sleep(wait, e);
                }
                failed = e;
            }
        }
    }

    /**
     * Holds every save's next write for the wait GitHub asked for with a refusal as rate limited,
     * when that wait is one a write is made again after.
     *
     * @return whether the pace now holds for it, so the next write waits it out in its turn
     */
    private boolean heard(final GitHubException e) {
        final Duration asked = e.delay();
        if (!e.rateLimited()
                || e.delivery() != Delivery.ANSWERED
                || asked == null
                || !asked.isPositive()
                || asked.compareTo(mostWait) > 0) {
            return false;
        }
        holdUntil(clock.instant().plus(asked));
        return true;
    }

    private synchronized void holdUntil(final Instant until) {
        final Instant before = held;
        if (before == null || until.isAfter(before)) {
            held = until;
        }
    }

    /** The wait before the next try, or null when the failure does not pass. */
    private @Nullable Duration waitBefore(
            final GitHubException e, final int attempt, final boolean passingAgain) {
        final boolean limited = e.rateLimited() && e.delivery() == Delivery.ANSWERED;
        final boolean passing = e.status() == 0 || e.status() >= 500;
        if (!limited && !(passing && passingAgain)) {
            return null;
        }
        final Duration asked = e.delay();
        if (asked != null && asked.isPositive()) {
            return asked.compareTo(mostWait) <= 0 ? asked : null;
        }
        final Duration last = backoff.getLast();
        return (limited && !passing) || attempt > backoff.size() ? last : backoff.get(attempt - 1);
    }

    private void logged(
            final String what, final GitHubException e, final int attempt, final boolean again) {
        final Duration asked = e.delay();
        LOG.warn(
                "GitHub's answer to {} (try {} of {}): status {}, {}, rate limited {}, wait asked"
                        + " {}; {}: {}",
                what,
                attempt,
                tries,
                e.status(),
                e.delivery(),
                e.rateLimited(),
                asked == null ? "none" : asked.toMillis() + " ms",
                again ? "asked again" : "not asked again",
                Scrubbed.text(String.valueOf(e.getMessage()), List.of(token)));
    }

    /** Takes the next write's turns and waits for the last, outside the pace's own bookkeeping. */
    private void spaced(final @Nullable GitHubException failed, final int turns) {
        Duration wait = Duration.ZERO;
        synchronized (this) {
            for (int taken = 0; taken < turns; taken++) {
                final Duration each = turn();
                if (each.compareTo(wait) > 0) {
                    wait = each;
                }
            }
        }
        if (wait.isPositive()) {
            sleep(wait, failed);
        }
    }

    /**
     * Takes the next turn: at once while the burst lasts, else a spacing after the turn before, and
     * never before a wait GitHub asked for ends.
     *
     * @return how long the write waits for its turn
     */
    private synchronized Duration turn() {
        final Instant now = clock.instant();
        final Instant due = next == null || next.isBefore(now) ? now : next;
        Instant at = due.minus(spacing.multipliedBy(BURST - 1L));
        if (at.isBefore(now)) {
            at = now;
        }
        final Instant until = held;
        if (until != null && until.isAfter(at)) {
            at = until;
        }
        next = (at.isAfter(due) ? at : due).plus(spacing);
        return Duration.between(now, at);
    }

    /**
     * Takes the moment the next comments go: the first at which the comments counted in the window
     * before it leave room for them, never before a hold after comments refused for the rate limit
     * ends.
     *
     * @return how long the comments wait for it
     */
    private synchronized Duration commentTurn(final int count) {
        final Instant now = clock.instant();
        final Instant held = commentsHeld;
        Instant at = held != null && held.isAfter(now) ? held : now;
        // In the order they are taken, so no later window holds more than the one checked.
        if (!comments.isEmpty() && comments.getLast().isAfter(at)) {
            at = comments.getLast();
        }
        while (true) {
            final List<Instant> counted = inWindow(at);
            final int over = counted.size() + count - COMMENTS;
            if (over <= 0) {
                break;
            }
            at = counted.get(Math.min(over, counted.size()) - 1).plus(COMMENT_WINDOW);
        }
        comments.addAll(Collections.nCopies(count, at));
        return Duration.between(now, at);
    }

    /**
     * The comments counted in the window that ends at a moment, oldest first, after the pace forgot
     * those older than a window before now.
     */
    private List<Instant> inWindow(final Instant end) {
        final Instant forgotten = clock.instant().minus(COMMENT_WINDOW);
        comments.removeIf(sent -> !sent.isAfter(forgotten));
        final Instant from = end.minus(COMMENT_WINDOW);
        return comments.stream().filter(sent -> sent.isAfter(from) && !sent.isAfter(end)).toList();
    }

    private void sleep(final Duration wait, final @Nullable GitHubException failure) {
        try (CallPhases.Span pace = CallPhases.begin(CallPhases.Part.PACE)) {
            sleeper.sleep(wait);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            if (failure != null) {
                throw failure;
            }
            throw new IllegalStateException("the save was stopped while it waited for GitHub", e);
        }
    }
}
