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
import org.fuin.porelo.issues.api.ForgeIssuesRefused;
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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One installed adapter's issues service as the tracker store asks it: started at the first
 * question and asked by one caller at a time, since a question and its answer share one connection;
 * a caller waiting for its turn can be interrupted. It is kept for every project that names the
 * adapter and closed when the planner stops. Each question is logged with what it asked, what came
 * back and how long it took, its wait for the turn apart, so a slow read shows where its time goes.
 */
public final class AdapterIssues implements IssuesReader, AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(AdapterIssues.class);

    private final Supplier<InstalledIssuesReader> start;

    private final ReentrantLock turn = new ReentrantLock();

    private volatile @Nullable InstalledIssuesReader adapter;

    /** Set by {@link #close()}: no question reaches the adapter from then on. */
    private volatile boolean closed;

    /** Whether the question under way is a write, which a stop waits for. */
    private volatile boolean writing;

    /** How long a stop waits for a write under way. */
    private static final long WRITE_WAIT_SECONDS = 30;

    /** The questions that write: a stop waits for one under way and cuts off any other. */
    private static final List<String> WRITES =
            List.of(
                    "Create",
                    "Edit",
                    "Comment",
                    "BoardWrite",
                    "AddLabel",
                    "DeleteLabel",
                    "UpdateLabel");

    /**
     * Makes the service, starting nothing yet.
     *
     * @param start starts the adapter and completes its handshake for the issues service
     */
    public AdapterIssues(final Supplier<InstalledIssuesReader> start) {
        this(start, System::nanoTime);
    }

    /** The clock of the tracker's limit, in nanoseconds. */
    private final java.util.function.LongSupplier nanos;

    /** How long a limit the tracker named no time for is waited out. */
    private static final long UNTIMED_LIMIT_SECONDS = 60;

    /** The longest wait a tracker's limit is held to, whatever time it names. */
    private static final long LONGEST_LIMIT_SECONDS = 15 * 60;

    /** When each forge's API may be asked again, by {@link #nanos}; absent while it set none. */
    private final java.util.concurrent.ConcurrentHashMap<String, Long> notBefore =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Starts the adapter on the first question, with the clock its limit is told by.
     *
     * @param start starts the installed adapter
     * @param nanos the clock, in nanoseconds
     */
    AdapterIssues(
            final Supplier<InstalledIssuesReader> start,
            final java.util.function.LongSupplier nanos) {
        this.start = start;
        this.nanos = nanos;
    }

    /** Asks the adapter in this caller's turn, and logs the question with its answer. */
    private <T extends @Nullable Object> T asked(
            final String api,
            final String what,
            final Function<InstalledIssuesReader, T> question,
            final Function<T, String> answered) {
        final long asked = System.nanoTime();
        final long[] began = {asked};
        final T answer;
        try {
            answer = asked(api, question, began, write(what));
        } catch (final RuntimeException e) {
            // Only the failure's kind: its words are the adapter's, which the store logs itself.
            LOG.info(
                    "The adapter did not answer {} after {} ms ({} ms waited for its turn): {}",
                    what,
                    millis(began[0], System.nanoTime()),
                    millis(asked, began[0]),
                    e.getClass().getSimpleName());
            throw e;
        }
        LOG.info(
                "The adapter answered {} in {} ms ({} ms waited for its turn): {}",
                what,
                millis(began[0], System.nanoTime()),
                millis(asked, began[0]),
                described(answered, answer));
        return answer;
    }

    /** What an answer holds, for the log; a write done is never told as failed for its words. */
    private static <T extends @Nullable Object> String described(
            final Function<T, String> answered, final T answer) {
        try {
            return answered.apply(answer);
        } catch (final RuntimeException e) {
            return "an answer not described (" + e.getClass().getSimpleName() + ")";
        }
    }

    private static long millis(final long from, final long to) {
        return (to - from) / 1_000_000L;
    }

    private static boolean write(final String what) {
        for (final String kind : WRITES) {
            if (what.equals(kind) || what.startsWith(kind + " ")) {
                return true;
            }
        }
        return false;
    }

    /** Asks the adapter in this caller's turn, starting it first if it is not running. */
    private <T extends @Nullable Object> T asked(
            final String api,
            final Function<InstalledIssuesReader, T> question,
            final long[] began,
            final boolean write) {
        try {
            turn.lockInterruptibly();
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            final CancellationException cancelled =
                    new CancellationException("interrupted while waiting for the adapter");
            cancelled.initCause(interrupted);
            throw cancelled;
        }
        began[0] = System.nanoTime();
        try {
            if (closed) {
                throw new CancellationException("the planner stops; the adapter is not asked");
            }
            writing = write;
            final Long limit = notBefore.get(api);
            if (limit != null) {
                final long left = limit - nanos.getAsLong();
                if (left > 0) {
                    final long seconds = (left + 999_999_999L) / 1_000_000_000L;
                    // Asking inside the tracker's limit keeps it from running out.
                    LOG.info(
                            "The tracker's limit holds {} s more; the adapter is not asked",
                            seconds);
                    throw ForgeIssuesRefused.rateLimited(seconds);
                }
                notBefore.remove(api, limit);
            }
            InstalledIssuesReader now = adapter;
            if (now == null) {
                now = start.get();
                if (closed) {
                    // The stop came while it started: it ends here, never left running.
                    now.close();
                    throw new CancellationException("the planner stops; the adapter is not asked");
                }
                adapter = now;
            }
            return question.apply(now);
        } catch (final ForgeIssuesRefused refused) {
            if (refused.reason() == ForgeIssuesRefused.Reason.RATE_LIMITED
                    && !notBefore.containsKey(api)) {
                final long seconds =
                        refused.retryAfterSeconds() > 0
                                ? Math.min(refused.retryAfterSeconds(), LONGEST_LIMIT_SECONDS)
                                : UNTIMED_LIMIT_SECONDS;
                notBefore.putIfAbsent(api, nanos.getAsLong() + seconds * 1_000_000_000L);
            }
            throw refused;
        } finally {
            writing = false;
            turn.unlock();
        }
    }

    @Override
    public TrackerIssue issue(final ForgeAccess access, final String reference) {
        return asked(
                access.api(),
                "Issue",
                service -> service.issue(access, reference),
                AdapterIssues::one);
    }

    @Override
    public TrackerIssue create(final ForgeAccess access, final String scope, final NewIssue issue) {
        return asked(
                access.api(),
                "Create in " + scope,
                service -> service.create(access, scope, issue),
                AdapterIssues::one);
    }

    @Override
    public TrackerIssue edit(
            final ForgeAccess access,
            final String reference,
            final IssueChanges changes,
            final String version) {
        return asked(
                access.api(),
                "Edit",
                service -> service.edit(access, reference, changes, version),
                AdapterIssues::one);
    }

    @Override
    public IssueComment comment(
            final ForgeAccess access, final String reference, final String text) {
        return asked(
                access.api(),
                "Comment",
                service -> service.comment(access, reference, text),
                answer -> "a comment");
    }

    @Override
    public CommentPage issueComments(
            final ForgeAccess access, final String reference, final @Nullable String cursor) {
        return asked(
                access.api(),
                "IssueComments" + (cursor == null ? "" : " after a cursor"),
                service -> service.issueComments(access, reference, cursor),
                answer -> "comments");
    }

    @Override
    public IssuePage board(
            final ForgeAccess access,
            final String scope,
            final BoardSide which,
            final @Nullable String board,
            final @Nullable String cursor,
            final @Nullable String since) {
        return asked(
                access.api(),
                "Board "
                        + which
                        + " of "
                        + scope
                        + (cursor == null ? ", first page" : ", a later page")
                        + (since == null ? "" : ", since a token"),
                service -> service.board(access, scope, which, board, cursor, since),
                AdapterIssues::page);
    }

    @Override
    public org.fuin.porelo.issues.api.UnlistedPage unlisted(
            final ForgeAccess access,
            final String board,
            final List<String> scopes,
            final java.util.Map<String, String> since,
            final @Nullable String cursor) {
        return asked(
                access.api(),
                "Unlisted of "
                        + scopes.size()
                        + " repositories"
                        + (cursor == null ? ", first page" : ", a later page")
                        + (since.isEmpty() ? "" : ", " + since.size() + " since a token"),
                service -> service.unlisted(access, board, scopes, since, cursor),
                AdapterIssues::lists);
    }

    @Override
    public List<@Nullable TrackerIssue> boardIssues(
            final ForgeAccess access, final String scope, final List<String> references) {
        return asked(
                access.api(),
                "BoardIssues of " + references.size() + " issues",
                service -> service.boardIssues(access, scope, references),
                answer -> answer.size() + " answers");
    }

    @Override
    public List<BoardOutcome> boardWrite(
            final ForgeAccess access, final String scope, final List<BoardChange> changes) {
        return asked(
                access.api(),
                "BoardWrite of " + changes.size() + " changes",
                service -> service.boardWrite(access, scope, changes),
                answer -> answer.size() + " outcomes");
    }

    @Override
    public List<IssueLabel> labels(final ForgeAccess access, final String scope) {
        return asked(
                access.api(),
                "Labels of " + scope,
                service -> service.labels(access, scope),
                answer -> answer.size() + " labels");
    }

    @Override
    public boolean addLabel(final ForgeAccess access, final String scope, final IssueLabel label) {
        return asked(
                access.api(),
                "AddLabel in " + scope,
                service -> service.addLabel(access, scope, label),
                String::valueOf);
    }

    @Override
    public boolean deleteLabel(final ForgeAccess access, final String scope, final String name) {
        return asked(
                access.api(),
                "DeleteLabel in " + scope,
                service -> service.deleteLabel(access, scope, name),
                String::valueOf);
    }

    @Override
    public @Nullable IssueLabel updateLabel(
            final ForgeAccess access,
            final String scope,
            final String name,
            final LabelChanges changes) {
        return asked(
                access.api(),
                "UpdateLabel in " + scope,
                service -> service.updateLabel(access, scope, name, changes),
                answer -> answer == null ? "none" : "a label");
    }

    @Override
    public ReviewAccount account(final ForgeAccess access) {
        return asked(
                access.api(),
                "Account",
                service -> service.account(access),
                answer -> "an account");
    }

    @Override
    public SignInGrant signIn(final String api, final @Nullable String clientId) {
        return asked(api, "SignIn", service -> service.signIn(api, clientId), answer -> "a grant");
    }

    /** An issue answered, never with its words. */
    private static String one(final TrackerIssue issue) {
        return "an issue";
    }

    /** A page answered: unchanged, or its issues and whether another follows. */
    private static String page(final IssuePage page) {
        if (page.unchanged()) {
            return "unchanged";
        }
        return (page.delta() ? "a delta of " : "")
                + page.issues().size()
                + " issues"
                + (page.delta() ? ", " + page.gone().size() + " gone" : "")
                + (page.cursor() == null ? ", the last page" : ", another page follows");
    }

    private static String lists(final org.fuin.porelo.issues.api.UnlistedPage page) {
        if (page.cursor() != null) {
            return page.issues().size() + " issues, another page follows";
        }
        final java.util.Map<String, Long> outcomes =
                page.lists().stream()
                        .collect(
                                java.util.stream.Collectors.groupingBy(
                                        list ->
                                                list.refused() != null
                                                        ? "refused"
                                                        : list.unchanged()
                                                                ? "unchanged"
                                                                : list.delta() ? "delta" : "whole",
                                        java.util.TreeMap::new,
                                        java.util.stream.Collectors.counting()));
        return page.issues().size() + " issues, the last page; lists " + outcomes;
    }

    /**
     * Ends the adapter's process at once, cutting off a read under way, and refuses every question
     * from then on; only a write under way is waited for, so it is never cut off with its request
     * out.
     */
    @Override
    public void close() {
        closed = true;
        boolean held = turn.tryLock();
        try {
            if (!held && writing) {
                LOG.info("The planner stops; a write under way is waited for");
                held = turn.tryLock(WRITE_WAIT_SECONDS, java.util.concurrent.TimeUnit.SECONDS);
            }
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        try {
            final InstalledIssuesReader now = adapter;
            adapter = null;
            if (now != null) {
                // A read under way fails as its connection closes; nothing it asked is written.
                now.close();
            }
        } finally {
            if (held) {
                turn.unlock();
            }
        }
    }
}
