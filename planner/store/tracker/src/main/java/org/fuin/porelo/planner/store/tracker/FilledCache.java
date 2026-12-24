package org.fuin.porelo.planner.store.tracker;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Supplier;
import org.fuin.porelo.issues.api.Failure;
import org.fuin.porelo.issues.api.IssueTracker;
import org.fuin.porelo.issues.api.Progress;
import org.fuin.porelo.issues.api.TrackerException;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.command.CommandResult;
import org.fuin.porelo.issues.api.model.FetchedAttachment;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.view.View;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fills the adapter's cache when it holds none: a call the adapter answers {@code notLoaded} to (a
 * view other than the whole board, or a batch not written for it) is followed by one whole board,
 * which fills the cache, and asked again once. A second {@code notLoaded} right after the fill, or
 * a {@code notLoaded} to the fill itself, is a fault of the adapter, refused as such and never
 * asked a third time.
 *
 * <p>One fill runs at a time: calls that meet {@code notLoaded} while a fill or a whole read of the
 * caller's own runs wait for it and ask again, and a call sent before a read that filled the cache
 * ended asks again without a fill of its own. No lock is held while the adapter is asked: a call
 * waits for a fill only as long as the fill's own read runs.
 */
final class FilledCache implements IssueTracker {

    private static final Logger LOG = LoggerFactory.getLogger(FilledCache.class);

    private final IssueTracker tracker;

    /** The board's turns: a call gives its own up while it waits for a fill. */
    private final BoardTurns turns;

    /** Guards {@link #running} and {@link #filled}. */
    private final Object fills = new Object();

    /** The read that fills the cache under way, which a call that meets notLoaded waits for. */
    private @Nullable CompletableFuture<@Nullable Void> running;

    /** How many reads ended with the cache filled: fills and whole reads of the caller's own. */
    private long filled;

    /**
     * Fills the cache of the given tracker on demand.
     *
     * @param tracker the adapter's tracker
     */
    FilledCache(final IssueTracker tracker) {
        this(tracker, new BoardTurns());
    }

    /**
     * Fills the cache of the given tracker on demand, outside the turn of the call that needs it.
     *
     * @param tracker the adapter's tracker, each of whose calls takes a turn
     * @param turns the board's turns
     */
    FilledCache(final IssueTracker tracker, final BoardTurns turns) {
        this.tracker = Objects.requireNonNull(tracker, "tracker");
        this.turns = Objects.requireNonNull(turns, "turns");
    }

    @Override
    public <R> R read(final View<R> view, final Progress progress) {
        if (view instanceof View.WholeBoard || view instanceof View.Reload) {
            // A whole read is the fill: its notLoaded is its caller's, never followed by another.
            return whole(view, progress);
        }
        return asked(view.getClass().getSimpleName(), () -> tracker.read(view, progress));
    }

    /** Nothing was uploaded where the adapter answers notLoaded, so the call is sent again. */
    @Override
    public URI attach(
            final IssueRef issue, final Path file, final String name, final String contentType) {
        return asked("Attach", () -> tracker.attach(issue, file, name, contentType));
    }

    @Override
    public FetchedAttachment fetch(final IssueRef issue, final URI address, final Path into) {
        return asked("Fetch", () -> tracker.fetch(issue, address, into));
    }

    /** Asks, and once more after a fill where the adapter answers that it holds no cache. */
    private <R> R asked(final String call, final Supplier<R> ask) {
        final long sent = filledSoFar();
        try {
            return ask.get();
        } catch (final TrackerException e) {
            if (!(e.failure() instanceof Failure.NotLoaded)) {
                throw e;
            }
            fill(call, sent);
            try {
                return ask.get();
            } catch (final TrackerException again) {
                throw refusedAgain(again, call);
            }
        }
    }

    @Override
    public List<BatchResult> execute(final List<Batch> batches, final Duration within) {
        final long sent = filledSoFar();
        final List<BatchResult> results = tracker.execute(batches, within);
        final List<Integer> unloaded = new ArrayList<>();
        for (int at = 0; at < results.size(); at++) {
            if (notLoaded(results.get(at))) {
                unloaded.add(at);
            }
        }
        if (unloaded.isEmpty()) {
            return results;
        }
        // While every batch was answered notLoaded nothing of the call is written, so a failure is
        // the call's own; once a batch is answered otherwise, its answer stands and a failure is
        // told on the batches resent alone.
        final boolean none = unloaded.size() == results.size();
        final List<BatchResult> answer = new ArrayList<>(results);
        try {
            fill("Execute", sent);
        } catch (final RuntimeException e) {
            if (none) {
                throw e;
            }
            // The fill sent nothing of the batches answered notLoaded.
            final Failure why = failureOf(e);
            unloaded.forEach(at -> answer.set(at, notWritten(batches.get(at), why)));
            return List.copyOf(answer);
        }
        // Nothing of a batch answered notLoaded was written, so it is sent again as it was. The
        // batches of a call are independent of each other, so writing these after the others
        // changes nothing of what they are judged on.
        final List<Batch> again = unloaded.stream().map(batches::get).toList();
        final List<BatchResult> resent;
        try {
            // With the whole time again: what the fill took was none of the tracker's write.
            resent = tracker.execute(again, within);
        } catch (final RuntimeException e) {
            if (none) {
                throw e;
            }
            unloaded.forEach(at -> answer.set(at, unanswered(batches.get(at), e)));
            return List.copyOf(answer);
        }
        if (resent.size() != again.size()) {
            if (none) {
                // The run checks the answer against the batches sent and tells it unknown.
                return resent;
            }
            final IllegalStateException wrong =
                    new IllegalStateException("The adapter answered other batches than were sent.");
            unloaded.forEach(at -> answer.set(at, unanswered(batches.get(at), wrong)));
            return List.copyOf(answer);
        }
        if (none && resent.stream().allMatch(FilledCache::notLoaded)) {
            throw new TrackerException(new Failure.Internal(againWords("Execute")));
        }
        for (int i = 0; i < unloaded.size(); i++) {
            final BatchResult result = resent.get(i);
            final int at = unloaded.get(i);
            answer.set(
                    at,
                    notLoaded(result)
                            ? notWritten(
                                    batches.get(at), new Failure.Internal(againWords("Execute")))
                            : result);
        }
        return List.copyOf(answer);
    }

    /** A whole read of the caller's, which fills the cache as a fill does and is waited for so. */
    private <R> R whole(final View<R> view, final Progress progress) {
        final CompletableFuture<@Nullable Void> mine = new CompletableFuture<>();
        synchronized (fills) {
            if (running == null) {
                running = mine;
            }
        }
        final R read;
        try {
            read = tracker.read(view, progress);
        } catch (final RuntimeException | Error e) {
            ended(mine, fillFailed(e, view.getClass().getSimpleName()));
            throw e;
        }
        ended(mine, null);
        return read;
    }

    /**
     * Fills the cache for a call sent when {@code sent} reads had filled it: not at all when a read
     * filled it since, by waiting for the fill under way, or by one whole read of its own.
     */
    private void fill(final String call, final long sent) {
        turns.aside(
                () -> {
                    filled(call, sent);
                    return null;
                });
    }

    private void filled(final String call, final long sent) {
        final CompletableFuture<@Nullable Void> mine;
        final boolean leads;
        synchronized (fills) {
            if (filled != sent) {
                // A read filled the cache after the call was sent: the call is asked again.
                return;
            }
            final CompletableFuture<@Nullable Void> under = running;
            leads = under == null;
            mine = under == null ? new CompletableFuture<>() : under;
            running = mine;
        }
        if (!leads) {
            awaited(mine);
            return;
        }
        LOG.info(
                "The adapter holds no cache for {}: reading the whole board to fill it, then asking"
                        + " again",
                call);
        try {
            tracker.read(new View.WholeBoard());
        } catch (final RuntimeException | Error e) {
            final Throwable told = fillFailed(e, call);
            ended(mine, told);
            throw unchecked(told);
        }
        ended(mine, null);
    }

    /** Ends a read that fills the cache, telling each call that waits for it. */
    private void ended(
            final CompletableFuture<@Nullable Void> read, final @Nullable Throwable failed) {
        synchronized (fills) {
            if (failed == null) {
                filled++;
            }
            if (running == read) {
                running = null;
            }
        }
        if (failed == null) {
            read.complete(null);
        } else {
            read.completeExceptionally(failed);
        }
    }

    private long filledSoFar() {
        synchronized (fills) {
            return filled;
        }
    }

    /** Waits for the fill under way, failing as it failed. */
    private static void awaited(final CompletableFuture<@Nullable Void> fill) {
        try {
            fill.get();
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TrackerException(
                    new Failure.Unreachable(
                            "Interrupted while waiting for the adapter's cache to be filled"),
                    e);
        } catch (final ExecutionException e) {
            throw unchecked(Objects.requireNonNull(e.getCause()));
        }
    }

    /**
     * The failure of a read that fills the cache as a call is told it: a notLoaded refused as the
     * adapter's fault, any other failure as it is.
     */
    private static Throwable fillFailed(final Throwable e, final String call) {
        if (e instanceof TrackerException refused
                && refused.failure() instanceof Failure.NotLoaded) {
            return new TrackerException(
                    new Failure.Internal(
                            "The adapter answered WholeBoard notLoaded when it was read to fill"
                                    + " its cache for "
                                    + call),
                    e);
        }
        return e;
    }

    private static RuntimeException unchecked(final Throwable e) {
        if (e instanceof RuntimeException runtime) {
            return runtime;
        }
        if (e instanceof Error error) {
            throw error;
        }
        return new IllegalStateException(e);
    }

    private static boolean notLoaded(final BatchResult result) {
        return result instanceof BatchResult.NotWritten not
                && not.why() instanceof Failure.NotLoaded;
    }

    private static BatchResult notWritten(final Batch batch, final Failure why) {
        return new BatchResult.NotWritten(batch.id(), null, why);
    }

    /**
     * A resent batch whose call failed: not written when the failure comes before anything is sent,
     * unknown otherwise, so a create is never sent again unseen.
     */
    private static BatchResult unanswered(final Batch batch, final RuntimeException e) {
        if (e instanceof TrackerException refused && PlanRun.unsent(refused.failure())) {
            return notWritten(batch, refused.failure());
        }
        final Failure why = failureOf(e);
        return new BatchResult.Written(
                batch.id(),
                batch.commands().stream()
                        .<CommandResult>map(command -> new CommandResult.Unknown(command.id(), why))
                        .toList(),
                Map.of(),
                Map.of(),
                List.of());
    }

    /** The failure a fill's exception tells, for the batches it leaves unsent. */
    private static Failure failureOf(final RuntimeException e) {
        if (e instanceof TrackerException refused) {
            return refused.failure();
        }
        return new Failure.Internal(
                "Filling the adapter's cache failed: " + e.getClass().getSimpleName());
    }

    private static String againWords(final String call) {
        return "The adapter answered " + call + " notLoaded again right after its cache was filled";
    }

    private static TrackerException refusedAgain(final TrackerException e, final String call) {
        if (e.failure() instanceof Failure.NotLoaded) {
            return new TrackerException(new Failure.Internal(againWords(call)), e);
        }
        return e;
    }
}
