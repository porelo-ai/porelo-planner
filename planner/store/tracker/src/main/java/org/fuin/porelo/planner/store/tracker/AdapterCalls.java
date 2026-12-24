package org.fuin.porelo.planner.store.tracker;

import java.util.List;
import java.util.function.Supplier;
import org.fuin.porelo.issues.api.Failure;
import org.fuin.porelo.issues.api.TrackerException;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.planner.store.Traces;
import org.jspecify.annotations.Nullable;

/**
 * Tells each call of an issue tracker's adapter as one step, with how it ended: the contract's own
 * names and numbers alone, never a word of the tracker's.
 */
final class AdapterCalls {

    private static final String SERVICE = "issues";

    private AdapterCalls() {}

    /**
     * Tells a read.
     *
     * @param view the contract's name of what is read
     * @param host the tracker's host, or null for an address without one
     * @param call the read
     * @param <T> what it answers
     * @return what it answered
     */
    static <T extends @Nullable Object> T read(
            final String view, final @Nullable String host, final Supplier<T> call) {
        return Traces.during(
                Traces.Kind.ADAPTER,
                SERVICE + "/read",
                step -> {
                    begun(step, "read", view, host);
                    return answered(step, call);
                });
    }

    /**
     * Tells a write.
     *
     * @param host the tracker's host, or null for an address without one
     * @param batches what is written
     * @param call the write
     * @return what the tracker answered
     */
    static List<BatchResult> execute(
            final @Nullable String host,
            final List<Batch> batches,
            final Supplier<List<BatchResult>> call) {
        return Traces.during(
                Traces.Kind.ADAPTER,
                SERVICE + "/execute",
                step -> {
                    begun(step, "execute", "execute", host);
                    step.says(
                            Traces.Fact.COMMANDS,
                            batches.stream().mapToLong(batch -> batch.commands().size()).sum());
                    final List<BatchResult> results = answered(step, call);
                    results.forEach(result -> judged(step, result));
                    return results;
                });
    }

    /**
     * Tells an upload or a download, never the file's name or address.
     *
     * @param method the contract's name of the call
     * @param host the tracker's host, or null for an address without one
     * @param call the transfer
     * @param <T> what it answers
     * @return what it answered
     */
    static <T extends @Nullable Object> T transfer(
            final String method, final @Nullable String host, final Supplier<T> call) {
        return Traces.during(
                Traces.Kind.ADAPTER,
                SERVICE + "/" + method,
                step -> {
                    begun(step, method, method, host);
                    return answered(step, call);
                });
    }

    private static void begun(
            final Traces.Step step,
            final String method,
            final String view,
            final @Nullable String host) {
        step.says(Traces.Fact.SERVICE, SERVICE);
        step.says(Traces.Fact.METHOD, method);
        step.says(Traces.Fact.VIEW, view);
        if (host != null) {
            step.says(Traces.Fact.HOST, host);
        }
    }

    private static <T extends @Nullable Object> T answered(
            final Traces.Step step, final Supplier<T> call) {
        try {
            return call.get();
        } catch (final TrackerException refused) {
            failed(step, refused.failure());
            throw refused;
        }
    }

    private static void judged(final Traces.Step step, final BatchResult result) {
        switch (result) {
            case BatchResult.NotWritten none -> failed(step, none.why());
            case BatchResult.Conflict other -> step.failed("Conflict");
            default -> {}
        }
    }

    private static void failed(final Traces.Step step, final Failure why) {
        if (why instanceof Failure.RateLimited limited) {
            step.says(Traces.Fact.RETRY_AFTER, limited.retryAfter().toSeconds());
        }
        step.failed(why.getClass().getSimpleName());
    }
}
