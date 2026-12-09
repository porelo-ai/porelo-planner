package org.fuin.porelo.planner.store.tracker;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.build.api.ForgeAccess;
import org.fuin.porelo.build.api.ReviewAccount;
import org.fuin.porelo.issues.api.BoardChange;
import org.fuin.porelo.issues.api.BoardField;
import org.fuin.porelo.issues.api.BoardOutcome;
import org.fuin.porelo.issues.api.BoardSide;
import org.fuin.porelo.issues.api.CommentPage;
import org.fuin.porelo.issues.api.ForgeIssuesRefused;
import org.fuin.porelo.issues.api.IssueChanges;
import org.fuin.porelo.issues.api.IssueComment;
import org.fuin.porelo.issues.api.IssueLabel;
import org.fuin.porelo.issues.api.IssuePage;
import org.fuin.porelo.issues.api.IssuesProtocol;
import org.fuin.porelo.issues.api.IssuesReader;
import org.fuin.porelo.issues.api.LabelChanges;
import org.fuin.porelo.issues.api.NewIssue;
import org.fuin.porelo.issues.api.TrackerComment;
import org.fuin.porelo.issues.api.TrackerIssue;
import org.fuin.porelo.issues.api.UnlistedList;
import org.fuin.porelo.issues.api.UnlistedPage;
import org.jspecify.annotations.Nullable;

/**
 * An in-memory issue tracker that answers the issues service as its contract says, for tests.
 *
 * <p>Issues are held by reference. A reference is a scope (a repository's address) and a number,
 * written {@code scope#number}; the fake never parses it back, it keeps scope and number apart. A
 * board is a scope too, holding a set of references with board fields; its field definitions are
 * answered on the first page. Every write gives the issues it touches a new version and moves the
 * change token of every board they are on; an edit at a stale version is a conflict, and a field a
 * board does not define is refused. A comment changes neither.
 *
 * <p>Every function counts its calls, the token each call was made with is kept, and a failure can
 * be set for the next call of a function: a refusal, a write made whose answer is then {@code
 * WriteOutcomeUnknown}, or {@code WriteOutcomeUnknown} with nothing written. A failure of a create
 * after the issue exists is set by the step it fails at.
 *
 * <p>Tests set a tracker up with {@link #board(String)} and {@link #repositoryIssue(String)}:
 *
 * <pre>{@code
 * fake.board("https://github.com/orgs/o/projects/1")
 *         .field("Status", BoardField.Kind.SELECT, "Ready", "Done")
 *         .issue("https://github.com/o/r#1").title("First").field("Status", "Ready");
 * }</pre>
 */
public final class FakeIssues implements IssuesReader {

    /** The functions that are counted and that a failure can be set for. */
    public enum Fn {
        /** {@code issue}. */
        ISSUE(false),
        /** {@code create}. */
        CREATE(true),
        /** {@code edit}. */
        EDIT(true),
        /** {@code comment}. */
        COMMENT(true),
        /** {@code comments}. */
        COMMENTS(false),
        /** {@code board}. */
        BOARD(false),
        /** {@code boardIssues}. */
        BOARD_ISSUES(false),
        /** {@code boardWrite}. */
        BOARD_WRITE(true),
        /** {@code labels}. */
        LABELS(false),
        /** {@code addLabel}. */
        ADD_LABEL(true),
        /** {@code deleteLabel}. */
        DELETE_LABEL(true),
        /** {@code updateLabel}. */
        UPDATE_LABEL(true),
        /** {@code account}. */
        ACCOUNT(false);

        private final boolean write;

        Fn(final boolean write) {
            this.write = write;
        }

        /**
         * Whether the function changes the tracker.
         *
         * @return true for a write
         */
        public boolean write() {
            return write;
        }
    }

    /**
     * One call the fake received.
     *
     * @param fn the function
     * @param api the address given in the call's access
     * @param token the token the call was lent
     * @param target the reference or scope the call named
     */
    public record Call(Fn fn, String api, String token, @Nullable String target) {}

    private enum FailureKind {
        REFUSE,
        UNKNOWN_AFTER_WRITE,
        UNKNOWN_WITHOUT_WRITE
    }

    private record Failure(FailureKind kind, ForgeIssuesRefused error) {}

    /** One issue as the fake keeps it. */
    private static final class Item {
        final String reference;
        final String scope;
        final long number;
        String title;
        String body = "";
        String state = "open";
        @Nullable String type;
        List<String> labels = new ArrayList<>();
        List<String> assignees = new ArrayList<>();
        final Map<String, String> fields = new LinkedHashMap<>();
        final Map<String, String> fieldsSet = new LinkedHashMap<>();
        @Nullable String parent;
        List<String> children = new ArrayList<>();
        List<String> blockedBy = new ArrayList<>();
        String version = "";
        String updated = "";
        @Nullable String closed;
        @Nullable String author;
        TrackerIssue.@Nullable Standing standing;
        boolean archived;
        final List<TrackerComment> comments = new ArrayList<>();

        Item(final String reference, final String scope, final long number) {
            this.reference = reference;
            this.scope = scope;
            this.number = number;
            this.title = "Issue " + reference;
        }
    }

    private static final class Board {
        final String scope;
        final Map<String, BoardField> fields = new LinkedHashMap<>();
        final Set<String> members = new LinkedHashSet<>();
        long changes;

        Board(final String scope) {
            this.scope = scope;
        }
    }

    private final Map<String, Item> items = new LinkedHashMap<>();
    private final Map<String, Board> boards = new LinkedHashMap<>();
    private final Map<String, Long> numbers = new LinkedHashMap<>();
    private final Map<String, List<IssueLabel>> labels = new LinkedHashMap<>();
    private final List<Call> calls = new ArrayList<>();
    private final Map<Fn, Deque<Failure>> failures = new EnumMap<>(Fn.class);
    private final Map<Fn, Integer> counts = new EnumMap<>(Fn.class);
    private Instant clock = Instant.parse("2026-01-01T00:00:00Z");
    private long versions;
    private long commentIds;
    private int pageSize = IssuePage.MAX_ISSUES;
    private int boardIssuesAnswered = Integer.MAX_VALUE;
    private int commentPageSize = 100;
    private ReviewAccount account = new ReviewAccount("1", "tester");
    private @Nullable String createFailsAt;
    private @Nullable Fn readAfterWrite;
    private volatile @Nullable Runnable beforeBoardWrite;
    private int readsAfterWrite;
    private @Nullable ForgeIssuesRefused readAfterWriteError;

    /** Creates an empty tracker. */
    public FakeIssues() {
        for (final Fn fn : Fn.values()) {
            failures.put(fn, new ArrayDeque<>());
            counts.put(fn, 0);
        }
    }

    // ---- setup -----------------------------------------------------------------------------

    /**
     * A board by its scope, made when it is not there yet.
     *
     * @param scope the board's address
     * @return a builder for the board
     */
    public synchronized BoardBuilder board(final String scope) {
        return new BoardBuilder(boardOf(scope));
    }

    /**
     * An open issue of a repository that is on no board, made as the builder says.
     *
     * @param reference the issue's reference, {@code scope#number}
     * @return a builder for the issue
     */
    public synchronized IssueBuilder repositoryIssue(final String reference) {
        return new IssueBuilder(itemOf(reference));
    }

    /**
     * The account the lent token stands for.
     *
     * @param id the account's id
     * @param login the account's login
     * @return this
     */
    public synchronized FakeIssues signedInAs(final String id, final String login) {
        this.account = new ReviewAccount(id, login);
        return this;
    }

    /**
     * Sets how many issues a board page holds, at most.
     *
     * @param size 1 to 100
     * @return this
     */
    public synchronized FakeIssues pageSize(final int size) {
        if (size < 1 || size > IssuePage.MAX_ISSUES) {
            throw new IllegalArgumentException("page size " + size);
        }
        this.pageSize = size;
        return this;
    }

    /**
     * Sets how many issues one read of board issues answers at most, as the service cuts an answer
     * that would pass its size.
     *
     * @param most the most answered, at least one
     * @return this
     */
    public synchronized FakeIssues boardIssuesAnswered(final int most) {
        if (most < 1) {
            throw new IllegalArgumentException("at least one is answered");
        }
        boardIssuesAnswered = most;
        return this;
    }

    /**
     * Sets how many comments a comment page holds, at most.
     *
     * @param size 1 to 100
     * @return this
     */
    public synchronized FakeIssues commentPageSize(final int size) {
        if (size < 1 || size > CommentPage.MAX_COMMENTS) {
            throw new IllegalArgumentException("page size " + size);
        }
        this.commentPageSize = size;
        return this;
    }

    /**
     * Adds a label to a scope without a call.
     *
     * @param scope the repository
     * @param label the label
     * @return this
     */
    public synchronized FakeIssues label(final String scope, final IssueLabel label) {
        labels.computeIfAbsent(scope, k -> new ArrayList<>()).add(label);
        return this;
    }

    // ---- failures --------------------------------------------------------------------------

    /**
     * The next call of the function throws this refusal and writes nothing.
     *
     * @param fn the function
     * @param error the refusal, for example {@code ForgeIssuesRefused.rateLimited(30)}
     * @return this
     */
    public synchronized FakeIssues failNext(final Fn fn, final ForgeIssuesRefused error) {
        failures.get(fn).add(new Failure(FailureKind.REFUSE, error));
        return this;
    }

    /**
     * The next call of the function makes its write and then answers {@code WriteOutcomeUnknown}.
     *
     * @param fn the function
     * @return this
     */
    public synchronized FakeIssues unknownAfterWrite(final Fn fn) {
        failures.get(fn)
                .add(
                        new Failure(
                                FailureKind.UNKNOWN_AFTER_WRITE,
                                new ForgeIssuesRefused(
                                        ForgeIssuesRefused.Reason.WRITE_OUTCOME_UNKNOWN)));
        return this;
    }

    /**
     * The next call of the function answers {@code WriteOutcomeUnknown} and writes nothing.
     *
     * @param fn the function
     * @return this
     */
    public synchronized FakeIssues unknownWithoutWrite(final Fn fn) {
        failures.get(fn)
                .add(
                        new Failure(
                                FailureKind.UNKNOWN_WITHOUT_WRITE,
                                new ForgeIssuesRefused(
                                        ForgeIssuesRefused.Reason.WRITE_OUTCOME_UNKNOWN)));
        return this;
    }

    /**
     * The next write call arms the given number of refusals of the read function: the reads after
     * that write fail, the write itself is made.
     *
     * @param read the read function that fails after the write
     * @param times how many of its calls fail
     * @param error the refusal they throw
     * @return this
     */
    public synchronized FakeIssues failReadsAfterNextWrite(
            final Fn read, final int times, final ForgeIssuesRefused error) {
        this.readAfterWrite = read;
        this.readsAfterWrite = times;
        this.readAfterWriteError = error;
        return this;
    }

    /**
     * Runs the action at each board write before the write takes the tracker, outside its lock, so
     * a test can hold a write while others go on.
     *
     * @param action what runs, or null for nothing
     * @return this
     */
    public FakeIssues beforeEachBoardWrite(final @Nullable Runnable action) {
        this.beforeBoardWrite = action;
        return this;
    }

    /**
     * The next create fails at a step after the issue exists: it answers {@code Refused(step,
     * reference made)}. The steps are {@code board}, {@code fields}, {@code parent} and {@code
     * blockedBy}; a step fails before it does its work.
     *
     * @param step the step to fail at
     * @return this
     */
    public synchronized FakeIssues failCreateAt(final String step) {
        this.createFailsAt = step;
        return this;
    }

    // ---- observation -----------------------------------------------------------------------

    /**
     * How many calls the function received, those that failed included.
     *
     * @param fn the function
     * @return the count
     */
    public synchronized int calls(final Fn fn) {
        return counts.get(fn);
    }

    /**
     * How many calls of the functions that write were received.
     *
     * @return the count
     */
    public synchronized int writeCalls() {
        int n = 0;
        for (final Fn fn : Fn.values()) {
            if (fn.write()) {
                n += counts.get(fn);
            }
        }
        return n;
    }

    /**
     * How many calls were received.
     *
     * @return the count
     */
    public synchronized int calls() {
        return calls.size();
    }

    /**
     * Every call, in the order received.
     *
     * @return a copy of the log
     */
    public synchronized List<Call> log() {
        return List.copyOf(calls);
    }

    /**
     * The token of each call, in the order received.
     *
     * @return the tokens
     */
    public synchronized List<String> tokens() {
        return calls.stream().map(Call::token).toList();
    }

    /**
     * Takes an issue away, as a person deletes it or takes its repository out of reach: the tracker
     * knows none of that reference from then on.
     *
     * @param reference the issue's reference
     * @return this
     */
    public synchronized FakeIssues deleteIssue(final String reference) {
        items.remove(reference);
        return this;
    }

    /**
     * An issue as it stands, without a call.
     *
     * @param reference the issue's reference
     * @return the issue
     */
    public synchronized TrackerIssue current(final String reference) {
        final Item item = items.get(reference);
        if (item == null) {
            throw new IllegalArgumentException("no issue " + reference);
        }
        return view(item);
    }

    /**
     * The change token a board now has, without a call.
     *
     * @param scope the board
     * @return the token
     */
    public synchronized String changesOf(final String scope) {
        return token(boardOf(scope));
    }

    /**
     * Whether an issue is on a board, without a call.
     *
     * @param scope the board
     * @param reference the issue
     * @return true when it is on the board
     */
    public synchronized boolean onBoard(final String scope, final String reference) {
        return boardOf(scope).members.contains(reference);
    }

    // ---- the service -----------------------------------------------------------------------

    @Override
    public synchronized TrackerIssue issue(final ForgeAccess access, final String reference) {
        final Failure failure = enter(Fn.ISSUE, access, reference);
        // One issue's read names no board, so it answers none of a board's values, as the
        // contract has it.
        final TrackerIssue answer = withoutBoards(known(reference));
        afterwards(failure);
        return answer;
    }

    @Override
    public synchronized TrackerIssue create(
            final ForgeAccess access, final String scope, final NewIssue issue) {
        final Failure failure = enter(Fn.CREATE, access, scope);
        final long number = numbers.merge(scope, 1L, Long::sum);
        final String reference = scope + "#" + number;
        final Item item = new Item(reference, scope, number);
        items.put(reference, item);
        item.title = issue.title();
        item.body = issue.body();
        item.type = issue.type();
        item.labels = new ArrayList<>(issue.labels());
        item.assignees = new ArrayList<>(issue.assignees());
        item.author = account.login();
        item.standing = TrackerIssue.Standing.MEMBER;
        touch(item);
        final String failAt = createFailsAt;
        createFailsAt = null;
        step("board", failAt, reference);
        final @Nullable String boardScope = issue.board();
        Board board = null;
        if (boardScope != null) {
            board = boards.get(boardScope);
            if (board == null) {
                throw new ForgeIssuesRefused(ForgeIssuesRefused.Reason.NO_SUCH_SCOPE);
            }
            board.members.add(reference);
            board.changes++;
        }
        step("fields", failAt, reference);
        if (!issue.fields().isEmpty()) {
            final @Nullable String bad = badField(item, issue.fields());
            if (bad != null || board == null) {
                throw ForgeIssuesRefused.refused(bad == null ? "fields" : bad, reference);
            }
            setFields(item, issue.fields());
            touch(item);
        }
        step("parent", failAt, reference);
        final @Nullable String parent = issue.parent();
        if (parent != null && !parent.isEmpty()) {
            if (!items.containsKey(parent)) {
                throw ForgeIssuesRefused.refused("parent", reference);
            }
            attach(item, parent);
        }
        step("blockedBy", failAt, reference);
        if (!issue.blockedBy().isEmpty()) {
            for (final String blocker : issue.blockedBy()) {
                if (!items.containsKey(blocker)) {
                    throw ForgeIssuesRefused.refused("blockedBy", reference);
                }
            }
            item.blockedBy = new ArrayList<>(issue.blockedBy());
            touch(item);
        }
        final TrackerIssue answer = view(item);
        afterwards(failure);
        return answer;
    }

    @Override
    public synchronized TrackerIssue edit(
            final ForgeAccess access,
            final String reference,
            final IssueChanges changes,
            final String version) {
        final Failure failure = enter(Fn.EDIT, access, reference);
        final Item item = known(reference);
        if (!item.version.equals(version)) {
            throw ForgeIssuesRefused.conflict(item.version);
        }
        validate(item, changes);
        if (changes.title() != null) {
            item.title = changes.title();
        }
        if (changes.body() != null) {
            item.body = changes.body();
        }
        if (changes.state() != null) {
            item.state = changes.state();
            item.closed = "open".equals(changes.state()) ? null : stamp();
        }
        if (changes.type() != null) {
            item.type = changes.type().isEmpty() ? null : changes.type();
        }
        if (changes.labels() != null) {
            item.labels = new ArrayList<>(changes.labels());
        }
        if (changes.assignees() != null) {
            item.assignees = new ArrayList<>(changes.assignees());
        }
        if (changes.fields() != null) {
            setFields(item, changes.fields());
        }
        if (changes.parent() != null) {
            if (changes.parent().isEmpty()) {
                detach(item);
            } else {
                attach(item, changes.parent());
            }
        }
        if (changes.children() != null) {
            for (final String old : List.copyOf(item.children)) {
                if (!changes.children().contains(old)) {
                    detach(items.get(old));
                }
            }
            for (final String child : changes.children()) {
                attach(items.get(child), reference);
            }
            item.children = new ArrayList<>(changes.children());
        }
        if (changes.blockedBy() != null) {
            item.blockedBy = new ArrayList<>(changes.blockedBy());
        }
        touch(item);
        final TrackerIssue answer = view(item);
        afterwards(failure);
        return answer;
    }

    @Override
    public synchronized IssueComment comment(
            final ForgeAccess access, final String reference, final String text) {
        final Failure failure = enter(Fn.COMMENT, access, reference);
        final Item item = known(reference);
        final String id = "c" + (++commentIds);
        item.comments.add(new TrackerComment(id, text, account.login(), stamp()));
        final IssueComment answer = new IssueComment(id, "https://tracker.invalid/" + id);
        afterwards(failure);
        return answer;
    }

    @Override
    public synchronized CommentPage issueComments(
            final ForgeAccess access, final String reference, final @Nullable String cursor) {
        final Failure failure = enter(Fn.COMMENTS, access, reference);
        final Item item = known(reference);
        final int from = offset(cursor);
        final int to = Math.min(item.comments.size(), from + commentPageSize);
        final CommentPage answer =
                new CommentPage(
                        List.copyOf(item.comments.subList(Math.min(from, to), to)),
                        to < item.comments.size() ? "o" + to : null);
        afterwards(failure);
        return answer;
    }

    @Override
    public synchronized IssuePage board(
            final ForgeAccess access,
            final String scope,
            final BoardSide which,
            final @Nullable String board,
            final @Nullable String cursor,
            final @Nullable String since) {
        final Failure failure = enter(Fn.BOARD, access, scope);
        final IssuePage answer =
                which == BoardSide.BOARD
                        ? boardPage(scope, cursor, since)
                        : unlistedPage(scope, board, cursor);
        afterwards(failure);
        return answer;
    }

    /** The answer of the lists read under way, kept from its first page for its later ones. */
    private @Nullable UnlistedPage unlistedAnswer;

    /** The issues of the lists read under way, kept from its first page for its later ones. */
    private List<TrackerIssue> unlistedIssues = List.of();

    @Override
    public synchronized UnlistedPage unlisted(
            final ForgeAccess access,
            final String board,
            final List<String> scopes,
            final Map<String, String> since,
            final @Nullable String cursor) {
        if (cursor == null) {
            final List<TrackerIssue> answered = new ArrayList<>();
            final List<UnlistedList> lists = new ArrayList<>();
            for (final String scope : scopes) {
                // Each list is asked as a list was asked alone, so a refusal armed for it holds.
                final Failure failure;
                try {
                    failure = enter(Fn.BOARD, access, scope);
                } catch (final ForgeIssuesRefused e) {
                    if (e.reason() != ForgeIssuesRefused.Reason.NO_SUCH_SCOPE) {
                        throw e;
                    }
                    lists.add(
                            new UnlistedList(
                                    scope, false, false, List.of(), null, e.reason().wire()));
                    continue;
                }
                final List<TrackerIssue> open = new ArrayList<>();
                for (final Item item : items.values()) {
                    if (item.scope.equals(scope)
                            && "open".equals(item.state)
                            && !knownBoard(board).members.contains(item.reference)) {
                        open.add(view(item));
                    }
                }
                afterwards(failure);
                final String token =
                        "u"
                                + Integer.toHexString(
                                        open.stream()
                                                .map(i -> i.reference() + i.title())
                                                .toList()
                                                .hashCode());
                if (token.equals(since.get(scope))) {
                    lists.add(new UnlistedList(scope, true, false, List.of(), token, null));
                } else {
                    answered.addAll(open);
                    lists.add(new UnlistedList(scope, false, false, List.of(), token, null));
                }
            }
            unlistedIssues = List.copyOf(answered);
            unlistedAnswer = new UnlistedPage(List.of(), null, lists);
        }
        final UnlistedPage answer = java.util.Objects.requireNonNull(unlistedAnswer);
        final int from = offset(cursor);
        final int to = Math.min(unlistedIssues.size(), from + pageSize);
        final boolean last = to >= unlistedIssues.size();
        return new UnlistedPage(
                unlistedIssues.subList(Math.min(from, to), to),
                last ? null : "o" + to,
                last ? answer.lists() : List.of());
    }

    @Override
    public synchronized List<@Nullable TrackerIssue> boardIssues(
            final ForgeAccess access, final String scope, final List<String> references) {
        final Failure failure = enter(Fn.BOARD_ISSUES, access, scope);
        // The service's own check, before any request to the tracker.
        if (references.isEmpty()
                || references.size() > IssuesProtocol.MAX_BOARD_ISSUES
                || new LinkedHashSet<>(references).size() != references.size()) {
            throw ForgeIssuesRefused.refused("references", null);
        }
        final Board board = knownBoard(scope);
        final List<@Nullable TrackerIssue> answer = new ArrayList<>();
        for (final String reference : references) {
            if (answer.size() == boardIssuesAnswered) {
                break;
            }
            final Item item = items.get(reference);
            // One off the board is answered without the board's values, as a read of it alone.
            answer.add(
                    item == null
                            ? null
                            : board.members.contains(reference) ? view(item) : withoutBoards(item));
        }
        afterwards(failure);
        return Collections.unmodifiableList(answer);
    }

    @Override
    public List<BoardOutcome> boardWrite(
            final ForgeAccess access, final String scope, final List<BoardChange> changes) {
        final Runnable hook = beforeBoardWrite;
        if (hook != null) {
            // Outside the fake's lock, so a write held here leaves the tracker to the others.
            hook.run();
        }
        return boardWriteNow(access, scope, changes);
    }

    private synchronized List<BoardOutcome> boardWriteNow(
            final ForgeAccess access, final String scope, final List<BoardChange> changes) {
        final Failure failure = enter(Fn.BOARD_WRITE, access, scope);
        final Board board = knownBoard(scope);
        final List<BoardOutcome> outcomes = new ArrayList<>();
        for (final BoardChange change : changes) {
            outcomes.add(write(board, change));
        }
        afterwards(failure);
        return List.copyOf(outcomes);
    }

    @Override
    public synchronized List<IssueLabel> labels(final ForgeAccess access, final String scope) {
        final Failure failure = enter(Fn.LABELS, access, scope);
        final List<IssueLabel> answer = List.copyOf(labels.getOrDefault(scope, List.of()));
        afterwards(failure);
        return answer;
    }

    @Override
    public synchronized boolean addLabel(
            final ForgeAccess access, final String scope, final IssueLabel label) {
        final Failure failure = enter(Fn.ADD_LABEL, access, scope);
        final List<IssueLabel> held = labels.computeIfAbsent(scope, k -> new ArrayList<>());
        final boolean added = held.stream().noneMatch(l -> l.name().equals(label.name()));
        if (added) {
            held.add(label);
        }
        afterwards(failure);
        return added;
    }

    @Override
    public synchronized boolean deleteLabel(
            final ForgeAccess access, final String scope, final String name) {
        final Failure failure = enter(Fn.DELETE_LABEL, access, scope);
        final boolean deleted =
                labels.getOrDefault(scope, new ArrayList<>())
                        .removeIf(held -> held.name().equals(name));
        afterwards(failure);
        return deleted;
    }

    @Override
    public synchronized @Nullable IssueLabel updateLabel(
            final ForgeAccess access,
            final String scope,
            final String name,
            final LabelChanges changes) {
        final Failure failure = enter(Fn.UPDATE_LABEL, access, scope);
        final List<IssueLabel> held = labels.getOrDefault(scope, new ArrayList<>());
        IssueLabel updated = null;
        for (int at = 0; at < held.size(); at++) {
            final IssueLabel old = held.get(at);
            if (old.name().equals(name)) {
                updated =
                        new IssueLabel(
                                java.util.Objects.requireNonNullElse(changes.name(), old.name()),
                                java.util.Objects.requireNonNullElse(changes.color(), old.color()),
                                changes.description() != null
                                        ? changes.description()
                                        : old.description());
                held.set(at, updated);
            }
        }
        afterwards(failure);
        return updated;
    }

    @Override
    public synchronized ReviewAccount account(final ForgeAccess access) {
        final Failure failure = enter(Fn.ACCOUNT, access, null);
        final ReviewAccount answer = account;
        afterwards(failure);
        return answer;
    }

    // ---- board reads and writes ------------------------------------------------------------

    private IssuePage boardPage(
            final String scope, final @Nullable String cursor, final @Nullable String since) {
        final Board board = knownBoard(scope);
        final String now = token(board);
        if (cursor == null && now.equals(since)) {
            return new IssuePage(List.of(), null, true, now, null);
        }
        final List<String> refs = List.copyOf(board.members);
        final int from = offset(cursor);
        final int to = Math.min(refs.size(), from + pageSize);
        final List<TrackerIssue> page = new ArrayList<>();
        for (final String ref : refs.subList(Math.min(from, to), to)) {
            page.add(view(items.get(ref)));
        }
        final boolean last = to >= refs.size();
        return new IssuePage(
                page,
                last ? null : "o" + to,
                false,
                last ? now : null,
                cursor == null ? List.copyOf(board.fields.values()) : null);
    }

    private IssuePage unlistedPage(
            final String scope, final @Nullable String boardScope, final @Nullable String cursor) {
        if (boardScope == null) {
            throw ForgeIssuesRefused.refused("board", null);
        }
        final Board board = knownBoard(boardScope);
        final List<Item> open = new ArrayList<>();
        for (final Item item : items.values()) {
            if (item.scope.equals(scope)
                    && "open".equals(item.state)
                    && !board.members.contains(item.reference)) {
                open.add(item);
            }
        }
        final int from = offset(cursor);
        final int to = Math.min(open.size(), from + pageSize);
        final List<TrackerIssue> page = new ArrayList<>();
        for (final Item item : open.subList(Math.min(from, to), to)) {
            page.add(view(item));
        }
        return new IssuePage(page, to < open.size() ? "o" + to : null, false, null, null);
    }

    private BoardOutcome write(final Board board, final BoardChange change) {
        final Item item = items.get(change.reference());
        if (item == null) {
            return new BoardOutcome(change.reference(), BoardOutcome.Outcome.NO_SUCH_ISSUE, null);
        }
        final boolean on = board.members.contains(item.reference);
        switch (change.place()) {
            case REMOVE -> {
                if (on) {
                    board.members.remove(item.reference);
                    item.archived = false;
                    touch(item);
                    board.changes++;
                }
                return done(change);
            }
            case KEEP -> {
                if (!on) {
                    return new BoardOutcome(
                            change.reference(), BoardOutcome.Outcome.REFUSED, "place");
                }
            }
            case ADD -> {}
        }
        final @Nullable String bad = badField(board, change.fields());
        if (bad != null) {
            return new BoardOutcome(change.reference(), BoardOutcome.Outcome.REFUSED, bad);
        }
        if (!on) {
            board.members.add(item.reference);
            board.changes++;
        }
        setFields(item, change.fields());
        touch(item);
        return done(change);
    }

    private static BoardOutcome done(final BoardChange change) {
        return new BoardOutcome(change.reference(), BoardOutcome.Outcome.DONE, null);
    }

    // ---- state -----------------------------------------------------------------------------

    private Board boardOf(final String scope) {
        return boards.computeIfAbsent(scope, Board::new);
    }

    private Board knownBoard(final String scope) {
        final Board board = boards.get(scope);
        if (board == null) {
            throw new ForgeIssuesRefused(ForgeIssuesRefused.Reason.NO_SUCH_SCOPE);
        }
        return board;
    }

    private Item known(final String reference) {
        final Item item = items.get(reference);
        if (item == null) {
            throw new ForgeIssuesRefused(ForgeIssuesRefused.Reason.NO_SUCH_ISSUE);
        }
        return item;
    }

    private Item itemOf(final String reference) {
        final Item held = items.get(reference);
        if (held != null) {
            return held;
        }
        final int hash = reference.lastIndexOf('#');
        if (hash <= 0) {
            throw new IllegalArgumentException("a reference is scope#number: " + reference);
        }
        final String scope = reference.substring(0, hash);
        final long number = Long.parseLong(reference.substring(hash + 1));
        final Item item = new Item(reference, scope, number);
        items.put(reference, item);
        numbers.merge(scope, number, Math::max);
        touch(item);
        return item;
    }

    private List<Board> boardsOf(final Item item) {
        final List<Board> on = new ArrayList<>();
        for (final Board board : boards.values()) {
            if (board.members.contains(item.reference)) {
                on.add(board);
            }
        }
        return on;
    }

    private void touch(final Item item) {
        item.version = "v" + (++versions);
        item.updated = stamp();
        for (final Board board : boardsOf(item)) {
            board.changes++;
        }
    }

    private String stamp() {
        clock = clock.plusSeconds(1);
        return clock.toString();
    }

    private static String token(final Board board) {
        return "b" + board.changes;
    }

    private static int offset(final @Nullable String cursor) {
        return cursor == null ? 0 : Integer.parseInt(cursor.substring(1));
    }

    private @Nullable String badField(final Item item, final Map<String, String> values) {
        final List<Board> on = boardsOf(item);
        for (final Map.Entry<String, String> value : values.entrySet()) {
            boolean ok = false;
            for (final Board board : on) {
                ok |= holds(board, value.getKey(), value.getValue());
            }
            if (!ok) {
                return value.getKey();
            }
        }
        return null;
    }

    private static @Nullable String badField(final Board board, final Map<String, String> values) {
        for (final Map.Entry<String, String> value : values.entrySet()) {
            if (!holds(board, value.getKey(), value.getValue())) {
                return value.getKey();
            }
        }
        return null;
    }

    private static boolean holds(final Board board, final String name, final String value) {
        final BoardField field = board.fields.get(name);
        if (field == null) {
            return false;
        }
        return value.isEmpty()
                || field.kind() != BoardField.Kind.SELECT
                || field.options().contains(value);
    }

    private void setFields(final Item item, final Map<String, String> values) {
        for (final Map.Entry<String, String> value : values.entrySet()) {
            if (value.getValue().isEmpty()) {
                item.fields.remove(value.getKey());
                item.fieldsSet.remove(value.getKey());
            } else {
                item.fields.put(value.getKey(), value.getValue());
                item.fieldsSet.put(value.getKey(), stamp());
            }
        }
    }

    private void validate(final Item item, final IssueChanges changes) {
        if (changes.state() != null && !transitions(item).contains(changes.state())) {
            throw ForgeIssuesRefused.refused("state", null);
        }
        if (changes.fields() != null) {
            // Edit sets the tracker's own issue fields only; a board's field is set by BoardWrite.
            for (final String name : changes.fields().keySet()) {
                for (final Board board : boards.values()) {
                    if (board.fields.containsKey(name)) {
                        throw ForgeIssuesRefused.refused(name, null);
                    }
                }
            }
            final @Nullable String bad = badField(item, changes.fields());
            if (bad != null) {
                throw ForgeIssuesRefused.refused(bad, null);
            }
        }
        final @Nullable String parent = changes.parent();
        if (parent != null
                && !parent.isEmpty()
                && (!items.containsKey(parent) || parent.equals(item.reference))) {
            throw ForgeIssuesRefused.refused("parent", null);
        }
        existing("children", changes.children(), item);
        existing("blockedBy", changes.blockedBy(), item);
    }

    private void existing(final String field, final @Nullable List<String> refs, final Item item) {
        if (refs == null) {
            return;
        }
        for (final String ref : refs) {
            if (!items.containsKey(ref) || ref.equals(item.reference)) {
                throw ForgeIssuesRefused.refused(field, null);
            }
        }
    }

    private void attach(final Item child, final String parentRef) {
        detach(child);
        final Item parent = items.get(parentRef);
        child.parent = parentRef;
        parent.children.add(child.reference);
        touch(parent);
        touch(child);
    }

    private void detach(final Item child) {
        final @Nullable String old = child.parent;
        if (old == null) {
            return;
        }
        final Item parent = items.get(old);
        parent.children.remove(child.reference);
        child.parent = null;
        touch(parent);
        touch(child);
    }

    private static List<String> transitions(final Item item) {
        return switch (item.state) {
            case "open" -> List.of("completed", "not planned");
            case "completed" -> List.of("open", "not planned");
            default -> List.of("open", "completed");
        };
    }

    private TrackerIssue withoutBoards(final Item item) {
        final TrackerIssue whole = view(item);
        final Set<String> boardFields = new LinkedHashSet<>();
        for (final Board board : boardsOf(item)) {
            boardFields.addAll(board.fields.keySet());
        }
        final Map<String, String> fields = new LinkedHashMap<>(whole.fields());
        final Map<String, String> fieldsSet = new LinkedHashMap<>(whole.fieldsSet());
        fields.keySet().removeAll(boardFields);
        fieldsSet.keySet().removeAll(boardFields);
        return new TrackerIssue(
                whole.reference(),
                whole.url(),
                whole.title(),
                whole.body(),
                whole.state(),
                whole.transitions(),
                whole.type(),
                whole.labels(),
                whole.assignees(),
                Map.copyOf(fields),
                whole.parent(),
                whole.children(),
                whole.blockedBy(),
                whole.version(),
                whole.updated(),
                whole.author(),
                whole.authorStanding(),
                null,
                whole.closed(),
                Map.copyOf(fieldsSet),
                whole.scope(),
                whole.number());
    }

    private TrackerIssue view(final Item item) {
        final boolean onBoard = !boardsOf(item).isEmpty();
        return new TrackerIssue(
                item.reference,
                "https://tracker.invalid/" + item.reference,
                item.title,
                item.body,
                item.state,
                transitions(item),
                item.type,
                List.copyOf(item.labels),
                List.copyOf(item.assignees),
                Map.copyOf(item.fields),
                item.parent,
                List.copyOf(item.children),
                List.copyOf(item.blockedBy),
                item.version,
                item.updated,
                item.author,
                item.standing,
                onBoard ? item.archived : null,
                item.closed,
                Map.copyOf(item.fieldsSet),
                item.scope,
                item.number);
    }

    // ---- failures and the log --------------------------------------------------------------

    private Failure enter(final Fn fn, final ForgeAccess access, final @Nullable String target) {
        calls.add(new Call(fn, access.api(), access.token(), target));
        counts.merge(fn, 1, Integer::sum);
        final Fn armed = readAfterWrite;
        final ForgeIssuesRefused error = readAfterWriteError;
        if (fn.write() && armed != null && error != null) {
            for (int i = 0; i < readsAfterWrite; i++) {
                failures.get(armed).add(new Failure(FailureKind.REFUSE, error));
            }
            readAfterWrite = null;
            readAfterWriteError = null;
        }
        final Failure failure = failures.get(fn).poll();
        if (failure != null && failure.kind() != FailureKind.UNKNOWN_AFTER_WRITE) {
            throw failure.error();
        }
        return failure == null ? NONE : failure;
    }

    private static final Failure NONE =
            new Failure(
                    FailureKind.REFUSE,
                    new ForgeIssuesRefused(ForgeIssuesRefused.Reason.UNREACHABLE));

    private static void afterwards(final Failure failure) {
        if (failure != NONE) {
            throw failure.error();
        }
    }

    private static void step(final String step, final @Nullable String failAt, final String made) {
        if (step.equals(failAt)) {
            throw ForgeIssuesRefused.refused(step, made);
        }
    }

    // ---- builders --------------------------------------------------------------------------

    /** Sets a board up. */
    public final class BoardBuilder {
        private final Board board;

        private BoardBuilder(final Board board) {
            this.board = board;
        }

        /**
         * Defines a board field.
         *
         * @param name the field's name
         * @param kind its kind
         * @param options a select's options, in order
         * @return this
         */
        public BoardBuilder field(
                final String name, final BoardField.Kind kind, final String... options) {
            synchronized (FakeIssues.this) {
                board.fields.put(name, new BoardField(name, kind, Arrays.asList(options)));
                board.changes++;
                return this;
            }
        }

        /**
         * An open issue that is on this board, made as the builder says.
         *
         * @param reference the issue's reference, {@code scope#number}
         * @return a builder for the issue
         */
        public IssueBuilder issue(final String reference) {
            synchronized (FakeIssues.this) {
                final Item item = itemOf(reference);
                if (board.members.add(reference)) {
                    board.changes++;
                }
                return new IssueBuilder(item);
            }
        }

        /**
         * Takes an issue off the board, as a person does at the tracker; the issue stays.
         *
         * @param reference the issue's reference
         * @return this
         */
        public BoardBuilder remove(final String reference) {
            synchronized (FakeIssues.this) {
                if (board.members.remove(reference)) {
                    board.changes++;
                }
                return this;
            }
        }

        /**
         * The board's scope.
         *
         * @return the scope
         */
        public String scope() {
            return board.scope;
        }
    }

    /** Sets an issue up; each call is a change that gives the issue a new version. */
    public final class IssueBuilder {
        private final Item item;

        private IssueBuilder(final Item item) {
            this.item = item;
        }

        private IssueBuilder set(final Runnable change) {
            synchronized (FakeIssues.this) {
                change.run();
                touch(item);
                return this;
            }
        }

        /**
         * Sets the title.
         *
         * @param title the title
         * @return this
         */
        public IssueBuilder title(final String title) {
            return set(() -> item.title = title);
        }

        /**
         * Sets the body.
         *
         * @param body the Markdown text
         * @return this
         */
        public IssueBuilder body(final String body) {
            return set(() -> item.body = body);
        }

        /**
         * Sets the state: {@code open}, {@code completed} or {@code not planned}.
         *
         * @param state the state
         * @return this
         */
        public IssueBuilder state(final String state) {
            return set(
                    () -> {
                        item.state = state;
                        item.closed = "open".equals(state) ? null : stamp();
                    });
        }

        /**
         * Sets the issue type.
         *
         * @param type the type
         * @return this
         */
        public IssueBuilder type(final String type) {
            return set(() -> item.type = type);
        }

        /**
         * Adds labels.
         *
         * @param names the label names
         * @return this
         */
        public IssueBuilder labels(final String... names) {
            return set(() -> item.labels.addAll(Arrays.asList(names)));
        }

        /**
         * Adds assignees.
         *
         * @param logins the logins
         * @return this
         */
        public IssueBuilder assignees(final String... logins) {
            return set(() -> item.assignees.addAll(Arrays.asList(logins)));
        }

        /**
         * Sets a field's value; a field the issue's boards do not define is defined as text on the
         * first board the issue is on, and an issue on no board holds it as its own field.
         *
         * @param name the field's name
         * @param value its value
         * @return this
         */
        public IssueBuilder field(final String name, final String value) {
            return set(
                    () -> {
                        final List<Board> on = boardsOf(item);
                        // An issue on no board holds only its own fields, such as its Priority.
                        if (!on.isEmpty()
                                && on.stream().noneMatch(b -> b.fields.containsKey(name))) {
                            on.get(0)
                                    .fields
                                    .put(
                                            name,
                                            new BoardField(name, BoardField.Kind.TEXT, List.of()));
                        }
                        item.fields.put(name, value);
                        item.fieldsSet.put(name, stamp());
                    });
        }

        /**
         * Makes the issue a sub-issue of another that exists.
         *
         * @param parent the parent's reference
         * @return this
         */
        public IssueBuilder parent(final String parent) {
            return set(
                    () -> {
                        if (!items.containsKey(parent)) {
                            throw new IllegalArgumentException("no issue " + parent);
                        }
                        attach(item, parent);
                    });
        }

        /**
         * Makes the issue wait for issues that exist.
         *
         * @param references the references of the blocking issues
         * @return this
         */
        public IssueBuilder blockedBy(final String... references) {
            return set(
                    () -> {
                        for (final String ref : references) {
                            if (!items.containsKey(ref)) {
                                throw new IllegalArgumentException("no issue " + ref);
                            }
                        }
                        item.blockedBy.addAll(Arrays.asList(references));
                    });
        }

        /**
         * Sets who opened the issue and how that account stands to the scope.
         *
         * @param login the login
         * @param standing the standing
         * @return this
         */
        public IssueBuilder author(final String login, final TrackerIssue.Standing standing) {
            return set(
                    () -> {
                        item.author = login;
                        item.standing = standing;
                    });
        }

        /**
         * Sets whether the issue is archived on its board.
         *
         * @param archived true to archive
         * @return this
         */
        public IssueBuilder archived(final boolean archived) {
            return set(() -> item.archived = archived);
        }

        /**
         * Puts the issue on one more board, which is made when it is not there yet.
         *
         * @param scope the board's scope
         * @return this
         */
        public IssueBuilder alsoOn(final String scope) {
            return set(() -> boardOf(scope).members.add(item.reference));
        }

        /**
         * The issue's reference.
         *
         * @return the reference
         */
        public String reference() {
            return item.reference;
        }

        /**
         * The issue as it now stands.
         *
         * @return the issue
         */
        public TrackerIssue get() {
            return current(item.reference);
        }
    }
}
