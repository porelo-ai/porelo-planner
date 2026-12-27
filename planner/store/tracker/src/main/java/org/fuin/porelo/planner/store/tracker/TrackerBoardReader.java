package org.fuin.porelo.planner.store.tracker;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.fuin.porelo.issues.api.Failure;
import org.fuin.porelo.issues.api.IssueTracker;
import org.fuin.porelo.issues.api.TrackerException;
import org.fuin.porelo.issues.api.model.Author;
import org.fuin.porelo.issues.api.model.ChangeToken;
import org.fuin.porelo.issues.api.model.CloseReason;
import org.fuin.porelo.issues.api.model.Field;
import org.fuin.porelo.issues.api.model.FieldName;
import org.fuin.porelo.issues.api.model.FieldValue;
import org.fuin.porelo.issues.api.model.Issue;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.model.Part;
import org.fuin.porelo.issues.api.model.Priority;
import org.fuin.porelo.issues.api.model.Schema;
import org.fuin.porelo.issues.api.model.ScopeRef;
import org.fuin.porelo.issues.api.view.BoardContent;
import org.fuin.porelo.issues.api.view.Changes;
import org.fuin.porelo.issues.api.view.IssueSet;
import org.fuin.porelo.issues.api.view.Related;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.AttachmentLimits;
import org.fuin.porelo.planner.store.CallHold;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.ItemNames;
import org.fuin.porelo.planner.store.LookFailure;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Takes;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.fuin.porelo.planner.store.issues.IssueMapping;
import org.fuin.porelo.planner.store.issues.PriorityOptions;
import org.fuin.porelo.planner.store.issues.StoryStates;
import org.fuin.porelo.planner.store.issues.Waited;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reads a board through the issues interface: the board's schema once, the whole board to open or
 * reload it, the issues of one item by name with those around them, and what changed since the
 * board's token for a poll. It never reads the whole board for anything but a whole read: a read by
 * name it cannot answer fails loudly.
 */
public final class TrackerBoardReader implements BoardReader {

    private static final Logger LOG = LoggerFactory.getLogger(TrackerBoardReader.class);

    /**
     * The start of the board's fault while the tracker's last answer to a read was a failure: the
     * board and its token are kept, not confirmed until a read succeeds.
     */
    static final String UNCONFIRMED = "Not confirmed by the tracker since its last read failed: ";

    /** A list read whole, which names no next page. */
    private static final BoardModel.PageInfo WHOLE = new BoardModel.PageInfo(false, null);

    /** What is read around an issue read by name: its story, its issues and what it waits on. */
    private static final Set<Related> AROUND =
            EnumSet.of(Related.PARENT, Related.CHILDREN, Related.BLOCKERS);

    private final IssueTracker tracker;

    private final String board;

    private final StoryStates states;

    private final InstantSource clock;

    /** The board's schema, read once at the first whole read. */
    private final AtomicReference<@Nullable Schema> schema = new AtomicReference<>();

    /**
     * The tracker's failure of the last read and when it came, until a look or a whole read is
     * answered: it marks the board held unconfirmed and says when to ask again, and is no gate.
     */
    private record Failed(Failure failure, Instant at) {}

    /** The tracker's name in a refusal. */
    private final Supplier<String> name;

    private final AtomicReference<@Nullable Failed> failed = new AtomicReference<>();

    /**
     * Until when the tracker asked not to be asked, and its words: the failure's time plus its
     * wait. Only a later rate limit moves it, and only later; no answer and no other failure lifts
     * it.
     */
    private record Wait(Instant until, String words) {}

    /** The longest a told wait holds saves and looks back, as long as a save itself waits. */
    private static final Duration MOST_WAIT = Duration.ofDays(1);

    private final AtomicReference<@Nullable Wait> notBefore = new AtomicReference<>();

    private final ChangeProbe probe = new Probe();

    /**
     * Each issue as last read or answered, by the planner's id: what a save's expectations are
     * taken from, so a write needs no read of its own before it.
     */
    private volatile Map<String, Issue> held = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * The issues a whole read answered, with every read laid since, until the store holds the board
     * it gives: then they replace {@link #held} in one step, so a save judged meanwhile takes its
     * expectations from the board still held, never from one it does not show yet. Null while no
     * whole read waits to be taken in.
     */
    private @Nullable Map<String, Issue> takenIn;

    /**
     * What the last look laid of an issue held: the issue before it, null for none, and after, with
     * the last save's answer kept for it before and after.
     */
    private record LookLaid(
            @Nullable Issue before,
            @Nullable Issue after,
            @Nullable Saved savedBefore,
            @Nullable Saved savedAfter) {}

    /**
     * The issues the last look laid among those held, until the store takes or drops its board: a
     * board the store drops leaves the issues held as they were, so a save's expectations stay
     * those of the board shown.
     */
    private @Nullable Map<String, LookLaid> lookLaid;

    /** Guards {@link #takenIn} and each change of {@link #held}. */
    private final Object heldLock = new Object();

    /**
     * The issues a save asked by name that the tracker did not answer, until the next whole read.
     */
    private final Set<String> unanswered = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * The issues a save laid with what it wrote and the tracker's read did not carry yet, each at
     * the version read, as {@link MadeReads.Completed#key} names it, with the parts filled in.
     */
    private final Map<String, Set<Part>> filled = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * An issue as the tracker answered the last save of it.
     *
     * @param before the tracker's version of it when that save began, as {@link #shown} gives it,
     *     or null for an issue that save made
     * @param after the issue as that save laid it
     * @param shown the version the window is shown of it since
     * @param first the workflow's first state when that save made the issue, else null
     * @param laid whether an issue that save made was held since
     * @param whole whether the tracker gave an issue that save made whole, as the save left it: in
     *     the read after the save or in a later one
     */
    private record Saved(
            @Nullable String before,
            Issue after,
            String shown,
            @Nullable String first,
            boolean laid,
            boolean whole) {

        /** Whether that save made the issue and a read gives it as that save left it. */
        boolean madeAs(final Issue fresh) {
            return first != null && MadeReads.asLeft(after, first, fresh);
        }
    }

    /**
     * The last save's answer for each issue: while the issue is held at one of its versions, and
     * for an issue that save made until the next save of it, until a read gives it otherwise once
     * the tracker gave it whole, or until a whole read lacks it.
     */
    private final Map<IssueRef, Saved> saved = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Makes the reader.
     *
     * @param tracker the board's tracker
     * @param board the board's address, which a snapshot read here names as its project id
     * @param states derives a story's state from its issues' when its {@code Status} is empty
     */
    public TrackerBoardReader(
            final IssueTracker tracker, final String board, final StoryStates states) {
        this(tracker, board, states, InstantSource.system());
    }

    /**
     * Makes the reader with its own clock.
     *
     * @param tracker the board's tracker
     * @param board the board's address, which a snapshot read here names as its project id
     * @param states derives a story's state from its issues' when its {@code Status} is empty
     * @param clock tells the time of a failure, from which the tracker's wait is counted
     */
    public TrackerBoardReader(
            final IssueTracker tracker,
            final String board,
            final StoryStates states,
            final InstantSource clock) {
        this(tracker, board, states, clock, () -> "the tracker");
    }

    /**
     * Makes the reader with its own clock and the name its tracker is shown by.
     *
     * @param tracker the board's tracker
     * @param board the board's address, which a snapshot read here names as its project id
     * @param states derives a story's state from its issues' when its {@code Status} is empty
     * @param clock tells the time of a failure, from which the tracker's wait is counted
     * @param name the tracker's name in a refusal, asked after a read, since an adapter tells it
     *     only once it runs
     */
    TrackerBoardReader(
            final IssueTracker tracker,
            final String board,
            final StoryStates states,
            final InstantSource clock,
            final Supplier<String> name) {
        if (board.isBlank()) {
            throw new IllegalArgumentException("A board is read by its address");
        }
        this.tracker = tracker;
        this.board = board;
        this.states = states;
        this.clock = clock;
        this.name = name;
    }

    /**
     * Answers the probe that asks the tracker what changed since the token of the board it is
     * given.
     *
     * @return the probe
     */
    public ChangeProbe probe() {
        return probe;
    }

    /**
     * Answers the board's tracker, which a save writes to.
     *
     * @return the tracker
     */
    IssueTracker tracker() {
        return tracker;
    }

    @Override
    public Instant now() {
        return clock.instant();
    }

    // ------------------------------------------------------------------ whole reads

    /**
     * Reads the whole board in one read, then the schema once, before the board is mapped; the
     * board answered carries the read's token, so it and its token are held together or not at all.
     */
    @Override
    public Snapshot read(final ProjectConfig config) {
        return wholeAsked(config, new View.WholeBoard());
    }

    /**
     * Reads the whole board as {@link #read(ProjectConfig)} does, the tracker's cache read anew.
     */
    @Override
    public Snapshot reload(final ProjectConfig config) {
        return wholeAsked(config, new View.Reload());
    }

    private Snapshot wholeAsked(final ProjectConfig config, final View<BoardContent> view) {
        // The whole read first: on an adapter that holds no cache it is the read that fills it,
        // so the schema after it is answered from the cache and a start reads the board once.
        final BoardContent content = asked(config, view);
        final Schema read = schema(config);
        final Snapshot whole = whole(config, defined(read), content.issues(), content.token());
        failed.set(null);
        return whole;
    }

    /**
     * The board a whole answer gives: its items, the open issues off it of the project's
     * repositories and the issues off it the items wait on, with the token beside it. Issues the
     * answer names but does not hold are read by name in one read, and with them each parent off
     * the board: only a read by name tells whether one is archived.
     */
    private Snapshot whole(
            final ProjectConfig config,
            final Map<String, Field> defined,
            final List<Issue> issues,
            final ChangeToken token) {
        final ProjectConfig mapped = mapped(config, defined);
        final List<String> faults = new ArrayList<>();
        checkFields(config, defined, faults);
        final Map<String, Issue> named = new LinkedHashMap<>();
        for (final Issue issue : issues) {
            named.putIfAbsent(issue.ref().value(), issue);
        }
        unanswered.clear();
        final Set<IssueRef> around = new LinkedHashSet<>();
        for (final Issue issue : issues) {
            if (issue.onBoard()) {
                around.addAll(issue.children());
                around.addAll(issue.blockedBy());
            }
        }
        around.removeIf(ref -> named.containsKey(ref.value()));
        final Set<String> above = new LinkedHashSet<>();
        for (final Issue issue : issues) {
            final IssueRef parent = issue.onBoard() ? issue.parent() : null;
            final Issue given = parent == null ? null : named.get(parent.value());
            if (parent != null && (given == null || !given.onBoard())) {
                above.add(parent.value());
                around.add(parent);
            }
        }
        final Map<String, Issue> told = new LinkedHashMap<>();
        if (!around.isEmpty()) {
            // The issues the board names that the answer does not hold, for their numbers.
            asked(config, new View.Issues(List.copyOf(around), Set.of()))
                    .issues()
                    .forEach(
                            (ref, issue) -> {
                                told.put(ref.value(), issue);
                                if (above.contains(ref.value())) {
                                    named.put(ref.value(), issue);
                                } else {
                                    named.putIfAbsent(ref.value(), issue);
                                }
                            });
        }
        final Map<String, BoardModel.ProjectItem> items = new LinkedHashMap<>();
        for (final Issue issue : issues) {
            if (!issue.onBoard()) {
                continue;
            }
            final BoardModel.ProjectItem item = item(mapped, issue, defined, named, null, faults);
            if (item != null) {
                items.put(item.id(), item);
            }
        }
        synchronized (heldLock) {
            // A whole read is all there is: an issue it lacks is no longer held, once its board is.
            takenIn = new java.util.concurrent.ConcurrentHashMap<>(named);
        }
        return BoardMapping.mappedSnapshot(
                        mapped,
                        faults,
                        items,
                        fieldNames(defined),
                        Map.of(),
                        waits(mapped, items, named, null),
                        archived(BoardMapping.parentsOffBoard(items, mapped), told),
                        unlisted(mapped, offered(issues)),
                        states)
                .withTokens(new Snapshot.Tokens(token.value(), Map.of()));
    }

    /** The open issues off the board among those given, which the board offers. */
    private static List<Issue> offered(final List<Issue> issues) {
        return issues.stream().filter(issue -> !issue.onBoard() && issue.open()).toList();
    }

    /** The board's schema, read at the first whole read, after its board, and kept. */
    private Schema schema(final ProjectConfig config) {
        final Schema held = schema.get();
        if (held != null) {
            return held;
        }
        final Schema read = asked(config, new View.BoardSchema());
        schema.compareAndSet(null, read);
        return read;
    }

    /**
     * The scope of a repository of the project, by the schema's scopes once the schema was read.
     *
     * @param config the project's files
     * @param repository the repository's name
     * @return its scope
     */
    ScopeRef scope(final ProjectConfig config, final String repository) {
        final Schema held = schema.get();
        return Scopes.of(held == null ? config : config.withScopes(held.scopes()), repository);
    }

    // ------------------------------------------------------------------ reads by name

    /**
     * Reads the issues touched by name in one read, with each one's story, issues and blockers,
     * never the board whole: an id it cannot read by name, or a board not read here, fails loudly.
     */
    @Override
    public Reread fetch(
            final ProjectConfig config,
            final Snapshot held,
            final Touched.Ids touched,
            final Map<String, Boolean> archived) {
        if (!board.equals(held.config().projectId()) || !touched.databaseIds().isEmpty()) {
            throw new StoreException.Unreadable(
                    config.own(), "the items asked for cannot be read by name from the tracker");
        }
        final Set<String> asked = new LinkedHashSet<>(touched.issues());
        asked.addAll(touched.items());
        // The story each stood under and the issues it held, so the board agrees after a move.
        final Set<String> laid = linked(asked, held);
        final Set<String> byName = Set.copyOf(laid);
        final IssueSet set =
                asked(config, new View.Issues(laid.stream().map(IssueRef::new).toList(), AROUND));
        final Map<String, Issue> named = new LinkedHashMap<>();
        set.issues().forEach((ref, issue) -> named.put(ref.value(), issue));
        for (final String reference : asked) {
            final Issue now = named.get(reference);
            if (now != null) {
                if (now.parent() != null) {
                    laid.add(now.parent().value());
                }
                now.children().forEach(child -> laid.add(child.value()));
            }
        }
        // Only an issue asked for by its own name is told archived, not one answered around it.
        final Map<String, Boolean> told = archived(byName, named);
        return delta(
                held,
                laid,
                named,
                archived,
                items -> parentsRead(config, items, told, Set.of(), held));
    }

    /** Reads the items touched by name, as {@link #fetch} does, and lays them on the board held. */
    @Override
    public Snapshot reread(
            final ProjectConfig config, final Snapshot held, final Touched.Ids touched) {
        return reread(config, held, touched, Map.of());
    }

    /** Reads the items touched by name, as {@link #fetch} does, and lays them on the board held. */
    @Override
    public Snapshot reread(
            final ProjectConfig config,
            final Snapshot held,
            final Touched.Ids touched,
            final Map<String, Boolean> archived) {
        return apply(held, fetch(config, held, touched, archived));
    }

    /** The issues named with the story each stands under and the issues under each, as held. */
    private static Set<String> linked(final Set<String> issues, final Snapshot held) {
        final Set<String> linked = new LinkedHashSet<>(issues);
        for (final BoardModel.ProjectItem item : held.raw().values()) {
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
        return linked;
    }

    /**
     * What was read by name, as a delta of the board held: each issue laid is put or gone.
     *
     * @param parents tells whether each parent off the board of the items laid on is archived
     */
    private Reread delta(
            final Snapshot held,
            final Set<String> laid,
            final Map<String, Issue> named,
            final Map<String, Boolean> archived,
            final java.util.function.Function<Map<String, BoardModel.ProjectItem>, Reread.Parents>
                    parents) {
        final ProjectConfig config = held.config();
        final Map<String, Field> defined = defined(held);
        final List<String> faults = new ArrayList<>();
        final Map<String, BoardModel.ProjectItem> put = new LinkedHashMap<>();
        for (final String reference : laid) {
            final Issue now = named.get(reference);
            if (now != null && now.onBoard()) {
                final BoardModel.ProjectItem item = item(config, now, defined, named, held, faults);
                if (item != null) {
                    put.put(item.id(), item);
                }
            }
        }
        if (!faults.isEmpty()) {
            LOG.info("{} issues read by name are left out: {}", faults.size(), faults);
        }
        final Map<String, BoardModel.ProjectItem> items = new LinkedHashMap<>(held.raw());
        items.values().removeIf(item -> item.issue() != null && laid.contains(item.issue().id()));
        items.putAll(put);
        return new Reread(
                config,
                null,
                put,
                laid,
                archived,
                waits(config, items, named, held),
                parents.apply(items),
                named);
    }

    /**
     * Tells of each parent off the board whether it is archived: as told by a read by its name,
     * else as the board held knows it, else by one more read by name of all the others.
     *
     * @param config the project's files
     * @param items the board's items
     * @param told whether each issue a read asked for by its name is archived, one it did not
     *     answer is not
     * @param stale the issues the tracker named as changed or gone, of which nothing held stands
     * @param held the board held
     * @return what is told of the parents off the board, those the board held knew apart
     */
    private Reread.Parents parentsRead(
            final ProjectConfig config,
            final Map<String, BoardModel.ProjectItem> items,
            final Map<String, Boolean> told,
            final Set<String> stale,
            final Snapshot held) {
        final Map<String, Boolean> parents = new LinkedHashMap<>();
        final Map<String, Boolean> known = new LinkedHashMap<>();
        final Set<String> unknown = new LinkedHashSet<>();
        for (final String id : BoardMapping.parentsOffBoard(items, held.config())) {
            final Boolean read = told.get(id);
            final Boolean was = stale.contains(id) ? null : held.parents().get(id);
            if (read != null) {
                parents.put(id, read);
            } else if (was != null) {
                known.put(id, was);
            } else {
                unknown.add(id);
            }
        }
        if (!unknown.isEmpty()) {
            final Map<String, Issue> named = new LinkedHashMap<>();
            asked(config, new View.Issues(unknown.stream().map(IssueRef::new).toList(), Set.of()))
                    .issues()
                    .forEach((ref, issue) -> named.put(ref.value(), issue));
            parents.putAll(archived(unknown, named));
        }
        return new Reread.Parents(parents, known);
    }

    /** Whether each parent is archived as a read by name gave it; one not answered is not. */
    private static Map<String, Boolean> archived(
            final Set<String> parents, final Map<String, Issue> told) {
        final Map<String, Boolean> archived = new LinkedHashMap<>();
        for (final String id : parents) {
            final Issue parent = told.get(id);
            archived.put(id, parent != null && parent.archived());
        }
        return archived;
    }

    /**
     * Keeps each issue laid as it was named now, and forgets one laid that is gone: only once it is
     * laid, so an issue the store kept out of a read, as one a read or save begun later laid
     * already, keeps the version the board shows for a save's expectations.
     */
    private void keep(final Set<String> laid, final Map<String, Issue> named) {
        synchronized (heldLock) {
            keep(this.held, laid, named);
            final Map<String, Issue> waiting = takenIn;
            if (waiting != null) {
                keep(waiting, laid, named);
            }
            for (final String reference : laid) {
                final Issue now = named.get(reference);
                if (now != null) {
                    followed(now);
                }
            }
        }
    }

    private static void keep(
            final Map<String, Issue> into, final Set<String> laid, final Map<String, Issue> named) {
        for (final String reference : laid) {
            final Issue now = named.get(reference);
            if (now == null) {
                into.remove(reference);
            } else {
                into.put(reference, now);
            }
        }
        named.forEach(into::putIfAbsent);
    }

    /**
     * Answers the issues as last read or answered, which a save's expectations are taken from: each
     * item of the board, each issue offered off it and every other issue held of the project's
     * owner by the planner's id for it; an issue of another owner is not among them.
     *
     * @param board the board held, which names each item's issue
     * @return what is held
     */
    Seen seen(final Snapshot board) {
        return seenOf(board);
    }

    /**
     * Answers the issues held as {@link #seen} does, after reading by name, from the tracker's
     * cache, each issue the board names that no read of this process gave yet. A failed read
     * refuses with the tracker's failure, never as an unknown issue.
     *
     * @param board the board held, which names each item's issue
     * @return what is held
     */
    Seen seenRead(final Snapshot board) {
        final Set<IssueRef> missing = new LinkedHashSet<>();
        board.items().values().forEach(item -> unheld(item.issueId(), missing));
        board.unlisted().forEach(offered -> unheld(offered.nodeId(), missing));
        if (!missing.isEmpty()) {
            final Map<IssueRef, Issue> answered =
                    asked(board.config(), new View.Issues(List.copyOf(missing), Set.of())).issues();
            synchronized (heldLock) {
                final Map<String, Issue> waiting = takenIn;
                answered.forEach(
                        (ref, issue) -> {
                            held.putIfAbsent(ref.value(), issue);
                            if (waiting != null) {
                                waiting.putIfAbsent(ref.value(), issue);
                            }
                        });
            }
            // One the tracker does not answer is not asked again on every save; the next look
            // or whole read tells what became of it.
            missing.forEach(
                    ref -> {
                        if (!answered.containsKey(ref)) {
                            unanswered.add(ref.value());
                        }
                    });
        }
        return seenOf(board);
    }

    private void unheld(final String reference, final Set<IssueRef> missing) {
        if (!held.containsKey(reference) && !unanswered.contains(reference)) {
            missing.add(new IssueRef(reference));
        }
    }

    private Seen seenOf(final Snapshot board) {
        final Map<String, Issue> byRef = Map.copyOf(held);
        final Map<String, Issue> seen = new LinkedHashMap<>();
        final Set<String> placed = new java.util.HashSet<>();
        board.items()
                .forEach(
                        (id, item) -> {
                            final Issue issue = byRef.get(item.issueId());
                            if (issue != null) {
                                seen.put(id, issue);
                                placed.add(item.issueId());
                            }
                        });
        // An issue offered off the board is named by its id, as the window adds
        // it.
        for (final Snapshot.Unlisted offered : board.unlisted()) {
            final Issue issue = byRef.get(offered.nodeId());
            if (issue != null) {
                seen.put(offered.nodeId(), issue);
                placed.add(offered.nodeId());
            }
        }
        // Any other issue held, off the board, by the planner's id too; one of another owner has
        // none and is not among them.
        final ProjectConfig config = board.config();
        byRef.forEach(
                (ref, issue) -> {
                    final String id = placed.contains(ref) ? null : plannerId(config, issue);
                    if (id != null) {
                        seen.putIfAbsent(id, issue);
                    }
                });
        final Map<IssueRef, String> stands = new java.util.HashMap<>();
        if (!filled.isEmpty()) {
            // Once a read laid its issue anew, an issue filled in is held no more.
            final Set<String> held = new java.util.HashSet<>();
            byRef.values().forEach(issue -> held.add(MadeReads.Completed.key(issue)));
            filled.keySet().retainAll(held);
        }
        saved.forEach(
                (ref, last) -> {
                    final Issue now = last.first() == null ? null : byRef.get(ref.value());
                    if (now != null && last.madeAs(now)) {
                        stands.put(ref, last.shown());
                    }
                });
        // An issue held at any other version was changed by someone else since. One a save made is
        // kept: a tracker may show it in steps until it stands whole as that save left it.
        saved.entrySet()
                .removeIf(
                        each -> {
                            if (each.getValue().first() != null) {
                                return false;
                            }
                            final Issue now = byRef.get(each.getKey().value());
                            final String version = now == null ? "" : shown(now.version());
                            return !version.equals(each.getValue().before())
                                    && !version.equals(each.getValue().shown());
                        });
        return new Seen(seen, Map.copyOf(filled), stands);
    }

    @Override
    public Snapshot apply(final Snapshot newest, final Reread delta) {
        final Map<String, Issue> named = delta.named();
        if (named != null) {
            keep(delta.issues(), named);
        }
        return BoardMapping.laidOn(newest, delta, states);
    }

    /**
     * Takes in the issues the last whole read answered, with the reads laid since, as the ones a
     * save's expectations come from, in one step as the store holds its board; nothing without a
     * whole read waiting.
     */
    void takeIn() {
        synchronized (heldLock) {
            final Map<String, Issue> waiting = takenIn;
            if (waiting == null) {
                return;
            }
            held = waiting;
            takenIn = null;
        }
    }

    // ------------------------------------------------------------------ waits off the board

    /**
     * Reads the issues named with their blockers by name in one read, as a Start reads them: the
     * change check names only issues of the board, so a blocker off it is seen closed only here.
     */
    @Override
    public StartRead waitsOf(
            final ProjectConfig config, final Snapshot held, final Set<String> issueIds) {
        if (issueIds.isEmpty()) {
            return new StartRead(Map.of(), Set.of(), held.waits());
        }
        if (!board.equals(held.config().projectId())) {
            throw new StoreException.Unreadable(
                    config.own(), "the blockers asked for cannot be read by name from the tracker");
        }
        final IssueSet set =
                asked(
                        config,
                        new View.Issues(
                                issueIds.stream().map(IssueRef::new).toList(),
                                Set.of(Related.BLOCKERS)));
        final Map<String, Issue> named = new LinkedHashMap<>();
        set.issues().forEach((ref, issue) -> named.put(ref.value(), issue));
        final Map<String, List<BoardModel.IssueRef>> blockers = new LinkedHashMap<>();
        final Set<String> unread = new LinkedHashSet<>();
        final Map<String, Waited> waits = new LinkedHashMap<>(held.waits());
        for (final String id : issueIds) {
            final Issue issue = named.get(id);
            if (issue == null) {
                unread.add(id);
                continue;
            }
            final BoardModel.IssueRefs refs = refs(held.config(), issue.blockedBy(), named, held);
            if (refs.nodes().size() < issue.blockedBy().size()) {
                // A blocker neither read nor held is not known done.
                unread.add(id);
            }
            blockers.put(id, refs.nodes());
            for (final BoardModel.IssueRef ref : refs.nodes()) {
                final Issue blocker = named.get(ref.id());
                if (blocker != null && !held.raw().containsKey(ref.id())) {
                    waits.put(ref.id(), new Waited(ref.link(), !blocker.open() && done(blocker)));
                }
            }
        }
        return new StartRead(blockers, unread, waits);
    }

    /**
     * Reads the issues the board's issues wait on and stand under off the board by name in one
     * read, never the board whole; null when none changed.
     */
    @Override
    public @Nullable Reread fetchWaits(final ProjectConfig config, final Snapshot held) {
        final Map<String, BoardModel.IssueRef> offBoard =
                BoardMapping.offBoard(held.raw(), held.config());
        final Set<String> above = BoardMapping.parentsOffBoard(held.raw(), held.config());
        final Set<String> refs = new LinkedHashSet<>(offBoard.keySet());
        refs.addAll(above);
        if (refs.isEmpty()) {
            return null;
        }
        if (!board.equals(held.config().projectId())) {
            throw new StoreException.Unreadable(
                    config.own(),
                    "the blockers and parents asked for cannot be read by name from the tracker");
        }
        final IssueSet set =
                asked(config, new View.Issues(refs.stream().map(IssueRef::new).toList(), Set.of()));
        final Map<String, Issue> named = new LinkedHashMap<>();
        set.issues().forEach((ref, issue) -> named.put(ref.value(), issue));
        final Map<String, Waited> waits = waits(held.config(), held.raw(), named, held);
        final Map<String, Boolean> parents = archived(above, named);
        return waits.equals(held.waits()) && parents.equals(held.parents())
                ? null
                : new Reread(
                        held.config(),
                        null,
                        Map.of(),
                        Set.of(),
                        Map.of(),
                        waits,
                        new Reread.Parents(parents, Map.of()),
                        null);
    }

    @Override
    public Snapshot rewait(final ProjectConfig config, final Snapshot held) {
        final Reread delta = fetchWaits(config, held);
        return delta == null ? held : apply(held, delta);
    }

    // ------------------------------------------------------------------ an execute's answer

    /**
     * The issues an execute answered, as a delta of the board held, read from nothing: the answer
     * is laid as it comes, never read back.
     *
     * @param held the newest board held
     * @param issues the issues the answer gives, as the tracker holds them after the write
     * @return the delta
     */
    Reread answered(final Snapshot held, final List<Issue> issues) {
        final Map<String, Issue> named = new LinkedHashMap<>();
        issues.forEach(issue -> named.put(issue.ref().value(), issue));
        // What the board held knows of the parents stands: an answer does not tell it.
        return delta(
                held,
                new LinkedHashSet<>(named.keySet()),
                named,
                Map.of(),
                items -> new Reread.Parents(Map.of(), held.parents()));
    }

    /**
     * A board with issues as a save's answer gave them, for judging alone: nothing held changes.
     *
     * @param held the board held
     * @param issues the issues as the answer gave them
     * @return the board with them
     */
    Snapshot laidOn(final Snapshot held, final List<Issue> issues) {
        return BoardMapping.laidOn(held, answered(held, issues), states);
    }

    /**
     * Keeps what a save's answer gave of an issue, for a write judged on it.
     *
     * @param before the version the window was shown of it when the save began
     * @param after the issue as the answer gives it
     */
    void savedAs(final String before, final Issue after) {
        // The window may be shown the version a create answered for the tracker's later one.
        final Issue was = held.get(after.ref().value());
        final String began =
                was != null && shownOf(was).equals(before) ? shown(was.version()) : before;
        saved.put(after.ref(), new Saved(began, after, shown(after.version()), null, true, true));
    }

    /**
     * Keeps an issue a save made as that save lays it: the version it is shown at now stands for
     * each later one the tracker gives it at while it reads as the save left it, since the tracker
     * may show a made issue's place on the project, its values and its links only later. One read
     * otherwise is shown at the tracker's own version, since a person may have changed it.
     *
     * @param after the issue as the save lays it
     * @param first the workflow's first state
     */
    void madeAs(final Issue after, final String first) {
        final boolean whole = !filled.containsKey(MadeReads.Completed.key(after));
        saved.put(after.ref(), new Saved(null, after, shown(after.version()), first, false, whole));
    }

    /**
     * Follows what a read gave of an issue a save made: one it gives otherwise once the tracker
     * gave it whole is forgotten, so the version its create answered never comes back, not even
     * when a person undoes a change. Until then a read that differs may be one the tracker lags in.
     */
    private void followed(final Issue now) {
        saved.computeIfPresent(
                now.ref(),
                (ref, last) -> {
                    if (last.first() == null) {
                        return last;
                    }
                    final boolean left = last.madeAs(now);
                    if (!left && last.whole()) {
                        return null;
                    }
                    final boolean whole =
                            last.whole() || left && !now.version().equals(last.after().version());
                    return last.laid() && whole == last.whole()
                            ? last
                            : new Saved(
                                    null, last.after(), last.shown(), last.first(), true, whole);
                });
    }

    /**
     * Forgets each issue a save made that the whole board now held lacks, and follows the others,
     * once every save's answer and read laid over that board is laid.
     */
    void wholeHeld() {
        synchronized (heldLock) {
            for (final Map.Entry<IssueRef, Saved> each : saved.entrySet()) {
                if (each.getValue().first() == null || !each.getValue().laid()) {
                    // A save's answer not laid yet is missing from no board.
                    continue;
                }
                final Issue now = held.get(each.getKey().value());
                if (now == null) {
                    saved.remove(each.getKey(), each.getValue());
                } else {
                    followed(now);
                }
            }
        }
    }

    /**
     * Forgets an issue a save made whose answer is not laid: the window is shown the version of the
     * read that laid it, or of the next one.
     *
     * @param ref the issue
     */
    void madeNotLaid(final IssueRef ref) {
        saved.remove(ref);
    }

    /**
     * Whether a read gives an issue as the save that made it left it, with no save of it since.
     *
     * @param fresh the issue as read
     * @return true when it does
     */
    boolean asMade(final Issue fresh) {
        final Saved last = saved.get(fresh.ref());
        return last != null && last.madeAs(fresh);
    }

    /** The version the window is shown of an issue: the one its create answered while it stands. */
    private String shownOf(final Issue issue) {
        final Saved last = saved.get(issue.ref());
        return last != null && last.madeAs(issue) ? last.shown() : shown(issue.version());
    }

    /**
     * The issues the commands were judged on as an earlier save's answer gave them, while the board
     * shows them as before that save. A tracker's version has no order, so such a board may come
     * from a late answer or from a person who took the save back; a write that expects the answered
     * version is written in the one case and refused by the tracker in the other.
     *
     * @param seen the issues held
     * @param commands the commands to be written
     * @return the issues as the earlier save's answer gave them
     */
    List<Issue> savedSince(final Seen seen, final List<Command> commands) {
        final Map<IssueRef, Issue> since = new LinkedHashMap<>();
        for (final Command command : commands) {
            command.basis()
                    .items()
                    .forEach(
                            (id, judged) -> {
                                final Issue now = seen.find(id);
                                if (now == null) {
                                    return;
                                }
                                final Saved last = saved.get(now.ref());
                                if (last != null
                                        && !seen.filledIn(last.after())
                                        && shown(now.version()).equals(last.before())
                                        && last.shown().equals(judged.value())) {
                                    since.put(now.ref(), last.after());
                                }
                            });
        }
        return List.copyOf(since.values());
    }

    /**
     * Gives back the issues held as they were before the last look, where nothing laid them anew
     * since: the store dropped the board that look answered, for a newer one a save held, so the
     * issues a save's expectations come from stay those of the board shown.
     */
    void lookDropped() {
        synchronized (heldLock) {
            final Map<String, LookLaid> changes = lookLaid;
            lookLaid = null;
            if (changes == null) {
                return;
            }
            changes.forEach(
                    (ref, change) -> {
                        if (held.get(ref) != change.after()) {
                            // Laid anew since, by a save or a read: that stands.
                            return;
                        }
                        final IssueRef issue = new IssueRef(ref);
                        if (saved.get(issue) == change.savedAfter()) {
                            final Saved savedBefore = change.savedBefore();
                            if (savedBefore == null) {
                                saved.remove(issue);
                            } else {
                                saved.put(issue, savedBefore);
                            }
                        }
                        final Issue before = change.before();
                        if (before == null) {
                            held.remove(ref);
                        } else {
                            held.put(ref, before);
                        }
                    });
        }
    }

    /** Forgets what the last look laid, once the store took its board. */
    void lookTaken() {
        synchronized (heldLock) {
            lookLaid = null;
        }
    }

    /**
     * Notes the issues a save laid with parts its read did not carry, which a write must not expect
     * on their versions.
     *
     * @param parts the parts filled in of each issue at its version, as {@link
     *     MadeReads.Completed#key} names it
     */
    void filledIn(final Map<String, Set<Part>> parts) {
        filled.putAll(parts);
    }

    /**
     * Reads issues by name, with their parents and children, as the tracker holds them now; a
     * failure refuses as any read does.
     *
     * @param config the project's files
     * @param refs the issues
     * @return what the tracker answered
     */
    IssueSet named(final ProjectConfig config, final List<IssueRef> refs) {
        return asked(config, new View.Issues(refs, EnumSet.of(Related.PARENT, Related.CHILDREN)));
    }

    // ------------------------------------------------------------------ the poll

    /**
     * Asks the tracker what changed since the token of the board it is given, and answers the board
     * with the answer and its token laid on; it keeps neither, so a board the store never holds
     * leaves the next look asking from the board it does hold.
     */
    private final class Probe implements ChangeProbe {

        @Override
        public @Nullable Snapshot look(final Snapshot current) {
            final String token = current.tokens().board();
            if (token == null || !board.equals(current.config().projectId())) {
                // No token to ask from: the store reads the board whole.
                return null;
            }
            final ProjectConfig config = current.config();
            final Wait wait = notBefore.get();
            final Instant now = clock.instant();
            if (wait != null && now.isBefore(wait.until())) {
                // The tracker's wait stands: no look is made inside it.
                throw new StoreException.Unreachable(
                        config.own(), wait.words(), Duration.between(now, wait.until()));
            }
            // Only this look's own changes are ever given back.
            lookTaken();
            final Changes answer = asked(config, new View.ChangedSince(new ChangeToken(token)));
            final Snapshot looked;
            if (answer.whole()) {
                looked = whole(config, defined(current), answer.changed(), answer.token());
            } else if (answer.changed().isEmpty() && answer.gone().isEmpty()) {
                // Nothing to lay on, a refused scope at most: the board held, the token moved.
                looked =
                        answer.token().value().equals(token)
                                ? current
                                : current.withTokens(
                                        new Snapshot.Tokens(
                                                answer.token().value(), current.tokens().lists()));
            } else {
                looked = laidOn(current, answer);
            }
            final Failure refused = worst(answer.failed().values());
            if (refused == null) {
                failed.set(null);
            } else {
                // The token moves, since the tracker keeps the scope in it; the board is not
                // confirmed while a scope of it was refused.
                failedNow(refused);
            }
            return looked;
        }

        @Override
        public boolean unchanged(final Snapshot current) {
            return look(current) == current;
        }

        @Override
        public Pace pace() {
            return TrackerBoardReader.this.pace();
        }

        @Override
        public java.util.Optional<LookFailure> lookFailure() {
            final Failed last = failed.get();
            if (last == null) {
                return java.util.Optional.empty();
            }
            return java.util.Optional.of(
                    switch (last.failure()) {
                        case Failure.RateLimited limited ->
                                new LookFailure(
                                        LookFailure.Kind.RATE_LIMITED,
                                        limited.message(),
                                        last.at().plus(limited.retryAfter()));
                        case Failure.Unreachable unreachable ->
                                new LookFailure(
                                        LookFailure.Kind.UNREACHABLE, unreachable.message(), null);
                        default ->
                                new LookFailure(
                                        LookFailure.Kind.REFUSED, last.failure().message(), null);
                    });
        }

        @Override
        public boolean readsGiveTheToken() {
            return true;
        }

        @Override
        public boolean confirmsByLook() {
            return true;
        }

        @Override
        public boolean looksAfterSaves() {
            return false;
        }

        @Override
        public void dropped() {
            lookDropped();
        }

        @Override
        public boolean waitsChanged(final Snapshot current) {
            // A blocker off the board is answered with the board's own changes.
            return false;
        }
    }

    /**
     * The board held with a look's answer laid on and the answer's token beside it. Issues the
     * answer names that neither it nor the board holds are read by name in one read, and in one
     * more the parents off the board that it names or that are new there, since it does not tell
     * whether one is archived.
     */
    private Snapshot laidOn(final Snapshot current, final Changes answer) {
        final ProjectConfig config = current.config();
        final Map<String, Issue> named = new LinkedHashMap<>();
        answer.changed().forEach(issue -> named.put(issue.ref().value(), issue));
        final Set<IssueRef> lacking = new LinkedHashSet<>();
        for (final Issue issue : answer.changed()) {
            if (!issue.onBoard()) {
                continue;
            }
            for (final IssueRef ref : concat(issue.children(), issue.blockedBy())) {
                if (!named.containsKey(ref.value()) && heldRef(current, ref.value()) == null) {
                    lacking.add(ref);
                }
            }
        }
        if (!lacking.isEmpty()) {
            asked(config, new View.Issues(List.copyOf(lacking), Set.of()))
                    .issues()
                    .forEach((ref, issue) -> named.putIfAbsent(ref.value(), issue));
        }
        final Set<String> laid = new LinkedHashSet<>();
        answer.changed().forEach(issue -> laid.add(issue.ref().value()));
        answer.gone().forEach(ref -> laid.add(ref.value()));
        // The issues offered off the board: those the answer names leave as they were, and
        // those it gives open off the board come in as they stand now.
        final List<Snapshot.Unlisted> offered = new ArrayList<>();
        current.unlisted().stream()
                .filter(issue -> !laid.contains(issue.nodeId()))
                .forEach(offered::add);
        offered.addAll(unlisted(config, offered(answer.changed())));
        final Snapshot base =
                offered.equals(current.unlisted())
                        ? current
                        : BoardMapping.mappedSnapshot(
                                        config,
                                        current.fieldFaults(),
                                        current.raw(),
                                        current.fieldNames(),
                                        current.restFieldIds(),
                                        current.waits(),
                                        current.parents(),
                                        offered,
                                        states)
                                .withTokens(current.tokens());
        final Reread delta =
                delta(
                        base,
                        laid,
                        named,
                        Map.of(),
                        items -> parentsRead(config, items, Map.of(), laid, base));
        // Laid as every read by name is, so a save's expectations follow what the look laid; what
        // it laid is kept, so a board the store drops gives them back.
        final Map<String, LookLaid> changes = new LinkedHashMap<>();
        final Snapshot looked;
        synchronized (heldLock) {
            final Map<String, @Nullable Issue> before = new LinkedHashMap<>();
            final Set<String> touched = new LinkedHashSet<>(delta.issues());
            final Map<String, Issue> given = delta.named();
            if (given != null) {
                touched.addAll(given.keySet());
            }
            final Map<String, @Nullable Saved> savedBefore = new LinkedHashMap<>();
            touched.forEach(
                    ref -> {
                        before.put(ref, held.get(ref));
                        savedBefore.put(ref, saved.get(new IssueRef(ref)));
                    });
            looked = apply(base, delta);
            touched.forEach(
                    ref ->
                            changes.put(
                                    ref,
                                    new LookLaid(
                                            before.get(ref),
                                            held.get(ref),
                                            savedBefore.get(ref),
                                            saved.get(new IssueRef(ref)))));
            lookLaid = changes;
        }
        return looked.withTokens(
                new Snapshot.Tokens(answer.token().value(), current.tokens().lists()));
    }

    private static List<IssueRef> concat(final List<IssueRef> one, final List<IssueRef> two) {
        final List<IssueRef> all = new ArrayList<>(one);
        all.addAll(two);
        return all;
    }

    // ------------------------------------------------------------------ the tracker's answers

    /** Reads a view, telling a tracker's failure as the store's and keeping it as the last. */
    private <R> R asked(final ProjectConfig config, final View<R> view) {
        try {
            return tracker.read(view);
        } catch (final TrackerException e) {
            final Failure failure = scrubbed(e.failure());
            failedNow(failure);
            throw refused(config, failure, e);
        }
    }

    /**
     * Keeps a failure as the last, and a rate limit's wait counted from now unless one is later.
     */
    private void failedNow(final Failure told) {
        // Kept for later calls, which hold other tokens or none: scrubbed now, while the tokens
        // this call carried are known.
        final Failure failure = scrubbed(told);
        final Instant at = clock.instant();
        failed.set(new Failed(failure, at));
        waits(failure, at);
    }

    /**
     * Keeps the wait of a rate limit a save was told, for the looks and the saves after it; any
     * other failure is no wait. The board stays confirmed, since no read of it failed.
     *
     * @param told what the tracker answered the save
     */
    void saveToldToWait(final Failure told) {
        waits(scrubbed(told), clock.instant());
    }

    /** Keeps a rate limit's wait counted from the time given unless one is later. */
    private void waits(final Failure failure, final Instant at) {
        if (failure instanceof Failure.RateLimited limited) {
            final Duration told = limited.retryAfter();
            final Wait asked =
                    new Wait(
                            at.plus(told.compareTo(MOST_WAIT) > 0 ? MOST_WAIT : told),
                            limited.message());
            notBefore.accumulateAndGet(
                    asked,
                    (held, given) ->
                            held == null || given.until().isAfter(held.until()) ? given : held);
        }
    }

    /**
     * Refuses a save while the wait the tracker told lasts, with the time left; nothing is asked.
     *
     * @param config the project's files
     * @throws StoreException.RateLimited while the wait lasts
     */
    void refuseInsideWait(final ProjectConfig config) {
        final Wait wait = notBefore.get();
        final Instant now = clock.instant();
        if (wait != null && now.isBefore(wait.until())) {
            throw new StoreException.RateLimited(
                    config.own(), wait.words(), Duration.between(now, wait.until()));
        }
    }

    /**
     * The refusal of a save whose own read met a rate limit, in the words of the wait kept for it.
     *
     * @param config the project's files
     * @param left how long the tracker asked to wait
     * @return the refusal
     */
    StoreException.RateLimited limited(final ProjectConfig config, final Duration left) {
        final Wait wait = notBefore.get();
        return new StoreException.RateLimited(config.own(), wait == null ? "" : wait.words(), left);
    }

    /** The worst of the failures of refused scopes: the longest rate limit first, else any. */
    private static @Nullable Failure worst(final java.util.Collection<Failure> failures) {
        Failure worst = null;
        for (final Failure failure : failures) {
            if (failure instanceof Failure.RateLimited limited) {
                if (!(worst instanceof Failure.RateLimited held)
                        || limited.retryAfter().compareTo(held.retryAfter()) > 0) {
                    worst = limited;
                }
            } else if (worst == null) {
                worst = failure;
            }
        }
        return worst;
    }

    /** A tracker's failure in words free of every token the call open on this thread carried. */
    private static Failure scrubbed(final Failure failure) {
        final java.util.List<String> tokens = CallHold.handedOut();
        final String words = Scrubbed.text(failure.message(), tokens);
        if (words.equals(failure.message())) {
            return failure;
        }
        return switch (failure) {
            case Failure.RateLimited limited ->
                    new Failure.RateLimited(limited.retryAfter(), words);
            case Failure.CredentialRefused ignored -> new Failure.CredentialRefused(words);
            case Failure.NotFound found -> new Failure.NotFound(found.what(), words);
            case Failure.NotSupported not -> new Failure.NotSupported(not.capability(), words);
            case Failure.Invalid invalid -> new Failure.Invalid(invalid.part(), words);
            case Failure.Refused refused -> new Failure.Refused(refused.part(), words);
            case Failure.Unreachable ignored -> new Failure.Unreachable(words);
            case Failure.NotLoaded ignored -> new Failure.NotLoaded(words);
            case Failure.Internal ignored -> new Failure.Internal(words);
        };
    }

    /**
     * A tracker's failure of a read as the store's refusal, in the tracker's words, which {@link
     * #scrubbed} cleaned of every token the call carried.
     */
    private static StoreException refused(
            final ProjectConfig config, final Failure failure, final TrackerException e) {
        final String own = config.own();
        final String words = failure.message();
        return switch (failure) {
            case Failure.RateLimited limited ->
                    new StoreException.Unreachable(own, words, limited.retryAfter());
            // The tracker refused the person's token: no Git login, the forge's own access.
            case Failure.CredentialRefused ignored ->
                    new StoreException.NoForgeAccess(config.forge().toString(), null);
            case Failure.Unreachable unreachable -> new StoreException.Unreachable(own, words);
            default -> {
                // Its class alone: its words may repeat the token.
                LOG.debug("The tracker refused a read: {}", e.getClass().getSimpleName());
                yield new StoreException.Unreadable(own, words);
            }
        };
    }

    /**
     * What the last read's failure says, the board unconfirmed while it stands, and the tracker's
     * wait: no poll before the failure's time plus its wait, whatever answered or failed since.
     */
    private Pace pace() {
        final Failed last = failed.get();
        final Wait wait = notBefore.get();
        final Instant now = clock.instant();
        final @Nullable Duration left =
                wait == null || !now.isBefore(wait.until())
                        ? null
                        : Duration.between(now, wait.until());
        if (last == null && left == null) {
            return Pace.STEADY;
        }
        return new Pace() {
            @Override
            public @Nullable String hold() {
                return left == null || wait == null ? null : wait.words();
            }

            @Override
            public List<String> faults() {
                return last == null ? List.of() : List.of(UNCONFIRMED + last.failure().message());
            }

            @Override
            public Duration delay(final Duration probed) {
                return left == null ? probed : left;
            }
        };
    }

    // ------------------------------------------------------------------ mapping

    /** The board's fields by name, its column as the field Status with each column an option. */
    private static Map<String, Field> defined(final Schema schema) {
        final Map<String, Field> defined = new LinkedHashMap<>();
        defined.put(
                FieldNames.STATUS,
                new Field(new FieldName(FieldNames.STATUS), Field.Kind.SELECT, schema.columns()));
        for (final Field field : schema.fields()) {
            // A later field of the same name stands for it, as on the tracker.
            defined.put(field.name().value(), field);
        }
        return defined;
    }

    /**
     * The fields of the board's schema, read once in this process when none was: a field's kind is
     * taken from the schema, never guessed from the board held, which names a field without options
     * but not its kind.
     */
    private Map<String, Field> defined(final Snapshot held) {
        return defined(schema(held.config()));
    }

    private static Map<String, String> fieldNames(final Map<String, Field> defined) {
        final Map<String, String> names = new LinkedHashMap<>();
        defined.keySet().forEach(name -> names.put(name, name));
        return names;
    }

    /** What the board is read with: each field and option named by its name, as written. */
    private ProjectConfig mapped(final ProjectConfig config, final Map<String, Field> defined) {
        final Schema read = schema(config);
        final PriorityOptions options = priorities(read.priority());
        final Map<String, Map<String, String>> optionIds = new LinkedHashMap<>();
        for (final Field field : defined.values()) {
            if (field.kind() == Field.Kind.SELECT) {
                final Map<String, String> byName = new LinkedHashMap<>();
                field.options().forEach(option -> byName.put(option, option));
                optionIds.put(field.name().value(), byName);
            }
        }
        return new ProjectConfig(
                config.forge(),
                config.owner(),
                config.commit(),
                config.workflow(),
                config.repositories(),
                fieldNames(defined),
                optionIds,
                board,
                read.scopes(),
                options,
                takes(read.limits(), options));
    }

    /** What the tracker takes, as its schema declares it. */
    private Takes takes(final Schema.Limits limits, final PriorityOptions options) {
        return new Takes(
                Objects.requireNonNull(name.get()),
                limits.title(),
                limits.body(),
                limits.comment(),
                limits.children(),
                limits.blockers(),
                limits.labels(),
                limits.labelName(),
                options.words(),
                attachments(limits.attachment()));
    }

    /** What the tracker takes as attachments, or null where the board takes none. */
    private static @Nullable AttachmentLimits attachments(
            final Schema.@Nullable Attachment declared) {
        return declared == null
                ? null
                : new AttachmentLimits(
                        declared.attach(),
                        declared.image(),
                        declared.file(),
                        declared.images(),
                        declared.addresses(),
                        declared.removalNote());
    }

    private static void checkFields(
            final ProjectConfig config,
            final Map<String, Field> defined,
            final List<String> faults) {
        final Map<String, String> dataTypes = new LinkedHashMap<>();
        final Map<String, Map<String, String>> optionIds = new LinkedHashMap<>();
        for (final Field field : defined.values()) {
            final String name = field.name().value();
            dataTypes.put(
                    name,
                    field.kind() == Field.Kind.SELECT
                            ? FieldNames.Kind.SINGLE_SELECT.name()
                            : field.kind().name());
            if (field.kind() == Field.Kind.SELECT) {
                final Map<String, String> byName = new LinkedHashMap<>();
                field.options().forEach(option -> byName.put(option, option));
                optionIds.put(name, byName);
            }
        }
        BoardMapping.checkFields(config, dataTypes, optionIds, faults);
    }

    /**
     * The table of the planner's priorities as the schema declares it, none where it has none. An
     * option declared for two of them stands for the higher one: no read could tell them apart.
     */
    private static PriorityOptions priorities(final @Nullable Priority declared) {
        if (declared == null) {
            return PriorityOptions.NONE;
        }
        final Map<String, String> options = new LinkedHashMap<>();
        final List<@Nullable String> each =
                java.util.Arrays.asList(
                        declared.highest(),
                        declared.high(),
                        declared.medium(),
                        declared.low(),
                        declared.lowest());
        for (int at = 0; at < each.size(); at++) {
            final String option = each.get(at);
            if (option != null && !options.containsValue(option)) {
                options.put(Story.PRIORITIES.get(at), option);
            }
        }
        return new PriorityOptions(declared.field().value(), options);
    }

    /**
     * The labels the tracker gives a new repository, as its schema names them.
     *
     * @return the labels' names, none before the schema was read or where the tracker names none
     */
    List<String> defaultLabels() {
        final Schema held = schema.get();
        final List<String> declared = held == null ? null : held.defaultLabels();
        return declared == null ? List.of() : declared;
    }

    /**
     * Gives one issue of the board as a project item, with the tracker's version, with its names.
     */
    private BoardModel.@Nullable ProjectItem item(
            final ProjectConfig config,
            final Issue issue,
            final Map<String, Field> defined,
            final Map<String, Issue> named,
            final @Nullable Snapshot held,
            final List<String> faults) {
        final String repository = Scopes.repository(config, issue.scope());
        final CloseReason why = issue.closeReason();
        final String state = issue.open() ? BoardMapping.OPEN : "closed";
        final String reason =
                issue.open() || why == null
                        ? null
                        : switch (why) {
                            case COMPLETED -> IssueMapping.COMPLETED;
                            case NOT_PLANNED -> IssueMapping.NOT_PLANNED;
                        };
        final String priorityField = config.options().field();
        final List<BoardModel.ItemValue> values = values(issue, defined, priorityField);
        final FieldValue priority = issue.fields().get(new FieldName(priorityField));
        final BoardModel.BoardIssue mapped =
                new BoardModel.BoardIssue(
                        issue.ref().value(),
                        0L,
                        new ItemNames(issue.sortKey(), issue.shortName(), issue.mention()),
                        issue.title(),
                        issue.body(),
                        state,
                        reason,
                        issue.updated(),
                        repository,
                        issue.url(),
                        issue.labels(),
                        issue.parent() == null ? null : issue.parent().value(),
                        refs(config, issue.children(), named, held),
                        refs(config, issue.blockedBy(), named, held),
                        WHOLE,
                        issue.type(),
                        issue.closed(),
                        priority == null
                                ? List.of()
                                : List.of(
                                        new BoardModel.IssueFieldOption(
                                                FieldNames.PRIORITY, text(priority))),
                        issue.labels().size(),
                        issue.assignees(),
                        issue.author() == null ? null : issue.author().name(),
                        issue.author() == null ? "none" : standing(issue.author()),
                        created(issue));
        return new BoardModel.ProjectItem(
                issue.ref().value(),
                issue.archived(),
                mapped,
                values,
                WHOLE,
                values.size(),
                shownOf(issue));
    }

    /**
     * The form the window is shown a tracker's version in: the SHA-256 of the tracker's own
     * version, which is opaque and of any form, so the window's versions keep their one form.
     */
    static String shown(final org.fuin.porelo.issues.api.model.Version version) {
        try {
            return java.util.HexFormat.of()
                    .formatHex(
                            java.security.MessageDigest.getInstance("SHA-256")
                                    .digest(
                                            version.value()
                                                    .getBytes(
                                                            java.nio.charset.StandardCharsets
                                                                    .UTF_8)));
        } catch (final java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is missing", e);
        }
    }

    /**
     * The issues named, each with its repository and number; one the tracker did not show is
     * counted but not named, so it holds its issue back.
     */
    private static BoardModel.IssueRefs refs(
            final ProjectConfig config,
            final List<IssueRef> refs,
            final Map<String, Issue> named,
            final @Nullable Snapshot held) {
        final List<BoardModel.IssueRef> mapped = new ArrayList<>();
        for (final IssueRef ref : refs) {
            final Issue issue = named.get(ref.value());
            if (issue != null) {
                mapped.add(
                        new BoardModel.IssueRef(
                                ref.value(),
                                0L,
                                Scopes.repository(config, issue.scope()),
                                issue.url()));
            } else if (held != null) {
                // One not read now stands as the board held it, on the board or off it.
                final BoardModel.IssueRef was = heldRef(held, ref.value());
                if (was != null) {
                    mapped.add(was);
                }
            }
        }
        return new BoardModel.IssueRefs(mapped, WHOLE, refs.size());
    }

    /** An issue as the board held names it, on the board or as a blocker off it, or null. */
    private static BoardModel.@Nullable IssueRef heldRef(
            final Snapshot held, final String reference) {
        final BoardModel.ProjectItem item = held.raw().get(reference);
        final BoardModel.BoardIssue issue = item == null ? null : item.issue();
        if (issue != null) {
            return new BoardModel.IssueRef(
                    reference, issue.databaseId(), issue.repository(), issue.link());
        }
        final Waited wait = held.waits().get(reference);
        return wait == null ? null : new BoardModel.IssueRef(reference, 0L, "", wait.link());
    }

    /**
     * An issue's values of the board's fields: its column as the field Status, an option by its
     * name, a number as a number, anything else as text, each with the time it was last set.
     */
    private static List<BoardModel.ItemValue> values(
            final Issue issue, final Map<String, Field> defined, final String priority) {
        final List<BoardModel.ItemValue> values = new ArrayList<>();
        final String column = issue.column();
        if (column != null) {
            values.add(
                    new BoardModel.ItemValue(
                            FieldNames.STATUS,
                            column,
                            column,
                            null,
                            null,
                            issue.fieldsSet().get(Issue.COLUMN)));
        }
        for (final Map.Entry<FieldName, FieldValue> value : issue.fields().entrySet()) {
            final String name = value.getKey().value();
            final Field field = defined.get(name);
            if (field == null
                    || priority.equals(name)
                    || FieldNames.PRIORITY.equals(name)
                    || FieldNames.STATUS.equals(name)) {
                continue;
            }
            final Instant at = issue.fieldsSet().get(value.getKey());
            switch (value.getValue()) {
                case FieldValue.Option option ->
                        values.add(
                                new BoardModel.ItemValue(
                                        name, option.name(), option.name(), null, null, at));
                case FieldValue.Number number ->
                        values.add(
                                new BoardModel.ItemValue(
                                        name, null, null, null, number(number.value()), at));
                default ->
                        values.add(
                                new BoardModel.ItemValue(
                                        name, null, null, text(value.getValue()), null, at));
            }
        }
        return values;
    }

    /** How an author stands to the repository, in the planner's words. */
    private static String standing(final Author author) {
        return author.standing().name().toLowerCase(Locale.ROOT);
    }

    private static double number(final BigDecimal value) {
        return value.doubleValue();
    }

    private static String text(final FieldValue value) {
        return switch (value) {
            case FieldValue.Text text -> text.value();
            case FieldValue.Number number -> number.value().toPlainString();
            case FieldValue.Option option -> option.name();
            case FieldValue.Date date -> date.value().toString();
            case FieldValue.Iteration iteration -> iteration.title();
        };
    }

    /** The waits of the board's issues on issues off it, each with its state as read. */
    private static Map<String, Waited> waits(
            final ProjectConfig config,
            final Map<String, BoardModel.ProjectItem> items,
            final Map<String, Issue> named,
            final @Nullable Snapshot held) {
        final Map<String, Waited> waits = new LinkedHashMap<>();
        for (final Map.Entry<String, BoardModel.IssueRef> blocker :
                BoardMapping.offBoard(items, config).entrySet()) {
            final Issue issue = named.get(blocker.getKey());
            final BoardModel.IssueRef ref = blocker.getValue();
            final Waited was = held == null ? null : held.waits().get(blocker.getKey());
            waits.put(
                    blocker.getKey(),
                    new Waited(
                            ref.link(),
                            issue != null
                                    ? Boolean.valueOf(!issue.open() && done(issue))
                                    : was == null ? null : was.closed()));
        }
        return waits;
    }

    /** Done only when closed as completed, or closed where the tracker keeps no reason. */
    private static boolean done(final Issue issue) {
        return issue.closeReason() != CloseReason.NOT_PLANNED;
    }

    /** The open issues off the board of the project's repositories, as the planner shows them. */
    private static List<Snapshot.Unlisted> unlisted(
            final ProjectConfig config, final List<Issue> issues) {
        final String owner = config.owner().toLowerCase(Locale.ROOT) + "/";
        final List<Snapshot.Unlisted> unlisted = new ArrayList<>();
        for (final Issue issue : issues) {
            final String repository = Scopes.repository(config, issue.scope());
            if (!repository.toLowerCase(Locale.ROOT).startsWith(owner)) {
                continue;
            }
            unlisted.add(
                    new Snapshot.Unlisted(
                            issue.ref().value(),
                            repository.substring(owner.length()).toLowerCase(Locale.ROOT),
                            issue.mention(),
                            issue.url(),
                            issue.title(),
                            issue.type(),
                            issue.author() == null ? null : issue.author().name(),
                            issue.author() == null ? null : standing(issue.author()),
                            created(issue)));
        }
        return unlisted;
    }

    /**
     * When the tracker made an issue, as its issues service tells it: the one place the tracker's
     * creation time enters the board, for a board issue and an issue outside the project alike.
     * Null when the service told no time, so a held create whose outcome the tracker did not tell
     * stays held for the person, as no look can judge it.
     *
     * @param issue the issue as the tracker answered it
     * @return when it was made, or null when the tracker told no time
     */
    static @Nullable Instant created(final Issue issue) {
        return issue.created();
    }

    /**
     * The planner's id of an issue, which is the tracker's own.
     *
     * @param config the project's files, whose owner and forge the issue's scope must lie under
     * @param issue the issue as the tracker answered it
     * @return the id, or null for an issue of another owner or forge
     */
    static @Nullable String plannerId(final ProjectConfig config, final Issue issue) {
        final String owner = config.owner().toLowerCase(Locale.ROOT) + "/";
        final String repository = Scopes.repository(config, issue.scope()).toLowerCase(Locale.ROOT);
        if (!repository.startsWith(owner)
                || repository.length() == owner.length()
                || repository.indexOf('/', owner.length()) >= 0) {
            return null;
        }
        return issue.ref().value();
    }
}
