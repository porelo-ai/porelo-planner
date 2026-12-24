package org.fuin.porelo.planner.store.tracker;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.fuin.porelo.issues.api.IssueTracker;
import org.fuin.porelo.issues.api.Progress;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.view.View;

/**
 * An issue tracker that counts what is asked of the tracker it wraps, so that a test can say how
 * many reads and calls an operation made. A read or call that fails is counted as well: it was
 * made.
 */
public final class CountingTracker implements IssueTracker {

    private final IssueTracker inner;
    private final List<View<?>> reads = new CopyOnWriteArrayList<>();
    private final List<List<Batch>> executes = new CopyOnWriteArrayList<>();
    private final List<Duration> times = new CopyOnWriteArrayList<>();

    /**
     * Wraps a tracker.
     *
     * @param inner the tracker that does the work
     */
    public CountingTracker(final IssueTracker inner) {
        this.inner = inner;
    }

    @Override
    public <R> R read(final View<R> view, final Progress progress) {
        reads.add(view);
        return inner.read(view, progress);
    }

    @Override
    public List<BatchResult> execute(final List<Batch> batches, final Duration within) {
        executes.add(List.copyOf(batches));
        times.add(within);
        return inner.execute(batches, within);
    }

    @Override
    public java.net.URI attach(
            final org.fuin.porelo.issues.api.model.IssueRef issue,
            final java.nio.file.Path file,
            final String name,
            final String contentType) {
        return inner.attach(issue, file, name, contentType);
    }

    @Override
    public org.fuin.porelo.issues.api.model.FetchedAttachment fetch(
            final org.fuin.porelo.issues.api.model.IssueRef issue,
            final java.net.URI address,
            final java.nio.file.Path into) {
        return inner.fetch(issue, address, into);
    }

    /**
     * Every read, in the order made.
     *
     * @return the views
     */
    public List<View<?>> reads() {
        return List.copyOf(reads);
    }

    /**
     * The reads of one kind of view, in the order made.
     *
     * @param kind the view's type, such as {@code View.Issues.class}
     * @param <V> the view's type
     * @return the views of that kind
     */
    public <V extends View<?>> List<V> reads(final Class<V> kind) {
        return reads.stream().filter(kind::isInstance).map(kind::cast).toList();
    }

    /**
     * Every call of execute, in the order made, each with the batches it carried.
     *
     * @return the calls
     */
    public List<List<Batch>> executes() {
        return List.copyOf(executes);
    }

    /**
     * The time each call of execute was given, in the order made.
     *
     * @return the times
     */
    public List<Duration> times() {
        return List.copyOf(times);
    }

    /** Forgets every read and call counted so far. */
    public void reset() {
        reads.clear();
        executes.clear();
        times.clear();
    }
}
