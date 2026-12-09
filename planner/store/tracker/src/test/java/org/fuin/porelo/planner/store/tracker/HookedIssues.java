package org.fuin.porelo.planner.store.tracker;

import java.util.List;
import java.util.function.Consumer;
import org.fuin.porelo.build.api.ForgeAccess;
import org.fuin.porelo.build.api.ReviewAccount;
import org.fuin.porelo.issues.api.BoardChange;
import org.fuin.porelo.issues.api.BoardOutcome;
import org.fuin.porelo.issues.api.BoardSide;
import org.fuin.porelo.issues.api.CommentPage;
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
 * The fake tracker with a hook that runs after each page of a board or a list it answered, on the
 * thread that asked, so a test can hold one read while another runs to its end.
 */
final class HookedIssues implements IssuesReader {

    private final FakeIssues fake;

    private volatile @Nullable Consumer<BoardSide> afterPage;

    /**
     * Wraps the fake.
     *
     * @param fake the tracker answering every call
     */
    HookedIssues(final FakeIssues fake) {
        this.fake = fake;
    }

    /**
     * Runs the hook after each page answered from now on, given the side the page is of.
     *
     * @param hook the hook, or null for none
     * @return this
     */
    HookedIssues afterEachPage(final @Nullable Consumer<BoardSide> hook) {
        this.afterPage = hook;
        return this;
    }

    @Override
    public TrackerIssue issue(final ForgeAccess access, final String reference) {
        return fake.issue(access, reference);
    }

    @Override
    public TrackerIssue create(final ForgeAccess access, final String scope, final NewIssue issue) {
        return fake.create(access, scope, issue);
    }

    @Override
    public TrackerIssue edit(
            final ForgeAccess access,
            final String reference,
            final IssueChanges changes,
            final String version) {
        return fake.edit(access, reference, changes, version);
    }

    @Override
    public IssueComment comment(
            final ForgeAccess access, final String reference, final String body) {
        return fake.comment(access, reference, body);
    }

    @Override
    public CommentPage issueComments(
            final ForgeAccess access, final String reference, final @Nullable String cursor) {
        return fake.issueComments(access, reference, cursor);
    }

    @Override
    public IssuePage board(
            final ForgeAccess access,
            final String scope,
            final BoardSide side,
            final @Nullable String board,
            final @Nullable String cursor,
            final @Nullable String since) {
        final IssuePage page = fake.board(access, scope, side, board, cursor, since);
        final Consumer<BoardSide> hook = afterPage;
        if (hook != null) {
            hook.accept(side);
        }
        return page;
    }

    @Override
    public org.fuin.porelo.issues.api.UnlistedPage unlisted(
            final ForgeAccess access,
            final String board,
            final List<String> scopes,
            final java.util.Map<String, String> since,
            final @Nullable String cursor) {
        final org.fuin.porelo.issues.api.UnlistedPage page =
                fake.unlisted(access, board, scopes, since, cursor);
        final Consumer<BoardSide> hook = afterPage;
        if (hook != null) {
            hook.accept(BoardSide.UNLISTED);
        }
        return page;
    }

    @Override
    public List<@Nullable TrackerIssue> boardIssues(
            final ForgeAccess access, final String scope, final List<String> references) {
        return fake.boardIssues(access, scope, references);
    }

    @Override
    public List<BoardOutcome> boardWrite(
            final ForgeAccess access, final String board, final List<BoardChange> changes) {
        return fake.boardWrite(access, board, changes);
    }

    @Override
    public List<IssueLabel> labels(final ForgeAccess access, final String scope) {
        return fake.labels(access, scope);
    }

    @Override
    public boolean addLabel(final ForgeAccess access, final String scope, final IssueLabel label) {
        return fake.addLabel(access, scope, label);
    }

    @Override
    public boolean deleteLabel(final ForgeAccess access, final String scope, final String name) {
        return fake.deleteLabel(access, scope, name);
    }

    @Override
    public @Nullable IssueLabel updateLabel(
            final ForgeAccess access,
            final String scope,
            final String name,
            final LabelChanges changes) {
        return fake.updateLabel(access, scope, name, changes);
    }

    @Override
    public ReviewAccount account(final ForgeAccess access) {
        return fake.account(access);
    }
}
