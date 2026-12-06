package org.fuin.porelo.planner.store.tracker;

import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Predicate;
import org.fuin.porelo.forge.github.Batch;
import org.fuin.porelo.forge.github.Delivery;
import org.fuin.porelo.forge.github.GitHubException;
import org.fuin.porelo.forge.github.GitHubGraphQl;
import org.fuin.porelo.forge.github.model.IssueField;
import org.fuin.porelo.forge.github.model.IssuesUpdateRequestIssueFieldValuesInner;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.CallTimes;
import org.fuin.porelo.planner.store.Dependencies;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.NewIdea;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.StageEntry;
import org.fuin.porelo.planner.store.StageResult;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.StoryFromIssues;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.TokenSource;
import org.fuin.porelo.planner.store.TopicLabels;
import org.fuin.porelo.planner.store.UnlistedIssue;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.Warning;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.issues.BodySections;
import org.fuin.porelo.planner.store.issues.CommentView;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.fuin.porelo.planner.store.issues.IssueMapping;
import org.fuin.porelo.planner.store.issues.IssuePriority;
import org.fuin.porelo.planner.store.issues.ItemVersions;
import org.fuin.porelo.planner.store.issues.ItemView;
import org.fuin.porelo.planner.store.issues.StageComment;
import org.fuin.porelo.wire.LimitFactors;
import org.jspecify.annotations.Nullable;

/**
 * Writes moves, workers, priorities, a stage's result and the edits by hand to the GitHub project's
 * fields, the issues' titles and bodies and their comments, and adds new issues and ideas, with the
 * person's own token. Right before it writes, it reads the items it writes and refuses the save
 * when a person changed one of them since the board was read; GitHub takes no condition on a write,
 * so a change in the moment between that read and the write is not caught. A write given the
 * board's revision is refused when anything on the board moved and compares each item it reads; a
 * write given a {@link Basis} compares only its targets' versions with the ones the caller saw.
 */
public final class FieldsBoardWriter implements BoardWriter {
    /**
     * The first words of the refusal of a save whose issue's comments GitHub answered with a page
     * of none but comments already read and a page after it, before what was sought in them.
     */
    static final String SAME_COMMENTS =
            "GitHub answered a page of the issue's comments that holds none not read before, so it"
                    + " is not known ";

    /**
     * The most requests one save has GitHub work on at once: GitHub applies a request's parts one
     * after another and runs requests sent at once side by side.
     */
    static final int MOST_AT_ONCE = 3;

    /**
     * The most values in one request: GitHub ends a request with a 502 after about ten seconds and
     * takes about 0.6 s a value, so this leaves half of that time.
     */
    static final int MOST_VALUES = 8;

    /**
     * How long after a request of comments began a save reads back which of them stand, when GitHub
     * failed on it or did not answer: GitHub ends a request at about ten seconds and may write a
     * comment of it until then, so a read before would miss it and the comment be written twice.
     */
    static final Duration COMMENT_SETTLES = Duration.ofSeconds(12);

    /** The number fields a stage's figures are added to. */
    private static final List<String> SUMMED =
            List.of(
                    FieldNames.MINUTES,
                    FieldNames.VM_MINUTES,
                    FieldNames.TOKENS,
                    FieldNames.STAGES);

    private final ProjectWrites github;

    private final TokenSource tokens;

    private final AccessRefusals refusals;

    private final InstantSource clock;

    private final WritePace.Sleeper sleeper;

    /** Runs the calls a save makes side by side. */
    private final StoreTime.Lanes lanes;

    /** The factors a write's tries and their waits follow. */
    private final LimitFactors limits;

    /** The opener's lookup of the pace shared by all projects writing with the same token. */
    private final @Nullable Function<String, WritePace> paces;

    /** A standalone writer's pace, made by its first save with the person's token. */
    private @Nullable WritePace shared;

    /**
     * Makes the writer.
     *
     * @param github the calls a write is made of
     * @param tokens the person's token, asked for once a write
     * @param refusals turns a failure into the store's refusal, scrubbed of the token
     */
    public FieldsBoardWriter(
            final ProjectWrites github, final TokenSource tokens, final AccessRefusals refusals) {
        this(github, tokens, refusals, LimitFactors.DEFAULT);
    }

    /**
     * Makes the writer whose tries and their waits follow the factors.
     *
     * @param github the calls a write is made of
     * @param tokens the person's token, asked for once a write
     * @param refusals turns a failure into the store's refusal, scrubbed of the token
     * @param limits the factors a write's tries and their waits follow
     */
    public FieldsBoardWriter(
            final ProjectWrites github,
            final TokenSource tokens,
            final AccessRefusals refusals,
            final LimitFactors limits) {
        this(github, tokens, refusals, InstantSource.system(), Thread::sleep, limits);
    }

    /**
     * Makes the writer with its own clock.
     *
     * @param github the calls a write is made of
     * @param tokens the person's token, asked for once a write
     * @param refusals turns a failure into the store's refusal, scrubbed of the token
     * @param clock tells the time a new issue's call is sent at
     */
    public FieldsBoardWriter(
            final ProjectWrites github,
            final TokenSource tokens,
            final AccessRefusals refusals,
            final InstantSource clock) {
        this(github, tokens, refusals, clock, Thread::sleep, LimitFactors.DEFAULT);
    }

    /**
     * Makes the writer with its own clock and its own waits between writes.
     *
     * @param github the calls a write is made of
     * @param tokens the person's token, asked for once a write
     * @param refusals turns a failure into the store's refusal, scrubbed of the token
     * @param clock tells the time a new issue's call is sent at
     * @param sleeper waits between writes and before a write is made again
     * @param limits the factors a write's tries and their waits follow
     */
    FieldsBoardWriter(
            final ProjectWrites github,
            final TokenSource tokens,
            final AccessRefusals refusals,
            final InstantSource clock,
            final WritePace.Sleeper sleeper,
            final LimitFactors limits) {
        this(github, tokens, refusals, clock, sleeper, limits, null, StoreTime.SYSTEM.lanes());
    }

    /** Makes a writer using the opener's token paces, or its own when no lookup is given. */
    FieldsBoardWriter(
            final ProjectWrites github,
            final TokenSource tokens,
            final AccessRefusals refusals,
            final InstantSource clock,
            final WritePace.Sleeper sleeper,
            final LimitFactors limits,
            final @Nullable Function<String, WritePace> paces,
            final StoreTime.Lanes lanes) {
        this.lanes = lanes;
        this.github = github;
        this.tokens = tokens;
        this.refusals = refusals;
        this.clock = clock;
        this.sleeper = sleeper;
        this.limits = limits;
        this.paces = paces;
    }

    @Override
    public void save(final Snapshot current, final Revision revision, final Writes writes) {
        save(current, Against.of(revision), writes);
    }

    @Override
    public void save(final Snapshot current, final Basis basis, final Writes writes) {
        save(current, basis, writes, ReadBefore.none(current));
    }

    @Override
    public void save(
            final Snapshot current, final Basis basis, final Writes writes, final ReadBefore read) {
        save(current, Against.of(basis), writes, read);
    }

    private void save(final Snapshot current, final Against against, final Writes writes) {
        save(current, against, writes, ReadBefore.none(current));
    }

    private void save(
            final Snapshot current,
            final Against against,
            final Writes writes,
            final ReadBefore read) {
        fresh(current, against);
        if (writes.none()) {
            return;
        }
        final Plan plan = new Plan(current, against);
        plan.readBefore = read;
        writes.issues()
                .forEach(
                        (id, state) -> {
                            final ItemView item = issueItem(current, id);
                            plan.state(id, item, state, false);
                        });
        writes.workers()
                .forEach(
                        (id, worker) ->
                                plan.option(
                                        id,
                                        issueItem(current, id),
                                        FieldNames.WORKER,
                                        worker == Worker.MANUAL ? "Manual" : "Agent"));
        writes.stories()
                .forEach(
                        (id, state) -> {
                            final ItemView item = storyItem(current, id);
                            plan.state(id, item, state, true);
                        });
        writes.priorities()
                .forEach((id, priority) -> plan.priority(id, storyItem(current, id), priority));
        writes.issueReasons()
                .forEach((id, reason) -> plan.closing(id, issueItem(current, id), reason));
        writes.storyReasons()
                .forEach((id, reason) -> plan.closing(id, storyItem(current, id), reason));
        final String token = tokens.token(current.config().forge());
        plan.write(token);
    }

    @Override
    public Map<String, Boolean> reasonsStanding(final Snapshot current, final Writes writes) {
        if (!writes.reasons()) {
            return Map.of();
        }
        final Plan plan = new Plan(current, Against.NONE);
        writes.issueReasons()
                .forEach((id, reason) -> plan.closing(id, issueItem(current, id), reason));
        writes.storyReasons()
                .forEach((id, reason) -> plan.closing(id, storyItem(current, id), reason));
        return plan.reasonsStanding(tokens.token(current.config().forge()));
    }

    /**
     * Answers the token's pace from the opener, or keeps one for a standalone writer, so saves made
     * at once never each start a burst of their own.
     */
    private synchronized WritePace paceOf(final String token) {
        if (paces != null) {
            return paces.apply(token);
        }
        final WritePace held = shared;
        if (held != null && held.serves(token)) {
            return held;
        }
        final WritePace made = new WritePace(clock, sleeper, token, limits);
        shared = made;
        return made;
    }

    /**
     * Makes the issue in its repository, adds it to the project, makes it its story's last
     * sub-issue and sets its fields; a call GitHub took without answering is never sent again
     * blindly, and an issue an earlier try of the same creation left half made is taken, not made
     * twice.
     */
    @Override
    public String createIssue(
            final Snapshot current, final Revision revision, final NewIssue issue) {
        return createIssue(current, Against.of(revision), issue);
    }

    @Override
    public String createIssue(final Snapshot current, final Basis basis, final NewIssue issue) {
        return createIssue(current, Against.of(basis), issue);
    }

    private String createIssue(
            final Snapshot current, final Against against, final NewIssue issue) {
        fresh(current, against);
        final String storyId = issue.story();
        final @Nullable ItemView story = storyId == null ? null : storyItem(current, storyId);
        final NewItems adding = new NewItems(github, refusals, clock, current, this::paceOf);
        // Without a priority of its own an issue takes the Medium a new issue has in Git.
        final NewItems.Planned planned =
                adding.issue(issue, Objects.requireNonNullElse(issue.priority(), "Medium"));
        final String token = tokens.token(current.config().forge());
        if (against.basis() != null) {
            // The story it is hung into is its one target, checked before anything is made.
            final Plan check = new Plan(current, against);
            if (story != null) {
                check.read(Objects.requireNonNull(storyId), story);
            }
            check.readUnchanged(token);
        }
        if (story == null) {
            adding.write(token, null, List.of(planned));
        } else {
            // GitHub hangs a new sub-issue last, so the story's list ends with it.
            adding.writeUnder(token, story, planned);
        }
        return planned.reference();
    }

    /**
     * Makes the story of the issue type Story, adds it to the project with its Priority and Rank,
     * then makes each issue in the idea's order, adds it to the project, makes it the story's next
     * sub-issue and sets its fields before the next one is made. A creation cut off midway is
     * finished by sending it again: what the earlier try made is taken, never made twice, and the
     * answer names every issue.
     */
    @Override
    public IdeaIds createIdea(final Snapshot current, final Revision revision, final NewIdea idea) {
        return createIdea(current, Against.of(revision), idea);
    }

    @Override
    public IdeaIds createIdea(final Snapshot current, final Basis basis, final NewIdea idea) {
        return createIdea(current, Against.of(basis), idea);
    }

    private IdeaIds createIdea(final Snapshot current, final Against against, final NewIdea idea) {
        fresh(current, against);
        final Set<String> named = new HashSet<>();
        for (final NewIssue issue : idea.issues()) {
            if (!named.add(issue.repository())) {
                throw new StoreException.NotSavable(
                        "", "the idea names " + issue.repository() + " twice");
            }
        }
        final NewItems adding = new NewItems(github, refusals, clock, current, this::paceOf);
        final NewItems.Planned story = adding.story(idea);
        final List<NewItems.Planned> issues = new ArrayList<>();
        idea.issues().forEach(issue -> issues.add(adding.issue(issue, idea.priority())));
        // An idea changes no existing item, so it has no target to check.
        adding.write(tokens.token(current.config().forge()), story, issues);
        return new IdeaIds(
                story.reference(), issues.stream().map(NewItems.Planned::reference).toList());
    }

    /**
     * Reads the issue by its node id right before the write and refuses it, writing nothing, when
     * GitHub holds it on the project already, or it is gone, closed, or moved to another
     * repository; and when the board read after the add would show it, or an item it blocks, only
     * as a warned issue no work starts on: a story outside the project's own repository, an issue
     * under an issue that is no item of the project, that the board does not place, that is a
     * sub-issue itself or that is of another repository, an issue blocked by a story or by an item
     * the board does not place, or a story that blocks an item of the project. Then it is added and
     * given its values.
     */
    @Override
    public void addUnlistedIssue(
            final Snapshot current, final Revision revision, final String issue) {
        addUnlistedIssue(current, Against.of(revision), issue);
    }

    /**
     * Adds the issue as its revision form does, checked against the version the caller saw of it
     * instead of the board's revision: the offer the board holds must carry that version, and
     * GitHub must still give the issue open, outside the project, with the title and the kind the
     * offer shows.
     */
    @Override
    public void addUnlistedIssue(final Snapshot current, final Basis basis, final String issue) {
        addUnlistedIssue(current, Against.of(basis), issue);
    }

    private void addUnlistedIssue(
            final Snapshot current, final Against against, final String issue) {
        fresh(current, against);
        final Basis basis = against.basis();
        final @Nullable Version seen = basis == null ? null : basis.of(issue);
        if (basis != null && seen == null) {
            throw new StoreException.BasisIncomplete(List.of(issue));
        }
        final String repository = Ids.repositoryOf(issue);
        final int number = Integer.parseInt(issue.substring(issue.lastIndexOf('#') + 1));
        // Checked again under the save's lock: a look since the caller's check moves the offer.
        final UnlistedIssue held =
                current.board().unlisted().stream()
                        .filter(u -> u.id().equals(issue))
                        .findFirst()
                        .orElse(null);
        if (held == null) {
            throw changed(current, against, issue);
        }
        final Snapshot.Unlisted offered = unlisted(current, repository, number);
        if (offered == null || (seen != null && !seen.equals(held.version()))) {
            throw changed(current, against, issue);
        }
        final String token = tokens.token(current.config().forge());
        final GitHubGraphQl.@Nullable IssueOnBoard now;
        try {
            final GitHubGraphQl.IssueBoard board =
                    github.issueBoard(
                            token, List.of(offered.nodeId()), current.config().projectId());
            now = board.issues().isEmpty() ? null : board.issues().get(0);
        } catch (final RuntimeException e) {
            throw refusals.refusal(repository, e, token);
        }
        if (now == null) {
            throw new StoreException.NoSuchIssue(issue);
        }
        final GitHubGraphQl.BoardIssue read = now.issue();
        if (read == null) {
            throw new StoreException.NoSuchIssue(issue);
        }
        final boolean story = IssueMapping.STORY_TYPE.equals(read.issueType());
        if (now.itemId() != null
                || !"OPEN".equals(read.state())
                || read.number() != number
                || !(current.config().project().owner() + "/" + repository)
                        .equalsIgnoreCase(read.repository())
                || (seen != null
                        && (!held.title().equals(read.title())
                                || story != (held.kind() == UnlistedIssue.Kind.STORY)))) {
            // A person added, closed, moved, retitled or retyped it since the board was read.
            throw changed(current, against, issue);
        }
        if (story && !repository.equals(current.config().own())) {
            throw new StoreException.NotSavable(
                    issue,
                    "It is of the issue type Story outside the project's own repository,"
                            + warned(Warning.STORY_OUTSIDE_OWN_REPOSITORY));
        }
        checkParent(current, issue, repository, story, read.parentId());
        checkBlockers(current, issue, read.blockedBy());
        if (story) {
            checkBlocksNoIssue(current, issue, offered.nodeId());
        }
        final NewItems adding = new NewItems(github, refusals, clock, current, this::paceOf);
        adding.list(
                token,
                adding.existing(
                        repository,
                        number,
                        offered.nodeId(),
                        read.databaseId(),
                        story,
                        PriorityField.held(read)));
    }

    /** The refusal of a write whose item changed: by its revision or by the item's version. */
    private static StoreException changed(
            final Snapshot current, final Against against, final String id) {
        return against.basis() == null
                ? new StoreException.StaleRevision(current.board().revision().value(), id)
                : new StoreException.Changed(List.of(id));
    }

    /**
     * Reads an issue the board offers as made outside the project, by its node id, and names its
     * links in the board's ids, for the rules that check its add.
     *
     * @param current the snapshot the store holds
     * @param issue the issue's tracker reference
     * @return its parent, its blockers, whether they were read whole, the project's items and the
     *     items it blocks
     * @throws StoreException.Changed if the board no longer offers it or GitHub no longer gives it
     */
    @Override
    public Dependencies.UnlistedLinks unlistedLinks(final Snapshot current, final String issue) {
        final String repository = Ids.repositoryOf(issue);
        final int number = Integer.parseInt(issue.substring(issue.lastIndexOf('#') + 1));
        final Snapshot.Unlisted offered = unlisted(current, repository, number);
        if (offered == null) {
            throw new StoreException.Changed(List.of(issue));
        }
        final String token = tokens.token(current.config().forge());
        final GitHubGraphQl.@Nullable IssueOnBoard now;
        try {
            final GitHubGraphQl.IssueBoard board =
                    github.issueBoard(
                            token, List.of(offered.nodeId()), current.config().projectId());
            now = board.issues().isEmpty() ? null : board.issues().get(0);
        } catch (final RuntimeException e) {
            throw refusals.refusal(repository, e, token);
        }
        if (now == null || now.issue() == null) {
            throw new StoreException.Changed(List.of(issue));
        }
        final GitHubGraphQl.BoardIssue read = now.issue();
        final String parentId = read.parentId();
        final List<String> blockers = new ArrayList<>();
        for (final GitHubGraphQl.IssueRef blocker : read.blockedBy().nodes()) {
            blockers.add(named(current, blocker.id()));
        }
        final Set<String> blocked = new LinkedHashSet<>();
        current.items()
                .forEach(
                        (id, item) -> {
                            if (item.blockedByIds().contains(offered.nodeId())) {
                                blocked.add(id);
                            }
                        });
        return new Dependencies.UnlistedLinks(
                parentId == null ? null : named(current, parentId),
                blockers,
                !Boolean.TRUE.equals(read.blockedBy().pageInfo().hasNextPage())
                        && ItemsBoardReader.unseen(read.blockedBy()) == 0,
                current.items().keySet(),
                blocked);
    }

    /**
     * An issue's board id by its node id, its tracker reference when the board offers it as made
     * outside the project, or else its node id, which names no item of the board.
     */
    private static String named(final Snapshot current, final String nodeId) {
        for (final Map.Entry<String, ItemView> entry : current.items().entrySet()) {
            if (entry.getValue().issueId().equals(nodeId)) {
                return entry.getKey();
            }
        }
        for (final Snapshot.Unlisted listed : current.unlisted()) {
            if (listed.nodeId().equals(nodeId)) {
                return listed.repository() + "#" + listed.number();
            }
        }
        return nodeId;
    }

    /** The issue a repository's list gave that is no item of the project, or null. */
    private static Snapshot.@Nullable Unlisted unlisted(
            final Snapshot current, final String repository, final int number) {
        for (final Snapshot.Unlisted listed : current.unlisted()) {
            if (listed.repository().equals(repository)
                    && listed.number() == number
                    && itemOf(current, listed.nodeId()) == null) {
                return listed;
            }
        }
        return null;
    }

    /** The project's item of an issue by its node id, or null. */
    private static @Nullable ItemView itemOf(final Snapshot current, final String issueId) {
        for (final ItemView item : current.items().values()) {
            if (item.issueId().equals(issueId)) {
                return item;
            }
        }
        return null;
    }

    /** An item's tracker reference. */
    private static String reference(final ItemView item) {
        return item.repository() + "#" + item.number();
    }

    /**
     * The end of a refusal for an add the board would show only as a warned issue: what it would
     * then show, naming the warning.
     */
    private static String warned(final String warning) {
        return " so the board would show the issue only as a warned issue no work starts on ("
                + warning
                + ").";
    }

    /**
     * Refuses an issue the board would show only as a warned issue for what blocks it: a story, or
     * an item the board does not place, as one archived, listed apart outside the workflow or left
     * out. A blocker that is no item leaves the issue waiting on it, so it is taken.
     */
    private static void checkBlockers(
            final Snapshot current, final String issue, final GitHubGraphQl.IssueRefs blockers) {
        if (Boolean.TRUE.equals(blockers.pageInfo().hasNextPage())) {
            throw new StoreException.NotSavable(
                    issue, "It is blocked by more issues than one read names.");
        }
        for (final GitHubGraphQl.IssueRef blocker : blockers.nodes()) {
            final ItemView item = itemOf(current, blocker.id());
            if (item == null) {
                continue;
            }
            if (IssueMapping.isStory(item)) {
                throw new StoreException.NotSavable(
                        issue, "It is blocked by a story," + warned(Warning.BLOCKED_BY_STORY));
            }
            if (current.board().issue(reference(item)).isEmpty()) {
                throw new StoreException.NotSavable(
                        issue,
                        "Its blocker "
                                + reference(item)
                                + " is not on the board, as one archived, listed apart outside the"
                                + " workflow or left out,"
                                + warned(Warning.DEPENDS_ON_UNPLACED)
                                + " Repair the blocker first.");
            }
        }
    }

    /**
     * Refuses a story that blocks an item of the project: the board shows an issue blocked by a
     * story only as a warned issue, so the add would turn that issue into one.
     */
    private static void checkBlocksNoIssue(
            final Snapshot current, final String issue, final String nodeId) {
        for (final ItemView item : current.items().values()) {
            if (item.blockedByIds().contains(nodeId)) {
                throw new StoreException.NotSavable(
                        issue,
                        "It blocks "
                                + reference(item)
                                + ", and once a story blocks it, the board would show that issue"
                                + " only as a warned issue no work starts on ("
                                + Warning.BLOCKED_BY_STORY
                                + ").");
            }
        }
    }

    /**
     * Refuses an issue the board would show only as a warned issue for its parent: one under an
     * issue that is no item of the project, under a story or issue the board does not place, under
     * a sub-issue, or an issue under an issue of another repository.
     */
    private static void checkParent(
            final Snapshot current,
            final String issue,
            final String repository,
            final boolean story,
            final @Nullable String parentId) {
        if (parentId == null) {
            return;
        }
        final ItemView parent = itemOf(current, parentId);
        if (parent == null) {
            String named = "its parent";
            for (final Snapshot.Unlisted listed : current.unlisted()) {
                if (listed.nodeId().equals(parentId)) {
                    named = "its parent " + listed.repository() + "#" + listed.number();
                }
            }
            throw new StoreException.NotSavable(
                    issue,
                    "Add "
                            + named
                            + " to the project first; it is no item of it,"
                            + warned(Warning.PARENT_OUTSIDE_PROJECT));
        }
        final String named = reference(parent);
        final boolean placed =
                IssueMapping.isStory(parent)
                        ? current.board().story(named).isPresent()
                        : current.board().issue(named).isPresent();
        if (!placed) {
            throw new StoreException.NotSavable(
                    issue,
                    "Its parent "
                            + named
                            + " is not on the board, as one archived, listed apart outside the"
                            + " workflow or left out,"
                            + warned(Warning.DEPENDS_ON_UNPLACED)
                            + " Repair the parent first.");
        }
        if (!IssueMapping.isStory(parent)
                && current.board().issue(named).orElseThrow().parent() != null) {
            throw new StoreException.NotSavable(
                    issue,
                    "Its parent "
                            + named
                            + " is a sub-issue itself,"
                            + warned(Warning.SUB_ISSUE_OF_SUB_ISSUE));
        }
        if (!story && !IssueMapping.isStory(parent) && !parent.repository().equals(repository)) {
            throw new StoreException.NotSavable(
                    issue,
                    "It stands under an issue of another repository,"
                            + warned(Warning.PARENT_IN_OTHER_REPOSITORY));
        }
    }

    /**
     * Makes the story of the issue type Story, as an idea's story is made, its body carrying the
     * request's marker, then hangs each issue under it in the story's order; the issues keep their
     * own fields. Before the story is made, every issue is refused that the board lacks, that is
     * closed, or that hangs under another parent on GitHub, and every one is read again and checked
     * unchanged. A creation cut off after the story was made is finished by sending it again
     * against the board read since: the story carrying the marker is taken, never made twice, and
     * an issue it holds is not hung again.
     */
    @Override
    public IdeaIds createStoryFromIssues(
            final Snapshot current, final Revision revision, final StoryFromIssues story) {
        return createStoryFromIssues(current, Against.of(revision), story);
    }

    @Override
    public IdeaIds createStoryFromIssues(
            final Snapshot current, final Basis basis, final StoryFromIssues story) {
        return createStoryFromIssues(current, Against.of(basis), story);
    }

    private IdeaIds createStoryFromIssues(
            final Snapshot current, final Against against, final StoryFromIssues story) {
        fresh(current, against);
        final Plan plan = new Plan(current, against);
        final List<NewItems.Over> existing = new ArrayList<>();
        final Workflow workflow = current.config().workflow();
        for (final String id : story.existing()) {
            final ItemView item = issueItem(current, id);
            final Issue issue =
                    current.board().issue(id).orElseThrow(() -> new StoreException.NoSuchIssue(id));
            if (!item.open() || workflow.closed().contains(issue.state())) {
                throw new StoreException.NotSavable(
                        id, "the issue " + id + " is closed; a new story takes open issues only");
            }
            if (!workflow.states().contains(issue.state())) {
                throw new StoreException.NotSavable(
                        id,
                        "the issue "
                                + id
                                + " stands outside the workflow; a new story takes issues of the"
                                + " workflow only");
            }
            plan.read(id, item);
            final @Nullable String holder = holderOf(current, id, "");
            if (holder != null) {
                // The issue leaves that story in the same call, which changes that story too.
                plan.read(holder, storyItem(current, holder));
            } else if (alsoNeedsHolder(current, id, "") instanceof final String also) {
                throw alsoNeedsRefused("", id, also);
            }
            existing.add(new NewItems.Over(id, item));
        }
        final NewItems adding = new NewItems(github, refusals, clock, current, this::paceOf);
        final NewItems.Planned planned =
                adding.story(
                        new NewIdea(
                                story.title(),
                                story.gain(),
                                story.test(),
                                story.priority(),
                                List.of()),
                        story.marker());
        final String token = tokens.token(current.config().forge());
        adding.writeOver(
                token,
                planned,
                existing,
                taken -> {
                    if (taken != null) {
                        // A story an earlier try made is read again too, so nothing a person hung
                        // under it since the board was read is missed.
                        plan.read(plan.idOf(taken), taken);
                    }
                    return plan.readUnchanged(token);
                });
        return new IdeaIds(planned.reference(), story.existing());
    }

    @Override
    public void saveResult(
            final Snapshot current, final StageResult result, final @Nullable StageEntry stage) {
        final Workflow workflow = current.config().workflow();
        final Plan plan = new Plan(current, Against.NONE);
        for (final StageResult.Verdict verdict : result.verdicts()) {
            // A readiness check moves the issue alone and keeps why it is not ready.
            final String id = verdict.id();
            final ItemView item = issueItem(current, id);
            final Issue issue =
                    current.board().issue(id).orElseThrow(() -> new StoreException.NoSuchIssue(id));
            if (!issue.state().equals(verdict.from())) {
                throw new StoreException.NotSavable(
                        id,
                        "it stands in " + issue.state() + ", not in the state the stage completes");
            }
            if (!workflow.states().contains(verdict.to())
                    || workflow.closed().contains(verdict.to())) {
                throw new StoreException.NotSavable(
                        id, "a result moves it to an open state of the workflow only");
            }
            plan.state(id, item, verdict.to(), false);
            final String reason = verdict.reason();
            if (reason != null) {
                plan.notReady(id, item, new Writes.Reason(verdict.to(), reason));
            }
        }
        for (final StageResult.ForIssue given : result.issues()) {
            final String id = given.id();
            final ItemView item = issueItem(current, id);
            final Issue issue =
                    current.board().issue(id).orElseThrow(() -> new StoreException.NoSuchIssue(id));
            if (!issue.state().equals(given.from())) {
                throw new StoreException.NotSavable(
                        id,
                        "it stands in " + issue.state() + ", not in the state the stage completes");
            }
            if (!workflow.states().contains(given.to()) || workflow.closed().contains(given.to())) {
                throw new StoreException.NotSavable(
                        id, "a result moves it to an open state of the workflow only");
            }
            plan.state(id, item, given.to(), false);
            plan.option(id, item, FieldNames.SIZE, given.size());
            final Integer minutes = given.estimateMinutes();
            if (minutes != null) {
                plan.number(id, item, FieldNames.ESTIMATE, minutes);
            }
            @Nullable String body;
            try {
                body = BodySections.read(item.body()).withResult(result.kind(), given).text();
            } catch (final BodySections.Ambiguous e) {
                // Never written over a guess; the board names the body for a person to repair.
                body = null;
            } catch (final IllegalArgumentException e) {
                throw new StoreException.NotSavable(
                        id, "its body cannot hold the result: " + e.getMessage());
            }
            if (body != null && !body.equals(item.body())) {
                plan.body(id, item, body);
            }
        }
        final String token = tokens.token(current.config().forge());
        if (stage != null && result.ids().size() == 1) {
            final String id = result.ids().getFirst();
            plan.stage(id, issueItem(current, id), stage);
        }
        plan.write(token);
    }

    @Override
    public boolean setFields(
            final Snapshot current,
            final Revision revision,
            final String issue,
            final Fields fields) {
        return setFields(current, Against.of(revision), issue, fields, ReadBefore.none(current));
    }

    @Override
    public boolean setFields(
            final Snapshot current, final Basis basis, final String issue, final Fields fields) {
        return setFields(current, Against.of(basis), issue, fields, ReadBefore.none(current));
    }

    @Override
    public boolean setFields(
            final Snapshot current,
            final Basis basis,
            final String issue,
            final Fields fields,
            final ReadBefore read) {
        return setFields(current, Against.of(basis), issue, fields, read);
    }

    private boolean setFields(
            final Snapshot current,
            final Against against,
            final String issue,
            final Fields fields,
            final ReadBefore read) {
        fresh(current, against);
        final ItemView item = issueItem(current, issue);
        final Plan plan = new Plan(current, against);
        plan.readBefore = read;
        for (final Fields.Field field : fields.named()) {
            switch (field) {
                case SIZE -> plan.optionOrClear(issue, item, FieldNames.SIZE, fields.size());
                case ESTIMATE ->
                        plan.numberOrClear(
                                issue, item, FieldNames.ESTIMATE, fields.estimateMinutes());
                case PRIORITY -> plan.priority(issue, item, fields.priority());
                case RANK -> plan.numberOrClear(issue, item, FieldNames.RANK, fields.rank());
            }
        }
        if (plan.empty()) {
            return false;
        }
        plan.write(tokens.token(current.config().forge()));
        return true;
    }

    /**
     * Sets a story's sub-issues to the list: takes out those it no longer names, makes the new ones
     * its sub-issues, then orders them as the list does. An issue the story holds only under {@code
     * Also needs} in its body keeps its place after the sub-issues and is refused taken out, since
     * this write does not change the body.
     */
    @Override
    public boolean setStoryIssues(
            final Snapshot current,
            final Revision revision,
            final String story,
            final List<String> issues) {
        return setStoryIssues(
                current, Against.of(revision), story, issues, ReadBefore.none(current));
    }

    @Override
    public boolean setStoryIssues(
            final Snapshot current,
            final Basis basis,
            final String story,
            final List<String> issues) {
        return setStoryIssues(current, Against.of(basis), story, issues, ReadBefore.none(current));
    }

    @Override
    public boolean setStoryIssues(
            final Snapshot current,
            final Basis basis,
            final String story,
            final List<String> issues,
            final ReadBefore read) {
        return setStoryIssues(current, Against.of(basis), story, issues, read);
    }

    private boolean setStoryIssues(
            final Snapshot current,
            final Against against,
            final String story,
            final List<String> issues,
            final ReadBefore read) {
        fresh(current, against);
        final ItemView parent = storyItem(current, story);
        final Story found =
                current.board()
                        .story(story)
                        .orElseThrow(() -> new StoreException.NoSuchStory(story));
        final Map<String, String> idOf = new LinkedHashMap<>();
        current.items().forEach((id, view) -> idOf.put(view.issueId(), id));
        final List<String> subs = new ArrayList<>();
        for (final String node : parent.subIssueIds()) {
            final String id = idOf.get(node);
            if (id != null && found.issues().contains(id)) {
                subs.add(id);
            }
        }
        final Plan plan = new Plan(current, against);
        plan.readBefore = read;
        final List<String> order = new ArrayList<>();
        for (final String id : subs) {
            if (issues.contains(id)) {
                order.add(id);
            } else {
                plan.link(Link.Kind.REMOVE_SUB, story, parent, issueItem(current, id));
            }
        }
        for (final String id : found.issues()) {
            if (!subs.contains(id) && !issues.contains(id)) {
                throw new StoreException.NotSavable(
                        story,
                        "the issue "
                                + id
                                + " stands under Also needs in the story's body, which this"
                                + " write does not change");
            }
        }
        final List<String> also = found.issues().stream().filter(id -> !subs.contains(id)).toList();
        if (!issues.subList(issues.size() - also.size(), issues.size()).equals(also)) {
            // GitHub orders sub-issues only; the board puts the body's issues after them.
            throw new StoreException.NotSavable(
                    story,
                    "the issues under Also needs in the story's body stand after its sub-issues,"
                            + " in their order, which this write does not change");
        }
        for (final String id : issues) {
            if (found.issues().contains(id)) {
                continue;
            }
            final ItemView child = issueItem(current, id);
            final @Nullable String holder = holderOf(current, id, story);
            if (holder != null) {
                // Taken from the story that holds it in the same call, which changes that story
                // too.
                plan.read(holder, storyItem(current, holder));
                plan.link(Link.Kind.MOVE_SUB, story, parent, child);
            } else if (alsoNeedsHolder(current, id, story) instanceof final String lister) {
                throw alsoNeedsRefused(story, id, lister);
            } else if (child.parentIssueId() != null) {
                throw new StoreException.NotSavable(
                        story, "the issue " + id + " has a parent on GitHub already", "", id);
            } else {
                plan.link(Link.Kind.ADD_SUB, story, parent, child);
            }
            order.add(id);
        }
        final List<String> wanted = issues.stream().filter(id -> order.contains(id)).toList();
        for (int at = 0; at < wanted.size(); at++) {
            final String id = wanted.get(at);
            if (order.get(at).equals(id)) {
                continue;
            }
            order.remove(id);
            final ItemView sibling = issueItem(current, order.get(at));
            order.add(at, id);
            final ItemView child = issueItem(current, id);
            if (at == 0) {
                plan.order(story, parent, child, null, sibling);
            } else {
                plan.order(story, parent, child, issueItem(current, wanted.get(at - 1)), null);
            }
        }
        if (plan.empty()) {
            return false;
        }
        plan.write(tokens.token(current.config().forge()));
        return true;
    }

    @Override
    public boolean setBlockedBy(
            final Snapshot current,
            final Revision revision,
            final String issue,
            final List<String> blockedBy) {
        return setBlockedBy(
                current, Against.of(revision), issue, blockedBy, ReadBefore.none(current));
    }

    /**
     * Sets the blockers as the revision form does; the blockers are only read, for their ids, and
     * are no targets, so a change to one of them does not refuse the write.
     */
    @Override
    public boolean setBlockedBy(
            final Snapshot current,
            final Basis basis,
            final String issue,
            final List<String> blockedBy) {
        return setBlockedBy(current, Against.of(basis), issue, blockedBy, ReadBefore.none(current));
    }

    @Override
    public boolean setBlockedBy(
            final Snapshot current,
            final Basis basis,
            final String issue,
            final List<String> blockedBy,
            final ReadBefore read) {
        return setBlockedBy(current, Against.of(basis), issue, blockedBy, read);
    }

    @Override
    public boolean setBlockedBy(
            final Snapshot current, final Basis basis, final Map<String, List<String>> blockedBy) {
        return setBlockedBy(current, Against.of(basis), blockedBy, ReadBefore.none(current));
    }

    private boolean setBlockedBy(
            final Snapshot current,
            final Against against,
            final String issue,
            final List<String> blockedBy,
            final ReadBefore read) {
        return setBlockedBy(current, against, Map.of(issue, blockedBy), read);
    }

    private boolean setBlockedBy(
            final Snapshot current,
            final Against against,
            final Map<String, List<String>> blockers,
            final ReadBefore read) {
        fresh(current, against);
        final Plan plan = new Plan(current, against);
        plan.readBefore = read;
        blockers.forEach((issue, blockedBy) -> blockers(current, plan, issue, blockedBy));
        if (plan.empty()) {
            return false;
        }
        plan.write(tokens.token(current.config().forge()));
        return true;
    }

    private static void blockers(
            final Snapshot current,
            final Plan plan,
            final String issue,
            final List<String> blockedBy) {
        final ItemView item = issueItem(current, issue);
        final Issue found =
                current.board()
                        .issue(issue)
                        .orElseThrow(() -> new StoreException.NoSuchIssue(issue));
        for (final String id : found.blockedBy()) {
            if (!blockedBy.contains(id)) {
                plan.link(Link.Kind.REMOVE_BLOCKER, issue, item, issueItem(current, id));
            }
        }
        for (final String id : blockedBy) {
            if (!found.blockedBy().contains(id)) {
                plan.link(Link.Kind.ADD_BLOCKER, issue, item, issueItem(current, id));
            }
        }
    }

    /**
     * Sets an item's title and named parts: the new body is built from the body the board read,
     * which the write's check confirms GitHub still holds, so every byte outside the parts named
     * stays; title and body go in one update.
     */
    @Override
    public boolean setText(
            final Snapshot current, final Revision revision, final String id, final TextEdit edit) {
        return setText(current, Against.of(revision), id, edit);
    }

    @Override
    public boolean setText(
            final Snapshot current, final Basis basis, final String id, final TextEdit edit) {
        return setText(current, Against.of(basis), id, edit);
    }

    private boolean setText(
            final Snapshot current, final Against against, final String id, final TextEdit edit) {
        fresh(current, against);
        final ItemView item =
                edit.kind() == TextEdit.Kind.STORY
                        ? storyItem(current, id)
                        : issueItem(current, id);
        final String body = BodySections.edited(id, item.body(), edit);
        final String title = edit.title();
        final boolean retitled = title != null && !title.equals(item.title());
        final boolean rewritten = !body.equals(item.body());
        final List<String> topic = edit.labels();
        final boolean relabelled =
                topic != null && !TopicLabels.topicOf(item.labels()).equals(topic);
        if (!retitled && !rewritten && !relabelled) {
            return false;
        }
        final Plan plan = new Plan(current, against);
        plan.text(
                id,
                item,
                retitled ? title : null,
                rewritten ? body : null,
                relabelled ? topic : null);
        plan.write(tokens.token(current.config().forge()));
        return true;
    }

    @Override
    public void comment(final Snapshot current, final String issue, final String text) {
        commented(current, issue, issueItem(current, issue), text);
    }

    @Override
    public void record(final Snapshot current, final String item, final String text) {
        final ItemView view = current.items().get(item);
        if (view == null) {
            throw new StoreException.NoSuchIssue(item);
        }
        commented(current, item, view, text);
    }

    /** Writes a comment on the item's issue on GitHub, refused as every call of a save is. */
    private void commented(
            final Snapshot current, final String issue, final ItemView item, final String text) {
        final String token = tokens.token(current.config().forge());
        try {
            github.createIssueComment(
                    token,
                    current.config().project().owner(),
                    item.repository(),
                    item.number(),
                    text);
        } catch (final RuntimeException e) {
            throw new Plan(current, Against.NONE)
                    .refusedCall(e, issue, item.repository(), Set.of(), token);
        }
    }

    /**
     * Refuses a write planned on another board than the store holds, before any call; a write
     * checked by its targets' versions is not refused for a board that moved elsewhere.
     */
    private static void fresh(final Snapshot current, final Against against) {
        final Revision revision = against.revision();
        if (revision != null && !current.board().revision().equals(revision)) {
            throw new StoreException.StaleRevision(current.board().revision().value());
        }
    }

    /**
     * What a write is checked against: the board's revision the caller read, or the versions the
     * caller saw of its targets; neither for a write that takes the items as they stand, such as a
     * stage's result.
     *
     * @param revision the revision, or null
     * @param basis the versions, or null
     */
    private record Against(@Nullable Revision revision, @Nullable Basis basis) {

        /** A write checked against neither: each item it reads is compared with the board. */
        static final Against NONE = new Against(null, null);

        static Against of(final Revision revision) {
            return new Against(revision, null);
        }

        static Against of(final Basis basis) {
            return new Against(null, basis);
        }
    }

    /** The item of an issue on the board, or the refusal that it has none. */
    private static ItemView issueItem(final Snapshot current, final String id) {
        final ItemView item = current.items().get(id);
        if (item == null || current.board().issue(id).isEmpty()) {
            throw new StoreException.NoSuchIssue(id);
        }
        return item;
    }

    /** The item of a story on the board, or the refusal that it has none. */
    /**
     * The other story of the board whose sub-issue on GitHub an issue is, or null when it is no
     * story's or the given story's own.
     */
    private static @Nullable String holderOf(
            final Snapshot current, final String issue, final String story) {
        final String parent = issueItem(current, issue).parentIssueId();
        if (parent == null) {
            return null;
        }
        for (final Story other : current.board().stories()) {
            final @Nullable ItemView item = current.items().get(other.id());
            if (!other.id().equals(story)
                    && other.issues().contains(issue)
                    && item != null
                    && parent.equals(item.issueId())) {
                return other.id();
            }
        }
        return null;
    }

    /**
     * The other story of the board that lists an issue, which no parent link of it ties to that
     * story, so only its {@code Also needs} body section holds it; null when there is none.
     */
    static @Nullable String alsoNeedsHolder(
            final Snapshot current, final String issue, final String story) {
        for (final Story other : current.board().stories()) {
            if (!other.id().equals(story) && other.issues().contains(issue)) {
                return other.id();
            }
        }
        return null;
    }

    /** The refusal of an issue another story's Also needs holds, which no write here changes. */
    static StoreException.NotSavable alsoNeedsRefused(
            final String story, final String issue, final String holder) {
        return new StoreException.NotSavable(
                story,
                "the issue "
                        + issue
                        + " stands under Also needs in the body of "
                        + holder
                        + ", which this write does not change",
                "",
                issue);
    }

    private static ItemView storyItem(final Snapshot current, final String id) {
        final ItemView item = current.items().get(id);
        if (item == null || current.board().story(id).isEmpty()) {
            throw new StoreException.NoSuchStory(id);
        }
        return item;
    }

    /** What one write sets, by item, and the calls it makes once every part is checked. */
    /**
     * Cuts the comments into requests of at most {@code most}, keeping each item's comments in one
     * request in their order, so its closing comment goes before its readiness comment.
     *
     * @param byItem the comments of each item, in their order
     * @param most the most comments one request carries
     * @param <N> a comment
     * @return the requests, in order
     */
    static <N> List<List<N>> chunked(final Map<String, List<N>> byItem, final int most) {
        final List<List<N>> chunks = new ArrayList<>();
        List<N> chunk = new ArrayList<>();
        for (final List<N> each : byItem.values()) {
            if (!chunk.isEmpty() && chunk.size() + each.size() > most) {
                chunks.add(chunk);
                chunk = new ArrayList<>();
            }
            chunk.addAll(each);
        }
        if (!chunk.isEmpty()) {
            chunks.add(chunk);
        }
        return chunks;
    }

    private final class Plan {

        private final Snapshot current;

        private final Against against;

        /** The items written or read, by their Porelo id, in the order first named. */
        private final Map<String, ItemView> items = new LinkedHashMap<>();

        /**
         * The items whose own stored state the write changes, its targets; an item only read for
         * its ids, such as a blocker linked or a sibling a sub-issue is ordered by, is none.
         */
        private final Set<String> targets = new LinkedHashSet<>();

        /** The field values, one per item and field, the last named winning. */
        private final Map<String, Value> values = new LinkedHashMap<>();

        private final Map<String, String> priorities = new LinkedHashMap<>();

        private final Map<String, List<IssuesUpdateRequestIssueFieldValuesInner>> issueFields =
                new LinkedHashMap<>();

        private final Map<String, ProjectWrites.Opening> openings = new LinkedHashMap<>();

        private final Map<String, String> bodies = new LinkedHashMap<>();

        private final Map<String, String> titles = new LinkedHashMap<>();

        /** The topic labels each item is to carry, its other labels kept as GitHub holds them. */
        private final Map<String, List<String>> topics = new LinkedHashMap<>();

        /** The items whose labels GitHub answered without the topic labels sent. */
        private final List<StoreException.LabelsNotKept> notKept = new ArrayList<>();

        private @Nullable Stage stage;

        /**
         * Why a stage's figure cannot be added to a field, by the field's name; raised only where
         * the save would write that field.
         */
        private final Map<String, StoreException.NotSavable> stageRefused = new LinkedHashMap<>();

        /** The reasons to keep as comments, by item, after every other change but the stage. */
        private final Map<String, Writes.Reason> closings = new LinkedHashMap<>();

        /**
         * Why a readiness check found each item not ready, kept as a comment after the closings.
         */
        private final Map<String, Writes.Reason> notReady = new LinkedHashMap<>();

        /** The links to change, in their order, after every field value. */
        private final List<Link> links = new ArrayList<>();

        /** What GitHub held of each item right before the write, by the issue's node id. */
        private final Map<String, GitHubGraphQl.BoardIssue> reads = new LinkedHashMap<>();

        /** The pace of the project's writes this save takes its turns in, given when it writes. */
        private WritePace pace =
                new WritePace(InstantSource.system(), Thread::sleep, "", LimitFactors.DEFAULT);

        /** What the save read already before its first write, judged without a read again. */
        private ReadBefore readBefore;

        /** Whether a part of the write failed or the save was interrupted, so no call starts. */
        private final AtomicBoolean halted = new AtomicBoolean();

        /**
         * The parts each item still owes the save's threads, by its Porelo id: a close or reopen, a
         * field value, a comment. An item still named here once every thread ended is not known to
         * be written, and a save partly saved names it.
         */
        private final Map<String, Integer> owed = new LinkedHashMap<>();

        Plan(final Snapshot current, final Against against) {
            this.current = current;
            this.against = against;
            this.readBefore = ReadBefore.none(current);
        }

        /**
         * Plans an item's move into a state: an issue's state is its {@code Status}, written unless
         * it holds that value already, with a close and its reason for a closed state. A closed
         * item is reopened by a move into an open state out of a closed state, out of one the
         * workflow lacks, or into the state it shows already; a move from one open state to another
         * leaves an issue GitHub has closed as it is, so a close made there is never undone unseen.
         * A story, whose issues give its state, is only closed or reopened, unless no issue is left
         * to give it: its open state is then its own {@code Status}.
         */
        void state(final String id, final ItemView item, final String state, final boolean story) {
            final Workflow workflow = current.config().workflow();
            if (!workflow.states().contains(state)) {
                throw new StoreException.NotSavable(id, "its state is none of the workflow");
            }
            final boolean closed = workflow.closed().contains(state);
            // The first closed state is done; any later one, such as Rejected, is not planned.
            final boolean notPlanned = closed && workflow.closed().indexOf(state) > 0;
            // The state the board shows it in, since a story and an issue without a Status hold
            // none: a closed story's is its closed state, such an issue's the workflow's first.
            final String from =
                    story
                            ? current.board().story(id).map(Story::state).orElse("")
                            : current.board().issue(id).map(Issue::state).orElse("");
            // A story's set Status would override its issues', so it gets one only when none is
            // left; its closed state is GitHub's close alone.
            if (!story || (!closed && current.board().noIssueLeft(id))) {
                if (state.equals(item.fields().get(FieldNames.STATUS))) {
                    // Held already: nothing to write, and an earlier move of the same write is
                    // dropped, so the same move sent again writes nothing.
                    values.remove(item.itemId() + "\n" + FieldNames.STATUS);
                } else {
                    option(id, item, FieldNames.STATUS, state);
                }
            }
            final boolean reopens = workflow.reopens(from, state);
            final boolean changes =
                    closed
                            ? item.open()
                                    || IssueMapping.rejecting(item.stateReason()) != notPlanned
                            : !item.open() && reopens;
            if (changes) {
                items.putIfAbsent(id, item);
                targets.add(id);
                openings.put(id, new ProjectWrites.Opening(!closed, notPlanned));
            } else {
                openings.remove(id);
            }
        }

        void option(final String id, final ItemView item, final String field, final String name) {
            final String fieldId = fieldId(id, field);
            final String optionId =
                    current.config().optionIds().getOrDefault(field, Map.of()).get(name);
            if (optionId == null) {
                throw new StoreException.NotSavable(
                        id, "the project's field " + field + " has no option " + name);
            }
            put(id, item, field, GitHubGraphQl.FieldValue.option(item.itemId(), fieldId, optionId));
        }

        void priority(final String id, final ItemView item, final @Nullable String priority) {
            final String option = IssuePriority.option(id, priority);
            if (!option.equals(item.fields().get(FieldNames.PRIORITY))) {
                items.putIfAbsent(id, item);
                targets.add(id);
                priorities.put(id, Objects.requireNonNull(priority));
            }
        }

        private void preparePriorities(final String token) {
            if (priorities.isEmpty()) {
                return;
            }
            final String owner = current.config().project().owner();
            final IssueField field =
                    PriorityField.field("", PriorityField.fields(github, current.config(), token));
            priorities.forEach(
                    (id, priority) -> {
                        final ItemView item = Objects.requireNonNull(items.get(id));
                        final var held =
                                github.issueFieldValues(
                                        token, owner, item.repository(), item.number());
                        if (!Objects.equals(
                                item.fields().get(FieldNames.PRIORITY), PriorityField.held(held))) {
                            throw new StoreException.StaleRevision(
                                    current.board().revision().value(), id);
                        }
                        final var values = PriorityField.update(id, field, held, priority);
                        if (values != null) {
                            issueFields.put(id, values);
                        }
                    });
        }

        void number(final String id, final ItemView item, final String field, final double n) {
            put(
                    id,
                    item,
                    field,
                    GitHubGraphQl.FieldValue.number(item.itemId(), fieldId(id, field), n));
        }

        void clear(final String id, final ItemView item, final String field) {
            put(id, item, field, GitHubGraphQl.FieldValue.clear(item.itemId(), fieldId(id, field)));
        }

        /** Sets an option, or clears the field for null; a value the item holds is left. */
        void optionOrClear(
                final String id,
                final ItemView item,
                final String field,
                final @Nullable String name) {
            final String held = item.fields().getOrDefault(field, "");
            if (name == null) {
                if (!held.isEmpty()) {
                    clear(id, item, field);
                }
            } else if (!name.equals(held)) {
                option(id, item, field, name);
            }
        }

        /** Sets a whole number, or clears the field for null; a value the item holds is left. */
        void numberOrClear(
                final String id,
                final ItemView item,
                final String field,
                final @Nullable Integer n) {
            final String held = item.fields().getOrDefault(field, "");
            if (n == null) {
                if (!held.isEmpty()) {
                    clear(id, item, field);
                }
            } else if (!Integer.toString(n).equals(held)) {
                number(id, item, field, n);
            }
        }

        /** Adds an item that is read before a write and checked unchanged, as a target. */
        void read(final String id, final ItemView item) {
            items.putIfAbsent(id, item);
            targets.add(id);
        }

        /**
         * Reads the items named and refuses, naming the first, when one differs from the board the
         * write was planned on; writes nothing.
         *
         * @param token the person's token
         * @return each item's issue id in REST, by its node id
         */
        Map<String, Long> readUnchanged(final String token) {
            try {
                unchanged(token);
                preparePriorities(token);
            } catch (final StoreException e) {
                throw e;
            } catch (final RuntimeException e) {
                throw refusals.refusal(current.config().own(), e, token);
            }
            final Map<String, Long> ids = new LinkedHashMap<>();
            reads.forEach((node, issue) -> ids.put(node, issue.databaseId()));
            return ids;
        }

        /** Adds a link to change; both items are read before the write and checked unchanged. */
        void link(final Link.Kind kind, final String id, final ItemView from, final ItemView to) {
            items.putIfAbsent(id, from);
            targets.add(id);
            final String toId = idOf(to);
            items.putIfAbsent(toId, to);
            if (kind == Link.Kind.ADD_SUB
                    || kind == Link.Kind.REMOVE_SUB
                    || kind == Link.Kind.MOVE_SUB) {
                // A sub-issue's parent changes with the link; a blocker's own state does not.
                targets.add(toId);
            }
            links.add(new Link(kind, id, from, to, null, null));
        }

        /** Moves a sub-issue right after one sibling or right before another. */
        void order(
                final String id,
                final ItemView parent,
                final ItemView child,
                final @Nullable ItemView after,
                final @Nullable ItemView before) {
            items.putIfAbsent(id, parent);
            targets.add(id);
            for (final ItemView each : java.util.Arrays.asList(child, after, before)) {
                if (each != null) {
                    items.putIfAbsent(idOf(each), each);
                }
            }
            links.add(new Link(Link.Kind.ORDER, id, parent, child, after, before));
        }

        /** Whether nothing is to be written. */
        boolean empty() {
            return values.isEmpty()
                    && priorities.isEmpty()
                    && openings.isEmpty()
                    && bodies.isEmpty()
                    && titles.isEmpty()
                    && topics.isEmpty()
                    && links.isEmpty()
                    && stage == null
                    && closings.isEmpty()
                    && notReady.isEmpty();
        }

        /** Keeps a reason with an item as a comment; the item is read and checked unchanged. */
        void closing(final String id, final ItemView item, final Writes.Reason reason) {
            try {
                ClosingComment.write(reason);
            } catch (final IllegalArgumentException e) {
                throw new StoreException.NotSavable(id, "its reason " + e.getMessage());
            }
            items.putIfAbsent(id, item);
            targets.add(id);
            closings.put(id, reason);
        }

        /**
         * Keeps why a readiness check found an item not ready as a comment of its own kind; the
         * item is read and checked unchanged.
         */
        void notReady(final String id, final ItemView item, final Writes.Reason reason) {
            try {
                ReadinessComment.write(reason);
            } catch (final IllegalArgumentException e) {
                throw new StoreException.NotSavable(id, "its reason " + e.getMessage());
            }
            items.putIfAbsent(id, item);
            targets.add(id);
            notReady.put(id, reason);
        }

        private String idOf(final ItemView item) {
            for (final Map.Entry<String, ItemView> entry : current.items().entrySet()) {
                if (entry.getValue().issueId().equals(item.issueId())) {
                    return entry.getKey();
                }
            }
            throw new IllegalStateException("An item of the snapshot has no id");
        }

        void body(final String id, final ItemView item, final String body) {
            items.putIfAbsent(id, item);
            targets.add(id);
            bodies.put(id, body);
        }

        /** Sets a title, a body, the topic labels or several of them, written in one update. */
        void text(
                final String id,
                final ItemView item,
                final @Nullable String title,
                final @Nullable String body,
                final @Nullable List<String> topic) {
            items.putIfAbsent(id, item);
            targets.add(id);
            if (title != null) {
                titles.put(id, title);
            }
            if (body != null) {
                bodies.put(id, body);
            }
            if (topic != null) {
                topics.put(id, topic);
            }
        }

        /**
         * Adds a stage: its comment, which names the number fields as they stand, and its figures
         * added to them; a field without a value counts as 0. A field the board reads as none, and
         * a sum past a field's bound, are held as refusals, never written over.
         */
        void stage(final String id, final ItemView item, final StageEntry entry) {
            final Map<String, Double> bases = new LinkedHashMap<>();
            if (StageComment.summed(entry)) {
                for (final String field : SUMMED) {
                    try {
                        bases.put(field, base(id, item, field));
                    } catch (final StoreException.NotSavable e) {
                        stageRefused.put(field, e);
                    }
                }
            }
            // With a field the board reads as none the comment is never written, so it needs no
            // base.
            final StageComment.Base base =
                    bases.size() == SUMMED.size()
                            ? new StageComment.Base(
                                    Objects.requireNonNull(bases.get(FieldNames.MINUTES)),
                                    Objects.requireNonNull(bases.get(FieldNames.VM_MINUTES)),
                                    Objects.requireNonNull(bases.get(FieldNames.TOKENS)),
                                    Objects.requireNonNull(bases.get(FieldNames.STAGES)))
                            : null;
            final String comment;
            try {
                comment = StageComment.write(entry, base);
            } catch (final IllegalArgumentException e) {
                throw new StoreException.NotSavable(
                        id, "its stage cannot be written as a comment: " + e.getMessage());
            }
            items.putIfAbsent(id, item);
            targets.add(id);
            added(id, item, bases, FieldNames.MINUTES, entry.minutes());
            added(id, item, bases, FieldNames.VM_MINUTES, entry.vmMinutes());
            added(id, item, bases, FieldNames.TOKENS, StageComment.newTokens(entry));
            added(id, item, bases, FieldNames.STAGES, 1);
            stage = new Stage(id, entry.key(), comment, Map.copyOf(bases));
        }

        /**
         * Adds a stage's figure to a field's base; a sum past the field's bound is held as a
         * refusal, never written.
         */
        private void added(
                final String id,
                final ItemView item,
                final Map<String, Double> bases,
                final String field,
                final double figure) {
            final Double base = bases.get(field);
            if (base == null) {
                return;
            }
            final double sum = base + figure;
            if (IssueMapping.inBounds(field, sum)) {
                number(id, item, field, sum);
            } else {
                stageRefused.put(
                        field,
                        new StoreException.NotSavable(
                                id,
                                "its field " + field + " would pass its bound with this stage"));
            }
        }

        private double base(final String id, final ItemView item, final String field) {
            final String given = item.fields().getOrDefault(field, "").strip();
            if (given.isEmpty()) {
                return 0;
            }
            // A value the board reads as none is never added to nor written over: fail closed.
            final Double value = IssueMapping.bounded(field, given);
            if (value == null) {
                throw new StoreException.NotSavable(
                        id, "its field " + field + " holds no number in range");
            }
            return value;
        }

        private String fieldId(final String id, final String field) {
            final String fieldId = current.config().fieldIds().get(field);
            if (fieldId == null) {
                throw new StoreException.NotSavable(id, "the project has no field " + field);
            }
            return fieldId;
        }

        private void put(
                final String id,
                final ItemView item,
                final String field,
                final GitHubGraphQl.FieldValue value) {
            items.putIfAbsent(id, item);
            targets.add(id);
            values.put(item.itemId() + "\n" + field, new Value(id, item, value));
        }

        /**
         * Checks that no item changed since the board was read, then makes every call: bodies
         * first, the stage's comment next, then the closes and reopens in chunks side by side, each
         * chunk's field values right after it, then the links, then the comments keeping reasons in
         * chunks side by side. A body or a stage comment GitHub refuses leaves the state and the
         * sums unwritten, so the result can be handed in again; a stage comment that stands names
         * the fields its figures were added to, so a result handed in again adds only to a field
         * that still stands there; and a reason is kept only with an item closed.
         */
        void write(final String token) {
            pace = paceOf(token);
            final String own = current.config().own();
            if (current.config().projectId().isBlank()) {
                throw new StoreException.Unreadable(own, "the GitHub project's id was not read");
            }
            final Set<String> written = Collections.synchronizedSet(new LinkedHashSet<>());
            final @Nullable Stage planned = stage;
            // The comments may take many calls, so they are read before the check, never between
            // the check and the write; a save that read its targets before it came here read
            // its reasons' comments before them.
            final StageComment.@Nullable Stage found =
                    planned == null ? null : stageWritten(token, planned);
            final @Nullable Stage toComment = planned == null || found != null ? null : planned;
            if (planned != null) {
                refuseStage(planned, found);
            }
            // A reason kept by an earlier try of the same move is not written twice.
            final Map<String, Writes.Reason> unread = new LinkedHashMap<>();
            closings.forEach(
                    (id, reason) -> {
                        if (!readBefore.reasons().containsKey(id)) {
                            unread.put(id, reason);
                        }
                    });
            final Set<String> closed = standing(token, unread, ClosingComment::keeps);
            // An item's closing comment and its readiness comment go in one request, in this order.
            final Map<String, List<Note>> notes = new LinkedHashMap<>();
            closings.forEach(
                    (id, reason) -> {
                        final @Nullable Boolean before = readBefore.reasons().get(id);
                        if (!(before != null ? before : closed.contains(id))) {
                            notes.computeIfAbsent(id, key -> new ArrayList<>())
                                    .add(
                                            note(
                                                    id,
                                                    ClosingComment.write(reason),
                                                    body -> ClosingComment.keeps(body, reason)));
                        }
                    });
            // Nor why an issue is not ready, kept by an earlier try of the same save.
            final Set<String> told = standing(token, notReady, ReadinessComment::keeps);
            notReady.forEach(
                    (id, reason) -> {
                        if (!told.contains(id)) {
                            notes.computeIfAbsent(id, key -> new ArrayList<>())
                                    .add(
                                            note(
                                                    id,
                                                    ReadinessComment.write(reason),
                                                    body -> ReadinessComment.keeps(body, reason)));
                        }
                    });
            try {
                unchanged(token);
                preparePriorities(token);
            } catch (final StoreException e) {
                throw e;
            } catch (final RuntimeException e) {
                throw refusals.refusal(own, e, token);
            }
            final Map<String, List<String>> labels = labels();
            final List<String> updated = new ArrayList<>();
            for (final Map.Entry<String, ItemView> entry : items.entrySet()) {
                final String id = entry.getKey();
                if (titles.get(id) != null
                        || bodies.get(id) != null
                        || issueFields.containsKey(id)
                        || labels.containsKey(id)) {
                    updated.add(id);
                }
            }
            final List<Value> all = new ArrayList<>(values.values());
            if (planned != null && found != null) {
                // The stage stands already: a field its figures were added to is left as it is.
                all.removeIf(
                        value ->
                                value.id().equals(planned.id())
                                        && added(value.value().fieldId(), planned, found));
            }
            // Every part is owed before the first write, so a save cut off anywhere names what of
            // it is not known to be written.
            updated.forEach(this::owe);
            if (toComment != null) {
                owe(toComment.id());
            }
            for (final String id : items.keySet()) {
                if (openings.containsKey(id)) {
                    owe(id);
                }
            }
            all.forEach(value -> owe(value.id()));
            links.forEach(link -> owe(link.id()));
            notes.values().forEach(each -> each.forEach(note -> owe(note.id())));
            try {
                for (final String id : updated) {
                    update(
                            token,
                            id,
                            Objects.requireNonNull(items.get(id)),
                            titles.get(id),
                            bodies.get(id),
                            labels.get(id),
                            written);
                    paid(id);
                }
                if (toComment != null) {
                    // Before the figures, so they are never added without the base they were
                    // added to.
                    final ItemView item = Objects.requireNonNull(items.get(toComment.id()));
                    try {
                        github.createIssueComment(
                                token,
                                current.config().project().owner(),
                                item.repository(),
                                item.number(),
                                toComment.comment());
                    } catch (final RuntimeException e) {
                        throw failed(e, item.repository(), written, token);
                    }
                    written.add(item.repository());
                    paid(toComment.id());
                }
                writeChanges(token, all, written);
                writeLinks(token, written);
                final List<Runnable> comments = new ArrayList<>();
                for (final List<Note> chunk : chunked(notes, GitHubGraphQl.MAX_COMMENTS)) {
                    comments.add(() -> comment(token, chunk, written));
                }
                together(comments, written);
            } catch (final StoreException.PartlySaved partly) {
                throw named(partly);
            }
            if (!notKept.isEmpty()) {
                // Everything else stands; the labels alone were left out.
                throw notKept.get(0);
            }
        }

        /**
         * Writes the closes, the reopens and every field value, in requests of {@code MAX_CLOSES}
         * closes or reopens and of {@code MOST_VALUES} values, at most {@link
         * FieldsBoardWriter#MOST_AT_ONCE} of them at once. An issue's {@code Status} is written
         * only after its own close or reopen, by the same thread right after that chunk: a close
         * cut off before it leaves the issue closed under its old Status, held and warned, never
         * open under a closed Status, which counts as done; a reopen cut off there leaves it open
         * under its closed Status, warned. The same move again writes the Status either way. The
         * field values of the issues with no close or reopen go in their order on one thread beside
         * the chunks. A refusal or a failure of any part starts no further call.
         */
        private void writeChanges(
                final String token, final List<Value> all, final Set<String> written) {
            final List<String> closes = new ArrayList<>();
            final List<String> reopens = new ArrayList<>();
            for (final String id : items.keySet()) {
                final ProjectWrites.Opening opening = openings.get(id);
                if (opening != null) {
                    (opening.open() ? reopens : closes).add(id);
                }
            }
            final Set<String> opened = new HashSet<>(closes);
            opened.addAll(reopens);
            final List<Value> first = new ArrayList<>();
            for (final Value value : all) {
                if (!opened.contains(value.id())) {
                    first.add(value);
                }
            }
            final List<Runnable> tasks = new ArrayList<>();
            if (!first.isEmpty()) {
                // In their order on one thread, beside the closes and reopens.
                tasks.add(() -> writeValues(token, first, written));
            }
            for (final List<String> ids : List.of(closes, reopens)) {
                for (int from = 0; from < ids.size(); from += GitHubGraphQl.MAX_CLOSES) {
                    final List<String> chunk =
                            ids.subList(
                                    from, Math.min(ids.size(), from + GitHubGraphQl.MAX_CLOSES));
                    final Set<String> own = new HashSet<>(chunk);
                    final List<Value> after =
                            all.stream().filter(value -> own.contains(value.id())).toList();
                    tasks.add(
                            () -> {
                                open(token, chunk, written);
                                writeValues(token, after, written);
                            });
                }
            }
            together(tasks, written);
        }

        /**
         * Runs the tasks on at most {@link FieldsBoardWriter#MOST_AT_ONCE} threads of the save's
         * own, each carrying what the save touched and the call's times, and returns once every
         * thread has ended, whatever became of them: a failure, an error or an interrupt of the
         * waiting save starts no task not yet begun, and the save waits for the calls in flight,
         * each bounded by the client's own time limit. The refusal is built once all have ended,
         * from what was written by then: the first failure is the cause, every later one suppressed
         * in it.
         */
        private void together(final List<Runnable> tasks, final Set<String> written) {
            if (tasks.isEmpty()) {
                return;
            }
            final java.util.Queue<Runnable> queue =
                    new java.util.concurrent.ConcurrentLinkedQueue<>(tasks);
            final List<Throwable> failures = Collections.synchronizedList(new ArrayList<>());
            final Runnable lane =
                    CallTimes.carrying(
                            github.carrying(
                                    () -> {
                                        for (Runnable task = queue.poll();
                                                task != null && !halted.get();
                                                task = queue.poll()) {
                                            try {
                                                task.run();
                                            } catch (final Throwable e) {
                                                halted.set(true);
                                                failures.add(e);
                                            }
                                        }
                                    }));
            final boolean interrupted =
                    lanes.run(Math.min(MOST_AT_ONCE, tasks.size()), lane, () -> halted.set(true));
            if (interrupted) {
                Thread.currentThread().interrupt();
                if (failures.isEmpty()) {
                    final String own = current.config().own();
                    failures.add(
                            new PartFailed(
                                    done ->
                                            done.isEmpty()
                                                    ? new IllegalStateException(
                                                            "The save was interrupted")
                                                    : new StoreException.PartlySaved(
                                                            own,
                                                            List.copyOf(done),
                                                            "The save was interrupted after a"
                                                                    + " part was written")));
                }
            }
            raise(failures, written);
        }

        /** Throws the first failure's refusal, every later one suppressed in it; none for none. */
        private void raise(final List<Throwable> failures, final Set<String> written) {
            if (failures.isEmpty()) {
                return;
            }
            final Throwable cause = settled(failures.get(0), written);
            for (final Throwable later : failures.subList(1, failures.size())) {
                final Throwable each = settled(later, written);
                if (each != cause) {
                    cause.addSuppressed(each);
                }
            }
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException(cause);
        }

        /**
         * The refusal of a save partly saved, naming every item not known to be written, from the
         * parts owed once the save's threads ended.
         */
        private StoreException.PartlySaved named(final StoreException.PartlySaved partly) {
            final List<String> left;
            synchronized (owed) {
                left = List.copyOf(owed.keySet());
            }
            if (left.isEmpty()) {
                return partly;
            }
            final StoreException.PartlySaved naming =
                    new StoreException.PartlySaved(
                            partly.subject(),
                            partly.pushed(),
                            partly.issues(),
                            partly.getMessage()
                                    + "; not known to be written: "
                                    + String.join(", ", left)
                                    + ".");
            partly.answer().ifPresent(naming::answered);
            return naming;
        }

        /** Counts a part an item owes the save's threads. */
        private void owe(final String id) {
            synchronized (owed) {
                owed.merge(id, 1, Integer::sum);
            }
        }

        /** Counts a part of an item as written. */
        private void paid(final String id) {
            synchronized (owed) {
                owed.computeIfPresent(id, (key, count) -> count > 1 ? count - 1 : null);
            }
        }

        /** A part's failure, its refusal built from what was written once every part ended. */
        private static Throwable settled(final Throwable failure, final Set<String> written) {
            if (failure instanceof PartFailed part) {
                final Set<String> done;
                synchronized (written) {
                    done = new LinkedHashSet<>(written);
                }
                return part.refusal().apply(done);
            }
            if (failure instanceof GitHubException unhandled) {
                return new IllegalStateException("A GitHub failure was not judged", unhandled);
            }
            return failure;
        }

        /**
         * Sends field values in mutations of at most {@code MOST_VALUES} each; a value GitHub
         * refused for its rate limit is sent again alone once the pace held every thread for the
         * wait GitHub asked for, and any other value it refused ends the save, judged once every
         * part has ended. A request that failed on GitHub's side or got no answer may have written
         * its first values: they are read back, and only those that do not stand are sent again,
         * after the pace's wait. One that never reached GitHub is sent again whole.
         */
        private void writeValues(
                final String token, final List<Value> all, final Set<String> written) {
            final String projectId = current.config().projectId();
            for (int from = 0; from < all.size(); from += MOST_VALUES) {
                List<Value> send = all.subList(from, Math.min(all.size(), from + MOST_VALUES));
                for (int round = 1; !send.isEmpty(); round++) {
                    if (halted.get()) {
                        return;
                    }
                    final List<Value> sent = send;
                    final Batch<String> batch;
                    try {
                        batch =
                                pace.limited(
                                        "the field values of " + sent.size() + " items",
                                        () ->
                                                github.setFieldValues(
                                                        token,
                                                        projectId,
                                                        sent.stream().map(Value::value).toList()));
                    } catch (final RuntimeException e) {
                        if (e instanceof GitHubException lost && passing(lost)) {
                            if (lost.delivery() != Delivery.NOT_SENT) {
                                send = notSet(token, sent, lost, written);
                            }
                            if (send.isEmpty()) {
                                break;
                            }
                            if (halted.get()) {
                                return;
                            }
                            if (paused(token, send, lost, round)) {
                                continue;
                            }
                        }
                        final String repository = send.get(0).item().repository();
                        throw new PartFailed(done -> failed(e, repository, done, token));
                    }
                    send =
                            unsaved(
                                    "a field value",
                                    sent,
                                    Value::id,
                                    Value::item,
                                    batch,
                                    written,
                                    token,
                                    round >= pace.tries(),
                                    false);
                }
            }
        }

        /**
         * Waits before values are sent again; false when they are not. A save stopped meanwhile is
         * partly saved, as some of its values may stand.
         */
        private boolean paused(
                final String token,
                final List<Value> send,
                final GitHubException failure,
                final int round) {
            try {
                return pace.pause(failure, round);
            } catch (final RuntimeException stopped) {
                throw unknown(failure, "the field values", ids(send), token);
            }
        }

        private static List<String> ids(final List<Value> values) {
            return values.stream().map(Value::id).distinct().toList();
        }

        /**
         * Reads back values whose request failed and answers those that do not stand, in their
         * order. Of those that stand, the ones the item did not hold before the save count as
         * written by it. When the read fails, whether they were written is unknown.
         */
        private List<Value> notSet(
                final String token,
                final List<Value> sent,
                final GitHubException failure,
                final Set<String> written) {
            final List<String> issues =
                    sent.stream().map(value -> value.item().issueId()).distinct().toList();
            final Map<String, GitHubGraphQl.IssueOnBoard> now = new LinkedHashMap<>();
            try {
                final GitHubGraphQl.IssueBoard read =
                        github.issueBoard(token, issues, current.config().projectId());
                for (int at = 0; at < issues.size(); at++) {
                    final GitHubGraphQl.@Nullable IssueOnBoard one =
                            at < read.issues().size() ? read.issues().get(at) : null;
                    if (one != null) {
                        now.put(issues.get(at), one);
                    }
                }
            } catch (final RuntimeException e) {
                throw unknown(failure, "the field values", ids(sent), token);
            }
            final List<Value> missing = new ArrayList<>();
            for (final Value value : sent) {
                final GitHubGraphQl.@Nullable IssueOnBoard item = now.get(value.item().issueId());
                if (item != null
                        && value.item().itemId().equals(item.itemId())
                        && stands(item, value.value())) {
                    if (!stoodBefore(value)) {
                        written.add(value.item().repository());
                    }
                    paid(value.id());
                } else {
                    missing.add(value);
                }
            }
            return missing;
        }

        /** Whether the item held a value as sent already as the save was planned. */
        private boolean stoodBefore(final Value value) {
            final GitHubGraphQl.FieldValue sent = value.value();
            for (final Map.Entry<String, String> field : current.config().fieldIds().entrySet()) {
                if (!field.getValue().equals(sent.fieldId())) {
                    continue;
                }
                final String name = field.getKey();
                final @Nullable String held = value.item().fields().get(name);
                if (held == null || held.isBlank()) {
                    return sent.clears();
                }
                final Double number = sent.number();
                if (number != null) {
                    try {
                        return number.equals(Double.valueOf(held));
                    } catch (final NumberFormatException e) {
                        return false;
                    }
                }
                return sent.optionId() != null
                        ? sent.optionId()
                                .equals(
                                        current.config()
                                                .optionIds()
                                                .getOrDefault(name, Map.of())
                                                .get(held))
                        : held.equals(sent.text());
            }
            return false;
        }

        /** Whether an item holds a value as sent; one past the page read is not known to. */
        private static boolean stands(
                final GitHubGraphQl.IssueOnBoard item, final GitHubGraphQl.FieldValue sent) {
            for (final GitHubGraphQl.ItemValue held : item.values()) {
                if (sent.fieldId().equals(held.fieldId())) {
                    return !sent.clears()
                            && Objects.equals(sent.optionId(), held.optionId())
                            && Objects.equals(sent.text(), held.text())
                            && Objects.equals(sent.number(), held.number());
                }
            }
            return sent.clears() && !Boolean.TRUE.equals(item.valuesPage().hasNextPage());
        }

        /**
         * Closes or reopens a chunk of issues in one request. When GitHub fails on its side or does
         * not answer, which it may after it applied a part, the issues are read back at once, as a
         * close or a reopen writes the same however often it is sent, and only those not applied
         * are sent again; a part GitHub refused for its rate limit is sent again once the pace held
         * every thread for the wait GitHub asked for. What is still not applied after {@link
         * WritePace#tries()} rounds ends the save as partly saved, naming the items.
         */
        private void open(final String token, final List<String> ids, final Set<String> written) {
            List<String> send = ids;
            for (int round = 1; !send.isEmpty(); round++) {
                if (halted.get()) {
                    return;
                }
                final List<String> sent = send;
                final Batch<String> batch;
                try {
                    batch = pace.limited(what("the open state", sent), () -> openings(token, sent));
                } catch (final GitHubException e) {
                    if (!passing(e)) {
                        throw refusedRequest(e, sent, token);
                    }
                    send = notOpened(token, sent, e, written);
                    if (!send.isEmpty() && round >= pace.tries()) {
                        throw notFound(e, "the open state", send, token);
                    }
                    continue;
                } catch (final RuntimeException e) {
                    throw refusedRequest(e, sent, token);
                }
                send =
                        unsaved(
                                "the open state",
                                sent,
                                id -> id,
                                id -> Objects.requireNonNull(items.get(id)),
                                batch,
                                written,
                                token,
                                round >= pace.tries(),
                                false);
            }
        }

        /** Sends the closes or the reopens of a chunk, which are all one or the other. */
        private Batch<String> openings(final String token, final List<String> ids) {
            final List<ItemView> chunk =
                    ids.stream().map(id -> Objects.requireNonNull(items.get(id))).toList();
            if (Objects.requireNonNull(openings.get(ids.get(0))).open()) {
                return github.reopenIssues(token, chunk.stream().map(ItemView::issueId).toList());
            }
            return github.closeIssues(
                    token,
                    ids.stream()
                            .map(
                                    id ->
                                            new GitHubGraphQl.IssueClose(
                                                    Objects.requireNonNull(items.get(id)).issueId(),
                                                    Objects.requireNonNull(openings.get(id))
                                                                    .notPlanned()
                                                            ? GitHubGraphQl.StateReason.NOT_PLANNED
                                                            : GitHubGraphQl.StateReason.COMPLETED))
                            .toList());
        }

        /**
         * Reads back a chunk whose request failed, marks the issues GitHub holds in the open state
         * sent as written and answers the rest, in their order.
         */
        private List<String> notOpened(
                final String token,
                final List<String> ids,
                final GitHubException failure,
                final Set<String> written) {
            final GitHubGraphQl.IssueBoard read;
            try {
                read =
                        github.issueBoard(
                                token,
                                ids.stream()
                                        .map(id -> Objects.requireNonNull(items.get(id)).issueId())
                                        .toList(),
                                current.config().projectId());
            } catch (final RuntimeException e) {
                throw unknown(failure, "the open state", ids, token);
            }
            final List<String> missing = new ArrayList<>();
            for (int at = 0; at < ids.size(); at++) {
                final String id = ids.get(at);
                final ProjectWrites.Opening opening = Objects.requireNonNull(openings.get(id));
                final GitHubGraphQl.@Nullable IssueOnBoard now =
                        at < read.issues().size() ? read.issues().get(at) : null;
                final GitHubGraphQl.@Nullable BoardIssue issue = now == null ? null : now.issue();
                final boolean holds =
                        issue != null
                                && "OPEN".equalsIgnoreCase(issue.state()) == opening.open()
                                && (opening.open()
                                        || IssueMapping.rejecting(issue.stateReason())
                                                == opening.notPlanned());
                if (holds) {
                    written.add(Objects.requireNonNull(items.get(id)).repository());
                    paid(id);
                } else {
                    missing.add(id);
                }
            }
            return missing;
        }

        /**
         * Writes a chunk of comments in one request. When GitHub fails on its side, does not answer
         * or refuses the request as rate limited, the save waits until {@link
         * FieldsBoardWriter#COMMENT_SETTLES} after the request began, then reads the items'
         * comments back and sends again only those not standing by their markers, so no comment is
         * written twice; a part GitHub refused for its rate limit is sent again once the pace held
         * every thread for the wait GitHub asked for. What is still not written after {@link
         * WritePace#tries()} rounds ends the save as partly saved, naming the items.
         */
        private void comment(
                final String token, final List<Note> notes, final Set<String> written) {
            List<Note> send = notes;
            for (int round = 1; !send.isEmpty(); round++) {
                if (halted.get()) {
                    return;
                }
                final List<Note> sent = send;
                final List<String> ids = sent.stream().map(Note::id).toList();
                final AtomicReference<@Nullable Instant> began = new AtomicReference<>();
                final Batch<String> batch;
                try {
                    batch =
                            pace.comments(
                                    what("the comment", ids),
                                    sent.size(),
                                    () -> {
                                        began.set(pace.now());
                                        return github.addComments(
                                                token,
                                                sent.stream()
                                                        .map(
                                                                note ->
                                                                        new GitHubGraphQl
                                                                                .NewComment(
                                                                                note.item()
                                                                                        .issueId(),
                                                                                note.body()))
                                                        .toList());
                                    });
                } catch (final GitHubException e) {
                    // A refusal as rate limited may come after GitHub wrote a part: the pace held
                    // every thread for it, and the comments are read back as after a 502.
                    if (!passing(e) && !limitedAnswer(e)) {
                        throw refusedRequest(e, ids, token);
                    }
                    if (limitedAnswer(e) && !pace.holdComments()) {
                        throw unknown(e, "the comment", ids, token);
                    }
                    final @Nullable Instant start = began.get();
                    try {
                        pace.waitUntil(
                                (start == null ? pace.now() : start).plus(COMMENT_SETTLES), e);
                    } catch (final RuntimeException stopped) {
                        throw unknown(e, "the comment", ids, token);
                    }
                    send = notCommented(token, sent, e, written);
                    if (!send.isEmpty() && round >= pace.tries()) {
                        throw notFound(
                                e, "the comment", send.stream().map(Note::id).toList(), token);
                    }
                    continue;
                } catch (final RuntimeException e) {
                    throw refusedRequest(e, ids, token);
                }
                send =
                        unsaved(
                                "the comment",
                                sent,
                                Note::id,
                                Note::item,
                                batch,
                                written,
                                token,
                                round >= pace.tries(),
                                true);
            }
        }

        /**
         * Reads back the comments of a chunk whose request failed, marks the ones that stand as
         * written and answers the rest, in their order.
         */
        private List<Note> notCommented(
                final String token,
                final List<Note> notes,
                final GitHubException failure,
                final Set<String> written) {
            final List<String> ids = notes.stream().map(Note::id).toList();
            final Map<String, List<GitHubGraphQl.IssueComment>> read;
            try {
                read =
                        github.commentsOf(
                                token,
                                notes.stream()
                                        .map(note -> note.item().issueId())
                                        .distinct()
                                        .toList());
            } catch (final RuntimeException e) {
                throw unknown(failure, "the comment", ids, token);
            }
            final List<Note> missing = new ArrayList<>();
            for (final Note note : notes) {
                final boolean stands =
                        read.getOrDefault(note.item().issueId(), List.of()).stream()
                                .map(comment -> Objects.requireNonNullElse(comment.body(), ""))
                                .anyMatch(note.keeps());
                if (stands) {
                    written.add(note.item().repository());
                    paid(note.id());
                } else {
                    missing.add(note);
                }
            }
            return missing;
        }

        /**
         * Marks each part GitHub saved as written and answers the parts it refused for its rate
         * limit, to send again once the pace holds every thread for the wait GitHub asked for; for
         * a comment, among them one GitHub refused as sent too quickly, the pace holds every
         * comment a whole window from now as well. The first part it refused otherwise ends the
         * save, judged once every part has ended; so does a part refused for the rate limit in the
         * last round or with a wait longer than a write is made again after.
         */
        private <P> List<P> unsaved(
                final String what,
                final List<P> parts,
                final Function<P, String> idOf,
                final Function<P, ItemView> itemOf,
                final Batch<String> batch,
                final Set<String> written,
                final String token,
                final boolean last,
                final boolean comments) {
            final List<P> limited = new ArrayList<>();
            @Nullable String limitedError = null;
            @Nullable P refused = null;
            @Nullable String error = null;
            for (int at = 0; at < parts.size(); at++) {
                final P part = parts.get(at);
                final Batch.Outcome<String> outcome =
                        at < batch.outcomes().size() ? batch.outcomes().get(at) : null;
                if (outcome != null && outcome.saved()) {
                    written.add(itemOf.apply(part).repository());
                    paid(idOf.apply(part));
                } else if (outcome != null && outcome.rateLimited()) {
                    if (limited.isEmpty()) {
                        limitedError = outcome.error();
                    }
                    limited.add(part);
                } else if (refused == null) {
                    refused = part;
                    error = outcome == null ? null : outcome.error();
                }
            }
            if (refused != null) {
                throw refusedPart(what, idOf.apply(refused), itemOf.apply(refused), error, token);
            }
            if (limited.isEmpty()) {
                return limited;
            }
            final @Nullable Duration wait = batch.delay();
            if (last || wait == null || !pace.hold(wait) || (comments && !pace.holdComments())) {
                final P first = limited.get(0);
                throw refusedPart(
                        what, idOf.apply(first), itemOf.apply(first), limitedError, token);
            }
            return limited;
        }

        /** Whether GitHub answered a request refused for its rate limit. */
        private static boolean limitedAnswer(final GitHubException e) {
            return e.rateLimited() && e.delivery() == Delivery.ANSWERED;
        }

        /** Whether a request may have been applied in part although it failed. */
        private static boolean passing(final GitHubException e) {
            return e.status() == 0 || e.status() >= 500;
        }

        /** What a request writes, for the log, by the items' Porelo ids. */
        private static String what(final String kind, final List<String> ids) {
            return kind + " of " + String.join(", ", ids);
        }

        /** The refusal of a part GitHub refused within a request it answered. */
        private PartFailed refusedPart(
                final String what,
                final String id,
                final ItemView item,
                final @Nullable String error,
                final String token) {
            final String reason =
                    "GitHub refused "
                            + what
                            + " of "
                            + id
                            + (error == null ? "" : ": " + Scrubbed.text(error, List.of(token)));
            return new PartFailed(
                    done ->
                            done.isEmpty()
                                    ? new StoreException.NotSavable(id, reason)
                                    : new StoreException.PartlySaved(
                                            item.repository(), List.copyOf(done), reason));
        }

        /** The refusal of a request GitHub refused or that failed before GitHub took it. */
        private PartFailed refusedRequest(
                final RuntimeException e, final List<String> ids, final String token) {
            final String repository = Objects.requireNonNull(items.get(ids.get(0))).repository();
            return new PartFailed(done -> refusedCall(e, ids.get(0), repository, done, token));
        }

        /**
         * The refusal of a request GitHub failed on its side or did not answer, whose parts could
         * not be read back, so whether they were written is unknown.
         */
        private PartFailed unknown(
                final GitHubException e,
                final String what,
                final List<String> ids,
                final String token) {
            return failedWhile(e, what, ids, "so whether they were written is unknown", token);
        }

        /**
         * The refusal of a request GitHub failed on its side or did not answer in every round,
         * whose parts a read back after the last did not find written.
         */
        private PartFailed notFound(
                final GitHubException e,
                final String what,
                final List<String> ids,
                final String token) {
            return failedWhile(
                    e, what, ids, "and a read after the last try did not find them written", token);
        }

        private PartFailed failedWhile(
                final GitHubException e,
                final String what,
                final List<String> ids,
                final String known,
                final String token) {
            final String repository = Objects.requireNonNull(items.get(ids.get(0))).repository();
            return new PartFailed(
                    done ->
                            new StoreException.PartlySaved(
                                    repository,
                                    List.copyOf(done),
                                    "GitHub failed while it wrote "
                                            + what
                                            + " of "
                                            + String.join(", ", ids)
                                            + ", "
                                            + known
                                            + "; the same move again writes what is missing: "
                                            + refusals.refusal(repository, e, token).getMessage()));
        }

        /** The comment to keep on an item, by its Porelo id, and how it is found again. */
        private Note note(final String id, final String body, final Predicate<String> keeps) {
            return new Note(id, Objects.requireNonNull(items.get(id)), body, keeps);
        }

        /**
         * Every label each item to relabel is to carry: the labels GitHub held right before the
         * write but the topic labels, then the topic labels asked. Refused, before any write, for
         * an item whose labels run past the read's page, since a write of them would drop the rest.
         */
        private Map<String, List<String>> labels() {
            final Map<String, List<String>> labels = new LinkedHashMap<>();
            topics.forEach(
                    (id, topic) -> {
                        final ItemView item = Objects.requireNonNull(items.get(id));
                        final GitHubGraphQl.BoardIssue read = reads.get(item.issueId());
                        if (read == null) {
                            throw new IllegalStateException("An item relabelled was not read");
                        }
                        if (Boolean.TRUE.equals(read.labelsPage().hasNextPage())) {
                            throw new StoreException.NotSavable(
                                    id, "it carries more labels than one read gives");
                        }
                        labels.put(id, TopicLabels.after(read.labels(), topic));
                    });
            return labels;
        }

        /**
         * Whether a summed field of a stage that stands already holds its figures: always for a
         * comment that names no base, which was written after them; else unless the field still
         * stands at the base the comment names, so a save cut off before the field took its sum
         * adds it once.
         */
        private boolean added(
                final String fieldId, final Stage planned, final StageComment.Stage found) {
            final StageComment.@Nullable Base before = found.base();
            if (!summedField(fieldId)) {
                return false;
            }
            if (before == null) {
                return true;
            }
            final Map<String, String> ids = current.config().fieldIds();
            final String field;
            final double was;
            if (fieldId.equals(ids.get(FieldNames.MINUTES))) {
                field = FieldNames.MINUTES;
                was = before.minutes();
            } else if (fieldId.equals(ids.get(FieldNames.VM_MINUTES))) {
                field = FieldNames.VM_MINUTES;
                was = before.vmMinutes();
            } else if (fieldId.equals(ids.get(FieldNames.TOKENS))) {
                field = FieldNames.TOKENS;
                was = before.tokens();
            } else {
                field = FieldNames.STAGES;
                was = before.stages();
            }
            // A field the board reads as none no longer stands at the base the comment names.
            final Double is = planned.bases().get(field);
            return is == null || Double.compare(was, is) != 0;
        }

        /**
         * Raises a stage's held refusal where the save would write its field: any one when the
         * comment is to be written; with the comment standing, one whose field still waits for its
         * sum, so a stage handed in again is never refused over a field it leaves as it is.
         */
        private void refuseStage(final Stage planned, final StageComment.@Nullable Stage found) {
            for (final Map.Entry<String, StoreException.NotSavable> refusal :
                    stageRefused.entrySet()) {
                final String fieldId = current.config().fieldIds().get(refusal.getKey());
                if (found == null || fieldId == null || !added(fieldId, planned, found)) {
                    throw refusal.getValue();
                }
            }
        }

        /**
         * Writes an issue's title, text, organization fields or labels, once more after a passing
         * failure; labels GitHub answered other than every label sent, the person's own included,
         * in any case and order, are kept as not kept.
         */
        private void update(
                final String token,
                final String id,
                final ItemView item,
                final @Nullable String title,
                final @Nullable String body,
                final @Nullable List<String> labels,
                final Set<String> written) {
            final List<String> answered;
            try {
                answered =
                        pace.again(
                                "the text of " + item.repository() + "#" + item.number(),
                                () -> {
                                    return github.updateIssue(
                                            token,
                                            current.config().project().owner(),
                                            item.repository(),
                                            item.number(),
                                            title,
                                            body,
                                            null,
                                            issueFields.get(id),
                                            labels);
                                });
            } catch (final RuntimeException e) {
                // GitHub's words may repeat the title or body sent, so a refusal is fixed.
                throw refusedCall(e, id, item.repository(), written, token);
            }
            written.add(item.repository());
            if (labels != null && !TopicLabels.same(answered, labels)) {
                notKept.add(new StoreException.LabelsNotKept(item.repository(), id));
            }
        }

        /**
         * Writes the links in their order: consecutive ones that are made or removed go in requests
         * of at most {@link GitHubGraphQl#MAX_ITEM_CHANGES}, and each place among a parent's
         * sub-issues in a request of its own, as GitHub has no other. A refusal starts no further
         * request, while the other links of the request it came in stand.
         */
        private void writeLinks(final String token, final Set<String> written) {
            int at = 0;
            while (at < links.size()) {
                final Link first = links.get(at);
                if (first.kind() == Link.Kind.ORDER) {
                    order(token, first, written);
                    at++;
                    continue;
                }
                int end = at + 1;
                while (end < links.size()
                        && end - at < GitHubGraphQl.MAX_ITEM_CHANGES
                        && links.get(end).kind() != Link.Kind.ORDER) {
                    end++;
                }
                try {
                    link(token, List.copyOf(links.subList(at, end)), written);
                } catch (final PartFailed e) {
                    throw e.refusal().apply(written);
                }
                at = end;
            }
        }

        private void order(final String token, final Link link, final Set<String> written) {
            final ItemView from = link.from();
            final ItemView after = link.after();
            final ItemView before = link.before();
            try {
                pace.once(
                        "a link of " + from.repository() + "#" + from.number(),
                        () -> {
                            github.reprioritizeSubIssue(
                                    token,
                                    current.config().project().owner(),
                                    from.repository(),
                                    from.number(),
                                    databaseId(link.to()),
                                    after == null ? null : databaseId(after),
                                    before == null ? null : databaseId(before));
                            return null;
                        });
            } catch (final RuntimeException e) {
                throw refusedCall(e, link.id(), from.repository(), written, token);
            }
            written.add(from.repository());
            paid(link.id());
        }

        /**
         * Sends links in one request. A link GitHub refused for its rate limit is sent again once
         * the pace held every thread for the wait GitHub asked for, with those refused after it in
         * the same request. Then, of those it refused otherwise, the ones a read finds as they were
         * to be, whoever made them so, are done, and the first of the others ends the save. A
         * request that failed on GitHub's side, got no answer or an answer the client cannot read
         * may have written its first links: they are read back, and after a failure that may pass
         * only those that do not stand are sent again.
         */
        private void link(final String token, final List<Link> all, final Set<String> written) {
            final List<Link> refused = new ArrayList<>();
            List<Link> send = all;
            for (int round = 1; !send.isEmpty(); round++) {
                final List<Link> sent = send;
                final Batch<String> batch;
                try {
                    batch =
                            pace.links(
                                    "the links of " + String.join(", ", linked(sent)),
                                    (int) sent.stream().filter(Link::made).count(),
                                    () ->
                                            github.changeItems(
                                                    token,
                                                    current.config().projectId(),
                                                    sent.stream().map(Link::change).toList()));
                } catch (final RuntimeException e) {
                    if (e instanceof GitHubException lost && maybe(lost)) {
                        if (lost.delivery() != Delivery.NOT_SENT) {
                            send = notLinked(token, sent, lost, written);
                        }
                        if (send.isEmpty()) {
                            break;
                        }
                        if (pausedLinks(token, send, lost, round)) {
                            continue;
                        }
                    }
                    final Link first = send.get(0);
                    throw refusedCall(e, first.id(), first.from().repository(), written, token);
                }
                send = unlinked(token, sent, batch, written, refused, round >= pace.tries());
            }
            judge(token, refused);
        }

        /**
         * The links to send again after an answer to their request: those GitHub refused for its
         * rate limit and, in their order, those refused after one of them, which may have been
         * refused only as it was not written. Those refused before are kept to be judged once no
         * link is sent again; when none can be, they and the limited ones end the save.
         */
        private List<Link> unlinked(
                final String token,
                final List<Link> sent,
                final Batch<String> batch,
                final Set<String> written,
                final List<Link> refused,
                final boolean last) {
            final List<Link> again = new ArrayList<>();
            for (int at = 0; at < sent.size(); at++) {
                final Link link = sent.get(at);
                final Batch.@Nullable Outcome<String> outcome =
                        at < batch.outcomes().size() ? batch.outcomes().get(at) : null;
                if (outcome != null && outcome.saved()) {
                    written.add(link.from().repository());
                    paid(link.id());
                } else if (outcome != null && outcome.rateLimited() || !again.isEmpty()) {
                    again.add(link);
                } else {
                    refused.add(link);
                }
            }
            if (again.isEmpty()) {
                return again;
            }
            final @Nullable Duration wait = batch.delay();
            if (last || wait == null || !pace.hold(wait)) {
                judge(token, refused);
                throw notAllowed(again.get(0));
            }
            return again;
        }

        /**
         * Judges links GitHub refused by a read: those that stand as they were to be, whoever made
         * them so, are done, and the first of the others ends the save.
         */
        private void judge(final String token, final List<Link> refused) {
            if (refused.isEmpty()) {
                return;
            }
            final Map<String, GitHubGraphQl.BoardIssue> now;
            try {
                now = linksNow(token, refused);
            } catch (final RuntimeException unread) {
                throw notJudged(refused.get(0));
            }
            @Nullable Link first = null;
            for (final Link link : refused) {
                if (link.stands(now)) {
                    paid(link.id());
                } else if (first == null) {
                    first = link;
                }
            }
            if (first != null) {
                throw notAllowed(first);
            }
        }

        /** The refusal of a link GitHub refused, which may stand, as it could not be read. */
        private PartFailed notJudged(final Link link) {
            return new PartFailed(
                    done ->
                            new StoreException.PartlySaved(
                                    link.from().repository(),
                                    List.copyOf(done),
                                    refusedLink(link)
                                            + ", and a read of whether it stands already failed"));
        }

        private String refusedLink(final Link link) {
            return "GitHub refused the link of " + link.id() + " to " + idOf(link.to());
        }

        /** The refusal of a link in fixed words, since GitHub's own may repeat what was sent. */
        private PartFailed notAllowed(final Link link) {
            final String to = idOf(link.to());
            final String reason = refusedLink(link);
            return new PartFailed(
                    done ->
                            done.isEmpty()
                                    ? new StoreException.NotSavable(
                                            link.id(),
                                            reason,
                                            "",
                                            link.ofSubIssue() ? to : link.id())
                                    : new StoreException.PartlySaved(
                                            link.from().repository(), List.copyOf(done), reason));
        }

        /**
         * Reads back links whose request failed, marks those that stand as written and answers the
         * others, in their order. When the read fails, whether they were written is unknown.
         */
        private List<Link> notLinked(
                final String token,
                final List<Link> sent,
                final GitHubException failure,
                final Set<String> written) {
            final Map<String, GitHubGraphQl.BoardIssue> now;
            try {
                now = linksNow(token, sent);
            } catch (final RuntimeException e) {
                throw unknown(failure, "the links", linked(sent), token);
            }
            final List<Link> missing = new ArrayList<>();
            for (final Link link : sent) {
                if (link.stands(now)) {
                    written.add(link.from().repository());
                    paid(link.id());
                } else {
                    missing.add(link);
                }
            }
            return missing;
        }

        /** Reads the issues links show on, by node id, in one query. */
        private Map<String, GitHubGraphQl.BoardIssue> linksNow(
                final String token, final List<Link> of) {
            final List<String> ids = of.stream().map(Link::shownOn).distinct().toList();
            final GitHubGraphQl.IssueBoard read =
                    github.issueBoard(token, ids, current.config().projectId());
            final Map<String, GitHubGraphQl.BoardIssue> now = new LinkedHashMap<>();
            for (int at = 0; at < ids.size(); at++) {
                final GitHubGraphQl.@Nullable IssueOnBoard one =
                        at < read.issues().size() ? read.issues().get(at) : null;
                if (one != null && one.issue() != null) {
                    now.put(ids.get(at), one.issue());
                }
            }
            return now;
        }

        /** Waits before links are sent again, as {@link #paused} does before values are. */
        private boolean pausedLinks(
                final String token,
                final List<Link> send,
                final GitHubException failure,
                final int round) {
            try {
                return pace.pause(failure, round);
            } catch (final RuntimeException stopped) {
                throw unknown(failure, "the links", linked(send), token);
            }
        }

        /**
         * Whether a failed request may have written a part: one that failed on GitHub's side or got
         * no answer, and one whose answer, not as asked for, was no refusal.
         */
        private static boolean maybe(final GitHubException e) {
            return passing(e)
                    || e.delivery() == Delivery.ANSWERED
                            && !e.rateLimited()
                            && e.status() >= 200
                            && e.status() < 300;
        }

        private static List<String> linked(final List<Link> all) {
            return all.stream().map(Link::id).distinct().toList();
        }

        /** An issue's id in REST, as GitHub answered it in the read right before the write. */
        private long databaseId(final ItemView item) {
            final GitHubGraphQl.BoardIssue read = reads.get(item.issueId());
            if (read == null) {
                throw new IllegalStateException("An item linked was not read before the write");
            }
            return read.databaseId();
        }

        /**
         * The refusal of a call GitHub refused or did not answer: a refusal of the request itself,
         * such as a link GitHub does not allow, is not savable in fixed words, since GitHub's own
         * words may repeat what was sent; partly saved once anything was written before it.
         */
        StoreException refusedCall(
                final RuntimeException e,
                final String id,
                final String repository,
                final Set<String> written,
                final String token) {
            if (e instanceof GitHubException refused
                    && refused.delivery() != Delivery.SENT_UNANSWERED
                    && refused.status() >= 400
                    && refused.status() < 500
                    && refused.status() != 401
                    && refused.status() != 403
                    && refused.status() != 429) {
                final String reason = "GitHub refused the call with status " + refused.status();
                if (written.isEmpty()) {
                    return new StoreException.NotSavable(id, reason);
                }
                return new StoreException.PartlySaved(
                        repository,
                        List.copyOf(written),
                        "A part of the save was written before a call failed: " + reason);
            }
            return failed(e, repository, written, token);
        }

        private boolean summedField(final String fieldId) {
            for (final String field : SUMMED) {
                if (fieldId.equals(current.config().fieldIds().get(field))) {
                    return true;
                }
            }
            return false;
        }

        /**
         * Reads the items to be written and refuses the save, naming the first, when one of them
         * differs from the board the save was planned on; a write given a basis is checked by its
         * targets' versions instead.
         */
        private void unchanged(final String token) {
            final Basis basis = against.basis();
            if (basis != null) {
                unchanged(token, basis);
                return;
            }
            final Map<String, String> fieldNames = new LinkedHashMap<>();
            current.config().fieldIds().forEach((name, fieldId) -> fieldNames.put(fieldId, name));
            final List<Map.Entry<String, ItemView>> all = new ArrayList<>(items.entrySet());
            for (int from = 0; from < all.size(); from += GitHubGraphQl.MAX_ISSUES) {
                final List<Map.Entry<String, ItemView>> chunk =
                        all.subList(from, Math.min(all.size(), from + GitHubGraphQl.MAX_ISSUES));
                final GitHubGraphQl.IssueBoard read =
                        github.issueBoard(
                                token,
                                chunk.stream().map(e -> e.getValue().issueId()).toList(),
                                current.config().projectId());
                for (int at = 0; at < chunk.size(); at++) {
                    final ItemView item = chunk.get(at).getValue();
                    final GitHubGraphQl.IssueOnBoard now =
                            at < read.issues().size() ? read.issues().get(at) : null;
                    if (now == null
                            || !item.itemId().equals(now.itemId())
                            || !Seen.of(item).equals(Seen.of(now, fieldNames))) {
                        throw new StoreException.StaleRevision(
                                current.board().revision().value(), chunk.get(at).getKey());
                    }
                    reads.put(item.issueId(), now.issue());
                }
            }
        }

        /**
         * Reads the items to be written, one query per up to a hundred, and refuses the write when
         * a target's version differs from the one the caller saw. The targets are the items the
         * write changes, each of which the basis must name; an item only read for its ids, and a
         * version the basis holds of any other item, is compared with nothing. Nothing is written
         * on a refusal.
         *
         * @throws StoreException.BasisIncomplete naming each item the write changes that the basis
         *     names no version for, before anything is read
         * @throws StoreException.Changed naming each target changed or gone from the project
         */
        private void unchanged(final String token, final Basis basis) {
            final List<String> missing =
                    targets.stream().filter(id -> basis.of(id) == null).sorted().toList();
            if (!missing.isEmpty()) {
                throw new StoreException.BasisIncomplete(missing);
            }
            final Set<String> changed = new TreeSet<>();
            final Map<String, String> fieldNames = new LinkedHashMap<>();
            current.config().fieldIds().forEach((name, fieldId) -> fieldNames.put(fieldId, name));
            final List<Map.Entry<String, ItemView>> all = new ArrayList<>();
            for (final Map.Entry<String, ItemView> entry : items.entrySet()) {
                if (readBefore.issueIds().contains(entry.getValue().issueId())) {
                    judgeRead(entry.getKey(), entry.getValue(), basis, changed);
                } else {
                    all.add(entry);
                }
            }
            for (int from = 0; from < all.size(); from += GitHubGraphQl.MAX_ISSUES) {
                final List<Map.Entry<String, ItemView>> chunk =
                        all.subList(from, Math.min(all.size(), from + GitHubGraphQl.MAX_ISSUES));
                final GitHubGraphQl.IssueBoard now =
                        github.issueBoard(
                                token,
                                chunk.stream().map(e -> e.getValue().issueId()).toList(),
                                current.config().projectId());
                for (int at = 0; at < chunk.size(); at++) {
                    final String id = chunk.get(at).getKey();
                    final ItemView item = chunk.get(at).getValue();
                    final GitHubGraphQl.@Nullable IssueOnBoard live =
                            at < now.issues().size() ? now.issues().get(at) : null;
                    final @Nullable Version seen = targets.contains(id) ? basis.of(id) : null;
                    if (live == null
                            || live.issue() == null
                            || !item.itemId().equals(live.itemId())) {
                        if (seen == null) {
                            throw new StoreException.NotSavable(
                                    id, "it is no longer an item of the project");
                        }
                        changed.add(id);
                        continue;
                    }
                    if (seen != null && !seen.equals(LiveVersions.of(live, fieldNames, item))) {
                        changed.add(id);
                    }
                    reads.put(item.issueId(), live.issue());
                }
            }
            if (!changed.isEmpty()) {
                throw new StoreException.Changed(List.copyOf(changed));
            }
        }

        /**
         * Judges an item this save read already before its first write, as a read by id would: an
         * item gone from the project, or a target whose version differs from the one the caller
         * saw, is refused.
         */
        private void judgeRead(
                final String id,
                final ItemView item,
                final Basis basis,
                final Set<String> changed) {
            final @Nullable Version seen = targets.contains(id) ? basis.of(id) : null;
            final ItemView live = readBefore.snapshot().items().get(id);
            GitHubGraphQl.@Nullable BoardIssue issue = null;
            for (final GitHubGraphQl.ProjectItem raw : readBefore.snapshot().raw().values()) {
                final GitHubGraphQl.BoardIssue each = raw.issue();
                if (each != null && each.id().equals(item.issueId())) {
                    issue = each;
                    break;
                }
            }
            if (live == null || issue == null || !item.itemId().equals(live.itemId())) {
                if (seen == null) {
                    throw new StoreException.NotSavable(
                            id, "it is no longer an item of the project");
                }
                changed.add(id);
                return;
            }
            if (seen != null && !seen.equals(ItemVersions.of(live))) {
                changed.add(id);
            }
            reads.put(item.issueId(), issue);
        }

        /** Whether the comment keeping each reason stands on its item already, by the item's id. */
        Map<String, Boolean> reasonsStanding(final String token) {
            final Set<String> found = standing(token, closings, ClosingComment::keeps);
            final Map<String, Boolean> standing = new LinkedHashMap<>();
            closings.keySet().forEach(id -> standing.put(id, found.contains(id)));
            return standing;
        }

        /**
         * The items on which a comment keeping their reason stands already, found by its marker in
         * reads of {@code MAX_COMMENT_READS} items' comments each.
         */
        private Set<String> standing(
                final String token,
                final Map<String, Writes.Reason> reasons,
                final BiPredicate<String, Writes.Reason> keeps) {
            final List<String> ids = new ArrayList<>(reasons.keySet());
            final Set<String> found = new HashSet<>();
            for (int from = 0; from < ids.size(); from += GitHubGraphQl.MAX_COMMENT_READS) {
                final List<ItemView> chunk =
                        ids
                                .subList(
                                        from,
                                        Math.min(
                                                ids.size(), from + GitHubGraphQl.MAX_COMMENT_READS))
                                .stream()
                                .map(id -> Objects.requireNonNull(items.get(id)))
                                .toList();
                final Map<String, List<GitHubGraphQl.IssueComment>> read;
                try {
                    read = github.commentsOf(token, chunk.stream().map(ItemView::issueId).toList());
                } catch (final RuntimeException e) {
                    throw refusals.refusal(chunk.get(0).repository(), e, token);
                }
                for (int at = 0; at < chunk.size(); at++) {
                    final String id = ids.get(from + at);
                    final Writes.Reason reason = Objects.requireNonNull(reasons.get(id));
                    final boolean stands =
                            read.getOrDefault(chunk.get(at).issueId(), List.of()).stream()
                                    .anyMatch(
                                            comment ->
                                                    keeps.test(
                                                            Objects.requireNonNullElse(
                                                                    comment.body(), ""),
                                                            reason));
                    if (stands) {
                        found.add(id);
                    }
                }
            }
            return found;
        }

        /** The stage's comment as it stands on its issue already, found by its key, or null. */
        private StageComment.@Nullable Stage stageWritten(final String token, final Stage written) {
            final StageComment.Stage[] found = new StageComment.Stage[1];
            holds(
                    token,
                    written.id(),
                    body -> {
                        final StageComment.Read read =
                                StageComment.read(new CommentView("comment", body, Instant.EPOCH))
                                        .orElse(null);
                        if (read instanceof StageComment.Stage stage
                                && stage.entry().key().equals(written.key())) {
                            found[0] = stage;
                            return true;
                        }
                        return false;
                    },
                    "whether its stage stands");
            return found[0];
        }

        /**
         * Whether one of an item's comments is found, reading its comments to GitHub's last page.
         * No count of pages ends the read; a page with a page after it that carries no comment this
         * read has not seen, by the comments' ids, is GitHub answering a page it gave already,
         * which would never end, and is refused.
         *
         * @param sought what the refusal names as sought, after {@link
         *     FieldsBoardWriter#SAME_COMMENTS}
         */
        private boolean holds(
                final String token,
                final String id,
                final java.util.function.Predicate<String> found,
                final String sought) {
            final ItemView item = Objects.requireNonNull(items.get(id));
            final Set<Long> seen = new HashSet<>();
            for (int page = 1; ; page++) {
                final ProjectWrites.CommentsPage comments;
                try {
                    comments =
                            github.issueComments(
                                    token,
                                    current.config().project().owner(),
                                    item.repository(),
                                    item.number(),
                                    page);
                } catch (final RuntimeException e) {
                    throw refusals.refusal(item.repository(), e, token);
                }
                boolean fresh = false;
                for (final ProjectWrites.Comment comment : comments.comments()) {
                    if (found.test(comment.body())) {
                        return true;
                    }
                    fresh |= seen.add(comment.id());
                }
                if (!comments.more()) {
                    return false;
                }
                if (!fresh) {
                    throw new StoreException.NotSavable(id, SAME_COMMENTS + sought);
                }
            }
        }

        /**
         * The refusal of a call that failed: partly saved once anything was written before it or
         * when GitHub may have taken it without answering, so the window reads the board anew and
         * nothing is made twice.
         */
        private StoreException failed(
                final RuntimeException e,
                final String repository,
                final Set<String> written,
                final String token) {
            final StoreException refusal = refusals.refusal(repository, e, token);
            if (refusal instanceof StoreException.NoForgeAccess) {
                // Told as partly saved below, which no longer says that the token was refused.
                tokens.refused(current.config().forge());
            }
            final boolean unanswered =
                    e instanceof GitHubException unknown
                            && unknown.delivery() == Delivery.SENT_UNANSWERED;
            if (written.isEmpty() && !unanswered) {
                return refusal;
            }
            return new StoreException.PartlySaved(
                    repository,
                    List.copyOf(written),
                    (unanswered
                                    ? "GitHub took a call without answering, so whether it was"
                                            + " written is unknown"
                                    : "A part of the save was written before a call failed")
                            + ": "
                            + refusal.getMessage());
        }
    }

    /**
     * One field value, with the item it is written to.
     *
     * @param id the item's Porelo id
     * @param item the item
     * @param value the value
     */
    private record Value(String id, ItemView item, GitHubGraphQl.FieldValue value) {}

    /**
     * A comment to keep on an item.
     *
     * @param id the item's Porelo id
     * @param item the item
     * @param body the comment's text
     * @param keeps whether a comment's text is this one, by its marker
     */
    private record Note(String id, ItemView item, String body, Predicate<String> keeps) {}

    /**
     * A part of a save that failed on one of the save's threads; its refusal is built once every
     * part has ended, from what was written by then, so whether the save is partly saved never
     * depends on which part ended first.
     */
    private static final class PartFailed extends RuntimeException {

        private static final long serialVersionUID = 1L;

        /** Builds the refusal from the repositories written. */
        private final transient Function<Set<String>, RuntimeException> refusal;

        PartFailed(final Function<Set<String>, RuntimeException> refusal) {
            super(null, null, false, false);
            this.refusal = refusal;
        }

        /** Answers how the refusal is built. */
        Function<Set<String>, RuntimeException> refusal() {
            return refusal;
        }
    }

    /**
     * A link of one issue to another to change.
     *
     * @param kind what changes
     * @param id the Porelo id of the item it is changed on
     * @param from the parent, or the issue whose blockers change
     * @param to the sub-issue, or the blocker
     * @param after the sibling an ordered sub-issue follows, or null
     * @param before the sibling an ordered sub-issue precedes, or null
     */
    private record Link(
            Kind kind,
            String id,
            ItemView from,
            ItemView to,
            @Nullable ItemView after,
            @Nullable ItemView before) {

        /** What a link's change does. */
        enum Kind {
            ADD_SUB,
            REMOVE_SUB,
            MOVE_SUB,
            ORDER,
            ADD_BLOCKER,
            REMOVE_BLOCKER
        }

        /** Whether the link is made, which GitHub counts as content created. */
        boolean made() {
            return kind == Kind.ADD_SUB || kind == Kind.MOVE_SUB || kind == Kind.ADD_BLOCKER;
        }

        /** Whether it is a parent's and a sub-issue's. */
        boolean ofSubIssue() {
            return kind != Kind.ADD_BLOCKER && kind != Kind.REMOVE_BLOCKER;
        }

        /** The node id of the issue a read shows the link on: a sub-issue names its one parent. */
        String shownOn() {
            return ofSubIssue() ? to.issueId() : from.issueId();
        }

        /** The change as GitHub's client takes it. */
        GitHubGraphQl.ItemChange change() {
            final String issue = from.issueId();
            final String other = to.issueId();
            return switch (kind) {
                case ADD_SUB -> new GitHubGraphQl.ItemChange.AddSub(issue, other, false);
                case MOVE_SUB -> new GitHubGraphQl.ItemChange.AddSub(issue, other, true);
                case REMOVE_SUB -> new GitHubGraphQl.ItemChange.RemoveSub(issue, other);
                case ADD_BLOCKER -> new GitHubGraphQl.ItemChange.AddBlocker(issue, other);
                case REMOVE_BLOCKER -> new GitHubGraphQl.ItemChange.RemoveBlocker(issue, other);
                case ORDER -> throw new IllegalStateException("A place is no link");
            };
        }

        /**
         * Whether an issue as read shows the change done; a blocker past the page read is not known
         * to be there or gone.
         */
        boolean stands(final Map<String, GitHubGraphQl.BoardIssue> now) {
            final GitHubGraphQl.BoardIssue issue = now.get(shownOn());
            if (issue == null) {
                return false;
            }
            return switch (kind) {
                case ADD_SUB, MOVE_SUB -> from.issueId().equals(issue.parentId());
                case REMOVE_SUB -> !from.issueId().equals(issue.parentId());
                case ADD_BLOCKER -> blockedBy(issue);
                case REMOVE_BLOCKER ->
                        !blockedBy(issue)
                                && !Boolean.TRUE.equals(issue.blockedBy().pageInfo().hasNextPage());
                case ORDER -> false;
            };
        }

        private boolean blockedBy(final GitHubGraphQl.BoardIssue issue) {
            return issue.blockedBy().nodes().stream()
                    .anyMatch(blocker -> blocker.id().equals(to.issueId()));
        }
    }

    /**
     * A stage to be written as a comment.
     *
     * @param id the issue's id
     * @param key the stage's key
     * @param comment the comment's text
     * @param bases the number fields its figures are added to, by name: none for a stage not
     *     summed, and none for a field the board reads as none
     */
    private record Stage(String id, String key, String comment, Map<String, Double> bases) {}

    /**
     * What a person's change to an item shows in: its field values, its parent, its sub-issues, its
     * blockers, its labels, its issue type, whether either list runs past the one page read,
     * whether it is open, why GitHub closed it, its title and its body.
     */
    private record Seen(
            Map<String, String> fields,
            @Nullable String parent,
            List<String> subIssues,
            List<String> blockers,
            List<String> labels,
            @Nullable String type,
            boolean more,
            boolean open,
            @Nullable String reason,
            String title,
            String body) {

        static Seen of(final ItemView item) {
            // An item whose lists run past one page is compared by the page read; the board holds
            // it back, warned.
            return new Seen(
                    item.fields(),
                    item.parentIssueId(),
                    item.subIssueIds(),
                    item.blockedByIds(),
                    item.labels(),
                    item.issueType(),
                    false,
                    item.open(),
                    item.stateReason(),
                    item.title(),
                    item.body());
        }

        static Seen of(final GitHubGraphQl.IssueOnBoard now, final Map<String, String> fieldNames) {
            final GitHubGraphQl.BoardIssue issue = now.issue();
            return new Seen(
                    ItemsBoardReader.values(now.values(), fieldNames, issue),
                    issue.parentId(),
                    ids(issue.subIssues()),
                    ids(issue.blockedBy()),
                    List.copyOf(issue.labels()),
                    issue.issueType(),
                    Boolean.TRUE.equals(issue.subIssues().pageInfo().hasNextPage())
                            || Boolean.TRUE.equals(issue.blockedBy().pageInfo().hasNextPage()),
                    "OPEN".equals(issue.state()),
                    reason(issue.stateReason()),
                    Objects.requireNonNullElse(issue.title(), ""),
                    Objects.requireNonNullElse(issue.body(), ""));
        }

        /** A reason as the board's read holds it, lowercased. */
        private static @Nullable String reason(final @Nullable String given) {
            return given == null ? null : given.toLowerCase(java.util.Locale.ROOT);
        }

        private static List<String> ids(final GitHubGraphQl.IssueRefs refs) {
            return refs.nodes().stream().map(GitHubGraphQl.IssueRef::id).toList();
        }
    }
}
