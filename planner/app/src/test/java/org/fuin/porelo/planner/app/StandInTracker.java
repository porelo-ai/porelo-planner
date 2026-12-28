package org.fuin.porelo.planner.app;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.fuin.porelo.issues.api.Failure;
import org.fuin.porelo.issues.api.IssueTracker;
import org.fuin.porelo.issues.api.Progress;
import org.fuin.porelo.issues.api.TrackerException;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.command.Command;
import org.fuin.porelo.issues.api.command.CommandResult;
import org.fuin.porelo.issues.api.command.Expectation;
import org.fuin.porelo.issues.api.command.Members;
import org.fuin.porelo.issues.api.command.Position;
import org.fuin.porelo.issues.api.model.Capability;
import org.fuin.porelo.issues.api.model.ChangeToken;
import org.fuin.porelo.issues.api.model.CloseReason;
import org.fuin.porelo.issues.api.model.CommandId;
import org.fuin.porelo.issues.api.model.Comment;
import org.fuin.porelo.issues.api.model.CommentRef;
import org.fuin.porelo.issues.api.model.Field;
import org.fuin.porelo.issues.api.model.FieldName;
import org.fuin.porelo.issues.api.model.FieldValue;
import org.fuin.porelo.issues.api.model.Issue;
import org.fuin.porelo.issues.api.model.IssueId;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.model.Label;
import org.fuin.porelo.issues.api.model.LocalId;
import org.fuin.porelo.issues.api.model.Part;
import org.fuin.porelo.issues.api.model.Schema;
import org.fuin.porelo.issues.api.model.ScopeRef;
import org.fuin.porelo.issues.api.model.Version;
import org.fuin.porelo.issues.api.view.BoardContent;
import org.fuin.porelo.issues.api.view.Changes;
import org.fuin.porelo.issues.api.view.IssueSet;
import org.fuin.porelo.issues.api.view.Related;
import org.fuin.porelo.issues.api.view.UnlistedContent;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.TopicLabels;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.fuin.porelo.planner.store.issues.IssueMapping;
import org.jspecify.annotations.Nullable;

/**
 * A board behind the issues interface as the planner's store asks it, holding a project in memory:
 * a write changes what the next read answers. Each read and each call of execute takes the time its
 * kind takes on the clock given and is noted, a read by its view and an execute with its batches,
 * with whether the project's work record was locked while it was made. A batch follows the
 * interface's rule: checked whole before its first write, its expectations against what is held and
 * each command for whether it can be carried out at all, so that a conflict or a command that
 * cannot be leaves everything as it was; then written in order as far as it goes, a failure found
 * while writing leaving the commands before it standing and sending none after it.
 */
final class StandInTracker implements IssueTracker {

    /** The labels GitHub gives a new repository, in its order. */
    static final List<String> GITHUB_DEFAULTS =
            List.of(
                    "bug",
                    "documentation",
                    "duplicate",
                    "enhancement",
                    "good first issue",
                    "help wanted",
                    "invalid",
                    "question",
                    "wontfix");

    /** The options of GitHub's issue field Priority for the planner's words; Lowest has none. */
    static final org.fuin.porelo.issues.api.model.Priority GITHUB_PRIORITY =
            new org.fuin.porelo.issues.api.model.Priority(
                    new FieldName(FieldNames.PRIORITY), "Urgent", "High", "Medium", "Low", null);

    static final String FORGE = "https://github.com";
    static final String OWNER = "example-org";
    static final String BOARD = FORGE + "/orgs/" + OWNER + "/projects/7";

    /** The kind a call of execute is noted by. */
    static final String EXECUTE = "execute";

    /** Where the files attached lie. */
    static final String ATTACHED = "https://files.example.org/a/";

    /** What it takes as attachments. */
    private static final Schema.Attachment FILES =
            new Schema.Attachment(
                    Map.of("image/png", 1000L),
                    1000,
                    1000,
                    List.of("image/png"),
                    List.of(ATTACHED),
                    null);

    /** The files attached so far. */
    private final java.util.concurrent.atomic.AtomicInteger files =
            new java.util.concurrent.atomic.AtomicInteger();

    private static final List<String> PRIORITIES = List.of("Urgent", "High", "Medium", "Low");

    /**
     * One read or call, as it was made: a read named by its view, a write by {@link #EXECUTE} with
     * its batches' commands in its detail.
     *
     * @param kind the view's name, or {@link #EXECUTE}
     * @param write whether it was a call of execute
     * @param locked whether the project's work record was locked while it was made
     * @param analysis whether an analysis of the project was held while it was made
     * @param detail what was asked: the commands of each batch, or the view
     * @param batches each batch of a call of execute, its commands as {@link #described} tells
     *     them; none for a read
     */
    record Request(
            String kind,
            boolean write,
            boolean locked,
            boolean analysis,
            String detail,
            List<List<String>> batches) {

        /**
         * Answers whether a call of execute sends a command that is told so.
         *
         * @param command the start of the command's words, as {@code "SetField example-app#3 Size"}
         * @return whether one of its batches holds such a command
         */
        boolean sends(final String command) {
            return batches.stream()
                    .flatMap(List::stream)
                    .anyMatch(each -> each.equals(command) || each.startsWith(command + " "));
        }

        /**
         * Counts the commands of a call of execute that are told so.
         *
         * @param command the start of the command's words
         * @return how many of its batches' commands are
         */
        int count(final String command) {
            return (int)
                    batches.stream()
                            .flatMap(List::stream)
                            .filter(each -> each.equals(command) || each.startsWith(command + " "))
                            .count();
        }

        /** Answers whether a call of execute creates an issue. */
        boolean creates() {
            return sends("CreateIssue");
        }

        /** Answers whether a call of execute writes an issue's place or fields on the board. */
        boolean writesBoard() {
            return sends("MoveTo") || sends("SetField") || sends("PutOnBoard") || sends("Rank");
        }

        /** Answers whether a call of execute edits an issue's own parts or its links. */
        boolean edits() {
            return List.of(
                            "SetTitle",
                            "SetBody",
                            "SetType",
                            "Close",
                            "Reopen",
                            "SetAssignees",
                            "SetLabels",
                            "SetParent",
                            "SetChildren",
                            "SetBlockers")
                    .stream()
                    .anyMatch(this::sends);
        }

        /** Answers whether it reads the board, whole or its changes. */
        boolean readsBoard() {
            return kind.equals("WholeBoard")
                    || kind.equals("Reload")
                    || kind.equals("ChangedSince");
        }

        /** Answers whether it reads issues by name. */
        boolean readsIssues() {
            return kind.equals("Issues");
        }
    }

    /**
     * One issue's blockers as a command writes them, by the planner's ids.
     *
     * @param issue the issue
     * @param blockedBy its blockers
     */
    record Link(String issue, List<String> blockedBy) {}

    /**
     * One command as it stands, in the order written.
     *
     * @param call which call of execute wrote it, counted from 1: each is one turn of the board
     * @param command the command
     * @param item the planner's id of the issue it is on or made, empty for a label's
     * @param changed the planner's ids of the issues it changed; none when all stood so already
     */
    record Written(int call, Command command, String item, Set<String> changed) {}

    /** Where a call or a save begins among the requests. */
    static final Request BEGIN = new Request("begin", false, false, false, "", List.of());

    /** An issue as the tracker holds it, by the planner's id. */
    final class Held {
        private final IssueRef ref;
        private final int number;

        private Held(final IssueRef ref, final int number) {
            this.ref = ref;
            this.number = number;
        }

        /** Its number in its repository. */
        int number() {
            return number;
        }

        /** The planner's id of the issue. */
        String id() {
            return idOf(ref.value());
        }

        /** The tracker's reference of the issue. */
        String reference() {
            return ref.value();
        }

        private Entry now() {
            synchronized (StandInTracker.this) {
                return entry(new IssueRef(reference()));
            }
        }

        /** Whether it stands in the column. */
        boolean at(final String status) {
            return status.equals(now().column);
        }

        String title() {
            return now().title;
        }

        String body() {
            return now().body;
        }

        List<String> blockers() {
            return now().blockedBy.stream().map(ref -> idOf(ref.value())).toList();
        }

        /** A board field's value as held, an option by its name, or null when it has none. */
        @Nullable String field(final String name) {
            final FieldValue value = now().fields.get(new FieldName(name));
            return value == null ? null : valueOf(value);
        }

        /** A person sets an issue that blocks this one. */
        void blockedBy(final Held blocker) {
            person(reference(), entry -> entry.blockedBy.add(new IssueRef(blocker.reference())));
        }
    }

    /** An issue as held, its parts open to the commands and to a person's changes. */
    private static final class Entry {
        final IssueRef ref;
        final String repository;
        final int number;
        String title = "";
        String body = "";
        @Nullable String type;
        boolean open = true;
        @Nullable CloseReason closeReason;
        List<String> assignees = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        @Nullable IssueRef parent;
        List<IssueRef> children = new ArrayList<>();
        List<IssueRef> blockedBy = new ArrayList<>();
        boolean onBoard;
        @Nullable String column;
        Map<FieldName, FieldValue> fields = new LinkedHashMap<>();
        List<String> comments = new ArrayList<>();
        long changedAt;

        Entry(final IssueRef ref, final String repository, final int number) {
            this.ref = ref;
            this.repository = repository;
            this.number = number;
        }

        Entry copy() {
            final Entry copy = new Entry(ref, repository, number);
            copy.title = title;
            copy.body = body;
            copy.type = type;
            copy.open = open;
            copy.closeReason = closeReason;
            copy.assignees = new ArrayList<>(assignees);
            copy.labels = new ArrayList<>(labels);
            copy.parent = parent;
            copy.children = new ArrayList<>(children);
            copy.blockedBy = new ArrayList<>(blockedBy);
            copy.onBoard = onBoard;
            copy.column = column;
            copy.fields = new LinkedHashMap<>(fields);
            copy.comments = new ArrayList<>(comments);
            copy.changedAt = changedAt;
            return copy;
        }
    }

    private final StandInClock clock;
    private final BooleanSupplier locked;

    /** Whether an analysis of the project is held now; none is where no test says how to ask. */
    volatile BooleanSupplier analysisHeld = () -> false;

    private final List<String> columns;
    private final List<Field> fields;

    // Guarded by this.
    private Map<IssueRef, Entry> entries = new LinkedHashMap<>();

    /** The reference of the next issue made, or null to count on. */
    private @Nullable IssueRef nextRef;

    private List<IssueRef> order = new ArrayList<>();
    private Map<ScopeRef, Map<String, Label>> labelLists = new LinkedHashMap<>();
    private Map<String, Integer> last = new LinkedHashMap<>();
    private @Nullable String key;
    private long sequence;
    private final Map<String, Held> byId = new LinkedHashMap<>();
    private final Set<String> unprioritized = new HashSet<>();

    /** The calls of execute answered so far; guarded by this. */
    private int calls;

    /** What was written, in order; guarded by this. */
    private final List<Written> written = new ArrayList<>();

    private final List<Request> requests = Collections.synchronizedList(new ArrayList<>());
    private final Map<String, long[]> spent = new TreeMap<>();
    private volatile @Nullable Consumer<Request> gate;

    /** The one line of an adapter's board, taken while {@link #oneAtATime}. */
    private final ReentrantLock line = new ReentrantLock(true);

    private volatile boolean oneAtATime;
    private volatile boolean comingTwice;

    /** Whether each command written is told as unchanged. */
    private volatile boolean toldUnchanged;

    private volatile boolean leavesMadeOut;
    private volatile boolean madeOffProject;
    private final Set<IssueRef> offOnce = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private volatile Predicate<Link> refusedLink = link -> false;
    private volatile @Nullable String refusedIssue;
    private volatile Predicate<String> refusedCommand = command -> false;
    private volatile Predicate<String> unknownCommand = command -> false;
    private volatile @Nullable Failure nextRead;

    /**
     * Makes a tracker with the project's board: its columns are the statuses and Rejected, its
     * fields the planner's.
     *
     * @param clock the clock its reads and calls move
     * @param statuses the project's statuses
     * @param locked whether the project's work record is locked
     */
    StandInTracker(
            final StandInClock clock, final List<String> statuses, final BooleanSupplier locked) {
        this.clock = clock;
        this.locked = locked;
        final List<String> options = new ArrayList<>(statuses);
        options.add("Rejected");
        this.columns = List.copyOf(options);
        final List<Field> defined = new ArrayList<>();
        defined.add(select(FieldNames.PRIORITY, PRIORITIES));
        defined.add(select(FieldNames.RISK, List.of("harm", "ordinary", "small")));
        defined.add(select(FieldNames.WORKER, List.of("Agent", "Manual")));
        defined.add(select(FieldNames.SIZE, IssueMapping.SIZES));
        for (final String number :
                List.of(
                        FieldNames.RANK,
                        FieldNames.ESTIMATE,
                        FieldNames.MINUTES,
                        FieldNames.VM_MINUTES,
                        FieldNames.TOKENS,
                        FieldNames.STAGES)) {
            defined.add(new Field(new FieldName(number), Field.Kind.NUMBER, List.of()));
        }
        defined.add(new Field(new FieldName(FieldNames.PLAN), Field.Kind.TEXT, List.of()));
        this.fields = List.copyOf(defined);
    }

    private static Field select(final String name, final List<String> options) {
        return new Field(new FieldName(name), Field.Kind.SELECT, options);
    }

    /** A repository's scope, its https address. */
    static String scope(final String repository) {
        return FORGE + "/" + OWNER + "/" + repository;
    }

    /** The planner's id of a tracker's reference. */
    static String idOf(final String reference) {
        final String prefix = FORGE + "/" + OWNER + "/";
        return reference.startsWith(prefix) ? reference.substring(prefix.length()) : reference;
    }

    private static String repositoryOf(final ScopeRef scope) {
        return idOf(scope.value());
    }

    /**
     * Names every issue made from now on as a tracker with keys does, {@code <key>-<number>} over
     * all repositories, and gives none a number.
     *
     * @param prefix the key's letters
     * @param next the number of the next issue
     */
    synchronized void keyed(final String prefix, final int next) {
        key = prefix;
        last.put(prefix, next - 1);
    }

    /** Each issue's id beside {@code <repository>#<its place among the repository's issues>}. */
    synchronized Map<String, String> counted() {
        final Map<String, Integer> places = new HashMap<>();
        final Map<String, String> counted = new LinkedHashMap<>();
        entries.values()
                .forEach(
                        entry ->
                                counted.put(
                                        idOf(entry.ref.value()),
                                        entry.repository
                                                + "#"
                                                + places.merge(entry.repository, 1, Integer::sum)));
        return counted;
    }

    /** Gives the next issue made this reference, whatever its repository. */
    synchronized void nextNamed(final String reference) {
        nextRef = new IssueRef(reference);
    }

    private IssueRef refOf(final String id) {
        return new IssueRef(id);
    }

    // ---- what the project holds ----

    /** A person takes an issue's priority away on the board. */
    void withoutPriority(final Held held) {
        person(held.reference(), entry -> entry.fields.remove(new FieldName(FieldNames.PRIORITY)));
    }

    /** Leaves the issue of this id without a priority when it is added. */
    synchronized void withoutPriority(final String id) {
        unprioritized.add(id);
    }

    /**
     * Adds an issue, on the board in the status's column when one is given, at priority Medium
     * unless it is to have none.
     */
    synchronized Held add(
            final String repository, final @Nullable String type, final @Nullable String status) {
        final Entry entry = made(repository);
        entry.title = "An item";
        entry.type = type;
        final Held held = held(entry);
        if (status != null) {
            board(entry);
            entry.column = status;
            if (!unprioritized.contains(held.id())) {
                entry.fields.put(
                        new FieldName(FieldNames.PRIORITY), new FieldValue.Option("Medium"));
            }
        }
        return held;
    }

    void describe(
            final Held held, final String title, final String body, final @Nullable String size) {
        person(
                held.reference(),
                entry -> {
                    entry.title = title;
                    entry.body = body;
                    if (size != null) {
                        entry.fields.put(
                                new FieldName(FieldNames.SIZE), new FieldValue.Option(size));
                        entry.fields.put(
                                new FieldName(FieldNames.WORKER), new FieldValue.Option("Agent"));
                    }
                });
    }

    synchronized void under(final Held parent, final Held child) {
        link(entry(new IssueRef(child.reference())), entry(new IssueRef(parent.reference())));
    }

    /** Gives a repository the planner's topic labels but the first ones, as a person left it. */
    synchronized void labelsBut(final String repository, final int missing) {
        TopicLabels.ALL.stream()
                .skip(missing)
                .forEach(
                        label ->
                                labelList(new ScopeRef(scope(repository)))
                                        .put(
                                                label.name().toLowerCase(Locale.ROOT),
                                                new Label(
                                                        label.name(),
                                                        label.color(),
                                                        label.description())));
    }

    /** Another writer takes a label of a repository away. */
    synchronized void labelsWithout(final String repository, final String label) {
        if (labelList(new ScopeRef(scope(repository))).remove(label) == null) {
            throw new IllegalArgumentException("The repository has no label " + label);
        }
    }

    /** A scope's labels as held now. */
    synchronized List<Label> labels(final String repository) {
        return List.copyOf(labelList(new ScopeRef(scope(repository))).values());
    }

    /** A person changes one part of an issue at the tracker, moving it under the parent named. */
    void personEdits(final String id, final String what, final String parentTo) {
        final String parent = held(parentTo).reference();
        person(
                held(id).reference(),
                entry -> {
                    switch (what) {
                        case "title" -> entry.title = "Theirs";
                        case "body" -> entry.body = entry.body + " Theirs.";
                        case "plan" ->
                                entry.body =
                                        entry.body.contains("## Plan\n\nRead it.")
                                                ? entry.body.replace("Read it.", "Theirs.")
                                                : entry.body + "\n\n## Plan\n\nTheirs.\n";
                        case "priority" ->
                                entry.fields.put(
                                        new FieldName(FieldNames.PRIORITY),
                                        new FieldValue.Option("Low"));
                        case "size" ->
                                entry.fields.put(
                                        new FieldName(FieldNames.SIZE),
                                        new FieldValue.Option("XL"));
                        case "state" -> entry.column = "Rejected";
                        case "parent" -> link(entry, entry(new IssueRef(parent)));
                        default -> throw new IllegalArgumentException(what);
                    }
                });
    }

    /**
     * Another writer moves an issue to a state at the tracker, as a planner's take of it before its
     * Start writes it.
     *
     * @param id the planner's id of the issue
     * @param state the state, a column of the board
     */
    void moves(final String id, final String state) {
        person(held(id).reference(), entry -> entry.column = state);
    }

    /** A person estimates an issue, as a release asks it of each issue of its draft. */
    void estimated(final String id, final int minutes) {
        person(
                held(id).reference(),
                entry ->
                        entry.fields.put(
                                new FieldName(FieldNames.ESTIMATE),
                                new FieldValue.Number(java.math.BigDecimal.valueOf(minutes))));
    }

    /** An issue carries a plan's mark, as a planner that stopped right after it left it. */
    void marked(final String id, final String plan) {
        person(
                held(id).reference(),
                entry ->
                        entry.fields.put(
                                new FieldName(FieldNames.PLAN), new FieldValue.Text(plan)));
    }

    /** Another writer sets an issue's priority at the tracker. */
    void prioritized(final String id, final String priority) {
        person(
                held(id).reference(),
                entry ->
                        entry.fields.put(
                                new FieldName(FieldNames.PRIORITY),
                                new FieldValue.Option(priority)));
    }

    /** Sets an issue's size at the tracker, as a batch cut off after that field leaves it. */
    void sizes(final String id, final String size) {
        person(
                held(id).reference(),
                entry ->
                        entry.fields.put(
                                new FieldName(FieldNames.SIZE), new FieldValue.Option(size)));
    }

    /** Whether the part a person changed stands as they left it. */
    synchronized boolean personKept(final String id, final String what, final String parentTo) {
        final Entry entry = entry(new IssueRef(held(id).reference()));
        return switch (what) {
            case "title" -> entry.title.equals("Theirs");
            case "body", "plan" -> entry.body.contains("Theirs.");
            case "priority" ->
                    new FieldValue.Option("Low")
                            .equals(entry.fields.get(new FieldName(FieldNames.PRIORITY)));
            case "size" ->
                    new FieldValue.Option("XL")
                            .equals(entry.fields.get(new FieldName(FieldNames.SIZE)));
            case "state" -> "Rejected".equals(entry.column);
            case "parent" -> new IssueRef(held(parentTo).reference()).equals(entry.parent);
            default -> throw new IllegalArgumentException(what);
        };
    }

    /** The issue of a planner's id, which must be held. */
    synchronized Held held(final String id) {
        final Held known = byId.get(id);
        if (known != null) {
            return known;
        }
        return held(entry(refOf(id)));
    }

    synchronized List<String> childrenOf(final String id) {
        return entry(new IssueRef(held(id).reference())).children.stream()
                .map(ref -> idOf(ref.value()))
                .toList();
    }

    /** The ids of the issues on the board. */
    synchronized List<String> listed() {
        return entries.values().stream()
                .filter(entry -> entry.onBoard)
                .map(entry -> idOf(entry.ref.value()))
                .toList();
    }

    /** The numbers of a repository's issues the board does not list. */
    synchronized List<Integer> unlisted(final String repository) {
        return entries.values().stream()
                .filter(entry -> entry.repository.equals(repository) && !entry.onBoard)
                .map(entry -> entry.number)
                .toList();
    }

    synchronized int size() {
        return entries.size();
    }

    /** The issue made last in a repository, by a command or by the setup. */
    synchronized Held last(final String repository) {
        return held(
                entries.values().stream()
                        .filter(entry -> entry.repository.equals(repository))
                        .reduce((first, second) -> second)
                        .orElseThrow());
    }

    // ---- what was asked ----

    /** Takes the requests noted since the last take. */
    List<Request> take() {
        synchronized (requests) {
            final List<Request> taken = List.copyOf(requests);
            requests.clear();
            return taken;
        }
    }

    /** Adds a read, call or helper of a kind, and the time it took, to what is summed. */
    void spend(final String kind, final long nanos) {
        synchronized (spent) {
            final long[] sum = spent.computeIfAbsent(kind, key -> new long[2]);
            sum[0]++;
            sum[1] += nanos;
        }
    }

    /** Takes what was summed per kind since the last take: the count and the nanoseconds. */
    Map<String, long[]> takeSpent() {
        synchronized (spent) {
            final Map<String, long[]> taken = new TreeMap<>(spent);
            spent.clear();
            return taken;
        }
    }

    /** Every command that stands, in the order written; one refused or left out is not in it. */
    synchronized List<Written> written() {
        return List.copyOf(written);
    }

    /** Notes that a call or a save begins. */
    void begins() {
        requests.add(BEGIN);
    }

    /**
     * Leaves every issue an execute made out of its answer, as the GitHub adapter does, so the
     * planner reads it by name; the created map still names it.
     */
    void leaveMadeOut() {
        leavesMadeOut = true;
    }

    /**
     * Leaves every issue an execute made out of its answer, and gives it at its first read by name
     * off the project, without its column or fields, as a project that holds it a moment after;
     * every later read gives it as it stands.
     */
    void giveMadeOffProjectOnce() {
        leavesMadeOut = true;
        madeOffProject = true;
    }

    /** Answers one read or call at a time from now on, in the order they came. */
    void answersOneAtATime() {
        oneAtATime = true;
    }

    /** Whether a thread waits for the read or call under way to be answered. */
    boolean awaited(final Thread thread) {
        return line.hasQueuedThread(thread);
    }

    /** Runs before each read or call is answered, or nothing with null. */
    void gate(final @Nullable Consumer<Request> each) {
        gate = each;
    }

    /** Refuses the batches that set these blockers, and writes the others. */
    void refuseLinks(final Predicate<Link> refused) {
        refusedLink = refused;
    }

    /**
     * Refuses the issue of this id at its read by name, as a tracker that will not hold its change
     * answers, so a save of it is refused before anything is written.
     */
    void refuseIssue(final String id) {
        refusedIssue = held(id).reference();
    }

    /**
     * Refuses as it is written each command that is told so, as a tracker refuses one it checked as
     * fit: the commands before it stand and none after it is sent.
     *
     * @param refused tells a command refused by its words, as {@link #described} tells them
     */
    void refuseCommands(final Predicate<String> refused) {
        refusedCommand = refused;
    }

    /**
     * Answers each command that is told so as sent with no answer, without writing it, as a tracker
     * whose answer broke off: none after it is sent.
     *
     * @param unknown tells such a command by its words, as {@link #described} tells them
     */
    void unknownOutcome(final Predicate<String> unknown) {
        unknownCommand = unknown;
    }

    /** Tells every command written as unchanged, as a tracker does that found it standing. */
    void tellUnchanged() {
        toldUnchanged = true;
    }

    private static BatchResult unchanged(final BatchResult result) {
        return result instanceof BatchResult.Written written
                ? new BatchResult.Written(
                        written.batch(),
                        written.commands().stream()
                                .<CommandResult>map(
                                        each ->
                                                each instanceof CommandResult.Done
                                                        ? new CommandResult.Unchanged(
                                                                each.command())
                                                        : each)
                                .toList(),
                        written.created(),
                        written.comments(),
                        written.issues())
                : result;
    }

    /**
     * Fails the next read with the failure given, as a tracker that refuses it.
     *
     * @param failure the failure
     */
    void failNextRead(final Failure failure) {
        nextRead = failure;
    }

    /** Notes each call of execute twice, as a save that asks the tracker once too often would. */
    void sendEachWriteTwice() {
        comingTwice = true;
    }

    private <T> T asked(
            final String kind,
            final String detail,
            final List<List<String>> batches,
            final boolean write,
            final long millis,
            final Supplier<T> answer) {
        final Request request =
                new Request(
                        kind,
                        write,
                        locked.getAsBoolean(),
                        analysisHeld.getAsBoolean(),
                        detail,
                        batches);
        requests.add(request);
        if (write && comingTwice) {
            requests.add(request);
        }
        final boolean alone = oneAtATime;
        if (alone) {
            line.lock();
        }
        try {
            return answered(request, millis, answer);
        } finally {
            if (alone) {
                line.unlock();
            }
        }
    }

    private <T> T answered(final Request request, final long millis, final Supplier<T> answer) {
        final Consumer<Request> held = gate;
        if (held != null) {
            held.accept(request);
        }
        final long started = clock.nanos();
        clock.pass(Duration.ofMillis(millis));
        try {
            return answer.get();
        } finally {
            final long took = clock.nanos() - started;
            spend(request.kind(), took);
        }
    }

    // ---- the issues interface ----

    @Override
    @SuppressWarnings("unchecked")
    public <R> R read(final View<R> view, final Progress progress) {
        return asked(
                view.getClass().getSimpleName(),
                view.toString(),
                List.of(),
                false,
                300,
                () -> {
                    final Failure failure = nextRead;
                    if (failure != null) {
                        nextRead = null;
                        throw new TrackerException(failure);
                    }
                    synchronized (this) {
                        return (R) answer(view);
                    }
                });
    }

    @Override
    public java.net.URI attach(
            final IssueRef issue,
            final java.nio.file.Path file,
            final String name,
            final String contentType) {
        return asked(
                "Attach",
                issue.value() + " " + name,
                List.of(),
                false,
                300,
                () -> java.net.URI.create(ATTACHED + files.incrementAndGet()));
    }

    private Object answer(final View<?> view) {
        return switch (view) {
            case View.BoardSchema ignored -> schema();
            case View.WholeBoard ignored -> new BoardContent(whole(), token());
            case View.Reload ignored -> new BoardContent(whole(), token());
            case View.Unlisted ignored -> new UnlistedContent(unlistedIssues(), Map.of());
            case View.Issues issues -> issues(issues);
            case View.ChangedSince since -> changedSince(since.since());
            case View.Comments comments -> comments(comments.issue());
            case View.Labels labels ->
                    List.copyOf(labelLists.getOrDefault(labels.scope(), Map.of()).values());
        };
    }

    private Schema schema() {
        final Set<ScopeRef> scopes = new LinkedHashSet<>();
        entries.values().forEach(entry -> scopes.add(new ScopeRef(scope(entry.repository))));
        scopes.addAll(labelLists.keySet());
        return new Schema(
                columns,
                fields,
                List.of(IssueMapping.STORY_TYPE),
                List.copyOf(scopes),
                EnumSet.of(
                        Capability.ISSUE_TYPES,
                        Capability.SEVERAL_ASSIGNEES,
                        Capability.CLOSE_REASONS,
                        Capability.PARENTS,
                        Capability.CHILD_ORDER,
                        Capability.BLOCKERS,
                        Capability.RANK,
                        Capability.UNLISTED,
                        Capability.LABEL_LIST,
                        Capability.LABEL_EDIT),
                new Schema.Limits(256, 65536, 65536, 100, 50, 100, 50, FILES),
                GITHUB_DEFAULTS,
                GITHUB_PRIORITY);
    }

    private List<Issue> onBoard() {
        return order.stream().map(entries::get).map(this::issue).toList();
    }

    /**
     * The whole picture: the items, then the open issues of the board's scopes off it, as the
     * store's own double gives it, since the store takes the issues it offers from the whole read.
     */
    private List<Issue> whole() {
        final List<Issue> whole = new ArrayList<>(onBoard());
        whole.addAll(unlistedIssues());
        return List.copyOf(whole);
    }

    /**
     * The open issues of the board's scopes that are no items. Whether they come in their own view
     * or with the changes is the interface's to settle; the whole read carries them too.
     */
    private List<Issue> unlistedIssues() {
        return entries.values().stream()
                .filter(entry -> entry.open && !entry.onBoard)
                .map(this::issue)
                .toList();
    }

    private IssueSet issues(final View.Issues view) {
        final Map<IssueRef, Issue> found = new LinkedHashMap<>();
        final List<IssueRef> missing = new ArrayList<>();
        for (final IssueRef ref : view.refs()) {
            if (ref.value().equals(refusedIssue)) {
                throw new TrackerException(
                        new Failure.Refused(
                                new Part.BoardField(new FieldName(FieldNames.STATUS)),
                                "The tracker will not hold a change of " + ref + "."));
            }
            final Entry entry = entries.get(ref);
            if (entry == null) {
                missing.add(ref);
                continue;
            }
            if (offOnce.remove(ref)) {
                final Entry off = entry.copy();
                off.onBoard = false;
                off.column = null;
                off.fields = new LinkedHashMap<>();
                found.put(ref, issue(off));
            } else {
                found.put(ref, issue(entry));
            }
            for (final Related related : view.with()) {
                for (final IssueRef around : around(entry, related)) {
                    final Entry other = entries.get(around);
                    if (other != null) {
                        found.putIfAbsent(around, issue(other));
                    }
                }
            }
        }
        return new IssueSet(found, missing);
    }

    private List<IssueRef> around(final Entry entry, final Related related) {
        return switch (related) {
            case PARENT -> entry.parent == null ? List.of() : List.of(entry.parent);
            case CHILDREN -> entry.children;
            case BLOCKERS -> entry.blockedBy;
            case SIBLINGS -> {
                final Entry parent = entry.parent == null ? null : entries.get(entry.parent);
                yield parent == null
                        ? List.<IssueRef>of()
                        : parent.children.stream().filter(c -> !c.equals(entry.ref)).toList();
            }
        };
    }

    /**
     * The issues changed since a token this tracker made up: its own count of changes. A token it
     * did not make is answered with the whole board.
     */
    private Changes changedSince(final ChangeToken since) {
        final long from = parse(since);
        if (from < 0 || from > sequence) {
            return new Changes(token(), whole(), List.of(), true, Map.of());
        }
        return new Changes(
                token(),
                entries.values().stream()
                        .filter(entry -> entry.changedAt > from)
                        .map(this::issue)
                        .toList(),
                List.of(),
                false,
                Map.of());
    }

    private List<Comment> comments(final IssueRef ref) {
        final Entry entry = entries.get(ref);
        if (entry == null) {
            throw new TrackerException(new Failure.NotFound(ref.value(), "No such issue."));
        }
        final List<Comment> all = new ArrayList<>();
        for (int i = 0; i < entry.comments.size(); i++) {
            all.add(
                    new Comment(
                            new CommentRef(ref + "/c" + i),
                            null,
                            null,
                            Instant.EPOCH,
                            entry.comments.get(i)));
        }
        return all;
    }

    private ChangeToken token() {
        return new ChangeToken("stand-in-" + sequence);
    }

    private static long parse(final ChangeToken token) {
        if (!token.value().startsWith("stand-in-")) {
            return -1;
        }
        try {
            return Long.parseLong(token.value().substring("stand-in-".length()));
        } catch (final NumberFormatException e) {
            return -1;
        }
    }

    /** What puts an issue in its order: its number filled up with zeros. */
    private String sortKey(final Entry e) {
        return (key == null ? e.repository + "#" : key + "-") + String.format("%010d", e.number);
    }

    private String shortName(final Entry e) {
        return key == null ? "#" + e.number : e.ref.value();
    }

    /** How a commit message names an issue so that the tracker finds it. */
    private String mention(final Entry e) {
        return key == null ? OWNER + "/" + e.ref.value() : e.ref.value();
    }

    private Issue issue(final Entry e) {
        final Instant at = Instant.EPOCH.plusSeconds(e.changedAt);
        final Map<FieldName, Instant> set = new HashMap<>();
        e.fields.keySet().forEach(name -> set.put(name, at));
        return new Issue(
                e.ref,
                sortKey(e),
                shortName(e),
                mention(e),
                URI.create(
                        key == null
                                ? scope(e.repository) + "/issues/" + e.number
                                : FORGE + "/browse/" + e.ref.value()),
                new ScopeRef(scope(e.repository)),
                version(e),
                at,
                at,
                null,
                e.title,
                e.body,
                e.type,
                e.open,
                e.open ? null : at,
                e.closeReason,
                e.assignees,
                e.labels,
                e.parent,
                e.children,
                e.blockedBy,
                e.onBoard,
                false,
                e.column,
                e.onBoard ? columns.stream().filter(c -> !c.equals(e.column)).toList() : List.of(),
                e.fields,
                set);
    }

    // ---- versions: each part's text, so an expectation on some parts is checked on those ----
    // No comment is in a version, as in the GitHub adapter's: a comment is no part of its issue.

    private static Map<String, String> parts(final Entry e) {
        final Map<String, String> parts = new TreeMap<>();
        parts.put(Part.Own.TITLE.name(), e.title);
        parts.put(Part.Own.BODY.name(), e.body);
        parts.put(Part.Own.TYPE.name(), String.valueOf(e.type));
        parts.put(Part.Own.OPEN.name(), e.open + ":" + e.closeReason);
        parts.put(Part.Own.ASSIGNEES.name(), e.assignees.toString());
        parts.put(Part.Own.LABELS.name(), e.labels.toString());
        parts.put(Part.Own.PARENT.name(), String.valueOf(e.parent));
        parts.put(Part.Own.CHILDREN.name(), e.children.toString());
        parts.put(Part.Own.BLOCKED_BY.name(), e.blockedBy.toString());
        parts.put(Part.Own.ON_BOARD.name(), String.valueOf(e.onBoard));
        parts.put(Part.Own.COLUMN.name(), String.valueOf(e.column));
        e.fields.forEach(
                (name, value) -> parts.put(key(new Part.BoardField(name)), value.toString()));
        return parts;
    }

    /** What a command can change of an issue: its parts, and its comments beside them. */
    private static Map<String, String> content(final Entry e) {
        final Map<String, String> content = parts(e);
        content.put("COMMENTS", e.comments.toString());
        return content;
    }

    private static String key(final Part part) {
        return switch (part) {
            case Part.Own own -> own.name();
            case Part.BoardField field -> "F:" + field.name().value();
        };
    }

    private static Version version(final Entry e) {
        final StringBuilder text = new StringBuilder();
        parts(e).forEach(
                        (key, value) ->
                                text.append(key)
                                        .append('=')
                                        .append(Integer.toHexString(value.hashCode()))
                                        .append(';'));
        return new Version(text.toString());
    }

    private static Map<String, String> decoded(final Version version) {
        final Map<String, String> hashes = new TreeMap<>();
        for (final String pair : version.value().split(";")) {
            final int at = pair.indexOf('=');
            if (at > 0) {
                hashes.put(pair.substring(0, at), pair.substring(at + 1));
            }
        }
        return hashes;
    }

    /** The parts named that no longer stand as seen, or null when all of them do. */
    private @Nullable Set<Part> differing(final Expectation expectation) {
        final Entry entry = entries.get(expectation.issue());
        final Map<String, String> seen = decoded(expectation.seen());
        final Map<String, String> now = entry == null ? Map.of() : decoded(version(entry));
        final Set<String> keys = new LinkedHashSet<>();
        if (expectation.parts().isEmpty()) {
            keys.addAll(seen.keySet());
            keys.addAll(now.keySet());
        } else {
            expectation.parts().forEach(part -> keys.add(key(part)));
        }
        final Set<Part> differ = new LinkedHashSet<>();
        for (final String key : keys) {
            if (!Objects.equals(seen.get(key), now.get(key))) {
                differ.add(
                        key.startsWith("F:")
                                ? new Part.BoardField(new FieldName(key.substring(2)))
                                : Part.Own.valueOf(key));
            }
        }
        return differ.isEmpty() ? null : differ;
    }

    // ---- writes ----

    @Override
    public List<BatchResult> execute(final List<Batch> batches, final Duration within) {
        final List<List<String>> told = batches.stream().map(StandInTracker::described).toList();
        return asked(
                EXECUTE,
                told.toString(),
                told,
                true,
                500,
                () -> {
                    synchronized (this) {
                        calls++;
                        return batches.stream()
                                .map(this::run)
                                .map(result -> toldUnchanged ? unchanged(result) : result)
                                .toList();
                    }
                });
    }

    /** A batch's commands, each by its name, the issue or scope it is on and what it sets. */
    private static List<String> described(final Batch batch) {
        return batch.commands().stream().map(StandInTracker::described).toList();
    }

    /**
     * A command by its name, the issue or scope it is on and what it sets, as {@code "SetField
     * example-app#3 Size=L"}: an issue by the planner's id, a new one by its local id.
     *
     * @param command the command
     * @return its words
     */
    static String described(final Command command) {
        final String name = command.getClass().getSimpleName();
        return switch (command) {
            case Command.CreateIssue create ->
                    name + " " + repositoryOf(create.scope()) + " " + create.as().value();
            case Command.SetField set ->
                    name
                            + " "
                            + target(set.issue())
                            + " "
                            + set.field().value()
                            + "="
                            + valueOf(set.value());
            case Command.MoveTo move -> name + " " + target(move.issue()) + " " + move.column();
            case Command.OnIssue on -> name + " " + target(on.issue());
            case Command.CreateLabel create ->
                    name + " " + repositoryOf(create.scope()) + " " + create.label().name();
            case Command.UpdateLabel update ->
                    name + " " + repositoryOf(update.scope()) + " " + update.name();
            case Command.DeleteLabel delete ->
                    name + " " + repositoryOf(delete.scope()) + " " + delete.name();
        };
    }

    private static String target(final IssueId issue) {
        return switch (issue) {
            case IssueRef ref -> idOf(ref.value());
            case LocalId local -> local.value();
        };
    }

    private static String valueOf(final @Nullable FieldValue value) {
        return switch (value) {
            case null -> "";
            case FieldValue.Option option -> option.name();
            default -> value.toString();
        };
    }

    /** Runs a batch by the interface's rule: checked whole, then written in order as it goes. */
    private BatchResult run(final Batch batch) {
        final Map<IssueRef, Set<Part>> changed = new LinkedHashMap<>();
        for (final Expectation expectation : batch.expectations()) {
            final Set<Part> differ = differing(expectation);
            if (differ != null) {
                changed.put(expectation.issue(), differ);
            }
        }
        if (!changed.isEmpty()) {
            return new BatchResult.Conflict(
                    batch.id(),
                    changed,
                    changed.keySet().stream()
                            .map(entries::get)
                            .filter(Objects::nonNull)
                            .map(this::issue)
                            .toList());
        }
        for (final Command command : batch.commands()) {
            final Failure unfit = unfit(command);
            if (unfit != null) {
                return new BatchResult.NotWritten(batch.id(), command.id(), unfit);
            }
        }
        final Map<LocalId, IssueRef> created = new LinkedHashMap<>();
        final Map<CommandId, CommentRef> comments = new LinkedHashMap<>();
        final List<CommandResult> results = new ArrayList<>();
        final Set<IssueRef> named = new LinkedHashSet<>();
        Failure failed = null;
        boolean cut = false;
        for (final Command command : batch.commands()) {
            if (failed != null || cut) {
                results.add(new CommandResult.NotSent(command.id()));
                continue;
            }
            if (unknownCommand.test(described(command))) {
                results.add(
                        new CommandResult.Unknown(
                                command.id(), new Failure.Unreachable("The answer was lost")));
                cut = true;
                continue;
            }
            final Map<IssueRef, Map<String, String>> before = new HashMap<>();
            entries.values().forEach(e -> before.put(e.ref, content(e)));
            final Map<ScopeRef, Map<String, Label>> labelsBefore = labelsHeld();
            final List<IssueRef> orderBefore = List.copyOf(order);
            failed =
                    refusedCommand.test(described(command))
                            ? new Failure.Refused(null, "The tracker refused it.")
                            : apply(command, created, comments);
            if (command instanceof Command.OnIssue on) {
                final IssueRef ref = resolved(on.issue(), created);
                if (ref != null) {
                    named.add(ref);
                }
            }
            boolean wrote = !labelsBefore.equals(labelsHeld()) || !orderBefore.equals(order);
            final Set<String> changes = new LinkedHashSet<>();
            for (final Entry entry : entries.values()) {
                if (!content(entry).equals(before.get(entry.ref))) {
                    entry.changedAt = ++sequence;
                    changes.add(idOf(entry.ref.value()));
                    wrote = true;
                }
            }
            if (failed != null) {
                results.add(new CommandResult.Failed(command.id(), failed));
            } else {
                written.add(new Written(calls, command, itemOf(command, created), changes));
                results.add(
                        wrote
                                ? new CommandResult.Done(command.id())
                                : new CommandResult.Unchanged(command.id()));
            }
        }
        if (madeOffProject) {
            offOnce.addAll(created.values());
        }
        return new BatchResult.Written(
                batch.id(),
                results,
                created,
                comments,
                named.stream()
                        .filter(ref -> !leavesMadeOut || !created.containsValue(ref))
                        .map(entries::get)
                        .filter(Objects::nonNull)
                        .map(this::issue)
                        .toList());
    }

    /** The issue a command is on or made, by the planner's id, or nothing for a label's. */
    private static String itemOf(final Command command, final Map<LocalId, IssueRef> created) {
        final IssueRef ref =
                switch (command) {
                    case Command.CreateIssue create -> created.get(create.as());
                    case Command.OnIssue on -> resolved(on.issue(), created);
                    default -> null;
                };
        return ref == null ? "" : idOf(ref.value());
    }

    /** Every scope's labels as held now, copied, so a later change is told by comparing. */
    private Map<ScopeRef, Map<String, Label>> labelsHeld() {
        final Map<ScopeRef, Map<String, Label>> lists = new HashMap<>();
        labelLists.forEach((scope, list) -> lists.put(scope, new HashMap<>(list)));
        return lists;
    }

    /**
     * Why a command can never be carried out, as the check of the whole batch finds before any
     * write, or null when it may be.
     */
    private @Nullable Failure unfit(final Command command) {
        return switch (command) {
            case Command.MoveTo move ->
                    columns.contains(move.column())
                            ? null
                            : new Failure.Invalid(Part.Own.COLUMN, "No column " + move.column());
            case Command.SetField set -> invalid(set);
            default -> null;
        };
    }

    /** Applies one command; answers why it cannot be, or null once it is applied. */
    private @Nullable Failure apply(
            final Command command,
            final Map<LocalId, IssueRef> created,
            final Map<CommandId, CommentRef> comments) {
        switch (command) {
            case Command.CreateIssue create -> {
                final Entry entry = made(repositoryOf(create.scope()));
                entry.title = create.title();
                entry.body = create.body();
                entry.type = create.type();
                created.put(create.as(), entry.ref);
                return null;
            }
            case Command.OnIssue on -> {
                final IssueRef ref = resolved(on.issue(), created);
                final Entry entry = ref == null ? null : entries.get(ref);
                if (entry == null) {
                    return new Failure.NotFound(String.valueOf(on.issue()), "No such issue.");
                }
                return applyOn(on, entry, created, comments);
            }
            case Command.CreateLabel create -> {
                final Map<String, Label> list = labelList(create.scope());
                final String key = create.label().name().toLowerCase(Locale.ROOT);
                final Label held = list.get(key);
                if (held != null && !held.equals(create.label())) {
                    return new Failure.Refused(null, "The label exists.");
                }
                list.put(key, create.label());
                return null;
            }
            case Command.UpdateLabel update -> {
                final Map<String, Label> list = labelList(update.scope());
                final Label held = list.remove(update.name().toLowerCase(Locale.ROOT));
                if (held == null) {
                    return new Failure.NotFound(update.name(), "No such label.");
                }
                final Label now =
                        new Label(
                                Objects.requireNonNullElse(update.edit().name(), held.name()),
                                update.edit().color() == null
                                        ? held.color()
                                        : update.edit().color(),
                                update.edit().description() == null
                                        ? held.description()
                                        : update.edit().description());
                list.put(now.name().toLowerCase(Locale.ROOT), now);
                relabel(update.scope(), update.name(), now.name());
                return null;
            }
            case Command.DeleteLabel delete -> {
                labelList(delete.scope()).remove(delete.name().toLowerCase(Locale.ROOT));
                relabel(delete.scope(), delete.name(), null);
                return null;
            }
        }
    }

    private @Nullable Failure applyOn(
            final Command.OnIssue command,
            final Entry entry,
            final Map<LocalId, IssueRef> created,
            final Map<CommandId, CommentRef> comments) {
        switch (command) {
            case Command.CreateIssue ignored -> {
                return null;
            }
            case Command.SetTitle set -> entry.title = set.title();
            case Command.SetBody set -> entry.body = set.body();
            case Command.SetType set -> entry.type = set.type();
            case Command.Close close -> {
                entry.open = false;
                entry.closeReason = close.reason();
            }
            case Command.Reopen ignored -> {
                entry.open = true;
                entry.closeReason = null;
            }
            case Command.SetAssignees set ->
                    entry.assignees = new ArrayList<>(members(entry.assignees, set.assignees()));
            case Command.SetLabels set -> {
                entry.labels = new ArrayList<>(members(entry.labels, set.labels()));
                // A label the scope's list does not hold yet is made.
                final Map<String, Label> list = labelList(new ScopeRef(scope(entry.repository)));
                entry.labels.forEach(
                        name ->
                                list.putIfAbsent(
                                        name.toLowerCase(Locale.ROOT),
                                        new Label(name, null, null)));
            }
            case Command.SetParent set -> {
                final IssueRef parent =
                        set.parent() == null ? null : resolved(set.parent(), created);
                if (set.parent() != null && (parent == null || !entries.containsKey(parent))) {
                    return new Failure.NotFound(String.valueOf(set.parent()), "No such issue.");
                }
                link(entry, parent == null ? null : entries.get(parent));
            }
            case Command.SetChildren set -> {
                final List<IssueRef> wanted = refs(entry.children, set.children(), created);
                if (wanted == null) {
                    return new Failure.NotFound("child", "No such issue.");
                }
                for (final IssueRef old : List.copyOf(entry.children)) {
                    if (!wanted.contains(old)) {
                        entries.get(old).parent = null;
                    }
                }
                wanted.forEach(child -> link(entries.get(child), entry));
                entry.children = new ArrayList<>(wanted);
            }
            case Command.SetBlockers set -> {
                final List<IssueRef> wanted = refs(entry.blockedBy, set.blockedBy(), created);
                if (wanted == null) {
                    return new Failure.NotFound("blocker", "No such issue.");
                }
                if (refusedLink.test(
                        new Link(
                                idOf(entry.ref.value()),
                                wanted.stream().map(ref -> idOf(ref.value())).toList()))) {
                    return new Failure.Refused(Part.Own.BLOCKED_BY, "The tracker refused it.");
                }
                entry.blockedBy = new ArrayList<>(wanted);
            }
            case Command.PutOnBoard ignored -> board(entry);
            case Command.MoveTo move -> {
                if (!columns.contains(move.column())) {
                    return new Failure.Invalid(Part.Own.COLUMN, "No column " + move.column());
                }
                board(entry);
                entry.column = move.column();
            }
            case Command.Rank rank -> {
                return ranked(entry, rank.position(), created);
            }
            case Command.SetField set -> {
                final Failure invalid = invalid(set);
                if (invalid != null) {
                    return invalid;
                }
                board(entry);
                if (set.value() == null) {
                    entry.fields.remove(set.field());
                } else {
                    entry.fields.put(set.field(), set.value());
                }
            }
            case Command.AddComment add -> {
                comments.put(add.id(), new CommentRef(entry.ref + "/c" + entry.comments.size()));
                entry.comments.add(add.text());
            }
        }
        return null;
    }

    /** Why a field's value cannot be set, or null when it can. */
    private @Nullable Failure invalid(final Command.SetField set) {
        final Field field =
                fields.stream().filter(f -> f.name().equals(set.field())).findFirst().orElse(null);
        if (field == null) {
            return new Failure.Invalid(new Part.BoardField(set.field()), "No such field.");
        }
        final FieldValue value = set.value();
        final boolean fits =
                switch (field.kind()) {
                    case SELECT ->
                            value == null
                                    || value instanceof FieldValue.Option option
                                            && field.options().contains(option.name());
                    case NUMBER -> value == null || value instanceof FieldValue.Number;
                    default -> true;
                };
        return fits
                ? null
                : new Failure.Invalid(new Part.BoardField(set.field()), "A value it cannot hold.");
    }

    private @Nullable Failure ranked(
            final Entry entry, final Position position, final Map<LocalId, IssueRef> created) {
        board(entry);
        order.remove(entry.ref);
        final int at =
                switch (position) {
                    case Position.First ignored -> 0;
                    case Position.Last ignored -> order.size();
                    case Position.Before before -> order.indexOf(resolved(before.issue(), created));
                    case Position.After after -> {
                        final int found = order.indexOf(resolved(after.issue(), created));
                        yield found < 0 ? -1 : found + 1;
                    }
                };
        if (at < 0) {
            order.add(entry.ref);
            return new Failure.NotFound(position.toString(), "No such item.");
        }
        order.add(at, entry.ref);
        return null;
    }

    // ---- the held issues ----

    private Entry made(final String repository) {
        final IssueRef given = nextRef;
        if (given != null) {
            nextRef = null;
            final Entry entry = new Entry(given, repository, 1);
            entry.changedAt = ++sequence;
            entries.put(given, entry);
            return entry;
        }
        final String prefix = key;
        final int number = last.merge(prefix == null ? repository : prefix, 1, Integer::sum);
        final IssueRef ref =
                new IssueRef(prefix == null ? repository + "#" + number : prefix + "-" + number);
        final Entry entry = new Entry(ref, repository, number);
        entry.changedAt = ++sequence;
        entries.put(ref, entry);
        return entry;
    }

    private Held held(final Entry entry) {
        return byId.computeIfAbsent(
                idOf(entry.ref.value()), id -> new Held(entry.ref, entry.number));
    }

    private Entry entry(final IssueRef ref) {
        final Entry entry = entries.get(ref);
        if (entry == null) {
            throw new IllegalArgumentException("No such issue: " + ref);
        }
        return entry;
    }

    private void board(final Entry entry) {
        if (!entry.onBoard) {
            entry.onBoard = true;
            order.add(entry.ref);
        }
    }

    /** A change by a person at the tracker: no write of the caller, and its changes count on. */
    private synchronized void person(final String reference, final Consumer<Entry> change) {
        final Entry entry = entry(new IssueRef(reference));
        change.accept(entry);
        entry.changedAt = ++sequence;
    }

    /** Makes the child's parent the one given, in both directions. */
    private void link(final Entry child, final @Nullable Entry parent) {
        final IssueRef old = child.parent;
        if (old != null && entries.containsKey(old)) {
            entries.get(old).children.remove(child.ref);
        }
        child.parent = parent == null ? null : parent.ref;
        if (parent != null && !parent.children.contains(child.ref)) {
            parent.children.add(child.ref);
        }
    }

    /** Renames a label on every issue of the scope that has it, or takes it off with null. */
    private void relabel(final ScopeRef scope, final String name, final @Nullable String to) {
        final String repository = repositoryOf(scope);
        for (final Entry entry : entries.values()) {
            if (!entry.repository.equals(repository)) {
                continue;
            }
            final List<String> labels = new ArrayList<>();
            for (final String label : entry.labels) {
                if (!label.equalsIgnoreCase(name)) {
                    labels.add(label);
                } else if (to != null && !labels.contains(to)) {
                    labels.add(to);
                }
            }
            entry.labels = labels;
        }
    }

    private Map<String, Label> labelList(final ScopeRef of) {
        return labelLists.computeIfAbsent(of, ignored -> new LinkedHashMap<>());
    }

    private static @Nullable IssueRef resolved(
            final IssueId id, final Map<LocalId, IssueRef> created) {
        return switch (id) {
            case IssueRef ref -> ref;
            case LocalId local -> created.get(local);
        };
    }

    private static List<String> members(final List<String> current, final Members<String> members) {
        return switch (members) {
            case Members.Exactly<String> exactly -> exactly.all();
            case Members.Changed<String> changed -> {
                final List<String> all = new ArrayList<>(current);
                all.removeAll(changed.removed());
                changed.added().stream().filter(a -> !all.contains(a)).forEach(all::add);
                yield all;
            }
        };
    }

    private @Nullable List<IssueRef> refs(
            final List<IssueRef> current,
            final Members<IssueId> members,
            final Map<LocalId, IssueRef> created) {
        final List<IssueId> asked = new ArrayList<>();
        final List<IssueId> removed = new ArrayList<>();
        switch (members) {
            case Members.Exactly<IssueId> exactly -> asked.addAll(exactly.all());
            case Members.Changed<IssueId> changed -> {
                asked.addAll(current);
                asked.addAll(changed.added());
                removed.addAll(changed.removed());
            }
        }
        final List<IssueRef> all = new ArrayList<>();
        for (final IssueId id : asked) {
            final IssueRef ref = resolved(id, created);
            if (ref == null || !entries.containsKey(ref)) {
                return null;
            }
            if (!all.contains(ref)) {
                all.add(ref);
            }
        }
        removed.forEach(id -> all.remove(resolved(id, created)));
        return all;
    }
}
