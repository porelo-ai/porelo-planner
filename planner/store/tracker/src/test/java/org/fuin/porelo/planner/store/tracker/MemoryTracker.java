package org.fuin.porelo.planner.store.tracker;

import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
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
import org.fuin.porelo.issues.api.model.Capability;
import org.fuin.porelo.issues.api.model.ChangeToken;
import org.fuin.porelo.issues.api.model.CloseReason;
import org.fuin.porelo.issues.api.model.CommandId;
import org.fuin.porelo.issues.api.model.Comment;
import org.fuin.porelo.issues.api.model.CommentRef;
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
import org.jspecify.annotations.Nullable;

/**
 * A board held in memory behind the issues interface, for tests of the tracker store and the app.
 * One lock guards every read and write, so a test that calls it from several threads sees the same
 * order a real tracker's single board gives.
 */
public final class MemoryTracker implements IssueTracker {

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

    /** GitHub's default labels that are none of the planner's. */
    static final List<String> OWN_DEFAULTS =
            GITHUB_DEFAULTS.stream().filter(name -> !"documentation".equals(name)).toList();

    /** The options of GitHub's issue field Priority for the planner's words; Lowest has none. */
    static final org.fuin.porelo.issues.api.model.Priority GITHUB_PRIORITY =
            new org.fuin.porelo.issues.api.model.Priority(
                    new FieldName("Priority"), "Urgent", "High", "Medium", "Low", null);

    /** The same as the store maps them. */
    static final org.fuin.porelo.planner.store.issues.PriorityOptions PRIORITIES =
            new org.fuin.porelo.planner.store.issues.PriorityOptions(
                    Map.of("Highest", "Urgent", "High", "High", "Medium", "Medium", "Low", "Low"));

    private static final String FIELD_PREFIX = "F:";

    /**
     * An issue as the tracker holds it. The fields are open so that a test can change an issue "as
     * a person at the tracker would" through {@link #asPerson}.
     */
    public static final class Entry {
        final IssueRef ref;
        public final long number;
        public String title;
        public String body = "";
        @Nullable String type;
        public boolean open = true;
        @Nullable CloseReason closeReason;
        List<String> assignees = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        @Nullable IssueRef parent;
        List<IssueRef> children = new ArrayList<>();
        List<IssueRef> blockedBy = new ArrayList<>();
        boolean onBoard;
        public @Nullable String column;
        boolean archived;
        public Map<FieldName, FieldValue> fields = new LinkedHashMap<>();
        final List<String> comments = new ArrayList<>();
        public long changedAt;

        /** Whether the change log last saw it on the board, so leaving the board is logged gone. */
        boolean loggedOnBoard;

        Entry(final IssueRef ref, final long number, final String title) {
            this.ref = ref;
            this.number = number;
            this.title = title;
        }

        /** A copy that shares no list with this one, to take a batch back that wrote nothing. */
        Entry copy() {
            final Entry copy = new Entry(ref, number, title);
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
            copy.archived = archived;
            copy.column = column;
            copy.fields = new LinkedHashMap<>(fields);
            copy.comments.addAll(comments);
            copy.changedAt = changedAt;
            copy.loggedOnBoard = loggedOnBoard;
            return copy;
        }
    }

    private volatile Schema.Limits limits =
            new Schema.Limits(256, 65536, 65536, 100, 50, 100, 50, null);

    /** Where the attachments lie, by the address each got. */
    private final Map<java.net.URI, byte[]> attachments =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** The issue, name and type of each file attached, in order. */
    public final List<String> attached = new java.util.concurrent.CopyOnWriteArrayList<>();

    @Override
    public java.net.URI attach(
            final IssueRef issue,
            final java.nio.file.Path file,
            final String name,
            final String contentType) {
        if (limits.attachment() == null) {
            return IssueTracker.super.attach(issue, file, name, contentType);
        }
        final java.net.URI address =
                java.net.URI.create(
                        limits.attachment().addresses().getFirst() + (attachments.size() + 1));
        try {
            attachments.put(address, java.nio.file.Files.readAllBytes(file));
        } catch (final java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        attached.add(issue.value() + " " + name + " " + contentType);
        return address;
    }

    @Override
    public org.fuin.porelo.issues.api.model.FetchedAttachment fetch(
            final IssueRef issue, final java.net.URI address, final java.nio.file.Path into) {
        if (limits.attachment() == null) {
            return IssueTracker.super.fetch(issue, address, into);
        }
        final byte[] bytes = attachments.get(address);
        if (bytes == null) {
            throw new TrackerException(new Failure.NotFound("attachment", "no such attachment"));
        }
        try {
            java.nio.file.Files.write(into, bytes, java.nio.file.StandardOpenOption.CREATE_NEW);
        } catch (final java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return new org.fuin.porelo.issues.api.model.FetchedAttachment(
                "a.png", "image/png", bytes.length);
    }

    private volatile @Nullable List<String> defaultLabels = GITHUB_DEFAULTS;
    private volatile org.fuin.porelo.issues.api.model.@Nullable Priority priority = GITHUB_PRIORITY;
    private final ReentrantLock lock = new ReentrantLock();
    private final ScopeRef scope;
    private final List<String> columns;
    private volatile List<org.fuin.porelo.issues.api.model.Field> fields = List.of();
    private final Map<IssueRef, Entry> entries = new LinkedHashMap<>();

    /** Each scope's list of labels, by lower-cased name, as the tracker matches names. */
    private final Map<ScopeRef, Map<String, Label>> labelLists = new LinkedHashMap<>();

    /** The failure the next label command on a lower-cased name answers, once. */
    private final Map<String, Failure> labelFailures = new HashMap<>();

    private final List<long[]> goneAt = new ArrayList<>();
    private final List<IssueRef> goneRefs = new ArrayList<>();
    private long sequence;
    private long logFloor;
    private long nextNumber = 1;
    private @Nullable Failure nextReadFails;
    private @Nullable Failure nextExecuteFails;
    private @Nullable Failure nextScopeFails;

    /** The issue as an earlier read held it, answered once by the next read of the kind given. */
    private List<Entry> lagging = List.of();

    private @Nullable Class<?> laggingKind;

    /** How an execute answers the issues its batches made; as they stand unless a test says. */
    private Created answersCreated = Created.AS_THEY_STAND;

    /** The issues every read by name fails for while they are named here. */
    private final Set<IssueRef> unreadable = new LinkedHashSet<>();

    /** The issues execute made, which a look leaves out while {@link #looksLeaveOutMade} holds. */
    private final Set<IssueRef> madeHere = new LinkedHashSet<>();

    /** Whether a look leaves out the issues execute made, as its caller had them answered. */
    private boolean looksLeaveOutMade;

    /** The issues made while creates were answered as not yet on the project, still so. */
    private final Set<IssueRef> offProject = new LinkedHashSet<>();

    /**
     * The issues made while creates were answered on the project without their column or fields.
     */
    private final Set<IssueRef> fieldless = new LinkedHashSet<>();

    /** The issues made while creates were answered without their links, still so. */
    private final Set<IssueRef> linkless = new LinkedHashSet<>();

    /**
     * How an execute answers the issues its batches made, as the batch contract allows a tracker
     * to: an issue that could not be read is left out, and the caller reads it by name.
     */
    public enum Created {

        /** Each made issue answered as it stands, its reference in the batch's created map. */
        AS_THEY_STAND,

        /** The created map names each made issue, and the answer's issues leave every one out. */
        LEFT_OUT,

        /**
         * Each made issue answered, and read by name, as not yet on the project, without its column
         * or fields, although the batch put it there; whole reads list it off the project.
         */
        NOT_ON_PROJECT,

        /**
         * Each made issue answered, and read by name, on the project but without its column or
         * fields yet, as a project that holds the item before its values.
         */
        ON_PROJECT_WITHOUT_FIELDS,

        /**
         * Each made issue answered, and read in every way, without its parent and its children
         * until {@link #linksShown} is called for it, as a tracker whose links lag its issues.
         */
        WITHOUT_LINKS,

        /** The created map names no made issue, and the answer's issues leave every one out. */
        UNNAMED,

        /**
         * The answer gives each story made without the issues the batch hung under it, as it stood
         * right after its create in that part alone; a read by name gives it as it stands.
         */
        ANSWERED_AS_MADE
    }

    /** Each story made, which the batch's answer gives without the issues hung under it. */
    private final Set<IssueRef> asMade = new LinkedHashSet<>();

    /** An issue as it stands but without its children, as at its create. */
    private Issue withoutChildren(final Entry entry) {
        final Entry copy = entry.copy();
        copy.children = new ArrayList<>();
        return issue(copy);
    }

    /**
     * Makes an empty board.
     *
     * @param columns the board's columns, in order
     */
    public MemoryTracker(final List<String> columns) {
        this(columns, new ScopeRef("memory"));
    }

    /**
     * Makes an empty board whose issues are kept in one named scope, as a repository of a project
     * is, each named {@code <scope>#<number>}.
     *
     * @param columns the board's columns, in order
     * @param scope the scope of every issue held
     */
    public MemoryTracker(final List<String> columns, final ScopeRef scope) {
        this.columns = List.copyOf(columns);
        this.scope = scope;
    }

    /**
     * The scope of every issue held.
     *
     * @return the scope
     */
    public ScopeRef scope() {
        return scope;
    }

    /**
     * The reference of an issue held, as the GitHub adapter names one: a scope that is an address
     * gives its repository's name and the number; any other scope stays whole.
     */
    private IssueRef referenceOf(final long number) {
        final String value = scope.value();
        final String path = value.contains("://") ? URI.create(value).getPath() : "";
        final String named = path.length() > 1 ? path.substring(1).replaceAll("/+$", "") : value;
        return new IssueRef(named.substring(named.lastIndexOf('/') + 1) + "#" + number);
    }

    /** The time of what is made from now on, or null for the times counted by the changes. */
    private java.util.function.@Nullable Supplier<Instant> now;

    /** When each issue and each comment was made, while {@link #now} tells the time. */
    private final Map<String, Instant> madeAt = new HashMap<>();

    /** Who wrote a comment, for each one given an author. */
    private final Map<String, org.fuin.porelo.issues.api.model.Author> authors = new HashMap<>();

    // ------------------------------------------------------------------ test helpers

    /**
     * Dates each issue and comment made from now on, and names who wrote each such comment, as a
     * tracker does.
     *
     * @param time tells the time
     */
    public void dated(final java.util.function.Supplier<Instant> time) {
        lock.lock();
        try {
            now = time;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Adds a comment of an account that stands so to the repository.
     *
     * @param ref the issue
     * @param standing how its author stands to the repository
     * @param text its text
     */
    void commentOf(
            final IssueRef ref,
            final org.fuin.porelo.issues.api.model.Author.Standing standing,
            final String text) {
        asPerson(
                ref,
                entry -> {
                    authors.put(
                            ref + "/c" + entry.comments.size(),
                            new org.fuin.porelo.issues.api.model.Author("account", standing));
                    entry.comments.add(text);
                });
    }

    private void dates(final String made) {
        if (now != null) {
            madeAt.put(made, now.get());
        }
    }

    /**
     * Seeds an open issue.
     *
     * @param title its title
     * @param column its column, or null for an issue that is not on the board
     * @return its reference
     */
    public IssueRef seed(final String title, final @Nullable String column) {
        lock.lock();
        try {
            final long number = nextNumber++;
            final Entry entry = new Entry(referenceOf(number), number, title);
            entry.onBoard = column != null;
            entry.column = column;
            entries.put(entry.ref, entry);
            dates(entry.ref.value());
            logged(entry);
            return entry.ref;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Declares a label of the scope.
     *
     * @param name the label's name
     */
    public void label(final String name) {
        lock.lock();
        try {
            labelList(scope).put(name.toLowerCase(Locale.ROOT), new Label(name, null, null));
        } finally {
            lock.unlock();
        }
    }

    /**
     * Declares a label of a scope's list, as a person at the tracker would.
     *
     * @param scope the scope
     * @param label the label
     */
    public void label(final ScopeRef scope, final Label label) {
        lock.lock();
        try {
            labelList(scope).put(label.name().toLowerCase(Locale.ROOT), label);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Takes a label of a scope away, as a person does beside the planner.
     *
     * @param scope the scope
     * @param name the label's name
     */
    public void unlabel(final ScopeRef scope, final String name) {
        lock.lock();
        try {
            labelList(scope).remove(name.toLowerCase(Locale.ROOT));
        } finally {
            lock.unlock();
        }
    }

    /**
     * A scope's list of labels as held now.
     *
     * @param scope the scope
     * @return the labels, in the order they were added
     */
    public List<Label> labels(final ScopeRef scope) {
        lock.lock();
        try {
            return List.copyOf(labelList(scope).values());
        } finally {
            lock.unlock();
        }
    }

    /**
     * Makes the next label command on a name fail once, the commands after it in its batch not
     * sent.
     *
     * @param name the label's name
     * @param failure why
     */
    public void failLabel(final String name, final Failure failure) {
        lock.lock();
        try {
            labelFailures.put(name.toLowerCase(Locale.ROOT), failure);
        } finally {
            lock.unlock();
        }
    }

    private Map<String, Label> labelList(final ScopeRef of) {
        return labelLists.computeIfAbsent(of, ignored -> new LinkedHashMap<>());
    }

    /**
     * Changes an issue as a person at the tracker would: the change is no write of the caller, and
     * the change log moves on.
     *
     * @param ref the issue
     * @param change the change
     */
    public void asPerson(final IssueRef ref, final Consumer<Entry> change) {
        lock.lock();
        try {
            final Entry entry = entries.get(ref);
            if (entry == null) {
                throw new IllegalArgumentException("No such issue: " + ref);
            }
            change.accept(entry);
            logged(entry);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Changes an issue as a person changing a board field at the tracker does: the issue's time of
     * change stays, and so does the change log.
     *
     * @param ref the issue
     * @param change the change
     */
    public void asPersonKeepingTime(final IssueRef ref, final Consumer<Entry> change) {
        lock.lock();
        try {
            final Entry entry = entries.get(ref);
            if (entry == null) {
                throw new IllegalArgumentException("No such issue: " + ref);
            }
            change.accept(entry);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Removes an issue as a person at the tracker would; the change log reports it gone.
     *
     * @param ref the issue
     */
    public void asPersonRemoves(final IssueRef ref) {
        lock.lock();
        try {
            final Entry removed = entries.remove(ref);
            if (removed != null) {
                ++sequence;
                if (removed.loggedOnBoard) {
                    goneAt.add(new long[] {sequence});
                    goneRefs.add(ref);
                }
            }
        } finally {
            lock.unlock();
        }
    }

    /** Moves the change log on for an issue changed, and logs it gone when it left the board. */
    private void logged(final Entry entry) {
        entry.changedAt = ++sequence;
        if (entry.loggedOnBoard && !entry.onBoard) {
            goneAt.add(new long[] {sequence});
            goneRefs.add(entry.ref);
        }
        entry.loggedOnBoard = entry.onBoard;
    }

    /**
     * Lets the schema declare another forge's differences than GitHub's, which it declares unless a
     * test says otherwise.
     *
     * @param most the limits
     * @param labels the labels the forge gives a new repository, or null when it names none
     * @param table the priority's field and options, or null when it has none
     */
    void declares(
            final Schema.Limits most,
            final @Nullable List<String> labels,
            final org.fuin.porelo.issues.api.model.@Nullable Priority table) {
        limits = most;
        defaultLabels = labels;
        priority = table;
    }

    /**
     * Names the board's fields beside its column in the schema.
     *
     * @param named the fields
     */
    public void fields(final List<org.fuin.porelo.issues.api.model.Field> named) {
        fields = List.copyOf(named);
    }

    /** Forgets the change log up to now, so every token handed out before is too old. */
    public void forgetChangesBefore() {
        lock.lock();
        try {
            logFloor = sequence;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Makes the next read fail once.
     *
     * @param failure why
     */
    public void failNextRead(final Failure failure) {
        lock.lock();
        try {
            nextReadFails = failure;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Makes the next change question answer with the scope's list refused, once: the answer is
     * otherwise whole and its token moves as usual.
     *
     * @param failure why the scope's list was refused
     */
    public void failScopeNextLook(final Failure failure) {
        lock.lock();
        try {
            nextScopeFails = failure;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Makes the next call of execute answer every batch as not written, once.
     *
     * @param failure why
     */
    public void failNextExecute(final Failure failure) {
        lock.lock();
        try {
            nextExecuteFails = failure;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Copies an issue as the tracker holds it now, for {@link #lagNextRead}.
     *
     * @param ref the issue
     * @return the copy, which no later change touches
     */
    public Entry copyOf(final IssueRef ref) {
        lock.lock();
        try {
            final Entry entry = entries.get(ref);
            if (entry == null) {
                throw new IllegalArgumentException("No such issue: " + ref);
            }
            return entry.copy();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Makes every later execute answer the issues it made as told, until told otherwise.
     *
     * @param how how they are answered
     */
    public void answerCreated(final Created how) {
        lock.lock();
        try {
            answersCreated = how;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Makes every later look leave out the issues execute made, or name them again, as a tracker
     * whose change log counts its caller's own writes as told already would.
     *
     * @param leaveOut whether the looks leave them out
     */
    public void looksLeaveOutMade(final boolean leaveOut) {
        lock.lock();
        try {
            looksLeaveOutMade = leaveOut;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Makes every later read by name that names the issue fail as unreachable, until {@link
     * #readable} is called for it.
     *
     * @param ref the issue
     */
    public void unreadable(final IssueRef ref) {
        lock.lock();
        try {
            unreadable.add(ref);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Makes the next read of the kind given answer an issue as an earlier read held it, once, as a
     * tracker's replica that has not caught up yet does; the issue itself stays as it is.
     *
     * @param earlier the issue as an earlier read held it, from {@link #copyOf}
     * @param kind the view whose next read lags
     */
    public void lagNextRead(final Entry earlier, final Class<? extends View<?>> kind) {
        lagNextRead(List.of(earlier), kind);
    }

    /**
     * Makes the next read of the kind given answer several issues as an earlier read held them,
     * once, as {@link #lagNextRead(Entry, Class)} does for one.
     *
     * @param earlier the issues as an earlier read held them, from {@link #copyOf}
     * @param kind the view whose next read lags
     */
    public void lagNextRead(final List<Entry> earlier, final Class<? extends View<?>> kind) {
        lock.lock();
        try {
            lagging = earlier.stream().map(Entry::copy).toList();
            laggingKind = kind;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Makes every later read answer the issue off the project, without its column or fields, as a
     * project that lags its issues, or as it stands again.
     *
     * @param ref the issue
     * @param off whether it is answered off the project
     */
    public void offProject(final IssueRef ref, final boolean off) {
        lock.lock();
        try {
            if (off) {
                offProject.add(ref);
            } else {
                offProject.remove(ref);
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Makes every later read answer the issue with its parent and children as they stand.
     *
     * @param ref the issue
     */
    public void linksShown(final IssueRef ref) {
        lock.lock();
        try {
            linkless.remove(ref);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Makes the issue readable by name again.
     *
     * @param ref the issue
     */
    public void readable(final IssueRef ref) {
        lock.lock();
        try {
            unreadable.remove(ref);
        } finally {
            lock.unlock();
        }
    }

    /**
     * The issues made so far, in the order made, those seeded among them.
     *
     * @return their references
     */
    public List<IssueRef> refs() {
        lock.lock();
        try {
            return List.copyOf(entries.keySet());
        } finally {
            lock.unlock();
        }
    }

    // ------------------------------------------------------------------ reads

    @Override
    @SuppressWarnings("unchecked")
    public <R> R read(final View<R> view, final Progress progress) {
        lock.lock();
        try {
            final Failure failure = nextReadFails;
            if (failure != null) {
                nextReadFails = null;
                throw new TrackerException(failure);
            }
            if (view instanceof View.Issues named
                    && named.refs().stream().anyMatch(unreadable::contains)) {
                throw new TrackerException(
                        new Failure.Unreachable("The issue could not be read by name."));
            }
            final List<Entry> current = new ArrayList<>();
            if (laggingKind != null && laggingKind.isInstance(view)) {
                for (final Entry stale : lagging) {
                    final Entry now = entries.put(stale.ref, stale);
                    if (now != null) {
                        current.add(now);
                    }
                }
                lagging = List.of();
                laggingKind = null;
            }
            try {
                return (R) answer(view);
            } finally {
                current.forEach(now -> entries.put(now.ref, now));
            }
        } finally {
            lock.unlock();
        }
    }

    private Object answer(final View<?> view) {
        final Object answer =
                switch (view) {
                    case View.BoardSchema ignored -> schema();
                    case View.WholeBoard ignored -> wholeBoard();
                    case View.Reload ignored -> wholeBoard();
                    case View.Unlisted ignored -> unlisted();
                    case View.Issues issues -> issues(issues);
                    case View.ChangedSince since -> changedSince(since.since());
                    case View.Comments comments -> comments(comments.issue());
                    case View.Labels labels -> List.copyOf(labelList(labels.scope()).values());
                };
        return answer;
    }

    private Schema schema() {
        return new Schema(
                columns,
                fields,
                List.of(),
                List.of(scope),
                EnumSet.of(
                        Capability.PARENTS,
                        Capability.BLOCKERS,
                        Capability.UNLISTED,
                        Capability.LABEL_LIST,
                        Capability.LABEL_EDIT,
                        Capability.CLOSE_REASONS),
                limits,
                defaultLabels,
                priority);
    }

    private BoardContent wholeBoard() {
        return new BoardContent(
                entries.values().stream().filter(this::shown).map(this::listed).toList(), token());
    }

    /**
     * Whether the whole picture names an issue: an item of the board, an open issue of the scope
     * off it, or an issue off it that an item waits on.
     */
    private boolean shown(final Entry entry) {
        if (entry.onBoard || entry.open) {
            return true;
        }
        return entries.values().stream()
                .anyMatch(other -> other.onBoard && other.blockedBy.contains(entry.ref));
    }

    private UnlistedContent unlisted() {
        return new UnlistedContent(
                entries.values().stream()
                        .filter(e -> e.open && !e.onBoard)
                        .map(this::issue)
                        .toList(),
                Map.of());
    }

    private IssueSet issues(final View.Issues view) {
        final Map<IssueRef, Issue> found = new LinkedHashMap<>();
        final List<IssueRef> missing = new ArrayList<>();
        for (final IssueRef ref : view.refs()) {
            final Entry entry = entries.get(ref);
            if (entry == null) {
                missing.add(ref);
                continue;
            }
            found.put(ref, issue(entry));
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

    private Changes changedSince(final ChangeToken since) {
        final long from = parse(since);
        if (from < 0 || from > sequence || from < logFloor) {
            return new Changes(token(), wholeBoard().issues(), List.of(), true, Map.of());
        }
        // As the interface says: every issue of the whole picture that changed, and those that
        // left it as gone.
        final List<Issue> changed =
                entries.values().stream()
                        .filter(e -> e.changedAt > from && shown(e))
                        .filter(e -> !looksLeaveOutMade || !madeHere.contains(e.ref))
                        .map(this::listed)
                        .toList();
        final List<IssueRef> gone = new ArrayList<>();
        for (final Entry e : entries.values()) {
            if (e.changedAt > from && !shown(e)) {
                gone.add(e.ref);
            }
        }
        for (int i = 0; i < goneAt.size(); i++) {
            final IssueRef ref = goneRefs.get(i);
            final Entry now = entries.get(ref);
            if (goneAt.get(i)[0] > from && (now == null || !shown(now)) && !gone.contains(ref)) {
                gone.add(ref);
            }
        }
        final Failure scopeFails = nextScopeFails;
        nextScopeFails = null;
        return new Changes(
                token(),
                changed,
                gone,
                false,
                scopeFails == null ? Map.of() : Map.of(scope, scopeFails));
    }

    private List<Comment> comments(final IssueRef ref) {
        final Entry entry = entries.get(ref);
        if (entry == null) {
            throw new TrackerException(new Failure.NotFound(ref.value(), "No such issue."));
        }
        final List<Comment> all = new ArrayList<>();
        for (int i = 0; i < entry.comments.size(); i++) {
            final @Nullable Instant written = madeAt.get(ref + "/c" + i);
            all.add(
                    new Comment(
                            new CommentRef(ref + "/c" + i),
                            null,
                            authors.getOrDefault(
                                    ref + "/c" + i,
                                    written == null
                                            ? null
                                            : new org.fuin.porelo.issues.api.model.Author(
                                                    "someone",
                                                    org.fuin.porelo.issues.api.model.Author.Standing
                                                            .values()[0])),
                            written == null ? Instant.EPOCH : written,
                            entry.comments.get(i)));
        }
        return all;
    }

    private ChangeToken token() {
        return new ChangeToken("m" + sequence);
    }

    private static long parse(final ChangeToken token) {
        final String value = token.value();
        if (!value.startsWith("m")) {
            return -1;
        }
        try {
            return Long.parseLong(value.substring(1));
        } catch (final NumberFormatException e) {
            return -1;
        }
    }

    /**
     * The issue as a list or a look gives it: one off the board is told archived by a read by name
     * alone, since a list of the board's items leaves out an archived and a removed one alike.
     */
    private Issue listed(final Entry held) {
        if (held.onBoard || !held.archived) {
            return issue(held);
        }
        final Entry e = held.copy();
        e.archived = false;
        return issue(e);
    }

    private Issue issue(final Entry held) {
        final Entry e;
        if (offProject.contains(held.ref)) {
            // As a tracker whose project lags its issues: off the project, with no column or field.
            e = held.copy();
            e.onBoard = false;
            e.column = null;
            e.fields = new LinkedHashMap<>();
        } else if (fieldless.contains(held.ref)) {
            // On the project already, its column and fields not set there yet.
            e = held.copy();
            e.column = null;
            e.fields = new LinkedHashMap<>();
        } else if (linkless.contains(held.ref)) {
            // Its parent and children not shown yet.
            e = held.copy();
            e.parent = null;
            e.children = new ArrayList<>();
        } else {
            e = held;
        }
        final Instant at = Instant.EPOCH.plusSeconds(e.changedAt);
        final Instant created = madeAt.getOrDefault(e.ref.value(), at);
        final Map<FieldName, Instant> fieldsSet = new HashMap<>();
        e.fields.keySet().forEach(name -> fieldsSet.put(name, at));
        final List<String> movesTo =
                e.onBoard ? columns.stream().filter(c -> !c.equals(e.column)).toList() : List.of();
        return new Issue(
                e.ref,
                e.ref.value().replaceFirst("[0-9]+$", String.format("%010d", e.number)),
                "#" + e.number,
                (scope.value().contains("://")
                                ? URI.create(scope.value()).getPath().replaceAll("^/|[^/]*/?$", "")
                                : "")
                        + e.ref.value(),
                URI.create(
                        scope.value().contains("://")
                                ? scope.value() + "/issues/" + e.number
                                : "memory:" + e.number),
                scope,
                new Version(encode(partHashes(e))),
                at,
                created,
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
                e.archived,
                e.column,
                movesTo,
                e.fields,
                fieldsSet);
    }

    // ------------------------------------------------------------------ versions

    private static Map<String, String> partHashes(final Entry e) {
        final Map<String, String> hashes = new TreeMap<>();
        hashes.put(key(Part.Own.TITLE), hash(e.title));
        hashes.put(key(Part.Own.BODY), hash(e.body));
        hashes.put(key(Part.Own.TYPE), hash(e.type));
        hashes.put(key(Part.Own.OPEN), hash(e.open + ":" + e.closeReason));
        hashes.put(key(Part.Own.ASSIGNEES), hash(e.assignees));
        hashes.put(key(Part.Own.LABELS), hash(e.labels));
        hashes.put(key(Part.Own.PARENT), hash(e.parent));
        hashes.put(key(Part.Own.CHILDREN), hash(e.children));
        hashes.put(key(Part.Own.BLOCKED_BY), hash(e.blockedBy));
        hashes.put(key(Part.Own.ON_BOARD), hash(e.onBoard));
        hashes.put(key(Part.Own.COLUMN), hash(e.column));
        e.fields.forEach((name, value) -> hashes.put(key(new Part.BoardField(name)), hash(value)));
        return hashes;
    }

    /**
     * What a command can change of an issue: its parts, and its comments beside them. No comment is
     * in a version, as in the GitHub adapter's: a comment is no part of its issue.
     */
    private static String content(final Entry e) {
        final Map<String, String> hashes = partHashes(e);
        hashes.put("COMMENTS", hash(e.comments));
        return encode(hashes);
    }

    private static String hash(final @Nullable Object value) {
        try {
            final byte[] digest =
                    java.security.MessageDigest.getInstance("SHA-256")
                            .digest(String.valueOf(value).getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (final java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every Java runtime has SHA-256", e);
        }
    }

    private static String key(final Part part) {
        return switch (part) {
            case Part.Own own -> own.name();
            case Part.BoardField field ->
                    FIELD_PREFIX + URLEncoder.encode(field.name().value(), StandardCharsets.UTF_8);
        };
    }

    private static Part part(final String key) {
        return key.startsWith(FIELD_PREFIX)
                ? new Part.BoardField(
                        new FieldName(
                                URLDecoder.decode(
                                        key.substring(FIELD_PREFIX.length()),
                                        StandardCharsets.UTF_8)))
                : Part.Own.valueOf(key);
    }

    private static String encode(final Map<String, String> hashes) {
        final StringBuilder text = new StringBuilder();
        hashes.forEach((k, v) -> text.append(k).append('=').append(v).append(';'));
        return text.toString();
    }

    private static Map<String, String> decode(final Version version) {
        final Map<String, String> hashes = new TreeMap<>();
        for (final String pair : version.value().split(";")) {
            final int at = pair.indexOf('=');
            if (at > 0) {
                hashes.put(pair.substring(0, at), pair.substring(at + 1));
            }
        }
        return hashes;
    }

    // ------------------------------------------------------------------ writes

    @Override
    public List<BatchResult> execute(final List<Batch> batches, final Duration within) {
        lock.lock();
        try {
            final Failure failure = nextExecuteFails;
            if (failure != null) {
                nextExecuteFails = null;
                return batches.stream()
                        .<BatchResult>map(b -> new BatchResult.NotWritten(b.id(), null, failure))
                        .toList();
            }
            final List<BatchResult> results = new ArrayList<>();
            for (final Batch batch : batches) {
                results.add(run(batch));
            }
            return results;
        } finally {
            lock.unlock();
        }
    }

    private BatchResult run(final Batch batch) {
        final Map<IssueRef, Set<Part>> changed = new LinkedHashMap<>();
        for (final Expectation expectation : batch.expectations()) {
            final Set<Part> differ = differing(expectation);
            if (differ != null) {
                changed.computeIfAbsent(expectation.issue(), r -> new LinkedHashSet<>())
                        .addAll(differ);
            }
        }
        if (!changed.isEmpty()) {
            final List<Issue> now =
                    changed.keySet().stream()
                            .map(entries::get)
                            .filter(e -> e != null)
                            .map(this::issue)
                            .toList();
            return new BatchResult.Conflict(batch.id(), changed, now);
        }
        // The batch is checked whole before its first write: the commands are tried on the state as
        // it stands, which is kept to be taken back, and a failure the check finds (Invalid,
        // NotSupported) writes nothing of the batch. A failure found only while writing (NotFound,
        // Refused) keeps what was written before it and sends nothing after it.
        final Map<IssueRef, Entry> kept = new LinkedHashMap<>();
        entries.forEach((ref, entry) -> kept.put(ref, entry.copy()));
        final long keptSequence = sequence;
        final long keptNumber = nextNumber;
        final int keptGone = goneAt.size();
        final Map<LocalId, IssueRef> created = new LinkedHashMap<>();
        final Map<CommandId, CommentRef> comments = new LinkedHashMap<>();
        final List<CommandResult> results = new ArrayList<>();
        final Set<IssueRef> named = new LinkedHashSet<>();
        for (final Command command : batch.commands()) {
            final Map<IssueRef, String> before = contents();
            final CommandResult result = apply(command, created, comments);
            if (answersCreated == Created.ANSWERED_AS_MADE
                    && command instanceof Command.CreateIssue create
                    && created.get(create.as()) instanceof IssueRef made
                    && entries.get(made) instanceof Entry entry
                    && org.fuin.porelo.planner.store.issues.IssueMapping.STORY_TYPE.equals(
                            entry.type)) {
                asMade.add(made);
            }
            if (result instanceof CommandResult.Failed failed && !foundInCheck(failed.why())) {
                touchChanged(before);
                results.add(result);
                batch.commands().stream()
                        .skip(results.size())
                        .forEach(rest -> results.add(new CommandResult.NotSent(rest.id())));
                final List<Issue> issues =
                        named.stream()
                                .map(entries::get)
                                .filter(e -> e != null)
                                .map(this::issue)
                                .toList();
                return new BatchResult.Written(batch.id(), results, created, comments, issues);
            }
            if (result instanceof CommandResult.Failed failed) {
                entries.clear();
                entries.putAll(kept);
                sequence = keptSequence;
                nextNumber = keptNumber;
                goneAt.subList(keptGone, goneAt.size()).clear();
                goneRefs.subList(keptGone, goneRefs.size()).clear();
                return new BatchResult.NotWritten(batch.id(), command.id(), failed.why());
            }
            // A child that left or joined a parent changed too, as the tracker answers it.
            final List<IssueRef> moved = changedSince(before);
            // A label command changes a scope's list, which no issue's version holds.
            final boolean wrote =
                    touchChanged(before)
                            || !(command instanceof Command.OnIssue)
                                    && result instanceof CommandResult.Done;
            if (command instanceof Command.OnIssue on) {
                final IssueRef ref = resolve(on.issue(), created);
                if (ref != null) {
                    named.add(ref);
                }
                named.addAll(moved);
            }
            results.add(wrote ? result : new CommandResult.Unchanged(command.id()));
        }
        madeHere.addAll(created.values());
        if (answersCreated == Created.NOT_ON_PROJECT) {
            offProject.addAll(created.values());
        }
        if (answersCreated == Created.ON_PROJECT_WITHOUT_FIELDS) {
            fieldless.addAll(created.values());
        }
        if (answersCreated == Created.WITHOUT_LINKS) {
            linkless.addAll(created.values());
        }
        final List<Issue> issues =
                named.stream()
                        .filter(
                                ref ->
                                        !created.containsValue(ref)
                                                || answersCreated != Created.LEFT_OUT
                                                        && answersCreated != Created.UNNAMED)
                        .map(entries::get)
                        .filter(e -> e != null)
                        .map(e -> asMade.contains(e.ref) ? withoutChildren(e) : issue(e))
                        .toList();
        asMade.clear();
        return new BatchResult.Written(
                batch.id(),
                results,
                answersCreated == Created.UNNAMED ? Map.of() : created,
                comments,
                issues);
    }

    /** Whether a failure is one the check before a batch's first write finds. */
    private static boolean foundInCheck(final Failure why) {
        return why instanceof Failure.Invalid || why instanceof Failure.NotSupported;
    }

    /** Answers the parts that no longer stand as seen, or null when all of them do. */
    private @Nullable Set<Part> differing(final Expectation expectation) {
        final Entry entry = entries.get(expectation.issue());
        final Map<String, String> seen = decode(expectation.seen());
        final Map<String, String> now = entry == null ? Map.of() : partHashes(entry);
        final Set<String> keys = new LinkedHashSet<>();
        if (expectation.parts().isEmpty()) {
            keys.addAll(seen.keySet());
            keys.addAll(now.keySet());
        } else {
            expectation.parts().forEach(p -> keys.add(key(p)));
        }
        final Set<Part> differ = new LinkedHashSet<>();
        for (final String key : keys) {
            if (!java.util.Objects.equals(seen.get(key), now.get(key))) {
                differ.add(part(key));
            }
        }
        return differ.isEmpty() ? null : differ;
    }

    private Map<IssueRef, String> contents() {
        final Map<IssueRef, String> all = new HashMap<>();
        entries.values().forEach(e -> all.put(e.ref, content(e)));
        return all;
    }

    /** Moves the change log on for each issue whose parts or comments differ from before. */
    private List<IssueRef> changedSince(final Map<IssueRef, String> before) {
        final List<IssueRef> changed = new ArrayList<>();
        for (final Entry entry : entries.values()) {
            if (before.containsKey(entry.ref) && !content(entry).equals(before.get(entry.ref))) {
                changed.add(entry.ref);
            }
        }
        return changed;
    }

    private boolean touchChanged(final Map<IssueRef, String> before) {
        boolean wrote = false;
        for (final Entry entry : entries.values()) {
            if (!content(entry).equals(before.get(entry.ref))) {
                logged(entry);
                wrote = true;
            }
        }
        return wrote;
    }

    private @Nullable IssueRef resolve(final IssueId id, final Map<LocalId, IssueRef> created) {
        return switch (id) {
            case IssueRef ref -> ref;
            case LocalId local -> created.get(local);
        };
    }

    private CommandResult apply(
            final Command command,
            final Map<LocalId, IssueRef> created,
            final Map<CommandId, CommentRef> comments) {
        final CommandId id = command.id();
        if (command instanceof Command.CreateIssue create) {
            final long number = nextNumber++;
            final Entry entry = new Entry(referenceOf(number), number, create.title());
            entry.body = create.body();
            entry.type = create.type();
            entries.put(entry.ref, entry);
            dates(entry.ref.value());
            created.put(create.as(), entry.ref);
            return new CommandResult.Done(id);
        }
        if (command instanceof Command.OnIssue on) {
            final IssueRef ref = resolve(on.issue(), created);
            final Entry entry = ref == null ? null : entries.get(ref);
            if (entry == null) {
                return failed(
                        id, new Failure.NotFound(String.valueOf(on.issue()), "No such issue."));
            }
            return applyOn(on, entry, created, comments);
        }
        return applyLabel(command);
    }

    /** Changes a scope's list of labels, by a name matched without case. */
    private CommandResult applyLabel(final Command command) {
        final CommandId id = command.id();
        final ScopeRef of;
        final String name;
        switch (command) {
            case Command.CreateLabel create -> {
                of = create.scope();
                name = create.label().name();
            }
            case Command.UpdateLabel update -> {
                of = update.scope();
                name = update.name();
            }
            case Command.DeleteLabel delete -> {
                of = delete.scope();
                name = delete.name();
            }
            default -> throw new IllegalArgumentException("Not a label command: " + command.id());
        }
        final String key = name.toLowerCase(Locale.ROOT);
        final Failure failure = labelFailures.remove(key);
        if (failure != null) {
            return failed(id, failure);
        }
        final Map<String, Label> list = labelList(of);
        final Label held = list.get(key);
        switch (command) {
            case Command.CreateLabel create -> {
                if (held != null) {
                    return held.equals(create.label())
                            ? new CommandResult.Unchanged(id)
                            : failed(id, new Failure.Refused(null, "The label exists."));
                }
                list.put(key, create.label());
            }
            case Command.UpdateLabel update -> {
                if (held == null) {
                    return failed(id, new Failure.NotFound(name, "No such label."));
                }
                final Label now =
                        new Label(
                                update.edit().name() == null ? held.name() : update.edit().name(),
                                update.edit().color() == null
                                        ? held.color()
                                        : update.edit().color(),
                                update.edit().description() == null
                                        ? held.description()
                                        : update.edit().description());
                if (now.equals(held)) {
                    return new CommandResult.Unchanged(id);
                }
                list.remove(key);
                list.put(now.name().toLowerCase(Locale.ROOT), now);
            }
            case Command.DeleteLabel ignored -> {
                if (held == null) {
                    return new CommandResult.Unchanged(id);
                }
                list.remove(key);
            }
            default -> throw new IllegalArgumentException("Not a label command: " + command.id());
        }
        return new CommandResult.Done(id);
    }

    private CommandResult applyOn(
            final Command.OnIssue command,
            final Entry entry,
            final Map<LocalId, IssueRef> created,
            final Map<CommandId, CommentRef> comments) {
        final CommandId id = command.id();
        final CommandResult done = new CommandResult.Done(id);
        switch (command) {
            case Command.CreateIssue ignored -> {
                return done;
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
                final List<String> wanted = members(entry.labels, set.labels());
                for (final String label : wanted) {
                    if (!labelList(scope).containsKey(label.toLowerCase(Locale.ROOT))) {
                        return failed(
                                id,
                                new Failure.Invalid(Part.Own.LABELS, "No label " + label + "."));
                    }
                }
                entry.labels = new ArrayList<>(wanted);
            }
            case Command.SetParent set -> {
                return setParent(id, entry, set.parent(), created);
            }
            case Command.SetChildren set -> {
                final List<IssueRef> wanted = refs(entry.children, set.children(), created);
                if (wanted == null) {
                    return failed(id, new Failure.NotFound("child", "No such issue."));
                }
                for (final IssueRef old : new ArrayList<>(entry.children)) {
                    final Entry child = entries.get(old);
                    // A child a person removed has no parent left to clear.
                    if (!wanted.contains(old) && child != null) {
                        child.parent = null;
                    }
                }
                for (final IssueRef child : wanted) {
                    link(child, entry);
                }
                entry.children = new ArrayList<>(wanted);
            }
            case Command.SetBlockers set -> {
                final List<IssueRef> wanted = refs(entry.blockedBy, set.blockedBy(), created);
                if (wanted == null) {
                    return failed(id, new Failure.NotFound("blocker", "No such issue."));
                }
                entry.blockedBy = new ArrayList<>(wanted);
            }
            case Command.PutOnBoard ignored -> {
                entry.onBoard = true;
                if (entry.column == null) {
                    entry.column = columns.getFirst();
                }
            }
            case Command.MoveTo move -> {
                if (!columns.contains(move.column())) {
                    return failed(
                            id,
                            new Failure.Invalid(
                                    Part.Own.COLUMN, "No column " + move.column() + "."));
                }
                if (!entry.onBoard) {
                    return failed(id, new Failure.Invalid(Part.Own.COLUMN, "Not on the board."));
                }
                entry.column = move.column();
            }
            case Command.SetField set -> {
                if (set.value() == null) {
                    entry.fields.remove(set.field());
                } else {
                    entry.fields.put(set.field(), set.value());
                }
            }
            case Command.AddComment add -> {
                comments.put(id, new CommentRef(entry.ref + "/c" + entry.comments.size()));
                dates(entry.ref + "/c" + entry.comments.size());
                entry.comments.add(add.text());
            }
            case Command.Rank ignored -> {
                return failed(
                        id,
                        new Failure.NotSupported(
                                Capability.RANK, "The memory tracker keeps no rank."));
            }
        }
        return done;
    }

    private CommandResult setParent(
            final CommandId id,
            final Entry entry,
            final @Nullable IssueId parent,
            final Map<LocalId, IssueRef> created) {
        Entry target = null;
        if (parent != null) {
            final IssueRef ref = resolve(parent, created);
            target = ref == null ? null : entries.get(ref);
            if (target == null) {
                return failed(id, new Failure.NotFound(String.valueOf(parent), "No such issue."));
            }
        }
        link(entry.ref, target);
        return new CommandResult.Done(id);
    }

    /** Makes the child's parent the given one, in both directions. */
    private void link(final IssueRef child, final @Nullable Entry parent) {
        final Entry entry = entries.get(child);
        final IssueRef oldParent = entry.parent;
        if (oldParent != null && entries.containsKey(oldParent)) {
            entries.get(oldParent).children.remove(child);
        }
        entry.parent = parent == null ? null : parent.ref;
        if (parent != null && !parent.children.contains(child)) {
            parent.children.add(child);
        }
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
                // One a person removed since is dropped, as the tracker drops its link.
                current.stream().filter(entries::containsKey).forEach(asked::add);
                asked.addAll(changed.added());
                removed.addAll(changed.removed());
            }
        }
        final List<IssueRef> all = new ArrayList<>();
        for (final IssueId id : asked) {
            final IssueRef ref = resolve(id, created);
            if (ref == null || !entries.containsKey(ref)) {
                return null;
            }
            if (!all.contains(ref)) {
                all.add(ref);
            }
        }
        for (final IssueId id : removed) {
            all.remove(resolve(id, created));
        }
        return all;
    }

    private static CommandResult failed(final CommandId id, final Failure why) {
        return new CommandResult.Failed(id, why);
    }
}
