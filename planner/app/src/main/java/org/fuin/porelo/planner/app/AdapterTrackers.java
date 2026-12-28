package org.fuin.porelo.planner.app;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.function.Supplier;
import org.fuin.porelo.build.api.BuildReaderException;
import org.fuin.porelo.issues.api.Access;
import org.fuin.porelo.issues.api.Failure;
import org.fuin.porelo.issues.api.InstalledIssueTrackers;
import org.fuin.porelo.issues.api.IssueTracker;
import org.fuin.porelo.issues.api.Progress;
import org.fuin.porelo.issues.api.TrackerException;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.model.BoardRef;
import org.fuin.porelo.issues.api.model.FetchedAttachment;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.LogText;
import org.fuin.porelo.planner.store.tracker.NamedTrackers;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The issue trackers of one installed adapter, started at the first read or write of any of its
 * boards, not when the planner starts or a board is opened: a planner whose projects name no
 * adapter, or whose vault stays locked, starts none.
 */
final class AdapterTrackers implements NamedTrackers, AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(AdapterTrackers.class);

    private final String name;

    private final Supplier<InstalledIssueTrackers> start;

    // Guarded by this.
    private @Nullable InstalledIssueTrackers started;

    // Guarded by this; kept from the last start, since the name outlives a process.
    private @Nullable String displayName;

    // Guarded by this; the reason last logged, so that one told at every question fills no log.
    private @Nullable String reason;

    // Guarded by this.
    private boolean closed;

    /**
     * Makes the trackers, starting nothing yet.
     *
     * @param name the adapter's name, as {@code planner.yml} gives it
     * @param start starts the adapter and checks it holds the issues service to its contract
     */
    AdapterTrackers(final String name, final Supplier<InstalledIssueTrackers> start) {
        this.name = name;
        this.start = start;
    }

    /** Answers the name the running adapter gives, without starting one. */
    @Override
    public synchronized @Nullable String displayName() {
        return displayName;
    }

    @Override
    public IssueTracker open(final Access access, final BoardRef board) {
        return new IssueTracker() {
            @Override
            public <R> R read(final View<R> view, final Progress progress) {
                return started().open(access, board).read(view, progress);
            }

            @Override
            public List<BatchResult> execute(final List<Batch> batches, final Duration within) {
                return started().open(access, board).execute(batches, within);
            }

            @Override
            public java.net.URI attach(
                    final IssueRef issue,
                    final Path file,
                    final String name,
                    final String contentType) {
                return started().open(access, board).attach(issue, file, name, contentType);
            }

            @Override
            public FetchedAttachment fetch(
                    final IssueRef issue, final java.net.URI address, final Path into) {
                return started().open(access, board).fetch(issue, address, into);
            }
        };
    }

    /**
     * Answers the running adapter, starting it when no start has held yet; a start that failed is
     * tried again at the next question, as an adapter installed meanwhile is then found.
     */
    private synchronized InstalledIssueTrackers started() {
        if (closed) {
            throw new TrackerException(
                    new Failure.Unreachable(
                            "The issue tracker adapter is closed; nothing was sent"));
        }
        InstalledIssueTrackers running = started;
        if (running == null) {
            try {
                running = start.get();
            } catch (final BuildReaderException e) {
                // The failure's words may name the adapter's path below the person's account, and
                // the message reaches the window; the log alone tells them.
                final String told = String.valueOf(e.getMessage());
                if (!told.equals(reason)) {
                    LOG.warn(
                            "The issue tracker adapter {} did not start: {}",
                            name,
                            LogText.of(told));
                    reason = told;
                }
                throw new TrackerException(
                        new Failure.Unreachable(
                                "The issue tracker adapter " + name + " did not start"),
                        e);
            }
            started = running;
            reason = null;
            displayName = running.displayName();
        }
        return running;
    }

    /** Ends the adapter if it was started; no adapter starts after this. */
    @Override
    public void close() {
        final InstalledIssueTrackers running;
        synchronized (this) {
            closed = true;
            running = started;
            started = null;
        }
        if (running != null) {
            running.close();
        }
    }
}
