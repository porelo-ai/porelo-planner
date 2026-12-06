package org.fuin.porelo.planner.store.tracker;

import java.time.Instant;
import java.time.InstantSource;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.fuin.porelo.build.api.BoardField;
import org.fuin.porelo.build.api.BoardSide;
import org.fuin.porelo.build.api.ForgeAccess;
import org.fuin.porelo.build.api.ForgeIssuesRefused;
import org.fuin.porelo.build.api.IssuePage;
import org.fuin.porelo.build.api.IssuesReader;
import org.fuin.porelo.build.api.TrackerIssue;
import org.fuin.porelo.forge.github.GitHubGraphQl;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.fuin.porelo.planner.store.issues.IssuePriority;
import org.fuin.porelo.planner.store.issues.StoryStates;
import org.fuin.porelo.planner.store.issues.Waited;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reads a board through an adapter's issues service and maps it as {@link ItemsBoardReader} maps a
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
    private static final GitHubGraphQl.PageInfo WHOLE = new GitHubGraphQl.PageInfo(false, null);

    private final IssuesReader issues;

    private final Supplier<ForgeAccess> access;

    private final String board;

    private final StoryStates states;

    private final InstantSource clock;

    /** The change token the last whole read of the board ended with, or null before one. */
    private volatile @Nullable String changes;

    /** Each repository's open issues off the board as last read, kept for a list refused. */
    private final Map<String, List<Snapshot.Unlisted>> unlistedHeld =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Each repository's change token of its list off the board, where the tracker gives one. */
    private final Map<String, String> unlistedChanges =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * How long the board's first page a probe found changed is taken by the read that follows it,
     * which the store starts at once; a page older than that is asked anew.
     */
    static final java.time.Duration PAGE_KEPT = java.time.Duration.ofSeconds(10);

    /** A first page of the board a probe found changed, and when it came. */
    private record KeptPage(IssuePage page, Instant at) {}

    /** The first page the last probe found changed, until a read takes it. */
    private final java.util.concurrent.atomic.AtomicReference<@Nullable KeptPage> kept =
            new java.util.concurrent.atomic.AtomicReference<>();

    private final ChangeProbe probe = new Probe();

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
            final String since = changes;
            if (since == null || !board.equals(current.config().projectId())) {
                return false;
            }
            final ForgeAccess lent = access.get();
            final IssuePage first = issues.board(lent, board, BoardSide.BOARD, null, null, since);
            if (!first.unchanged()) {
                kept.set(new KeptPage(first, clock.instant()));
                return false;
            }
            // An issue opened, closed or retitled off the board moves none of the board's tokens.
            return readUnlisted(current.config(), lent, new ArrayList<>())
                    .equals(current.unlisted());
        }

        @Override
        public void forget() {
            kept.set(null);
        }
    }

    @Override
    public Instant now() {
        return clock.instant();
    }

    @Override
    public Snapshot read(final ProjectConfig config) {
        final ForgeAccess lent = access.get();
        final List<String> faults = new ArrayList<>();
        // Read before the board, so an issue placed on it meanwhile is an item of this read and
        // never shown as outside it.
        final List<Snapshot.Unlisted> repositoryIssues = readUnlisted(config, lent, faults);
        final BoardRead read = boardPages(config, lent, keptPage());
        return whole(config, lent, read, faults, repositoryIssues);
    }

    /** The first page a probe kept a moment ago, taken once, or null for none. */
    private @Nullable IssuePage keptPage() {
        final KeptPage page = kept.getAndSet(null);
        return page == null || page.at().plus(PAGE_KEPT).isBefore(clock.instant())
                ? null
                : page.page();
    }

    /**
     * Reads the board again whole, once: the tracker's change token comes only on a read's last
     * page and does not move for a change the board does not show, such as an issue off it, so what
     * a save or a look touched is read with the board rather than asked about first.
     */
    @Override
    public Reread fetch(
            final ProjectConfig config,
            final Snapshot held,
            final Touched.Ids touched,
            final Map<String, Boolean> archived) {
        return Reread.whole(read(config));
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
        final ProjectConfig read = newest.config();
        final Map<String, Waited> waits = new LinkedHashMap<>(newest.waits());
        waits.putAll(delta.waits());
        final Map<String, Waited> ordered = new LinkedHashMap<>();
        for (final String id : ItemsBoardReader.offBoard(newest.raw(), read).keySet()) {
            final Waited wait = waits.get(id);
            if (wait != null) {
                ordered.put(id, wait);
            }
        }
        return ItemsBoardReader.mappedSnapshot(
                read,
                newest.fieldFaults(),
                newest.raw(),
                newest.fieldNames(),
                newest.restFieldIds(),
                ordered,
                newest.unlisted(),
                states);
    }

    /**
     * Reads again, one by one, the state of the issues the board's issues wait on that are no items
     * of it; a snapshot not read here is read again whole.
     */
    @Override
    public @Nullable Reread fetchWaits(final ProjectConfig config, final Snapshot held) {
        if (!readHere(config, held)) {
            return Reread.whole(read(config));
        }
        final ForgeAccess lent = access.get();
        final Map<String, Waited> waits = new LinkedHashMap<>();
        for (final Map.Entry<String, GitHubGraphQl.IssueRef> blocker :
                ItemsBoardReader.offBoard(held.raw(), held.config()).entrySet()) {
            final GitHubGraphQl.IssueRef ref = blocker.getValue();
            final TrackerIssue issue = shown(lent, blocker.getKey());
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

    /** Whether the snapshot was read here, under the project files named now. */
    private boolean readHere(final ProjectConfig config, final Snapshot held) {
        return board.equals(held.config().projectId())
                && held.config().commit().equals(config.commit());
    }

    /** Every page of one whole read of the board, and the token it ended with. */
    private record BoardRead(
            List<TrackerIssue> issues,
            @Nullable List<BoardField> fields,
            @Nullable String changes) {}

    /** Reads every page of the board, from the first page given when a probe kept one. */
    private BoardRead boardPages(
            final ProjectConfig config, final ForgeAccess lent, final @Nullable IssuePage kept) {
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
            final List<Snapshot.Unlisted> repositoryIssues) {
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
        ItemsBoardReader.checkFields(config, dataTypes, optionIds, faults);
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
        final Map<String, TrackerIssue> named = named(lent, byReference);
        final Map<String, GitHubGraphQl.ProjectItem> items = new LinkedHashMap<>();
        for (final TrackerIssue issue : byReference.values()) {
            final GitHubGraphQl.ProjectItem item = item(config, issue, defined, named, faults);
            if (item != null) {
                items.put(item.id(), item);
            }
        }
        final Map<String, Waited> waits = new LinkedHashMap<>();
        for (final Map.Entry<String, GitHubGraphQl.IssueRef> blocker :
                ItemsBoardReader.offBoard(items, mapped).entrySet()) {
            final TrackerIssue issue = named.get(blocker.getKey());
            final GitHubGraphQl.IssueRef ref = blocker.getValue();
            waits.put(
                    blocker.getKey(),
                    new Waited(
                            ref.repository(),
                            ref.number(),
                            issue == null ? null : done(issue.state())));
        }
        changes = read.changes();
        return ItemsBoardReader.mappedSnapshot(
                mapped, faults, items, fieldNames, Map.of(), waits, repositoryIssues, states);
    }

    /**
     * Every issue the board's issues name as sub-issue or blocker, by reference: those on the board
     * as read, the others read one by one; one the tracker does not show is left out.
     */
    private Map<String, TrackerIssue> named(
            final ForgeAccess lent, final Map<String, TrackerIssue> onBoard) {
        final Map<String, TrackerIssue> named = new LinkedHashMap<>(onBoard);
        final Set<String> wanted = new LinkedHashSet<>();
        for (final TrackerIssue issue : onBoard.values()) {
            wanted.addAll(issue.children());
            wanted.addAll(issue.blockedBy());
        }
        wanted.removeAll(onBoard.keySet());
        for (final String reference : wanted) {
            final TrackerIssue issue = shown(lent, reference);
            if (issue != null) {
                named.put(reference, issue);
            }
        }
        if (!wanted.isEmpty()) {
            LOG.info("Read {} issues the board names that are not on it", wanted.size());
        }
        return named;
    }

    /** Reads one issue, or answers null when the tracker knows none of that reference for us. */
    private @Nullable TrackerIssue shown(final ForgeAccess lent, final String reference) {
        try {
            return issues.issue(lent, reference);
        } catch (final ForgeIssuesRefused e) {
            if (e.reason() == ForgeIssuesRefused.Reason.NO_SUCH_ISSUE) {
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
    private static GitHubGraphQl.@Nullable ProjectItem item(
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
        final List<GitHubGraphQl.ItemValue> values = values(issue, defined);
        final String priority = issue.fields().get(FieldNames.PRIORITY);
        final GitHubGraphQl.BoardIssue mapped =
                new GitHubGraphQl.BoardIssue(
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
                                        new GitHubGraphQl.IssueFieldOption(
                                                FieldNames.PRIORITY, priority)),
                        issue.labels().size(),
                        issue.assignees(),
                        issue.author(),
                        // GitHub's own word for the standing, NONE where the tracker gives none.
                        issue.authorStanding() == null ? "NONE" : issue.authorStanding().name());
        return new GitHubGraphQl.ProjectItem(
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
    private static GitHubGraphQl.IssueRefs refs(
            final ProjectConfig config,
            final List<String> references,
            final Map<String, TrackerIssue> named) {
        final List<GitHubGraphQl.IssueRef> refs = new ArrayList<>();
        for (final String reference : references) {
            final TrackerIssue issue = named.get(reference);
            final Long number = issue == null ? null : issue.number();
            if (issue != null && number != null && number > 0 && number <= Integer.MAX_VALUE) {
                refs.add(
                        new GitHubGraphQl.IssueRef(
                                reference,
                                0L,
                                (int) (long) number,
                                repository(config, issue.scope())));
            }
        }
        return new GitHubGraphQl.IssueRefs(refs, WHOLE, references.size());
    }

    /**
     * An issue's values of the board's fields, as GitHub gives a project item's: an option by its
     * name, a number as a number, anything else as text, each with the time it was last set. The
     * field Priority is the issue's own, as on GitHub, and a field the board does not define is
     * none of its values.
     */
    private static List<GitHubGraphQl.ItemValue> values(
            final TrackerIssue issue, final Map<String, BoardField> defined) {
        final List<GitHubGraphQl.ItemValue> values = new ArrayList<>();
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
                values.add(new GitHubGraphQl.ItemValue(field.name(), text, text, null, null, at));
            } else if (number != null) {
                values.add(new GitHubGraphQl.ItemValue(field.name(), null, null, null, number, at));
            } else {
                values.add(new GitHubGraphQl.ItemValue(field.name(), null, null, text, null, at));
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

    /**
     * Reads the open issues off the board of each of the project's repositories; a repository the
     * tracker shows no list of adds a fault and keeps the list last read of it.
     */
    /** Keeps a list's change token, or forgets the one held when the tracker gave none. */
    private void tokenOf(final String repository, final @Nullable String token) {
        if (token == null) {
            unlistedChanges.remove(repository);
        } else {
            unlistedChanges.put(repository, token);
        }
    }

    private List<Snapshot.Unlisted> readUnlisted(
            final ProjectConfig config, final ForgeAccess lent, final List<String> faults) {
        final List<Snapshot.Unlisted> all = new ArrayList<>();
        for (final String repository : config.names()) {
            final String scope = scope(config, repository);
            final List<Snapshot.Unlisted> read = new ArrayList<>();
            try {
                final Set<String> cursors = new HashSet<>();
                @Nullable String cursor = null;
                final List<Snapshot.Unlisted> before = unlistedHeld.get(repository);
                final String since = before == null ? null : unlistedChanges.get(repository);
                do {
                    final IssuePage page =
                            issues.board(
                                    lent,
                                    scope,
                                    BoardSide.UNLISTED,
                                    board,
                                    cursor,
                                    cursor == null ? since : null);
                    if (page.unchanged() && before != null) {
                        read.addAll(before);
                        break;
                    }
                    for (final TrackerIssue issue : page.issues()) {
                        final Long number = issue.number();
                        if (number != null && number > 0 && number <= Integer.MAX_VALUE) {
                            read.add(
                                    new Snapshot.Unlisted(
                                            issue.reference(),
                                            repository,
                                            (int) (long) number,
                                            issue.title(),
                                            issue.type(),
                                            issue.author(),
                                            issue.authorStanding() == null
                                                    ? null
                                                    : issue.authorStanding().name()));
                        }
                    }
                    cursor = next(config, page, cursors, "the issues of " + repository);
                    if (cursor == null) {
                        tokenOf(repository, page.changes());
                    }
                } while (cursor != null);
            } catch (final ForgeIssuesRefused e) {
                if (e.reason() != ForgeIssuesRefused.Reason.NO_SUCH_SCOPE) {
                    throw e;
                }
                faults.add(
                        "The tracker refused the list of the issues of "
                                + repository
                                + " ("
                                + e.reason().wire()
                                + "); the list last read of it is kept");
                all.addAll(unlistedHeld.getOrDefault(repository, List.of()));
                continue;
            }
            unlistedHeld.put(repository, List.copyOf(read));
            all.addAll(read);
        }
        return all;
    }
}
