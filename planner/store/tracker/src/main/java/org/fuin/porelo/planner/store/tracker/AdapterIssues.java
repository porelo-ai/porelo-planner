package org.fuin.porelo.planner.store.tracker;

import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Supplier;
import org.fuin.porelo.build.api.ForgeAccess;
import org.fuin.porelo.build.api.ReviewAccount;
import org.fuin.porelo.build.api.SignInGrant;
import org.fuin.porelo.issues.api.BoardChange;
import org.fuin.porelo.issues.api.BoardOutcome;
import org.fuin.porelo.issues.api.BoardSide;
import org.fuin.porelo.issues.api.CommentPage;
import org.fuin.porelo.issues.api.InstalledIssuesReader;
import org.fuin.porelo.issues.api.IssueChanges;
import org.fuin.porelo.issues.api.IssueComment;
import org.fuin.porelo.issues.api.IssueLabel;
import org.fuin.porelo.issues.api.IssuePage;
import org.fuin.porelo.issues.api.IssuesReader;
import org.fuin.porelo.issues.api.LabelChanges;
import org.fuin.porelo.issues.api.NewIssue;
import org.fuin.porelo.issues.api.TrackerIssue;
import org.jspecify.annotations.Nullable;

/**
 * One installed adapter's issues service as the tracker store asks it: started at the first
 * question and asked by one caller at a time, since a question and its answer share one connection;
 * a caller waiting for its turn can be interrupted. It is kept for every project that names the
 * adapter and closed when the planner stops.
 */
public final class AdapterIssues implements IssuesReader, AutoCloseable {

    private final Supplier<InstalledIssuesReader> start;

    private final ReentrantLock turn = new ReentrantLock();

    private @Nullable InstalledIssuesReader adapter;

    /**
     * Makes the service, starting nothing yet.
     *
     * @param start starts the adapter and completes its handshake for the issues service
     */
    public AdapterIssues(final Supplier<InstalledIssuesReader> start) {
        this.start = start;
    }

    /** Asks the adapter in this caller's turn, starting it first if it is not running. */
    private <T> T asked(final Function<InstalledIssuesReader, T> question) {
        try {
            turn.lockInterruptibly();
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            final CancellationException cancelled =
                    new CancellationException("interrupted while waiting for the adapter");
            cancelled.initCause(interrupted);
            throw cancelled;
        }
        try {
            InstalledIssuesReader now = adapter;
            if (now == null) {
                now = start.get();
                adapter = now;
            }
            return question.apply(now);
        } finally {
            turn.unlock();
        }
    }

    @Override
    public TrackerIssue issue(final ForgeAccess access, final String reference) {
        return asked(service -> service.issue(access, reference));
    }

    @Override
    public TrackerIssue create(final ForgeAccess access, final String scope, final NewIssue issue) {
        return asked(service -> service.create(access, scope, issue));
    }

    @Override
    public TrackerIssue edit(
            final ForgeAccess access,
            final String reference,
            final IssueChanges changes,
            final String version) {
        return asked(service -> service.edit(access, reference, changes, version));
    }

    @Override
    public IssueComment comment(
            final ForgeAccess access, final String reference, final String text) {
        return asked(service -> service.comment(access, reference, text));
    }

    @Override
    public CommentPage issueComments(
            final ForgeAccess access, final String reference, final @Nullable String cursor) {
        return asked(service -> service.issueComments(access, reference, cursor));
    }

    @Override
    public IssuePage board(
            final ForgeAccess access,
            final String scope,
            final BoardSide which,
            final @Nullable String board,
            final @Nullable String cursor,
            final @Nullable String since) {
        return asked(service -> service.board(access, scope, which, board, cursor, since));
    }

    @Override
    public List<@Nullable TrackerIssue> boardIssues(
            final ForgeAccess access, final String scope, final List<String> references) {
        return asked(service -> service.boardIssues(access, scope, references));
    }

    @Override
    public List<BoardOutcome> boardWrite(
            final ForgeAccess access, final String scope, final List<BoardChange> changes) {
        return asked(service -> service.boardWrite(access, scope, changes));
    }

    @Override
    public List<IssueLabel> labels(final ForgeAccess access, final String scope) {
        return asked(service -> service.labels(access, scope));
    }

    @Override
    public boolean addLabel(final ForgeAccess access, final String scope, final IssueLabel label) {
        return asked(service -> service.addLabel(access, scope, label));
    }

    @Override
    public boolean deleteLabel(final ForgeAccess access, final String scope, final String name) {
        return asked(service -> service.deleteLabel(access, scope, name));
    }

    @Override
    public @Nullable IssueLabel updateLabel(
            final ForgeAccess access,
            final String scope,
            final String name,
            final LabelChanges changes) {
        return asked(service -> service.updateLabel(access, scope, name, changes));
    }

    @Override
    public ReviewAccount account(final ForgeAccess access) {
        return asked(service -> service.account(access));
    }

    @Override
    public SignInGrant signIn(final String api, final @Nullable String clientId) {
        return asked(service -> service.signIn(api, clientId));
    }

    /** Ends the adapter's process, if one was started; the next question starts it again. */
    @Override
    public void close() {
        turn.lock();
        try {
            final InstalledIssuesReader now = adapter;
            adapter = null;
            if (now != null) {
                now.close();
            }
        } finally {
            turn.unlock();
        }
    }
}
