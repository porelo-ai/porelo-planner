package org.fuin.porelo.planner.store.tracker;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.fuin.porelo.issues.api.IssueTracker;
import org.fuin.porelo.issues.api.Progress;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.model.FetchedAttachment;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.view.View;
import org.jspecify.annotations.Nullable;

/** Sends what the saves of one turn ask in shared calls, and every other call as it is. */
final class JoinedCalls implements IssueTracker {

    private final IssueTracker tracker;

    private final BoardTurns turns;

    /**
     * Joins the calls to a tracker.
     *
     * @param tracker the tracker, each of whose calls takes a turn
     * @param turns the board's turns
     */
    JoinedCalls(final IssueTracker tracker, final BoardTurns turns) {
        this.tracker = tracker;
        this.turns = turns;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <R> R read(final View<R> view, final Progress progress) {
        final @Nullable JoinedSaves saves = turns.joined();
        if (saves == null) {
            return tracker.read(view, progress);
        }
        return view instanceof View.Issues issues
                ? (R) saves.issues(issues, all -> tracker.read(all, progress))
                : saves.read(() -> tracker.read(view, progress));
    }

    @Override
    public List<BatchResult> execute(final List<Batch> batches, final Duration within) {
        final @Nullable JoinedSaves saves = turns.joined();
        return saves == null
                ? tracker.execute(batches, within)
                : saves.execute(batches, all -> tracker.execute(all, within));
    }

    /** Outside the turn and every shared call. */
    @Override
    public URI attach(
            final IssueRef issue, final Path file, final String name, final String contentType) {
        return tracker.attach(issue, file, name, contentType);
    }

    /** Outside the turn and every shared call, as an upload. */
    @Override
    public FetchedAttachment fetch(final IssueRef issue, final URI address, final Path into) {
        return tracker.fetch(issue, address, into);
    }
}
