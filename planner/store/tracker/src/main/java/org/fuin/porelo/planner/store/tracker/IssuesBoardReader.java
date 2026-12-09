package org.fuin.porelo.planner.store.tracker;

import java.time.Instant;
import java.time.InstantSource;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.fuin.porelo.build.api.ForgeAccess;
import org.fuin.porelo.issues.api.BoardField;
import org.fuin.porelo.issues.api.BoardSide;
import org.fuin.porelo.issues.api.ForgeIssuesRefused;
import org.fuin.porelo.issues.api.IssuePage;
import org.fuin.porelo.issues.api.IssuesProtocol;
import org.fuin.porelo.issues.api.IssuesReader;
import org.fuin.porelo.issues.api.TrackerIssue;
import org.fuin.porelo.issues.api.UnlistedList;
import org.fuin.porelo.issues.api.UnlistedPage;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.cache.BoardCopy;
import org.fuin.porelo.planner.store.cache.ChangeCursor;
import org.fuin.porelo.planner.store.cache.OverlaidItem;
import org.fuin.porelo.planner.store.cache.TrackedItem;
import org.fuin.porelo.planner.store.cache.TrackedWait;
import org.fuin.porelo.planner.store.cache.TrackerBoard;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.fuin.porelo.planner.store.issues.IssuePriority;
import org.fuin.porelo.planner.store.issues.ItemView;
import org.fuin.porelo.planner.store.issues.StoryStates;
import org.fuin.porelo.planner.store.issues.Waited;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reads a board through an adapter's issues service and maps it as {@link BoardMapping} maps a
 * GitHub project: each issue on the board is given to the mapping as the project item GitHub's read
 * would have given, its item id and node id the issue's reference, so the store holds the same
 * snapshot for the same board. It only reads: nothing it holds can change the person's tracker.
 *
 * <p>A refusal of the tracker leaves it as the service's {@link ForgeIssuesRefused}, which the
 * store turns into its own refusal; only an issue or a repository list the tracker does not show is
 * handled here, as a blocker not seen or a list kept.
 */
public final class IssuesBoardReader implements BoardReader {

    private static final Logger LOG = LoggerFactory.getLogger(IssuesBoardReader.class);

    /** The tracker's state of an open issue. */
    private static final String OPEN = "open";

    /** The tracker's state of an issue closed as done. */
    private static final String COMPLETED = "completed";

    /** The tracker's state of an issue closed as not planned. */
    private static final String NOT_PLANNED = "not planned";

    /** The planner's priorities a field Priority can hold, the highest first: it has no Lowest. */
    private static final List<String> HOLDABLE = List.of("Highest", "High", "Medium", "Low");

    /** An owner's or a repository's name as an address allows it. */
    private static final Pattern REPOSITORY_PART = Pattern.compile("[A-Za-z0-9._-]{1,100}");

    /** A page that names no next one. */
    private static final BoardModel.PageInfo WHOLE = new BoardModel.PageInfo(false, null);

    private final IssuesReader issues;

    private final Supplier<ForgeAccess> access;

    private final String board;

    private final StoryStates states;

    private final InstantSource clock;

    /** Counts the reads begun, so a read that ends after a later one never replaces its state. */
    private final java.util.concurrent.atomic.AtomicLong begun =
            new java.util.concurrent.atomic.AtomicLong();

    /**
     * Counts the reads a save or a call asked for; a page a probe kept before one of them began may
     * lack what that save wrote.
     */
    private final java.util.concurrent.atomic.AtomicLong asked =
            new java.util.concurrent.atomic.AtomicLong();

    /** A change token and when the read that gave it began, as {@link #begun} counts. */
    private record Token(@Nullable String token, long began) {}

    /** The change token of the newest whole read of the board, or null before one. */
    private final java.util.concurrent.atomic.AtomicReference<@Nullable Token> changes =
            new java.util.concurrent.atomic.AtomicReference<>();

    /**
     * A repository's open issues off the board as a read gave them, with the list's change token
     * where the tracker gives one, held as one, so a token never stands for another read's list.
     */
    private record Listed(List<Snapshot.Unlisted> issues, @Nullable String token, long began) {}

    /** Each repository's list off the board as the newest read gave it, kept for a list refused. */
    private final Map<String, Listed> unlistedHeld = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * How long the board's first page a probe found changed is taken by the read that follows it,
     * which the store starts at once; a page older than that is asked anew.
     */
    static final java.time.Duration PAGE_KEPT = java.time.Duration.ofSeconds(10);

    /**
     * A first page of the board a probe found changed, when it came, and how many reads saves and
     * calls had asked for before the probe began.
     */
    private record KeptPage(IssuePage page, Instant at, long asked) {}

    /** The first page the last probe found changed, until a read takes it. */
    private final java.util.concurrent.atomic.AtomicReference<@Nullable KeptPage> kept =
            new java.util.concurrent.atomic.AtomicReference<>();

    private final ChangeProbe probe = new Probe();

    /**
     * What a look read: the lists off the board, with the board they were read for, the board to
     * hold them on (that one, or it with the tracker's delta laid on), their faults and tokens.
     */
    private record ListsRead(
            Snapshot base,
            Snapshot board,
            List<Snapshot.Unlisted> lists,
            List<String> faults,
            Map<String, String> tokens,
            @Nullable Token advance) {}

    /** A board with a delta laid on, answered to the store, and the token it moves to once held. */
    private record Taken(Snapshot board, Token token) {}

    /** The board last answered with a delta laid on, until the store says it holds it. */
    private final java.util.concurrent.atomic.AtomicReference<@Nullable Taken> taken =
            new java.util.concurrent.atomic.AtomicReference<>();

    /** The lists the last look found changed while the board stood, until the store takes them. */
    private final java.util.concurrent.atomic.AtomicReference<@Nullable ListsRead> listed =
            new java.util.concurrent.atomic.AtomicReference<>();

    /** How a fault of a repository's list the tracker refused begins. */
    private static final String LIST_REFUSED = "The tracker refused the list of the issues of ";

    /** How far the whole read under way has come, or null while none runs. */
    private final java.util.concurrent.atomic.AtomicReference<
                    org.fuin.porelo.planner.store.@Nullable ReadProgress>
            reading = new java.util.concurrent.atomic.AtomicReference<>();

    /** The issues the last whole read gave, which a read under way expects; -1 before one. */
    private final java.util.concurrent.atomic.AtomicInteger expected =
            new java.util.concurrent.atomic.AtomicInteger(-1);

    /** The board's fields as a whole read under a shape of the project's files gave them. */
    private record Defined(String shape, Map<String, BoardField> fields) {}

    /** The fields of the newest whole read, which a read of named issues maps their values by. */
    private final java.util.concurrent.atomic.AtomicReference<@Nullable Defined> defined =
            new java.util.concurrent.atomic.AtomicReference<>();

    /**
     * Makes the reader.
     *
     * @param issues the adapter's issues service
     * @param access the tracker's API and the person's token, asked for once a read
     * @param board the scope of the board, as the issues service writes a scope
     * @param states derives a story's state from its issues' when its {@code Status} is empty
     */
    public IssuesBoardReader(
            final IssuesReader issues,
            final Supplier<ForgeAccess> access,
            final String board,
            final StoryStates states) {
        this(issues, access, board, states, InstantSource.system());
    }

    /**
     * Makes the reader with its own clock.
     *
     * @param issues the adapter's issues service
     * @param access the tracker's API and the person's token, asked for once a read
     * @param board the scope of the board, as the issues service writes a scope
     * @param states derives a story's state from its issues' when its {@code Status} is empty
     * @param clock tells the time a board read is timed by
     */
    public IssuesBoardReader(
            final IssuesReader issues,
            final Supplier<ForgeAccess> access,
            final String board,
            final StoryStates states,
            final InstantSource clock) {
        if (board.isBlank()) {
            throw new IllegalArgumentException("A board is read by its scope");
        }
        this.issues = issues;
        this.access = access;
        this.board = board;
        this.states = states;
        this.clock = clock;
    }

    /**
     * Answers the probe that tells the store whether the board changed since its last whole read.
     *
     * @return the probe
     */
    public ChangeProbe probe() {
        return probe;
    }

    /**
     * Asks the board's first page with the token of the last whole read, and each repository's list
     * of open issues off the board, which that token does not cover; it keeps the board's page when
     * it changed, so the read that follows does not ask for it again.
     */
    private final class Probe implements ChangeProbe {

        @Override
        public boolean unchanged(final Snapshot current) {
            final Token held = changes.get();
            final String since = held == null ? null : held.token();
            if (since == null || !board.equals(current.config().projectId())) {
                return false;
            }
            final long before = asked.get();
            final ForgeAccess lent = access.get();
            final IssuePage first;
            try {
                first = issues.board(lent, board, BoardSide.BOARD, null, null, since);
            } catch (final ForgeIssuesRefused e) {
                if (held == null || held.began() != 0) {
                    throw e;
                }
                // A copy's token the tracker will not take is dropped, and the board read whole,
                // which says the tracker's refusal itself if it has one.
                changes.compareAndSet(held, null);
                return false;
            }
            if (first.delta()) {
                final Snapshot laid = laidOn(current, lent, first);
                if (laid != null) {
                    // The token moves only once the store holds the board laid, so a look that
                    // fails here, or whose board is never held, is answered the delta again.
                    listed.set(
                            lists(
                                    current,
                                    laid,
                                    lent,
                                    new Token(laid.tokens().board(), begun.get())));
                }
                return false;
            }
            if (!first.unchanged()) {
                kept.set(new KeptPage(first, clock.instant(), before));
                return false;
            }
            // An issue opened, closed or retitled off the board moves none of the board's tokens.
            final ListsRead read = lists(current, current, lent, null);
            if (read.lists().equals(current.unlisted())) {
                return true;
            }
            listed.set(read);
            return false;
        }

        /** Reads the lists off the board for a look at [base], to hold on [board]. */
        private ListsRead lists(
                final Snapshot base,
                final Snapshot board,
                final ForgeAccess lent,
                final @Nullable Token advance) {
            final List<String> faults = new ArrayList<>();
            final Map<String, String> tokens = new LinkedHashMap<>();
            final List<Snapshot.Unlisted> lists =
                    readUnlisted(base.config(), lent, faults, begun.incrementAndGet(), tokens);
            return new ListsRead(base, board, lists, faults, tokens, advance);
        }

        /**
         * Reads the rest of a delta the tracker began on its first page and lays it on the board
         * held, or answers null where only a whole read can tell: a later page that is no delta, or
         * a board not read whole here under these files.
         */
        private @Nullable Snapshot laidOn(
                final Snapshot current, final ForgeAccess lent, final IssuePage first) {
            final List<TrackerIssue> changed = new ArrayList<>(first.issues());
            final List<String> gone = new ArrayList<>(first.gone());
            final Set<String> cursors = new HashSet<>();
            IssuePage page = first;
            @Nullable String cursor = next(current.config(), page, cursors, "the board's changes");
            while (cursor != null) {
                page = issues.board(lent, board, BoardSide.BOARD, null, cursor, null);
                if (!page.delta()) {
                    return null;
                }
                changed.addAll(page.issues());
                gone.addAll(page.gone());
                cursor = next(current.config(), page, cursors, "the board's changes");
            }
            return delta(current.config(), current, changed, gone, page.changes());
        }

        @Override
        public @Nullable Snapshot listsChanged(final Snapshot current) {
            final ListsRead read = listed.getAndSet(null);
            if (read == null || read.base() != current) {
                return null;
            }
            final Snapshot board = read.board();
            // The board's own faults stay; those of a list are the ones this look found.
            final List<String> faults =
                    new ArrayList<>(
                            board.fieldFaults().stream()
                                    .filter(fault -> !fault.startsWith(LIST_REFUSED))
                                    .toList());
            faults.addAll(read.faults());
            final Snapshot answered =
                    BoardMapping.mappedSnapshot(
                                    board.config(),
                                    faults,
                                    board.raw(),
                                    board.fieldNames(),
                                    board.restFieldIds(),
                                    board.waits(),
                                    read.lists(),
                                    states)
                            .withTokens(new Snapshot.Tokens(board.tokens().board(), read.tokens()));
            final Token advance = read.advance();
            taken.set(advance == null ? null : new Taken(answered, advance));
            return answered;
        }

        @Override
        public void held(final Snapshot held) {
            final Taken answered = taken.getAndSet(null);
            if (answered != null && answered.board() == held) {
                changes.accumulateAndGet(answered.token(), IssuesBoardReader::newer);
            }
        }

        @Override
        public void forget() {
            kept.set(null);
            listed.set(null);
            taken.set(null);
        }
    }

    @Override
    public Instant now() {
        return clock.instant();
    }

    /**
     * Answers the board's copy, taken now; see {@link BoardCopyMapping#toCopy}. The copy holds no
     * change token, so the first read after a start from it reads the board whole.
     *
     * @param held the snapshot
     * @param cursor where the tracker's look for changes stands
     * @param heldItems the items held over the tracker's last whole list until it shows them
     * @return the copy, or null for a snapshot not read from this board
     */
    @Override
    public @Nullable BoardCopy toCopy(
            final Snapshot held, final ChangeCursor cursor, final List<OverlaidItem> heldItems) {
        if (!board.equals(held.config().projectId())) {
            // Not read from this board: its items could not be mapped again to its board.
            return null;
        }
        return BoardCopyMapping.toCopy(held, cursor, heldItems, Map.of(), clock.instant());
    }

    /**
     * Maps the board anew from a copy's items, as a read of them maps them, so the board and its
     * revision are the ones the copy was taken of.
     *
     * <p>A copy held under project files of another shape is mapped with the files as they stand
     * now, its workflow and work rules, and keeps only the lists of repositories the files still
     * name; the store then reads the board whole behind it.
     *
     * @param copy the copy
     * @param config what the project is read with, as its files name it now
     * @return the snapshot, or null when the copy is of another project or board, or holds a
     *     priority none of the planner's
     */
    @Override
    public @Nullable Snapshot fromCopy(final BoardCopy copy, final ProjectConfig config) {
        final TrackerBoard copied = copy.board();
        if (!copy.project().equals(BoardCopyMapping.project(config))
                || !board.equals(copied.id())
                || !Story.PRIORITIES.containsAll(copied.priorities())) {
            return null;
        }
        final ProjectConfig read =
                new ProjectConfig(
                        config.forge(),
                        config.project(),
                        config.commit(),
                        config.workflow(),
                        config.work(),
                        config.repositories(),
                        copied.fieldIds(),
                        copied.optionIds(),
                        board,
                        copied.priorities());
        // The board's size as held, which the first whole read tells its progress against.
        expect(copy.items().size());
        final Map<String, BoardModel.ProjectItem> items = new LinkedHashMap<>();
        for (final TrackedItem item : copy.items()) {
            items.putIfAbsent(item.id(), BoardCopyMapping.item(item));
        }
        final Map<String, Waited> waits = new LinkedHashMap<>();
        for (final TrackedWait wait : copy.waits()) {
            waits.put(wait.id(), new Waited(wait.repository(), wait.number(), wait.closed()));
        }
        final Set<String> named = Set.copyOf(config.names());
        final List<Snapshot.Unlisted> repositoryIssues =
                copy.unlisted().stream()
                        .filter(issue -> named.contains(issue.repository()))
                        .map(
                                issue ->
                                        new Snapshot.Unlisted(
                                                issue.id(),
                                                issue.repository(),
                                                issue.number(),
                                                issue.title(),
                                                issue.type(),
                                                issue.author(),
                                                issue.authorAssociation()))
                        .toList();
        // The copy's tokens stand for its board only under files of the same shape.
        final boolean same = copy.shape().equals(config.shape());
        final Map<String, String> listTokens = new LinkedHashMap<>();
        if (same) {
            copy.lists()
                    .forEach(
                            list -> {
                                if (named.contains(list.repository())) {
                                    listTokens.put(list.repository(), list.token());
                                }
                            });
        }
        // A repository the next read cannot list keeps what the copy held of it, with its token.
        for (final String repository : config.names()) {
            unlistedHeld.putIfAbsent(
                    repository,
                    new Listed(
                            repositoryIssues.stream()
                                    .filter(issue -> issue.repository().equals(repository))
                                    .toList(),
                            listTokens.get(repository),
                            0));
        }
        final Snapshot.Tokens tokens =
                same ? new Snapshot.Tokens(copy.boardToken(), listTokens) : Snapshot.Tokens.NONE;
        if (tokens.board() != null) {
            // Only where no read of this process gave one: a read's token is never older.
            changes.compareAndSet(null, new Token(tokens.board(), 0));
        }
        return BoardMapping.mappedSnapshot(
                        read,
                        BoardMapping.withStatusOptions(copied.faults(), read),
                        items,
                        copied.fieldNames(),
                        copied.restFieldIds(),
                        waits,
                        repositoryIssues,
                        states)
                .withTokens(tokens);
    }

    @Override
    public Snapshot read(final ProjectConfig config) {
        return read(config, keptPage());
    }

    /** Reads the board whole, from the first page given or, for none, from the tracker's. */
    private Snapshot read(final ProjectConfig config, final @Nullable IssuePage first) {
        final long began = begun.incrementAndGet();
        final int before = expected.get();
        final org.fuin.porelo.planner.store.ReadProgress start =
                new org.fuin.porelo.planner.store.ReadProgress(
                        clock.instant(), 0, before < 0 ? null : before, null, "the tracker");
        reading.set(start);
        // This read's newest progress, so a read ending never clears another's still running.
        final List<org.fuin.porelo.planner.store.ReadProgress> mine =
                new ArrayList<>(List.of(start));
        try {
            final ForgeAccess lent = access.get();
            final List<String> faults = new ArrayList<>();
            // Read before the board, so an issue placed on it meanwhile is an item of this read
            // and never shown as outside it.
            final Map<String, String> listTokens = new LinkedHashMap<>();
            final List<Snapshot.Unlisted> repositoryIssues =
                    readUnlisted(config, lent, faults, began, listTokens);
            final BoardRead read = boardPages(config, lent, first, mine);
            final Snapshot whole =
                    whole(config, lent, read, faults, repositoryIssues, began)
                            .withTokens(new Snapshot.Tokens(read.changes(), listTokens));
            expected.set(read.issues().size());
            return whole;
        } finally {
            reading.compareAndSet(mine.get(0), null);
        }
    }

    @Override
    public java.util.Optional<org.fuin.porelo.planner.store.ReadProgress> progress() {
        return java.util.Optional.ofNullable(reading.get());
    }

    /**
     * Takes the number of issues a board held before this process read one, such as its copy's, as
     * what the next whole read expects.
     *
     * @param issues the issues the board held
     */
    void expect(final int issues) {
        expected.compareAndSet(-1, issues);
    }

    /**
     * Reads the board whole for a save or a call: never from a page a probe kept, which may be from
     * before the save wrote, and no page kept until now is taken after it either.
     */
    private Snapshot readAsked(final ProjectConfig config) {
        asked.incrementAndGet();
        return read(config, null);
    }

    /**
     * The first page a probe kept a moment ago, taken once, or null for none or for one kept before
     * a save or a call asked for a read.
     */
    private @Nullable IssuePage keptPage() {
        final KeptPage page = kept.getAndSet(null);
        return page == null
                        || page.asked() != asked.get()
                        || page.at().plus(PAGE_KEPT).isBefore(clock.instant())
                ? null
                : page.page();
    }

    /**
     * Reads the issues a save or a look touched by name, with their board values and their links,
     * without laying them onto a board and without moving the board's change token: the token comes
     * only on a whole read's last page, so the next probe finds the board changed, the save's own
     * write included, and reads it whole. The board is read whole at once only where a read by name
     * cannot answer: for touched ids that are not issues alone, for a board not read here under
     * these project files, and before a whole read under them gave the board's fields.
     */
    @Override
    public Reread fetch(
            final ProjectConfig config,
            final Snapshot held,
            final Touched.Ids touched,
            final Map<String, Boolean> archived) {
        final Defined fields = defined.get();
        final Set<String> issues = issuesOf(touched, held);
        if (issues == null
                || !readHere(config, held)
                || fields == null
                || !fields.shape().equals(config.shape())) {
            return Reread.whole(readAsked(config));
        }
        asked.incrementAndGet();
        return named(held, issues, fields.fields(), archived, Map.of());
    }

    /**
     * Lays what the tracker answered changed since the board's token onto the board held: each
     * issue changed replaces the held one of its reference or is added, each one gone leaves, and
     * the stories, sub-issues and blockers they touch are read by name so they agree, as after a
     * save. Answers null where only a whole read can: for a board not read here under these project
     * files, or before a whole read under them gave the board's fields.
     *
     * @param config the project's files as they stand now
     * @param held the board held, read from the token the delta is measured from or an older one
     * @param changed the issues changed since the token, each whole as a board page answers it
     * @param gone the references that left the board since the token
     * @param token the board's change token the delta ended with
     * @return the board with the delta laid on, or null for a whole read instead
     */
    @Nullable Snapshot delta(
            final ProjectConfig config,
            final Snapshot held,
            final List<TrackerIssue> changed,
            final List<String> gone,
            final @Nullable String token) {
        final Defined fields = defined.get();
        if (!readHere(config, held) || fields == null || !fields.shape().equals(config.shape())) {
            return null;
        }
        final Map<String, @Nullable TrackerIssue> given = new LinkedHashMap<>();
        gone.forEach(reference -> given.put(reference, null));
        // An issue seen again on a later page counts once, the last answer standing.
        changed.forEach(issue -> given.put(issue.reference(), issue));
        final Set<String> laid = new LinkedHashSet<>(given.keySet());
        // An issue held that waits on one gone is laid again, so its wait is told off the board.
        for (final BoardModel.ProjectItem item : held.raw().values()) {
            final BoardModel.BoardIssue issue = item.issue();
            if (issue != null
                    && issue.blockedBy().nodes().stream()
                            .anyMatch(blocker -> gone.contains(blocker.id()))) {
                laid.add(issue.id());
            }
        }
        final Snapshot laidOn = apply(held, named(held, laid, fields.fields(), Map.of(), given));
        return laidOn.withTokens(new Snapshot.Tokens(token, held.tokens().lists()));
    }

    @Override
    public Snapshot reread(
            final ProjectConfig config, final Snapshot held, final Touched.Ids touched) {
        return reread(config, held, touched, Map.of());
    }

    @Override
    public Snapshot reread(
            final ProjectConfig config,
            final Snapshot held,
            final Touched.Ids touched,
            final Map<String, Boolean> archived) {
        return apply(held, fetch(config, held, touched, archived));
    }

    /**
     * The issues named with those a write of them changes too: the story each stands under, before
     * and now, and the issues under each, before and now, so a story and its issues agree.
     */
    private static Set<String> linked(
            final Set<String> issues, final Snapshot held, final Snapshot whole) {
        final Set<String> linked = new LinkedHashSet<>(issues);
        for (final Snapshot board : List.of(held, whole)) {
            for (final BoardModel.ProjectItem item : board.raw().values()) {
                final BoardModel.BoardIssue issue = item.issue();
                if (issue == null) {
                    continue;
                }
                final String parent = issue.parentId();
                if (issues.contains(issue.id())) {
                    if (parent != null) {
                        linked.add(parent);
                    }
                    issue.subIssues().nodes().forEach(sub -> linked.add(sub.id()));
                } else if (parent != null && issues.contains(parent)) {
                    linked.add(issue.id());
                }
            }
        }
        return linked;
    }

    /**
     * The issues a save or a look touched, or null where it named something a read by name cannot
     * answer: an item here is its issue's reference, and a number must name an issue named, by its
     * reference or by its repository and number on the board held; a database id names none.
     */
    private static @Nullable Set<String> issuesOf(final Touched.Ids touched, final Snapshot held) {
        final Set<String> issues = new LinkedHashSet<>(touched.issues());
        issues.addAll(touched.items());
        if (issues.isEmpty() || !touched.databaseIds().isEmpty()) {
            return null;
        }
        final Set<String> numbers = new HashSet<>();
        issues.forEach(reference -> numbers.add(reference.toLowerCase(Locale.ROOT)));
        for (final ItemView item : held.items().values()) {
            if (issues.contains(item.issueId())) {
                numbers.add((item.repository() + "#" + item.number()).toLowerCase(Locale.ROOT));
            }
        }
        return numbers.containsAll(touched.numbered()) ? issues : null;
    }

    /**
     * The named issues as the tracker holds them now, with the issues linked to them, read by name
     * with their board values, never the board whole: laid onto a board, the others stay as they
     * were read, or a call takes the issues it wrote since for a person's change.
     */
    private Reread named(
            final Snapshot held,
            final Set<String> issues,
            final Map<String, BoardField> fields,
            final Map<String, Boolean> archived,
            final Map<String, @Nullable TrackerIssue> given) {
        final ProjectConfig config = held.config();
        final ForgeAccess lent = access.get();
        // What the tracker already answered is not asked again; null is one gone from the board.
        final Map<String, @Nullable TrackerIssue> read = new LinkedHashMap<>(given);
        final Set<String> laid = linked(issues, held, held);
        readNamed(config, lent, laid, read);
        // One a person hung under a story or over an issue since is laid too, so the two agree.
        for (final String reference : issues) {
            final TrackerIssue now = read.get(reference);
            if (now != null) {
                final String parent = now.parent();
                if (parent != null) {
                    laid.add(parent);
                }
                laid.addAll(now.children());
            }
        }
        readNamed(config, lent, laid, read);
        // The issues the laid ones name, for their numbers and the state of a blocker off the
        // board.
        final Set<String> linked = new LinkedHashSet<>();
        for (final String reference : laid) {
            final TrackerIssue now = read.get(reference);
            if (now != null) {
                linked.addAll(now.children());
                linked.addAll(now.blockedBy());
            }
        }
        readNamed(config, lent, linked, read);
        final Map<String, TrackerIssue> named = new LinkedHashMap<>();
        read.forEach(
                (reference, issue) -> {
                    if (issue != null) {
                        named.put(reference, issue);
                    }
                });
        final List<String> faults = new ArrayList<>();
        final Map<String, BoardModel.ProjectItem> put = new LinkedHashMap<>();
        for (final String reference : laid) {
            // One the tracker holds no more or answers off the board is put nowhere: laid, it is
            // gone from the board, as a whole read would leave it.
            final BoardModel.ProjectItem now =
                    onBoard(config, reference, read, fields, named, faults);
            if (now != null) {
                put.put(now.id(), now);
            }
        }
        if (!faults.isEmpty()) {
            LOG.info("{} issues read by name are left out: {}", faults.size(), faults);
        }
        // The blockers off the board that the issues laid wait on, as they stand now.
        final Map<String, BoardModel.ProjectItem> items = new LinkedHashMap<>(held.raw());
        items.values()
                .removeIf(
                        item -> {
                            final BoardModel.BoardIssue issue = item.issue();
                            return issue != null && laid.contains(issue.id());
                        });
        items.putAll(put);
        final Map<String, BoardModel.IssueRef> off = BoardMapping.offBoard(items, config);
        final Map<String, Waited> waits = new LinkedHashMap<>();
        for (final String reference : laid) {
            final TrackerIssue now = read.get(reference);
            if (now == null) {
                continue;
            }
            for (final String blocker : now.blockedBy()) {
                final BoardModel.IssueRef ref = off.get(blocker);
                if (ref != null) {
                    final TrackerIssue state = named.get(blocker);
                    waits.put(
                            blocker,
                            new Waited(
                                    ref.repository(),
                                    ref.number(),
                                    state == null ? null : done(state.state())));
                }
            }
        }
        return new Reread(config, null, put, laid, archived, waits);
    }

    /** The item of an issue read by name, or null where it is not on the board or not mapped. */
    private static BoardModel.@Nullable ProjectItem onBoard(
            final ProjectConfig config,
            final String reference,
            final Map<String, @Nullable TrackerIssue> read,
            final Map<String, BoardField> fields,
            final Map<String, TrackerIssue> named,
            final List<String> faults) {
        final TrackerIssue now = read.get(reference);
        return now != null && BoardIssueReads.onBoard(now)
                ? item(config, now, fields, named, faults)
                : null;
    }

    /** Reads by name, with their board values, the issues wanted that were not read yet. */
    private void readNamed(
            final ProjectConfig config,
            final ForgeAccess lent,
            final Set<String> wanted,
            final Map<String, @Nullable TrackerIssue> read) {
        final List<String> unread =
                wanted.stream().filter(reference -> !read.containsKey(reference)).toList();
        if (unread.isEmpty()) {
            return;
        }
        read.putAll(
                BoardIssueReads.read(
                        unread,
                        asked -> issues.boardIssues(lent, board, asked),
                        why -> new StoreException.Unreadable(config.own(), why)));
    }

    /**
     * Lays a fetch's answer onto the newest board: a board read whole replaces it, waits read again
     * are mapped onto its items, and a delta of nothing leaves it as it is.
     */
    @Override
    public Snapshot apply(final Snapshot newest, final Reread delta) {
        final Snapshot whole = delta.whole();
        if (whole != null) {
            return whole;
        }
        if (delta.put().isEmpty() && delta.issues().isEmpty() && delta.waits().isEmpty()) {
            return newest;
        }
        // A delta lays items and waits only: the board keeps the fields it was read with.
        final ProjectConfig read = newest.config();
        final Map<String, BoardModel.ProjectItem> items = new LinkedHashMap<>();
        for (final Map.Entry<String, BoardModel.ProjectItem> each : newest.raw().entrySet()) {
            final BoardModel.BoardIssue issue = each.getValue().issue();
            if (issue == null || !delta.issues().contains(issue.id())) {
                items.put(each.getKey(), each.getValue());
                continue;
            }
            final BoardModel.ProjectItem fresh = delta.put().get(each.getKey());
            if (fresh != null) {
                items.put(each.getKey(), archived(fresh, delta));
            }
        }
        for (final BoardModel.ProjectItem fresh : delta.put().values()) {
            items.putIfAbsent(fresh.id(), archived(fresh, delta));
        }
        final Map<String, Waited> waits = new LinkedHashMap<>(newest.waits());
        waits.putAll(delta.waits());
        final Map<String, Waited> ordered = new LinkedHashMap<>();
        for (final String id : BoardMapping.offBoard(items, read).keySet()) {
            final Waited wait = waits.get(id);
            if (wait != null) {
                ordered.put(id, wait);
            }
        }
        // An issue now on the board is no longer offered off it.
        final List<Snapshot.Unlisted> unlisted =
                newest.unlisted().stream()
                        .filter(each -> !items.containsKey(each.nodeId()))
                        .toList();
        // The tokens of the reads the board was laid on: older than what is laid, never newer.
        return BoardMapping.mappedSnapshot(
                        read,
                        newest.fieldFaults(),
                        items,
                        newest.fieldNames(),
                        newest.restFieldIds(),
                        ordered,
                        unlisted,
                        states)
                .withTokens(newest.tokens());
    }

    /** An item read by name, archived as a look's list named it, else as the tracker answered. */
    private static BoardModel.ProjectItem archived(
            final BoardModel.ProjectItem fresh, final Reread delta) {
        final Boolean listed = delta.archived().get(fresh.id());
        if (listed == null || listed == fresh.archived()) {
            return fresh;
        }
        return new BoardModel.ProjectItem(
                fresh.id(),
                listed,
                fresh.issue(),
                fresh.values(),
                fresh.valuesPage(),
                fresh.valueCount());
    }

    /**
     * Reads again, together, the state of the issues the board's issues wait on that are no items
     * of it; a snapshot not read here is read again whole.
     */
    @Override
    public @Nullable Reread fetchWaits(final ProjectConfig config, final Snapshot held) {
        if (!readHere(config, held)) {
            return Reread.whole(read(config));
        }
        final ForgeAccess lent = access.get();
        final Map<String, BoardModel.IssueRef> offBoard =
                BoardMapping.offBoard(held.raw(), held.config());
        final Map<String, @Nullable TrackerIssue> shown = shown(config, lent, offBoard.keySet());
        final Map<String, Waited> waits = new LinkedHashMap<>();
        for (final Map.Entry<String, BoardModel.IssueRef> blocker : offBoard.entrySet()) {
            final BoardModel.IssueRef ref = blocker.getValue();
            final TrackerIssue issue = shown.get(blocker.getKey());
            waits.put(
                    blocker.getKey(),
                    new Waited(
                            ref.repository(),
                            ref.number(),
                            issue == null ? null : done(issue.state())));
        }
        if (waits.equals(held.waits())) {
            return null;
        }
        LOG.info("Read again the state of {} issues the board's issues wait on", waits.size());
        return new Reread(held.config(), null, Map.of(), Set.of(), Map.of(), waits);
    }

    @Override
    public Snapshot rewait(final ProjectConfig config, final Snapshot held) {
        final Reread delta = fetchWaits(config, held);
        return delta == null ? held : apply(held, delta);
    }

    /** Whether the snapshot was read here, under project files of the shape named now. */
    private boolean readHere(final ProjectConfig config, final Snapshot held) {
        return board.equals(held.config().projectId())
                && held.config().shape().equals(config.shape());
    }

    /** Every page of one whole read of the board, and the token it ended with. */
    private record BoardRead(
            List<TrackerIssue> issues,
            @Nullable List<BoardField> fields,
            @Nullable String changes) {}

    /**
     * Reads every page of the board, from the first page given when a probe kept one, and tells
     * after each page how far the read has come.
     */
    private BoardRead boardPages(
            final ProjectConfig config,
            final ForgeAccess lent,
            final @Nullable IssuePage kept,
            final List<org.fuin.porelo.planner.store.ReadProgress> mine) {
        final org.fuin.porelo.planner.store.ReadProgress start = mine.get(0);
        final List<TrackerIssue> read = new ArrayList<>();
        final Set<String> cursors = new HashSet<>();
        @Nullable List<BoardField> fields = null;
        @Nullable String cursor = null;
        @Nullable IssuePage given = kept;
        while (true) {
            final IssuePage page =
                    given != null
                            ? given
                            : issues.board(lent, board, BoardSide.BOARD, null, cursor, null);
            given = null;
            if (cursor == null) {
                fields = page.fields();
            }
            read.addAll(page.issues());
            final org.fuin.porelo.planner.store.ReadProgress now =
                    new org.fuin.porelo.planner.store.ReadProgress(
                            start.since(),
                            read.size(),
                            start.total(),
                            read.isEmpty() ? null : read.get(read.size() - 1).reference(),
                            start.from());
            // A later read that began meanwhile tells its own progress.
            if (reading.compareAndSet(mine.get(0), now)) {
                mine.set(0, now);
            }
            cursor = next(config, page, cursors, "the board");
            if (cursor == null) {
                return new BoardRead(read, fields, page.changes());
            }
        }
    }

    /**
     * The cursor of the next page, or null after the last; a page that does not move the read on,
     * empty while it names a next one or naming a cursor given before, ends the read refused, since
     * the tracker could answer such pages without end.
     */
    private static @Nullable String next(
            final ProjectConfig config,
            final IssuePage page,
            final Set<String> seen,
            final String what) {
        final String cursor = page.cursor();
        if (cursor == null) {
            return null;
        }
        if (cursor.isBlank() || page.issues().isEmpty() || !seen.add(cursor)) {
            throw new StoreException.Unreadable(
                    config.own(),
                    "the tracker named a next page of " + what + " without a new place to read on");
        }
        return cursor;
    }

    /** Maps a whole read of the board, with the issues it names off it read one by one. */
    private Snapshot whole(
            final ProjectConfig config,
            final ForgeAccess lent,
            final BoardRead read,
            final List<String> faults,
            final List<Snapshot.Unlisted> repositoryIssues,
            final long began) {
        final Map<String, BoardField> defined = new LinkedHashMap<>();
        final List<BoardField> fields = read.fields();
        if (fields != null) {
            // A later field of the same name stands for it, as on GitHub.
            fields.forEach(field -> defined.put(field.name(), field));
        }
        final Map<String, String> fieldIds = new LinkedHashMap<>();
        final Map<String, String> fieldNames = new LinkedHashMap<>();
        final Map<String, String> dataTypes = new LinkedHashMap<>();
        final Map<String, Map<String, String>> optionIds = new LinkedHashMap<>();
        for (final BoardField field : defined.values()) {
            // A field is named by its name: the service writes fields by name.
            fieldIds.put(field.name(), field.name());
            fieldNames.put(field.name(), field.name());
            dataTypes.put(field.name(), dataType(field.kind()));
            if (field.kind() == BoardField.Kind.SELECT) {
                final Map<String, String> byName = new LinkedHashMap<>();
                field.options().forEach(option -> byName.put(option, option));
                optionIds.put(field.name(), byName);
            }
        }
        BoardMapping.checkFields(config, dataTypes, optionIds, faults);
        this.defined.set(
                new Defined(
                        config.shape(),
                        java.util.Collections.unmodifiableMap(new LinkedHashMap<>(defined))));
        final ProjectConfig mapped =
                new ProjectConfig(
                        config.forge(),
                        config.project(),
                        config.commit(),
                        config.workflow(),
                        config.work(),
                        config.repositories(),
                        fieldIds,
                        optionIds,
                        board,
                        priorities(defined.get(FieldNames.PRIORITY)));

        final Map<String, TrackerIssue> byReference = new LinkedHashMap<>();
        for (final TrackerIssue issue : read.issues()) {
            // An issue seen again on a later page, as the order shifts while it is read, counts
            // once.
            byReference.putIfAbsent(issue.reference(), issue);
        }
        final Map<String, TrackerIssue> named = named(config, lent, byReference);
        final Map<String, BoardModel.ProjectItem> items = new LinkedHashMap<>();
        for (final TrackerIssue issue : byReference.values()) {
            final BoardModel.ProjectItem item = item(config, issue, defined, named, faults);
            if (item != null) {
                items.put(item.id(), item);
            }
        }
        final Map<String, Waited> waits = new LinkedHashMap<>();
        for (final Map.Entry<String, BoardModel.IssueRef> blocker :
                BoardMapping.offBoard(items, mapped).entrySet()) {
            final TrackerIssue issue = named.get(blocker.getKey());
            final BoardModel.IssueRef ref = blocker.getValue();
            waits.put(
                    blocker.getKey(),
                    new Waited(
                            ref.repository(),
                            ref.number(),
                            issue == null ? null : done(issue.state())));
        }
        final Token token = new Token(read.changes(), began);
        changes.accumulateAndGet(token, IssuesBoardReader::newer);
        return BoardMapping.mappedSnapshot(
                mapped, faults, items, fieldNames, Map.of(), waits, repositoryIssues, states);
    }

    /**
     * Every issue the board's issues name as sub-issue or blocker, by reference: those on the board
     * as read, the others read together; one the tracker does not show is left out.
     */
    private Map<String, TrackerIssue> named(
            final ProjectConfig config,
            final ForgeAccess lent,
            final Map<String, TrackerIssue> onBoard) {
        final Map<String, TrackerIssue> named = new LinkedHashMap<>(onBoard);
        final Set<String> wanted = new LinkedHashSet<>();
        for (final TrackerIssue issue : onBoard.values()) {
            wanted.addAll(issue.children());
            wanted.addAll(issue.blockedBy());
        }
        wanted.removeAll(onBoard.keySet());
        shown(config, lent, wanted)
                .forEach(
                        (reference, issue) -> {
                            if (issue != null) {
                                named.put(reference, issue);
                            }
                        });
        if (!wanted.isEmpty()) {
            LOG.info("Read {} issues the board names that are not on it", wanted.size());
        }
        return named;
    }

    /**
     * Reads issues by reference, as many in one call as the issues service takes: null for one the
     * tracker knows none of for us.
     */
    private Map<String, @Nullable TrackerIssue> shown(
            final ProjectConfig config, final ForgeAccess lent, final Collection<String> wanted) {
        if (wanted.isEmpty()) {
            return Map.of();
        }
        try {
            return BoardIssueReads.read(
                    wanted,
                    asked -> issues.boardIssues(lent, board, asked),
                    why -> new StoreException.Unreadable(config.own(), why));
        } catch (final ForgeIssuesRefused e) {
            if (e.reason() != ForgeIssuesRefused.Reason.NO_SUCH_ISSUE
                    && e.reason() != ForgeIssuesRefused.Reason.NO_SUCH_SCOPE) {
                throw e;
            }
            // One issue the token cannot see refuses the whole call: read alone, only it is left
            // out.
            LOG.info(
                    "The tracker refused the {} issues the board names off it together ({});"
                            + " they are read one by one",
                    wanted.size(),
                    e.getMessage());
        } catch (final StoreException.Unreadable e) {
            // An answer naming another reference, as for a repository renamed since.
            LOG.info(
                    "The tracker answered the {} issues the board names off it out of order ({});"
                            + " they are read one by one",
                    wanted.size(),
                    e.getMessage());
        }
        final Map<String, @Nullable TrackerIssue> alone = new LinkedHashMap<>();
        for (final String reference : wanted) {
            alone.put(reference, shownAlone(lent, reference));
        }
        return alone;
    }

    /** Reads one issue, or answers null when the tracker knows none of that reference for us. */
    private @Nullable TrackerIssue shownAlone(final ForgeAccess lent, final String reference) {
        try {
            return issues.issue(lent, reference);
        } catch (final ForgeIssuesRefused e) {
            if (e.reason() == ForgeIssuesRefused.Reason.NO_SUCH_ISSUE
                    || e.reason() == ForgeIssuesRefused.Reason.NO_SUCH_SCOPE) {
                return null;
            }
            throw e;
        }
    }

    /**
     * Gives one issue of the board as the project item GitHub's read would give it, or answers null
     * with a fault for one the mapping cannot place: one of a state the planner does not know, or
     * without a number or a time it last changed.
     */
    private static BoardModel.@Nullable ProjectItem item(
            final ProjectConfig config,
            final TrackerIssue issue,
            final Map<String, BoardField> defined,
            final Map<String, TrackerIssue> named,
            final List<String> faults) {
        final String repository = repository(config, issue.scope());
        final Long number = issue.number();
        final Instant updated = time(issue.updated());
        final String where = where(repository, number);
        final String state;
        final @Nullable String reason;
        switch (issue.state()) {
            case OPEN -> {
                state = "OPEN";
                reason = null;
            }
            case COMPLETED -> {
                state = "CLOSED";
                reason = "COMPLETED";
            }
            case NOT_PLANNED -> {
                state = "CLOSED";
                reason = "NOT_PLANNED";
            }
            default -> {
                faults.add(where + " is in a state the planner does not know and is left out");
                return null;
            }
        }
        if (number == null || number <= 0 || number > Integer.MAX_VALUE) {
            faults.add(where + " has no number in its repository and is left out");
            return null;
        }
        if (updated == null) {
            faults.add(where + " has no time of its last change that can be read and is left out");
            return null;
        }
        final List<BoardModel.ItemValue> values = values(issue, defined);
        final String priority = issue.fields().get(FieldNames.PRIORITY);
        final BoardModel.BoardIssue mapped =
                new BoardModel.BoardIssue(
                        issue.reference(),
                        0L,
                        (int) (long) number,
                        issue.title(),
                        issue.body(),
                        state,
                        reason,
                        updated,
                        repository,
                        issue.labels(),
                        issue.parent(),
                        refs(config, issue.children(), named),
                        refs(config, issue.blockedBy(), named),
                        WHOLE,
                        issue.type(),
                        issue.closed() == null ? null : time(issue.closed()),
                        priority == null
                                ? List.of()
                                : List.of(
                                        new BoardModel.IssueFieldOption(
                                                FieldNames.PRIORITY, priority)),
                        issue.labels().size(),
                        issue.assignees(),
                        issue.author(),
                        // GitHub's own word for the standing, NONE where the tracker gives none.
                        issue.authorStanding() == null ? "NONE" : issue.authorStanding().name());
        return new BoardModel.ProjectItem(
                issue.reference(),
                Boolean.TRUE.equals(issue.archived()),
                mapped,
                values,
                WHOLE,
                values.size());
    }

    /**
     * The issues named, each with its repository and number; one the tracker did not show is
     * counted but not named, as GitHub leaves out one the person's login cannot read, so it holds
     * its issue back.
     */
    private static BoardModel.IssueRefs refs(
            final ProjectConfig config,
            final List<String> references,
            final Map<String, TrackerIssue> named) {
        final List<BoardModel.IssueRef> refs = new ArrayList<>();
        for (final String reference : references) {
            final TrackerIssue issue = named.get(reference);
            final Long number = issue == null ? null : issue.number();
            if (issue != null && number != null && number > 0 && number <= Integer.MAX_VALUE) {
                refs.add(
                        new BoardModel.IssueRef(
                                reference,
                                0L,
                                (int) (long) number,
                                repository(config, issue.scope())));
            }
        }
        return new BoardModel.IssueRefs(refs, WHOLE, references.size());
    }

    /**
     * An issue's values of the board's fields, as GitHub gives a project item's: an option by its
     * name, a number as a number, anything else as text, each with the time it was last set. The
     * field Priority is the issue's own, as on GitHub, and a field the board does not define is
     * none of its values.
     */
    private static List<BoardModel.ItemValue> values(
            final TrackerIssue issue, final Map<String, BoardField> defined) {
        final List<BoardModel.ItemValue> values = new ArrayList<>();
        for (final Map.Entry<String, String> value : issue.fields().entrySet()) {
            final BoardField field = defined.get(value.getKey());
            if (field == null || FieldNames.PRIORITY.equals(field.name())) {
                continue;
            }
            final String set = issue.fieldsSet().get(field.name());
            final Instant at = set == null ? null : time(set);
            final String text = value.getValue();
            final Double number = field.kind() == BoardField.Kind.NUMBER ? number(text) : null;
            if (field.kind() == BoardField.Kind.SELECT) {
                values.add(new BoardModel.ItemValue(field.name(), text, text, null, null, at));
            } else if (number != null) {
                values.add(new BoardModel.ItemValue(field.name(), null, null, null, number, at));
            } else {
                values.add(new BoardModel.ItemValue(field.name(), null, null, text, null, at));
            }
        }
        return values;
    }

    /** A finite number a text holds, or null for none. */
    private static @Nullable Double number(final String text) {
        try {
            final double parsed = Double.parseDouble(text.strip());
            return Double.isFinite(parsed) ? parsed : null;
        } catch (final NumberFormatException e) {
            return null;
        }
    }

    /** A field kind in GitHub's words, which the check of the board's fields compares. */
    private static String dataType(final BoardField.Kind kind) {
        return kind == BoardField.Kind.SELECT ? FieldNames.Kind.SINGLE_SELECT.name() : kind.name();
    }

    /**
     * The priorities a board's select Priority holds, the highest first. Without one on the board,
     * Priority is the issue's own field, which GitHub keeps for the organization and no board read
     * gives: every priority it can hold is offered, and the tracker refuses a write of one it
     * lacks.
     */
    private static List<String> priorities(final @Nullable BoardField field) {
        if (field == null) {
            return HOLDABLE;
        }
        if (field.kind() != BoardField.Kind.SELECT) {
            return List.of();
        }
        return HOLDABLE.stream()
                .filter(priority -> field.options().contains(IssuePriority.option("", priority)))
                .toList();
    }

    /**
     * An issue's repository as GitHub names it, owner and name, from its scope on the project's
     * forge; a scope of another form stays as it is, which the mapping leaves out as outside the
     * project's owner.
     */
    private static String repository(final ProjectConfig config, final String scope) {
        final String forge = config.forge().toString();
        final String prefix = forge.endsWith("/") ? forge : forge + "/";
        if (!scope.startsWith(prefix)) {
            return scope;
        }
        final String path = scope.substring(prefix.length());
        return path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    }

    /** The scope of one of the project's repositories, as the service writes it. */
    private static String scope(final ProjectConfig config, final String repository) {
        final String forge = config.forge().toString();
        return (forge.endsWith("/") ? forge : forge + "/")
                + config.project().owner()
                + "/"
                + repository;
    }

    /** Names an item in a fault only in a form an address can have. */
    private static String where(final String repository, final @Nullable Long number) {
        final int slash = repository.indexOf('/');
        final boolean shaped =
                slash > 0
                        && REPOSITORY_PART.matcher(repository.substring(0, slash)).matches()
                        && REPOSITORY_PART.matcher(repository.substring(slash + 1)).matches();
        return shaped && number != null ? "Item " + repository + "#" + number : "An item";
    }

    /** A time of the service's form, or null for one that cannot be read. */
    private static @Nullable Instant time(final String text) {
        try {
            return Instant.parse(text);
        } catch (final DateTimeParseException e) {
            return null;
        }
    }

    /** Done only when the tracker has it closed; open or a state of no known kind is not. */
    private static @Nullable Boolean done(final String state) {
        return switch (state) {
            case OPEN -> Boolean.FALSE;
            case COMPLETED, NOT_PLANNED -> Boolean.TRUE;
            default -> null;
        };
    }

    /** The token of the read begun later, so a read that ends late never moves the token back. */
    private static Token newer(final @Nullable Token held, final Token read) {
        return held == null || read.began() >= held.began() ? read : held;
    }

    /**
     * Reads the open issues off the board of each of the project's repositories; a repository the
     * tracker shows no list of adds a fault and keeps the list last read of it.
     *
     * @param began when the read began, as {@link #begun} counts
     */
    private List<Snapshot.Unlisted> readUnlisted(
            final ProjectConfig config,
            final ForgeAccess lent,
            final List<String> faults,
            final long began,
            final Map<String, String> tokens) {
        final List<String> names = config.names();
        final List<Snapshot.Unlisted> all = new ArrayList<>();
        for (int from = 0; from < names.size(); from += IssuesProtocol.MAX_UNLISTED_SCOPES) {
            all.addAll(
                    readUnlisted(
                            config,
                            lent,
                            names.subList(
                                    from,
                                    Math.min(
                                            names.size(),
                                            from + IssuesProtocol.MAX_UNLISTED_SCOPES)),
                            faults,
                            began,
                            tokens));
        }
        return all;
    }

    /** Reads the lists of up to the most repositories one call names, each with its outcome. */
    private List<Snapshot.Unlisted> readUnlisted(
            final ProjectConfig config,
            final ForgeAccess lent,
            final List<String> repositories,
            final List<String> faults,
            final long began,
            final Map<String, String> tokens) {
        final Map<String, String> byScope = new LinkedHashMap<>();
        final Map<String, String> since = new LinkedHashMap<>();
        // The list and its token are taken as one, so a token never vouches for another list.
        final Map<String, @Nullable Listed> before = new LinkedHashMap<>();
        for (final String repository : repositories) {
            final String scope = scope(config, repository);
            byScope.put(scope, repository);
            final Listed held = unlistedHeld.get(repository);
            before.put(repository, held);
            if (held != null && held.token() != null) {
                since.put(scope, held.token());
            }
        }
        final Map<String, List<TrackerIssue>> answered = new LinkedHashMap<>();
        final Set<String> cursors = new HashSet<>();
        @Nullable String cursor = null;
        UnlistedPage page;
        do {
            page = issues.unlisted(lent, board, List.copyOf(byScope.keySet()), since, cursor);
            for (final TrackerIssue issue : page.issues()) {
                if (!byScope.containsKey(issue.scope())) {
                    throw new StoreException.Unreadable(
                            config.own(),
                            "the tracker answered an issue of "
                                    + issue.scope()
                                    + ", a list it was not asked for");
                }
                answered.computeIfAbsent(issue.scope(), scope -> new ArrayList<>()).add(issue);
            }
            cursor = page.cursor();
            if (cursor != null && !cursors.add(cursor)) {
                throw new StoreException.Unreadable(
                        config.own(), "the tracker answered the lists off the board in a loop");
            }
        } while (cursor != null);
        final Set<String> told =
                page.lists().stream().map(UnlistedList::scope).collect(Collectors.toSet());
        if (!told.equals(byScope.keySet()) || told.size() != page.lists().size()) {
            throw new StoreException.Unreadable(
                    config.own(),
                    "the tracker answered the lists of "
                            + page.lists().stream().map(UnlistedList::scope).toList()
                            + " when asked for those of "
                            + byScope.keySet());
        }
        final List<Snapshot.Unlisted> all = new ArrayList<>();
        for (final UnlistedList list : page.lists()) {
            final String repository = Objects.requireNonNull(byScope.get(list.scope()));
            final Listed held = before.get(repository);
            if ((list.unchanged() || list.delta()) && !since.containsKey(list.scope())) {
                // Only a list read before has something to lay a delta on or to keep.
                throw new StoreException.Unreadable(
                        config.own(),
                        "the tracker answered the list of "
                                + list.scope()
                                + " as unchanged or as a delta, but the planner sent no token for it");
            }
            final String refused = list.refused();
            if (refused != null) {
                faults.add(
                        LIST_REFUSED
                                + repository
                                + " ("
                                + refused
                                + "); the list last read of it is kept");
                all.addAll(held == null ? List.of() : held.issues());
                if (held != null && held.token() != null) {
                    tokens.put(repository, held.token());
                }
                continue;
            }
            final List<Snapshot.Unlisted> read =
                    listed(repository, list, held, answered.getOrDefault(list.scope(), List.of()));
            final String token = list.changes();
            if (token != null) {
                tokens.put(repository, token);
            }
            // A read begun before the list held never replaces it.
            unlistedHeld.merge(
                    repository,
                    new Listed(List.copyOf(read), token, began),
                    (kept, mine) -> mine.began() >= kept.began() ? mine : kept);
            all.addAll(read);
        }
        return all;
    }

    /**
     * A repository's list as the tracker answered it: the one held for unchanged, the one held with
     * the delta laid on by reference, or the issues answered for a list read whole.
     */
    private static List<Snapshot.Unlisted> listed(
            final String repository,
            final UnlistedList list,
            final @Nullable Listed held,
            final List<TrackerIssue> answered) {
        if (held != null && list.unchanged()) {
            return held.issues();
        }
        final Map<String, Snapshot.Unlisted> read = new LinkedHashMap<>();
        if (held != null && list.delta()) {
            held.issues().forEach(issue -> read.put(issue.nodeId(), issue));
            list.gone().forEach(read::remove);
        }
        for (final TrackerIssue issue : answered) {
            final Snapshot.Unlisted unlisted = unlisted(repository, issue);
            if (unlisted != null) {
                read.put(unlisted.nodeId(), unlisted);
            } else {
                read.remove(issue.reference());
            }
        }
        return List.copyOf(read.values());
    }

    /** An open issue off the board as the planner shows it, or null for one of no number. */
    private static Snapshot.@Nullable Unlisted unlisted(
            final String repository, final TrackerIssue issue) {
        final Long number = issue.number();
        if (number == null || number <= 0 || number > Integer.MAX_VALUE) {
            return null;
        }
        return new Snapshot.Unlisted(
                issue.reference(),
                repository,
                (int) (long) number,
                issue.title(),
                issue.type(),
                issue.author(),
                issue.authorStanding() == null ? null : issue.authorStanding().name());
    }
}
