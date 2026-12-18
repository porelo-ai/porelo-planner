package org.fuin.porelo.planner.store.tracker;

import java.time.Duration;
import java.util.List;
import org.fuin.porelo.issues.api.Failure;
import org.fuin.porelo.issues.api.IssueTracker;
import org.fuin.porelo.issues.api.Progress;
import org.fuin.porelo.issues.api.TrackerException;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.view.View;

/**
 * An adapter that holds no cache until a whole board is read: it answers {@code notLoaded} to every
 * other view and to every batch until then, as an adapter just started does, and holds none again
 * once {@link #drop()} is called, as an adapter restarted does.
 */
final class ColdCache implements IssueTracker {

    private final IssueTracker inner;

    private volatile boolean held;

    /**
     * Wraps the tracker that answers once the cache is held.
     *
     * @param inner the tracker
     */
    ColdCache(final IssueTracker inner) {
        this.inner = inner;
    }

    /** Drops the cache, as a restart of the adapter does. */
    void drop() {
        held = false;
    }

    @Override
    public <R> R read(final View<R> view, final Progress progress) {
        if (view instanceof View.WholeBoard || view instanceof View.Reload) {
            final R read = inner.read(view, progress);
            held = true;
            return read;
        }
        if (!held) {
            throw new TrackerException(new Failure.NotLoaded("no cache held"));
        }
        return inner.read(view, progress);
    }

    @Override
    public List<BatchResult> execute(final List<Batch> batches, final Duration within) {
        if (!held) {
            return batches.stream()
                    .<BatchResult>map(
                            batch ->
                                    new BatchResult.NotWritten(
                                            batch.id(), null, new Failure.NotLoaded("no cache")))
                    .toList();
        }
        return inner.execute(batches, within);
    }
}
