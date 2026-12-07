package org.fuin.porelo.planner.store.tracker;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.fuin.porelo.build.api.ForgeAccess;
import org.fuin.porelo.issues.api.BoardChange;
import org.fuin.porelo.issues.api.BoardOutcome;
import org.fuin.porelo.issues.api.CommentPage;
import org.fuin.porelo.issues.api.ForgeIssuesRefused;
import org.fuin.porelo.issues.api.IssueChanges;
import org.fuin.porelo.issues.api.IssuesReader;
import org.fuin.porelo.issues.api.TrackerComment;
import org.fuin.porelo.issues.api.TrackerIssue;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Dependencies;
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
import org.fuin.porelo.planner.store.issues.NewItemTexts;
import org.fuin.porelo.planner.store.issues.StageComment;
import org.jspecify.annotations.Nullable;

/**
 * Writes moves, workers, priorities, a stage's result and the edits by hand, and adds new issues
 * and ideas, through an adapter's issues service with the person's own token, lent per call. Right
 * before it writes, it reads each item it writes by its reference and refuses the save when a
 * person changed one since the board was read; every change of one item then goes in one {@code
 * Edit} at the version that read gave, so the tracker refuses a change made in the moment between
 * them. A write given the board's revision compares each item read with the board; a write given a
 * {@link Basis} compares only its targets with the versions the caller saw.
 *
 * <p>An item's reference is its {@link ItemView#issueId()}, as the issues reader keeps it, and an
 * issue the board offers as made outside the project is named by its {@link
 * Snapshot.Unlisted#nodeId()}. The tracker's answers become the store's refusals: {@code Conflict}
 * and {@code Refused} before anything of the save was written are refusals before writing, which
 * the store holds and sends again; {@code WriteOutcomeUnknown} and any failure after a part was
 * written are {@link StoreException.PartlySaved}, which the store never sends again blindly.
 */
public final class IssuesBoardWriter implements BoardWriter {

    /**
     * The first words of the refusal of a save whose issue's comments the tracker answered with a
     * cursor it gave before, before what was sought in them.
     */
    static final String SAME_COMMENTS =
            "The tracker answered a page of the issue's comments it gave before, so it is not known ";

    /** The tracker's state of an open issue. */
    static final String OPEN = "open";

    /** The tracker's state of an issue closed as done. */
    static final String COMPLETED = "completed";

    /** The tracker's state of an issue closed as not planned. */
    static final String NOT_PLANNED = "not planned";

    /** The most changes one board write carries, as the issues service takes them. */
    static final int MOST_BOARD_CHANGES = 100;

    /** The number fields a stage's figures are added to. */
    private static final List<String> SUMMED =
            List.of(
                    FieldNames.MINUTES,
                    FieldNames.VM_MINUTES,
                    FieldNames.TOKENS,
                    FieldNames.STAGES);

    private final IssuesReader issues;

    private final Supplier<ForgeAccess> accesses;

    private final String board;

    private final Touched touched;

    private final Function<String, String> scopes;

    /**
     * Makes the writer.
     *
     * @param issues the adapter's issues service
     * @param accesses the tracker's address and the person's token, asked for once a write and lent
     *     with each of its calls
     * @param board the scope of the board the project's items stand on
     * @param touched names each issue a write is about to change, before it is sent, so the store
     *     reads it again after the write
     * @param scopes the scope of each of the project's repositories, by its name, which an issue is
     *     made in
     */
    public IssuesBoardWriter(
            final IssuesReader issues,
            final Supplier<ForgeAccess> accesses,
            final String board,
            final Touched touched,
            final Function<String, String> scopes) {
        this.issues = Objects.requireNonNull(issues, "issues");
        this.accesses = Objects.requireNonNull(accesses, "accesses");
        this.board = Objects.requireNonNull(board, "board");
        this.touched = Objects.requireNonNull(touched, "touched");
        this.scopes = Objects.requireNonNull(scopes, "scopes");
    }

    @Override
    public void save(final Snapshot current, final Revision revision, final Writes writes) {
        save(current, Against.of(revision), writes, ReadBefore.none(current));
    }

    @Override
    public void save(final Snapshot current, final Basis basis, final Writes writes) {
        save(current, Against.of(basis), writes, ReadBefore.none(current));
    }

    @Override
    public void save(
            final Snapshot current, final Basis basis, final Writes writes, final ReadBefore read) {
        save(current, Against.of(basis), writes, read);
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
        plan.reasonsRead = read.reasons();
        plan.readBefore = read;
        writes.issues()
                .forEach((id, state) -> plan.state(id, issueItem(current, id), state, false));
        writes.workers()
                .forEach(
                        (id, worker) ->
                                plan.option(
                                        id,
                                        issueItem(current, id),
                                        FieldNames.WORKER,
                                        worker == Worker.MANUAL ? "Manual" : "Agent"));
        writes.stories()
                .forEach((id, state) -> plan.state(id, storyItem(current, id), state, true));
        writes.priorities()
                .forEach((id, priority) -> plan.priority(id, storyItem(current, id), priority));
        writes.issueReasons()
                .forEach((id, reason) -> plan.closing(id, issueItem(current, id), reason));
        writes.storyReasons()
                .forEach((id, reason) -> plan.closing(id, storyItem(current, id), reason));
        plan.write(access());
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
        final ForgeAccess access = access();
        final Set<String> found = plan.standing(access, plan.closings, ClosingComment::keeps);
        final Map<String, Boolean> standing = new LinkedHashMap<>();
        plan.closings.keySet().forEach(id -> standing.put(id, found.contains(id)));
        return standing;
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
            completes(current, id, verdict.from(), verdict.to());
            plan.state(id, item, verdict.to(), false);
            final String reason = verdict.reason();
            if (reason != null) {
                plan.notReady(id, item, new Writes.Reason(verdict.to(), reason));
            }
        }
        for (final StageResult.ForIssue given : result.issues()) {
            final String id = given.id();
            final ItemView item = issueItem(current, id);
            completes(current, id, given.from(), given.to());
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
                plan.text(id, item, null, body, null);
            }
        }
        if (stage != null && result.ids().size() == 1) {
            final String id = result.ids().getFirst();
            plan.stage(id, issueItem(current, id), stage);
        }
        if (workflow.states().isEmpty()) {
            throw new StoreException.NotSavable("", "the workflow names no state");
        }
        plan.write(access());
    }

    /** Refuses a stage's move of an issue that stands elsewhere or into no open state. */
    private static void completes(
            final Snapshot current, final String id, final String from, final String to) {
        final Workflow workflow = current.config().workflow();
        final Issue issue =
                current.board().issue(id).orElseThrow(() -> new StoreException.NoSuchIssue(id));
        if (!issue.state().equals(from)) {
            throw new StoreException.NotSavable(
                    id, "it stands in " + issue.state() + ", not in the state the stage completes");
        }
        if (!workflow.states().contains(to) || workflow.closed().contains(to)) {
            throw new StoreException.NotSavable(
                    id, "a result moves it to an open state of the workflow only");
        }
    }

    @Override
    public boolean setFields(
            final Snapshot current,
            final Revision revision,
            final String issue,
            final org.fuin.porelo.planner.store.Fields fields) {
        return setFields(current, Against.of(revision), issue, fields, ReadBefore.none(current));
    }

    @Override
    public boolean setFields(
            final Snapshot current,
            final Basis basis,
            final String issue,
            final org.fuin.porelo.planner.store.Fields fields) {
        return setFields(current, Against.of(basis), issue, fields, ReadBefore.none(current));
    }

    @Override
    public boolean setFields(
            final Snapshot current,
            final Basis basis,
            final String issue,
            final org.fuin.porelo.planner.store.Fields fields,
            final ReadBefore read) {
        return setFields(current, Against.of(basis), issue, fields, read);
    }

    private boolean setFields(
            final Snapshot current,
            final Against against,
            final String issue,
            final org.fuin.porelo.planner.store.Fields fields,
            final ReadBefore read) {
        fresh(current, against);
        final ItemView item = issueItem(current, issue);
        final Plan plan = new Plan(current, against);
        plan.readBefore = read;
        for (final org.fuin.porelo.planner.store.Fields.Field field : fields.named()) {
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
        plan.write(access());
        return true;
    }

    /**
     * Sets a story's sub-issues to the list in one {@code Edit} of its children at the version
     * read: the issues it no longer names leave it, the new ones hang under it, in the list's
     * order. An issue the story holds only under {@code Also needs} in its body keeps its place
     * after the sub-issues and is refused taken out, since this write does not change the body; a
     * sub-issue the board does not show under the story is kept, after those it shows.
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
        final Map<String, String> idOf = idsByReference(current);
        final List<String> subs = new ArrayList<>();
        for (final String reference : parent.subIssueIds()) {
            final String id = idOf.get(reference);
            if (id != null && found.issues().contains(id)) {
                subs.add(id);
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
        if (issues.size() < also.size()
                || !issues.subList(issues.size() - also.size(), issues.size()).equals(also)) {
            // The tracker orders sub-issues only; the board puts the body's issues after them.
            throw new StoreException.NotSavable(
                    story,
                    "the issues under Also needs in the story's body stand after its sub-issues,"
                            + " in their order, which this write does not change");
        }
        final Plan plan = new Plan(current, against);
        plan.readBefore = read;
        plan.read(story, parent);
        final List<String> wanted = new ArrayList<>();
        for (final String id : issues) {
            if (also.contains(id)) {
                continue;
            }
            final ItemView child = issueItem(current, id);
            if (!subs.contains(id)) {
                final @Nullable String holder = holderOf(current, id, story);
                if (holder != null) {
                    // It leaves that story in the same write, which changes that story too.
                    plan.read(holder, storyItem(current, holder));
                } else if (alsoNeedsHolder(current, id, story) instanceof final String lister) {
                    throw alsoNeedsRefused(story, id, lister);
                } else if (child.parentIssueId() != null) {
                    throw new StoreException.NotSavable(
                            story,
                            "the issue " + id + " has a parent on the tracker already",
                            "",
                            id);
                }
            }
            if (subs.contains(id)) {
                // It stays: read for the write's check against the board, no target of it.
                plan.peek(id, child);
            } else {
                // Its parent changes with the list, so it is a target of the write.
                plan.read(id, child);
            }
            wanted.add(child.issueId());
        }
        for (final String id : subs) {
            if (!issues.contains(id)) {
                plan.read(id, issueItem(current, id));
            }
        }
        if (wanted.equals(
                parent.subIssueIds().stream()
                        .filter(reference -> subs.contains(idOf.get(reference)))
                        .toList())) {
            return false;
        }
        plan.children(
                story, wanted, subs.stream().map(id -> issueItem(current, id).issueId()).toList());
        plan.write(access());
        return true;
    }

    @Override
    public boolean setBlockedBy(
            final Snapshot current,
            final Revision revision,
            final String issue,
            final List<String> blockedBy) {
        return setBlockedBy(
                current, Against.of(revision), Map.of(issue, blockedBy), ReadBefore.none(current));
    }

    /**
     * Sets the blockers as the revision form does; the blockers are only named, by their
     * references, and are no targets, so a change to one of them does not refuse the write.
     */
    @Override
    public boolean setBlockedBy(
            final Snapshot current,
            final Basis basis,
            final String issue,
            final List<String> blockedBy) {
        return setBlockedBy(
                current, Against.of(basis), Map.of(issue, blockedBy), ReadBefore.none(current));
    }

    @Override
    public boolean setBlockedBy(
            final Snapshot current,
            final Basis basis,
            final String issue,
            final List<String> blockedBy,
            final ReadBefore read) {
        return setBlockedBy(current, Against.of(basis), Map.of(issue, blockedBy), read);
    }

    @Override
    public boolean setBlockedBy(
            final Snapshot current, final Basis basis, final Map<String, List<String>> blockedBy) {
        return setBlockedBy(current, Against.of(basis), blockedBy, ReadBefore.none(current));
    }

    /**
     * Sets each issue's blockers in one {@code Edit} of its blockedBy at the version read; a
     * blocker that is no item of the board is kept.
     */
    private boolean setBlockedBy(
            final Snapshot current,
            final Against against,
            final Map<String, List<String>> blockers,
            final ReadBefore read) {
        fresh(current, against);
        final Plan plan = new Plan(current, against);
        plan.readBefore = read;
        blockers.forEach(
                (issue, blockedBy) -> {
                    final ItemView item = issueItem(current, issue);
                    final Issue found =
                            current.board()
                                    .issue(issue)
                                    .orElseThrow(() -> new StoreException.NoSuchIssue(issue));
                    if (Set.copyOf(found.blockedBy()).equals(Set.copyOf(blockedBy))) {
                        return;
                    }
                    final List<String> references = new ArrayList<>();
                    for (final String id : blockedBy) {
                        references.add(issueItem(current, id).issueId());
                    }
                    final List<String> shown = new ArrayList<>();
                    for (final String id : found.blockedBy()) {
                        shown.add(issueItem(current, id).issueId());
                    }
                    plan.blockers(issue, item, references, shown);
                });
        if (plan.empty()) {
            return false;
        }
        plan.write(access());
        return true;
    }

    /**
     * Sets an item's title and named parts: the new body is built from the body the board read,
     * which the write's check confirms the tracker still holds, so every byte outside the parts
     * named stays; title, body and topic labels go in one {@code Edit}.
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
        plan.write(access());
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

    /** Posts a comment on the item, refused as every call of a save is. */
    private void commented(
            final Snapshot current, final String id, final ItemView item, final String text) {
        final ForgeAccess access = access();
        final Refusals refusals = new Refusals(current, Against.NONE);
        refusals.lend(access);
        touch(item);
        refusals.write(id, item.repository(), () -> issues.comment(access, item.issueId(), text));
    }

    /**
     * Makes the issue in its repository, on the board, under its story last and with its fields, in
     * one {@code Create}; a creation the tracker left unfinished after the issue exists is finished
     * on that issue, and an issue an earlier try of the same creation left is taken, never made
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
        final Creation adding = new Creation(current, against);
        // Without a priority of its own an issue takes the Medium a new issue has in Git.
        final Creation.Planned planned =
                adding.issue(issue, Objects.requireNonNullElse(issue.priority(), "Medium"));
        final ForgeAccess access = access();
        if (against.basis() != null && story != null) {
            // The story it is hung into is its one target, checked before anything is made.
            final Plan check = new Plan(current, against);
            check.read(Objects.requireNonNull(storyId), story);
            check.readUnchanged(access);
        }
        return adding.place(access, planned, story == null ? null : story.issueId());
    }

    /**
     * Makes the story of the issue type Story with its Priority and Rank, then each issue in the
     * idea's order under it, each with its fields, before the next one is made. A creation cut off
     * midway is finished by sending it again: what the earlier try made is taken, never made twice.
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
        final Creation adding = new Creation(current, against);
        final Creation.Planned story = adding.story(idea, "");
        final List<Creation.Planned> planned = new ArrayList<>();
        idea.issues().forEach(issue -> planned.add(adding.issue(issue, idea.priority())));
        // An idea changes no existing item, so it has no target to check.
        final ForgeAccess access = access();
        adding.under = List.copyOf(planned);
        final String storyId = adding.place(access, story, null);
        final String storyReference = Objects.requireNonNull(adding.reference(storyId));
        final List<String> ids = new ArrayList<>();
        for (final Creation.Planned issue : planned) {
            ids.add(adding.place(access, issue, storyReference));
        }
        return new IdeaIds(storyId, ids);
    }

    /**
     * Makes the story of the issue type Story, as an idea's story is made, its body carrying the
     * request's marker, then hangs the issues under it in the story's order in one {@code Edit} of
     * its children. Before the story is made, every issue is refused that the board lacks, that is
     * closed, or that hangs under another parent on the tracker, and every one is read again and
     * checked unchanged. A creation cut off after the story was made is finished by sending it
     * again: the story carrying the marker is taken, never made twice.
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
        final Workflow workflow = current.config().workflow();
        final String marker = story.marker();
        final @Nullable String taken = markedStory(current, marker);
        final List<String> references = new ArrayList<>();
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
            final @Nullable String holder = holderOf(current, id, taken == null ? "" : taken);
            if (holder != null) {
                // The issue leaves that story in the same write, which changes that story too.
                plan.read(holder, storyItem(current, holder));
            } else if (alsoNeedsHolder(current, id, taken == null ? "" : taken)
                    instanceof final String also) {
                throw alsoNeedsRefused("", id, also);
            } else if (item.parentIssueId() != null
                    && (taken == null
                            || !item.parentIssueId()
                                    .equals(
                                            Objects.requireNonNull(current.items().get(taken))
                                                    .issueId()))) {
                final String named =
                        idsByReference(current)
                                .getOrDefault(item.parentIssueId(), item.parentIssueId());
                throw new StoreException.InStory(
                        id, named, "existing[" + story.existing().indexOf(id) + "]");
            }
            references.add(item.issueId());
        }
        if (taken != null) {
            // A story an earlier try made is read again too, so nothing hung under it since the
            // board was read is missed.
            plan.read(taken, Objects.requireNonNull(current.items().get(taken)));
        }
        final ForgeAccess access = access();
        final Map<String, TrackerIssue> read = plan.readUnchanged(access);
        final Creation adding = new Creation(current, against);
        final String storyId;
        final TrackerIssue made;
        if (taken != null) {
            storyId = taken;
            made = Objects.requireNonNull(read.get(taken));
        } else {
            final Creation.Planned planned =
                    adding.story(
                            new NewIdea(
                                    story.title(),
                                    story.gain(),
                                    story.test(),
                                    story.priority(),
                                    List.of()),
                            marker);
            storyId = adding.place(access, planned, null);
            made = adding.issueMade(Objects.requireNonNull(adding.reference(storyId)));
        }
        if (!made.children().equals(references)) {
            final List<String> children = new ArrayList<>(references);
            made.children().stream().filter(c -> !references.contains(c)).forEach(children::add);
            adding.edit(
                    access,
                    storyId,
                    made,
                    new IssueChanges(
                            null, null, null, null, null, null, null, null, children, null));
        }
        return new IdeaIds(storyId, story.existing());
    }

    /** The story of the board whose body carries the request's marker, or null. */
    private static @Nullable String markedStory(final Snapshot current, final String marker) {
        if (marker.isBlank()) {
            return null;
        }
        for (final Map.Entry<String, ItemView> entry : current.items().entrySet()) {
            final ItemView item = entry.getValue();
            if (IssueMapping.isStory(item) && item.open() && item.body().contains(marker)) {
                return entry.getKey();
            }
        }
        return null;
    }

    /**
     * Reads the issue by its reference right before the write and refuses it, writing nothing, when
     * the tracker holds it on the board already, or it is gone, closed, or moved to another
     * repository; and when the board read after the add would show it, or an item it blocks, only
     * as a warned issue no work starts on. Then it is added to the board with its values in one
     * {@code BoardWrite}.
     */
    @Override
    public void addUnlistedIssue(
            final Snapshot current, final Revision revision, final String issue) {
        addUnlistedIssue(current, Against.of(revision), issue);
    }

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
        final Snapshot.Unlisted offered = unlisted(current, repository, number);
        if (held == null || offered == null || (seen != null && !seen.equals(held.version()))) {
            throw changed(current, against, issue);
        }
        final ForgeAccess access = access();
        final Refusals refusals = new Refusals(current, against);
        refusals.lend(access);
        final TrackerIssue read;
        try {
            read = refusals.call(issue, repository, () -> issues.issue(access, offered.nodeId()));
        } catch (final ForgeIssuesRefused gone) {
            if (gone.reason() == ForgeIssuesRefused.Reason.NO_SUCH_ISSUE) {
                throw new StoreException.NoSuchIssue(issue);
            }
            throw gone;
        }
        final boolean story = IssueMapping.STORY_TYPE.equals(read.type());
        if (onBoard(current, read)
                || onTrackerBoard(refusals, access, issue, repository, read.reference())
                || !OPEN.equals(read.state())
                || read.number() == null
                || read.number() != number
                || !Objects.equals(scopes.apply(repository), read.scope())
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
        checkParent(current, issue, repository, story, read.parent());
        checkBlockers(current, issue, read.blockedBy());
        if (story) {
            checkBlocksNoIssue(current, issue, read.reference());
        }
        final Creation adding = new Creation(current, against);
        final Map<String, String> fields = new LinkedHashMap<>();
        if (!story) {
            fields.put(
                    FieldNames.STATUS,
                    adding.option(FieldNames.STATUS, current.config().workflow().states().get(0)));
            fields.put(FieldNames.WORKER, adding.option(FieldNames.WORKER, "Manual"));
        }
        // A Priority the planner does not know is kept as it is and ranked with Medium, as the
        // board sorts it.
        final @Nullable String heldPriority = read.fields().get(FieldNames.PRIORITY);
        final String priority =
                Objects.requireNonNullElse(IssuePriority.read(heldPriority), "Medium");
        if (heldPriority == null) {
            fields.put(FieldNames.PRIORITY, IssuePriority.option(issue, priority));
        }
        adding.field(FieldNames.RANK);
        fields.put(FieldNames.RANK, Integer.toString(adding.nextRank(story, priority)));
        adding.placeOnBoard(
                access, issue, repository, read.reference(), fields, false, BoardChange.Place.ADD);
    }

    /**
     * Whether the issue stands on the tracker's board now: a person may have put it there since the
     * snapshot was read, and an add would write over the values the person gave it.
     */
    private boolean onTrackerBoard(
            final Refusals refusals,
            final ForgeAccess access,
            final String issue,
            final String repository,
            final String reference) {
        return BoardIssueReads.onBoard(
                BoardIssueReads.read(
                                List.of(reference),
                                asked ->
                                        refusals.call(
                                                issue,
                                                repository,
                                                () -> issues.boardIssues(access, board, asked)),
                                why -> notKnown(issue, why))
                        .get(reference));
    }

    /** The refusal of a write whose items' board values the tracker did not answer in full. */
    private static StoreException.NotSavable notKnown(final String id, final String why) {
        return new StoreException.NotSavable(
                id, "Its board values are not known, as " + why + ", so nothing was written");
    }

    /**
     * Whether an issue the tracker gave stands on the board the snapshot was read from: a read of
     * one issue names no board, so the snapshot's items tell it.
     */
    private static boolean onBoard(final Snapshot current, final TrackerIssue read) {
        for (final ItemView item : current.items().values()) {
            if (item.issueId().equals(read.reference())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Reads an issue the board offers as made outside the project, by its reference, and names its
     * links in the board's ids, for the rules that check its add.
     *
     * @param current the snapshot the store holds
     * @param issue the issue's tracker reference
     * @return its parent, its blockers, whether they were read whole, the project's items and the
     *     items it blocks
     * @throws StoreException.Changed if the board no longer offers it or the tracker no longer
     *     gives it
     */
    @Override
    public Dependencies.UnlistedLinks unlistedLinks(final Snapshot current, final String issue) {
        final String repository = Ids.repositoryOf(issue);
        final int number = Integer.parseInt(issue.substring(issue.lastIndexOf('#') + 1));
        final Snapshot.Unlisted offered = unlisted(current, repository, number);
        if (offered == null) {
            throw new StoreException.Changed(List.of(issue));
        }
        final ForgeAccess access = access();
        final Refusals refusals = new Refusals(current, Against.NONE);
        refusals.lend(access);
        final TrackerIssue read;
        try {
            read = refusals.call(issue, repository, () -> issues.issue(access, offered.nodeId()));
        } catch (final ForgeIssuesRefused gone) {
            if (gone.reason() == ForgeIssuesRefused.Reason.NO_SUCH_ISSUE) {
                throw new StoreException.Changed(List.of(issue));
            }
            throw gone;
        }
        final List<String> blockers = new ArrayList<>();
        for (final String blocker : read.blockedBy()) {
            blockers.add(named(current, blocker));
        }
        final Set<String> blocked = new LinkedHashSet<>();
        current.items()
                .forEach(
                        (id, item) -> {
                            if (item.blockedByIds().contains(offered.nodeId())) {
                                blocked.add(id);
                            }
                        });
        final String parent = read.parent();
        return new Dependencies.UnlistedLinks(
                parent == null ? null : named(current, parent),
                blockers,
                true,
                current.items().keySet(),
                blocked);
    }

    /**
     * An issue's board id by its reference, its Porelo id when the board offers it as made outside
     * the project, or else its reference, which names no item of the board.
     */
    private static String named(final Snapshot current, final String reference) {
        for (final Map.Entry<String, ItemView> entry : current.items().entrySet()) {
            if (entry.getValue().issueId().equals(reference)) {
                return entry.getKey();
            }
        }
        for (final Snapshot.Unlisted listed : current.unlisted()) {
            if (listed.nodeId().equals(reference)) {
                return listed.repository() + "#" + listed.number();
            }
        }
        return reference;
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

    /** The project's item of an issue by its reference, or null. */
    private static @Nullable ItemView itemOf(final Snapshot current, final String reference) {
        for (final ItemView item : current.items().values()) {
            if (item.issueId().equals(reference)) {
                return item;
            }
        }
        return null;
    }

    /** An item's id on the board. */
    private static String boardId(final ItemView item) {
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
     * an item the board does not place. A blocker that is no item leaves the issue waiting on it,
     * so it is taken.
     */
    private static void checkBlockers(
            final Snapshot current, final String issue, final List<String> blockers) {
        for (final String blocker : blockers) {
            final ItemView item = itemOf(current, blocker);
            if (item == null) {
                continue;
            }
            if (IssueMapping.isStory(item)) {
                throw new StoreException.NotSavable(
                        issue, "It is blocked by a story," + warned(Warning.BLOCKED_BY_STORY));
            }
            if (current.board().issue(boardId(item)).isEmpty()) {
                throw new StoreException.NotSavable(
                        issue,
                        "Its blocker "
                                + boardId(item)
                                + " is not on the board, as one archived, listed apart outside the"
                                + " workflow or left out,"
                                + warned(Warning.DEPENDS_ON_UNPLACED)
                                + " Repair the blocker first.");
            }
        }
    }

    /** Refuses a story that blocks an item of the project. */
    private static void checkBlocksNoIssue(
            final Snapshot current, final String issue, final String reference) {
        for (final ItemView item : current.items().values()) {
            if (item.blockedByIds().contains(reference)) {
                throw new StoreException.NotSavable(
                        issue,
                        "It blocks "
                                + boardId(item)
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
            final @Nullable String parentReference) {
        if (parentReference == null) {
            return;
        }
        final ItemView parent = itemOf(current, parentReference);
        if (parent == null) {
            String named = "its parent";
            for (final Snapshot.Unlisted listed : current.unlisted()) {
                if (listed.nodeId().equals(parentReference)) {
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
        final String named = boardId(parent);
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

    /** The refusal of a write whose item changed: by its revision or by the item's version. */
    private static StoreException changed(
            final Snapshot current, final Against against, final String id) {
        return against.basis() == null
                ? new StoreException.StaleRevision(current.board().revision().value(), id)
                : new StoreException.Changed(List.of(id));
    }

    /** The access of one write: the tracker's address and the person's token, asked once. */
    private ForgeAccess access() {
        return accesses.get();
    }

    /** Names an item as touched by the write, before a call that changes it is sent. */
    private void touch(final ItemView item) {
        touch(item.issueId(), item.repository() + "#" + item.number());
    }

    /**
     * Names an issue as touched by the write, by its reference and its board id where it is known,
     * before a call that changes it is sent.
     */
    private void touch(final String reference, final @Nullable String id) {
        touched.add(
                new Touched.Ids(
                        Set.of(reference),
                        Set.of(reference),
                        id == null ? Set.of() : Set.of(id.toLowerCase(java.util.Locale.ROOT)),
                        Set.of()));
    }

    /** The board's ids of its items, by their references. */
    private static Map<String, String> idsByReference(final Snapshot current) {
        final Map<String, String> idOf = new LinkedHashMap<>();
        current.items().forEach((id, view) -> idOf.put(view.issueId(), id));
        return idOf;
    }

    /**
     * The other story of the board whose sub-issue on the tracker an issue is, or null when it is
     * no story's or the given story's own.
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
     * Refuses a write planned on another board than the store holds, before any call; a write
     * checked by its targets' versions is not refused for a board that moved elsewhere.
     */
    private static void fresh(final Snapshot current, final Against against) {
        final Revision revision = against.revision();
        if (revision != null && !current.board().revision().equals(revision)) {
            throw new StoreException.StaleRevision(current.board().revision().value());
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
    private static ItemView storyItem(final Snapshot current, final String id) {
        final ItemView item = current.items().get(id);
        if (item == null || current.board().story(id).isEmpty()) {
            throw new StoreException.NoSuchStory(id);
        }
        return item;
    }

    /** A number as the board reads a field's value: whole without a fraction. */
    static String numberText(final double n) {
        return Double.isFinite(n) && n == Math.rint(n) && Math.abs(n) < 1e15
                ? Long.toString((long) n)
                : Double.toString(n);
    }

    /** A body as compared with an earlier try's: line ends and the ends of lines left out. */
    private static String plain(final String body) {
        return body.replace("\r\n", "\n").replace('\r', '\n').strip();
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

    /**
     * What a person's change to an item shows in, as the board and the tracker each give it: its
     * field values but the title the item holds, its parent, its sub-issues, its blockers, its
     * labels, its issue type, whether it is open, whether it was closed as not planned, its title
     * and its body.
     */
    private record Seen(
            Map<String, String> fields,
            @Nullable String parent,
            List<String> children,
            Set<String> blockers,
            Set<String> labels,
            @Nullable String type,
            boolean open,
            boolean rejected,
            String title,
            String body) {

        static Seen of(final ItemView item, final Set<String> board) {
            return new Seen(
                    TrackerFieldValues.compared(item.fields(), board),
                    item.parentIssueId(),
                    item.subIssueIds(),
                    Set.copyOf(item.blockedByIds()),
                    Set.copyOf(item.labels()),
                    item.issueType(),
                    item.open(),
                    !item.open() && IssueMapping.rejecting(item.stateReason()),
                    item.title(),
                    item.body());
        }

        static Seen of(final TrackerIssue issue, final Set<String> board) {
            return new Seen(
                    TrackerFieldValues.compared(issue.fields(), board),
                    issue.parent(),
                    issue.children(),
                    Set.copyOf(issue.blockedBy()),
                    Set.copyOf(issue.labels()),
                    issue.type(),
                    OPEN.equals(issue.state()),
                    NOT_PLANNED.equals(issue.state()),
                    issue.title(),
                    issue.body());
        }

        /** The same, without the board's values, which one issue's read does not answer. */
        Seen unboarded() {
            return new Seen(
                    Map.of(), parent, children, blockers, labels, type, open, rejected, title,
                    body);
        }

        /**
         * The same, without the parts a call wrote itself, as {@link CallReads} names them; the
         * issue type and whether it is open or rejected are no such part.
         */
        Seen without(final Set<String> own) {
            if (own.isEmpty()) {
                return this;
            }
            final Map<String, String> kept = new LinkedHashMap<>(fields);
            kept.keySet().removeIf(name -> own.contains(CallReads.FIELD + name));
            return new Seen(
                    Map.copyOf(kept),
                    own.contains(CallReads.PARENT) ? null : parent,
                    own.contains(CallReads.SUB_ISSUES) ? List.of() : children,
                    own.contains(CallReads.BLOCKERS) ? Set.of() : blockers,
                    own.contains(CallReads.LABELS) ? Set.of() : labels,
                    type,
                    open,
                    rejected,
                    own.contains(CallReads.TITLE) ? "" : title,
                    own.contains(CallReads.BODY) ? "" : body);
        }

        /**
         * Whether an item stands as the view a save is judged by shows it, but for the parts the
         * call wrote itself: on the board and archived there or not as the view, with the board's
         * values just read, and as the tracker gives the issue. One issue's read names no board, so
         * it answers none of the board's values nor whether it is on the board or archived there.
         */
        static boolean stands(
                final ItemView view,
                final TrackerIssue now,
                final @Nullable TrackerIssue placed,
                final Set<String> board,
                final Set<String> own) {
            return placed != null
                    && Boolean.TRUE.equals(placed.archived()) == view.archived()
                    && of(view, Set.of())
                            .unboarded()
                            .without(own)
                            .equals(of(now, Set.of()).unboarded().without(own))
                    && of(view, board)
                            .without(own)
                            .fields()
                            .equals(of(placed, board).without(own).fields());
        }
    }

    /**
     * Makes the calls of one write and lets the tracker's refusals out as they are, for the store's
     * refusals to judge, with two that only the write can judge: a conflict or a refusal of a
     * member before any part of the write was written is the write's refusal before writing. Any
     * failure after a part was written is wrapped in {@link BoardWriter.AfterWriting}, so it is
     * never told as a refusal that saved nothing.
     */
    private final class Refusals {

        private final Snapshot current;

        private final Against against;

        /** The repositories written to, in order. */
        final Set<String> written = new LinkedHashSet<>();

        /** The token lent to the write's calls, scrubbed from every word the tracker gave. */
        private final List<String> secrets = new ArrayList<>();

        Refusals(final Snapshot current, final Against against) {
            this.current = current;
            this.against = against;
        }

        /** Takes the token lent to the write's calls, to scrub the tracker's words of it. */
        void lend(final ForgeAccess access) {
            if (!secrets.contains(access.token())) {
                secrets.add(access.token());
            }
        }

        /** The tracker's words, free of the token. */
        String words(final @Nullable String given, final String none) {
            return given == null ? none : Scrubbed.text(given, secrets);
        }

        /** Makes a call, its failure judged as the write's. */
        <T> T call(final String id, final String repository, final Supplier<T> call) {
            try {
                return call.get();
            } catch (final RuntimeException e) {
                throw failed(e, id);
            }
        }

        /** Makes a write, counting its repository as written once it was answered. */
        <T> T write(final String id, final String repository, final Supplier<T> call) {
            final T answer = call(id, repository, call);
            written.add(repository);
            return answer;
        }

        /**
         * Judges a board write's outcomes, one per item in order: each done counts as written, then
         * the first other is thrown: refused or no such issue as not savable, naming the field;
         * unknown as a write without an answer, never sent again. Wrapped once a part of the save
         * was written.
         */
        void judge(
                final List<String> ids,
                final Map<String, ItemView> items,
                final List<BoardOutcome> outcomes) {
            @Nullable RuntimeException first = null;
            for (int at = 0; at < ids.size(); at++) {
                final String id = ids.get(at);
                final ItemView item = Objects.requireNonNull(items.get(id));
                final @Nullable BoardOutcome outcome =
                        at < outcomes.size() && outcomes.get(at).reference().equals(item.issueId())
                                ? outcomes.get(at)
                                : null;
                if (outcome != null && outcome.outcome() == BoardOutcome.Outcome.DONE) {
                    written.add(item.repository());
                } else if (first == null) {
                    first = boardRefusal(id, outcome);
                }
            }
            if (first != null) {
                throw written.isEmpty() && !(first instanceof ForgeIssuesRefused)
                        ? first
                        : new BoardWriter.AfterWriting(first);
            }
        }

        /** The failure of one item's board change that was not done. */
        private RuntimeException boardRefusal(
                final String id, final @Nullable BoardOutcome outcome) {
            if (outcome == null || outcome.outcome() == BoardOutcome.Outcome.UNKNOWN) {
                return new ForgeIssuesRefused(ForgeIssuesRefused.Reason.WRITE_OUTCOME_UNKNOWN);
            }
            if (outcome.outcome() == BoardOutcome.Outcome.NO_SUCH_ISSUE) {
                return new StoreException.NotSavable(id, "the tracker's board knows no such issue");
            }
            return new StoreException.NotSavable(
                    id, "the tracker would not hold its field " + words(outcome.field(), "values"));
        }

        /**
         * What a failed call throws: the write's refusal, or the failure, wrapped once written; a
         * write sent without an answer is wrapped too, as it may stand.
         */
        RuntimeException failed(final RuntimeException failure, final String id) {
            if (!written.isEmpty()
                    || failure instanceof ForgeIssuesRefused unknown
                            && unknown.reason()
                                    == ForgeIssuesRefused.Reason.WRITE_OUTCOME_UNKNOWN) {
                return failure instanceof BoardWriter.AfterWriting
                        ? failure
                        : new BoardWriter.AfterWriting(failure);
            }
            if (failure instanceof ForgeIssuesRefused refused) {
                if (refused.reason() == ForgeIssuesRefused.Reason.CONFLICT) {
                    return changed(current, against, id);
                }
                if (refused.reason() == ForgeIssuesRefused.Reason.REFUSED) {
                    return new StoreException.NotSavable(
                            id,
                            "the tracker would not hold its " + words(refused.field(), "change"));
                }
            }
            return failure;
        }
    }

    /**
     * One write of existing items: what it sets, by item, its comments, and the calls it makes once
     * every item was read and found unchanged.
     */
    private final class Plan {

        private final Snapshot current;

        private final Against against;

        /** What the call read already, which judges the items it names instead of a new read. */
        private ReadBefore readBefore;

        /** The items written or read, by their Porelo id, in the order first named. */
        private final Map<String, ItemView> items = new LinkedHashMap<>();

        /** The items whose own stored state the write changes, its targets. */
        private final Set<String> targets = new LinkedHashSet<>();

        /** The field values each item is given, by field name; "" clears. */
        private final Map<String, Map<String, String>> fields = new LinkedHashMap<>();

        /** The tracker's state each item moves to. */
        private final Map<String, String> states = new LinkedHashMap<>();

        private final Map<String, String> titles = new LinkedHashMap<>();

        private final Map<String, String> bodies = new LinkedHashMap<>();

        /** The topic labels each item is to carry, its other labels kept as the tracker holds. */
        private final Map<String, List<String>> topics = new LinkedHashMap<>();

        /**
         * Each story's sub-issues as the write sets them, with those the board showed under it,
         * which a sub-issue the tracker holds beyond them is kept after.
         */
        private final Map<String, List<List<String>>> children = new LinkedHashMap<>();

        /**
         * Each issue's blockers as the write sets them, with those the board showed, which a
         * blocker the tracker holds beyond them is kept beside.
         */
        private final Map<String, List<List<String>>> blockers = new LinkedHashMap<>();

        /** The reasons to keep as comments, by item, after every change. */
        private final Map<String, Writes.Reason> closings = new LinkedHashMap<>();

        /** Why a readiness check found each item not ready, kept as a comment after closings. */
        private final Map<String, Writes.Reason> notReady = new LinkedHashMap<>();

        /** Why a stage's figure cannot be added to a field, by the field's name. */
        private final Map<String, StoreException.NotSavable> stageRefused = new LinkedHashMap<>();

        private @Nullable Stage stage;

        /** Whether the comment keeping each reason stood, read before the targets. */
        private Map<String, Boolean> reasonsRead = Map.of();

        /** The items whose labels the tracker answered without the topic labels sent. */
        private final List<StoreException.LabelsNotKept> notKept = new ArrayList<>();

        private final Refusals refusals;

        Plan(final Snapshot current, final Against against) {
            this.current = current;
            this.against = against;
            this.readBefore = ReadBefore.none(current);
            this.refusals = new Refusals(current, against);
        }

        /**
         * Plans an item's move into a state: an issue's state is its {@code Status}, written unless
         * it holds that value already, with a close as done or not planned for a closed state. A
         * closed item is reopened by a move into an open state out of a closed state, out of one
         * the workflow lacks, or into the state it shows already; a move from one open state to
         * another leaves an issue the tracker has closed as it is. A story, whose issues give its
         * state, is only closed or reopened, unless no issue is left to give it.
         */
        void state(final String id, final ItemView item, final String state, final boolean story) {
            final Workflow workflow = current.config().workflow();
            if (!workflow.states().contains(state)) {
                throw new StoreException.NotSavable(id, "its state is none of the workflow");
            }
            final boolean closed = workflow.closed().contains(state);
            // The first closed state is done; any later one, such as Rejected, is not planned.
            final boolean notPlanned = closed && workflow.closed().indexOf(state) > 0;
            final String from =
                    story
                            ? current.board().story(id).map(Story::state).orElse("")
                            : current.board().issue(id).map(Issue::state).orElse("");
            if (!story || (!closed && current.board().noIssueLeft(id))) {
                if (state.equals(item.fields().get(FieldNames.STATUS))) {
                    // Held already: an earlier move of the same write is dropped.
                    final Map<String, String> own = fields.get(id);
                    if (own != null) {
                        own.remove(FieldNames.STATUS);
                    }
                } else {
                    option(id, item, FieldNames.STATUS, state);
                }
            }
            final boolean reopens = workflow.reopens(from, state);
            final boolean rejected = !item.open() && IssueMapping.rejecting(item.stateReason());
            final boolean changes =
                    closed ? item.open() || rejected != notPlanned : !item.open() && reopens;
            target(id, item);
            if (changes) {
                states.put(id, closed ? (notPlanned ? NOT_PLANNED : COMPLETED) : OPEN);
            } else {
                states.remove(id);
            }
        }

        /** Sets a select's option, refused when the board's field has no such option. */
        void option(final String id, final ItemView item, final String field, final String name) {
            known(id, field);
            final Map<String, String> options = current.config().optionIds().get(field);
            if (options != null && !options.containsKey(name)) {
                throw new StoreException.NotSavable(
                        id, "the project's field " + field + " has no option " + name);
            }
            put(id, item, field, name);
        }

        void priority(final String id, final ItemView item, final @Nullable String priority) {
            final String option = IssuePriority.option(id, priority);
            if (!option.equals(item.fields().get(FieldNames.PRIORITY))) {
                put(id, item, FieldNames.PRIORITY, option);
            }
        }

        void number(final String id, final ItemView item, final String field, final double n) {
            known(id, field);
            put(id, item, field, numberText(n));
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
                    known(id, field);
                    put(id, item, field, "");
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
                    known(id, field);
                    put(id, item, field, "");
                }
            } else if (!Integer.toString(n).equals(held)) {
                number(id, item, field, n);
            }
        }

        private void known(final String id, final String field) {
            if (!current.config().fieldIds().containsKey(field)) {
                throw new StoreException.NotSavable(id, "the project has no field " + field);
            }
        }

        private void put(
                final String id, final ItemView item, final String field, final String value) {
            target(id, item);
            fields.computeIfAbsent(id, key -> new LinkedHashMap<>()).put(field, value);
        }

        private void target(final String id, final ItemView item) {
            items.putIfAbsent(id, item);
            targets.add(id);
        }

        /** Adds an item that is read before a write and checked unchanged, as a target. */
        void read(final String id, final ItemView item) {
            target(id, item);
        }

        /**
         * Adds an item that is read before a write and compared with the board for a write given
         * the board's revision, but is no target, so a basis need not name it.
         */
        void peek(final String id, final ItemView item) {
            items.putIfAbsent(id, item);
        }

        /** Sets a title, a body, the topic labels or several of them, written in one edit. */
        void text(
                final String id,
                final ItemView item,
                final @Nullable String title,
                final @Nullable String body,
                final @Nullable List<String> topic) {
            target(id, item);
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

        /** Sets a story's sub-issues, by reference, beside those the board showed under it. */
        void children(final String id, final List<String> wanted, final List<String> shown) {
            children.put(id, List.of(List.copyOf(wanted), List.copyOf(shown)));
        }

        /** Sets an issue's blockers, by reference, beside those the board showed. */
        void blockers(
                final String id,
                final ItemView item,
                final List<String> wanted,
                final List<String> shown) {
            target(id, item);
            blockers.put(id, List.of(List.copyOf(wanted), List.copyOf(shown)));
        }

        /** Keeps a reason with an item as a comment; the item is read and checked unchanged. */
        void closing(final String id, final ItemView item, final Writes.Reason reason) {
            try {
                ClosingComment.write(reason);
            } catch (final IllegalArgumentException e) {
                throw new StoreException.NotSavable(id, "its reason " + e.getMessage());
            }
            target(id, item);
            closings.put(id, reason);
        }

        /** Keeps why a readiness check found an item not ready as a comment of its own kind. */
        void notReady(final String id, final ItemView item, final Writes.Reason reason) {
            try {
                ReadinessComment.write(reason);
            } catch (final IllegalArgumentException e) {
                throw new StoreException.NotSavable(id, "its reason " + e.getMessage());
            }
            target(id, item);
            notReady.put(id, reason);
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
            target(id, item);
            added(id, item, bases, FieldNames.MINUTES, entry.minutes());
            added(id, item, bases, FieldNames.VM_MINUTES, entry.vmMinutes());
            added(id, item, bases, FieldNames.TOKENS, StageComment.newTokens(entry));
            added(id, item, bases, FieldNames.STAGES, 1);
            stage = new Stage(id, entry.key(), comment, Map.copyOf(bases));
        }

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

        /** Whether nothing is to be written. */
        boolean empty() {
            return fields.values().stream().allMatch(Map::isEmpty)
                    && states.isEmpty()
                    && titles.isEmpty()
                    && bodies.isEmpty()
                    && topics.isEmpty()
                    && children.isEmpty()
                    && blockers.isEmpty()
                    && stage == null
                    && closings.isEmpty()
                    && notReady.isEmpty();
        }

        /**
         * Reads the board values of every item named, by reference, in as few reads as the issues
         * service allows; an item the tracker holds no more is answered null.
         */
        private Map<String, @Nullable TrackerIssue> boardIssues(
                final ForgeAccess access, final String id, final ItemView item) {
            return BoardIssueReads.read(
                    items.values().stream().map(ItemView::issueId).toList(),
                    asked ->
                            refusals.call(
                                    id,
                                    item.repository(),
                                    () -> issues.boardIssues(access, board, asked)),
                    why -> notKnown(id, why));
        }

        /** The item as the call read it, or null where the call did not read it on the board. */
        private @Nullable ItemView judged(final String id, final ItemView item) {
            return readBefore.issueIds().contains(item.issueId())
                    ? readBefore.snapshot().items().get(id)
                    : null;
        }

        /**
         * Reads every item named, and the board for its values, and refuses the write, naming what
         * changed, when one differs from the board the write was planned on, or a target from the
         * version the caller saw; writes nothing.
         *
         * @param access the tracker's address and the person's token
         * @return each item as the tracker holds it now, by its Porelo id
         */
        Map<String, TrackerIssue> readUnchanged(final ForgeAccess access) {
            refusals.lend(access);
            final Basis basis = against.basis();
            if (basis != null) {
                final List<String> missing =
                        targets.stream().filter(id -> basis.of(id) == null).sorted().toList();
                if (!missing.isEmpty()) {
                    throw new StoreException.BasisIncomplete(missing);
                }
            }
            final Map<String, TrackerIssue> reads = new LinkedHashMap<>();
            final Set<String> changed = new TreeSet<>();
            // The board values of exactly the items written, read by name, never the board whole.
            final Map.@Nullable Entry<String, ItemView> first =
                    items.isEmpty() ? null : items.entrySet().iterator().next();
            final Map<String, @Nullable TrackerIssue> onBoard =
                    first == null
                            ? Map.of()
                            : boardIssues(access, first.getKey(), first.getValue());
            final Set<String> defined = current.config().fieldIds().keySet();
            for (final Map.Entry<String, ItemView> entry : items.entrySet()) {
                final String id = entry.getKey();
                final ItemView item = entry.getValue();
                final TrackerIssue now;
                try {
                    now =
                            refusals.call(
                                    id,
                                    item.repository(),
                                    () -> issues.issue(access, item.issueId()));
                } catch (final ForgeIssuesRefused gone) {
                    if (gone.reason() != ForgeIssuesRefused.Reason.NO_SUCH_ISSUE) {
                        throw gone;
                    }
                    if (basis == null || !targets.contains(id)) {
                        throw new StoreException.NotSavable(
                                id, "it is no longer an item of the project");
                    }
                    changed.add(id);
                    continue;
                }
                final @Nullable ItemView judged = judged(id, item);
                // The call's read judges the save where it is young enough; only what the call
                // wrote itself before the save may differ from it.
                final ItemView view = judged == null ? item : judged;
                final Set<String> own =
                        judged == null
                                ? Set.of()
                                : readBefore.own().getOrDefault(item.issueId(), Set.of());
                // An issue answered off the board, or not held by the tracker, is no longer on it.
                final @Nullable TrackerIssue answered = onBoard.get(item.issueId());
                final boolean same =
                        Seen.stands(
                                view,
                                now,
                                BoardIssueReads.onBoard(answered) ? answered : null,
                                defined,
                                own);
                if (basis == null) {
                    if (!same) {
                        throw new StoreException.StaleRevision(
                                current.board().revision().value(), id);
                    }
                } else if (targets.contains(id)) {
                    final Version seen = Objects.requireNonNull(basis.of(id));
                    if (!same || !seen.equals(ItemVersions.of(view))) {
                        changed.add(id);
                    }
                }
                reads.put(id, now);
            }
            if (!changed.isEmpty()) {
                throw new StoreException.Changed(List.copyOf(changed));
            }
            return reads;
        }

        /**
         * Reads the comments the write needs to know about first, checks every item unchanged, then
         * writes: the stage's comment first, so the figures are never added without the base they
         * were added to, then each item's changes in one edit at the version read, then the
         * comments keeping reasons. A reason or a stage comment that stands already, as an earlier
         * try of the same write left it, is not written twice.
         */
        void write(final ForgeAccess access) {
            refusals.lend(access);
            final @Nullable Stage planned = stage;
            final StageComment.@Nullable Stage found =
                    planned == null ? null : stageWritten(access, planned);
            if (planned != null) {
                refuseStage(planned, found);
            }
            final Map<String, Writes.Reason> unread = new LinkedHashMap<>();
            closings.forEach(
                    (id, reason) -> {
                        if (!reasonsRead.containsKey(id)) {
                            unread.put(id, reason);
                        }
                    });
            final Set<String> closed = standing(access, unread, ClosingComment::keeps);
            final Set<String> told = standing(access, notReady, ReadinessComment::keeps);
            final Map<String, TrackerIssue> reads = readUnchanged(access);
            final Map<String, IssueChanges> edits = new LinkedHashMap<>();
            final Map<String, Map<String, String>> values = new LinkedHashMap<>();
            for (final String id : items.keySet()) {
                final IssueChanges change = changes(id, Objects.requireNonNull(reads.get(id)));
                if (change != null) {
                    edits.put(id, change);
                }
                final Map<String, String> board = boardValues(id, planned, found);
                if (!board.isEmpty()) {
                    values.put(id, board);
                }
            }
            if (planned != null && found == null) {
                final ItemView item = Objects.requireNonNull(items.get(planned.id()));
                touch(item);
                refusals.write(
                        planned.id(),
                        item.repository(),
                        () -> issues.comment(access, item.issueId(), planned.comment()));
            }
            edits.forEach(
                    (id, change) -> {
                        final ItemView item = Objects.requireNonNull(items.get(id));
                        final TrackerIssue now = Objects.requireNonNull(reads.get(id));
                        touch(item);
                        final TrackerIssue answered =
                                refusals.write(
                                        id,
                                        item.repository(),
                                        () ->
                                                issues.edit(
                                                        access,
                                                        item.issueId(),
                                                        change,
                                                        now.version()));
                        final List<String> labels = change.labels();
                        if (labels != null && !TopicLabels.same(answered.labels(), labels)) {
                            notKept.add(new StoreException.LabelsNotKept(item.repository(), id));
                        }
                    });
            final List<String> valued = new ArrayList<>(values.keySet());
            for (int from = 0; from < valued.size(); from += MOST_BOARD_CHANGES) {
                final List<String> chunk =
                        valued.subList(from, Math.min(valued.size(), from + MOST_BOARD_CHANGES));
                final List<BoardChange> sent = new ArrayList<>();
                for (final String id : chunk) {
                    touch(Objects.requireNonNull(items.get(id)));
                    sent.add(
                            new BoardChange(
                                    Objects.requireNonNull(items.get(id)).issueId(),
                                    BoardChange.Place.KEEP,
                                    Objects.requireNonNull(values.get(id))));
                }
                final List<BoardOutcome> outcomes =
                        refusals.call(
                                chunk.get(0),
                                Objects.requireNonNull(items.get(chunk.get(0))).repository(),
                                () -> issues.boardWrite(access, board, sent));
                refusals.judge(chunk, items, outcomes);
            }
            closings.forEach(
                    (id, reason) -> {
                        final @Nullable Boolean before = reasonsRead.get(id);
                        if (!(before != null ? before : closed.contains(id))) {
                            post(access, id, ClosingComment.write(reason));
                        }
                    });
            notReady.forEach(
                    (id, reason) -> {
                        if (!told.contains(id)) {
                            post(access, id, ReadinessComment.write(reason));
                        }
                    });
            if (!notKept.isEmpty()) {
                // Everything else stands; the labels alone were left out.
                throw notKept.get(0);
            }
        }

        private void post(final ForgeAccess access, final String id, final String text) {
            final ItemView item = Objects.requireNonNull(items.get(id));
            touch(item);
            refusals.write(
                    id, item.repository(), () -> issues.comment(access, item.issueId(), text));
        }

        /**
         * The board's field values of one item, which a board write sets: a field a standing
         * stage's figures were added to is left out.
         */
        private Map<String, String> boardValues(
                final String id,
                final @Nullable Stage planned,
                final StageComment.@Nullable Stage found) {
            final Map<String, String> values =
                    new LinkedHashMap<>(fields.getOrDefault(id, Map.of()));
            if (planned != null && found != null && planned.id().equals(id)) {
                values.keySet().removeIf(field -> added(field, planned, found));
            }
            return values;
        }

        /**
         * The changes of one item but its board's field values, as one edit, or null when it has
         * none.
         */
        private @Nullable IssueChanges changes(final String id, final TrackerIssue now) {
            final @Nullable String state = states.get(id);
            if (state != null && !now.transitions().contains(state)) {
                throw new StoreException.NotSavable(
                        id, "the tracker does not move it from " + now.state() + " to " + state);
            }
            final @Nullable List<String> topic = topics.get(id);
            final @Nullable List<String> labels =
                    topic == null ? null : TopicLabels.after(now.labels(), topic);
            final @Nullable List<List<String>> sub = children.get(id);
            final @Nullable List<String> kids =
                    sub == null ? null : kept(sub.get(0), sub.get(1), now.children());
            final @Nullable List<List<String>> block = blockers.get(id);
            final @Nullable List<String> blocked =
                    block == null ? null : kept(block.get(0), block.get(1), now.blockedBy());
            if (state == null
                    && titles.get(id) == null
                    && bodies.get(id) == null
                    && labels == null
                    && kids == null
                    && blocked == null) {
                return null;
            }
            return new IssueChanges(
                    titles.get(id),
                    bodies.get(id),
                    state,
                    null,
                    labels,
                    null,
                    null,
                    null,
                    kids,
                    blocked);
        }

        /** The references wanted but those taken away since, then those the board did not show. */
        private static List<String> kept(
                final List<String> wanted, final List<String> shown, final List<String> held) {
            // The write changes the list by what it adds and takes away; one it leaves as shown
            // stays as the tracker holds it, so a list the call changed since is not undone.
            final List<String> all = new ArrayList<>();
            for (final String reference : wanted) {
                if (!shown.contains(reference) || held.contains(reference)) {
                    all.add(reference);
                }
            }
            for (final String reference : held) {
                if (!shown.contains(reference) && !all.contains(reference)) {
                    all.add(reference);
                }
            }
            return all;
        }

        /**
         * Whether a summed field of a stage that stands already holds its figures: always for a
         * comment that names no base; else unless the field still stands at the base the comment
         * names, so a save cut off before the field took its sum adds it once.
         */
        private boolean added(
                final String field, final Stage planned, final StageComment.Stage found) {
            if (!SUMMED.contains(field)) {
                return false;
            }
            final StageComment.@Nullable Base before = found.base();
            if (before == null) {
                return true;
            }
            final double was =
                    switch (field) {
                        case FieldNames.MINUTES -> before.minutes();
                        case FieldNames.VM_MINUTES -> before.vmMinutes();
                        case FieldNames.TOKENS -> before.tokens();
                        default -> before.stages();
                    };
            final Double is = planned.bases().get(field);
            return is == null || Double.compare(was, is) != 0;
        }

        /** Raises a stage's held refusal where the save would write its field. */
        private void refuseStage(final Stage planned, final StageComment.@Nullable Stage found) {
            for (final Map.Entry<String, StoreException.NotSavable> refusal :
                    stageRefused.entrySet()) {
                if (found == null || !added(refusal.getKey(), planned, found)) {
                    throw refusal.getValue();
                }
            }
        }

        /** The items on which a comment keeping their reason stands already. */
        Set<String> standing(
                final ForgeAccess access,
                final Map<String, Writes.Reason> reasons,
                final BiPredicate<String, Writes.Reason> keeps) {
            final Set<String> found = new HashSet<>();
            reasons.forEach(
                    (id, reason) -> {
                        if (holds(
                                access,
                                id,
                                body -> keeps.test(body, reason),
                                "whether its reason stands")) {
                            found.add(id);
                        }
                    });
            return found;
        }

        /** The stage's comment as it stands on its issue already, found by its key, or null. */
        private StageComment.@Nullable Stage stageWritten(
                final ForgeAccess access, final Stage written) {
            final StageComment.Stage[] found = new StageComment.Stage[1];
            holds(
                    access,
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
         * Whether one of an item's comments is found, reading its comments to the last page. A page
         * of none before a next one, a blank cursor and a cursor the tracker gave before would
         * never end the read, and are refused.
         */
        private boolean holds(
                final ForgeAccess access,
                final String id,
                final Predicate<String> found,
                final String sought) {
            final ItemView item = Objects.requireNonNull(items.get(id));
            final Set<String> cursors = new HashSet<>();
            @Nullable String cursor = null;
            while (true) {
                final @Nullable String from = cursor;
                final CommentPage page =
                        refusals.call(
                                id,
                                item.repository(),
                                () -> issues.issueComments(access, item.issueId(), from));
                for (final TrackerComment comment : page.comments()) {
                    if (found.test(comment.body())) {
                        return true;
                    }
                }
                cursor = page.cursor();
                if (cursor == null) {
                    return false;
                }
                if (page.comments().isEmpty() || cursor.isBlank() || !cursors.add(cursor)) {
                    throw new StoreException.NotSavable(id, SAME_COMMENTS + sought);
                }
            }
        }
    }

    /**
     * A stage to keep as a comment with the figures added to its issue's fields.
     *
     * @param id the issue's id
     * @param key the stage's key
     * @param comment the comment's text
     * @param bases the number fields its figures are added to, by name
     */
    private record Stage(String id, String key, String comment, Map<String, Double> bases) {}

    /**
     * One write that adds new issues: every part is checked before the first call, then each is
     * made in one {@code Create} with its board, fields and parent. A {@code Create} the tracker
     * answers {@code Refused} for a step after the issue exists is finished on that issue; an issue
     * an earlier try left, open with the title and body planned and not on the board or without the
     * values planned, is taken and finished, never made twice.
     */
    private final class Creation {

        private final Snapshot current;

        private final Refusals refusals;

        /**
         * The last rank given, by kind and priority, so the items of one write follow each other.
         */
        private final Map<String, Integer> ranks = new LinkedHashMap<>();

        /** The issues made or taken by this write, by Porelo id, as the tracker answered them. */
        private final Map<String, TrackerIssue> made = new LinkedHashMap<>();

        /** The issues planned under the story this write makes, empty for any other write. */
        private List<Planned> under = List.of();

        /** The login the token stands for, once asked; empty when the tracker does not say. */
        private @Nullable String login;

        private boolean loginAsked;

        Creation(final Snapshot current, final Against against) {
            this.current = current;
            this.refusals = new Refusals(current, against);
        }

        /** An issue to make, with its values. */
        record Planned(
                String repository,
                String title,
                String body,
                boolean story,
                List<String> labels,
                Map<String, String> fields) {}

        /** Plans a new issue in its requested state, or the workflow's first. */
        Planned issue(final NewIssue issue, final String priority) {
            final String repository = issue.repository();
            if (!current.config().names().contains(repository)) {
                throw new StoreException.NotSavable(
                        "", repository + " is no repository of the project");
            }
            final String body = NewItemTexts.issueBody(issue);
            final Map<String, String> values = new LinkedHashMap<>();
            final String asked = issue.state();
            final String state =
                    asked == null ? current.config().workflow().states().get(0) : asked;
            if (!current.config().workflow().states().contains(state)
                    || current.config().workflow().closed().contains(state)) {
                throw new StoreException.NotSavable(
                        "", "a new issue starts in an open state of the workflow");
            }
            values.put(FieldNames.STATUS, option(FieldNames.STATUS, state));
            final String size = issue.size();
            if (size != null) {
                values.put(FieldNames.SIZE, option(FieldNames.SIZE, size));
            }
            final Integer estimate = issue.estimateMinutes();
            if (estimate != null) {
                field(FieldNames.ESTIMATE);
                values.put(FieldNames.ESTIMATE, Integer.toString(estimate));
            }
            values.put(
                    FieldNames.WORKER,
                    option(
                            FieldNames.WORKER,
                            issue.worker() == Worker.MANUAL ? "Manual" : "Agent"));
            values.put(FieldNames.PRIORITY, IssuePriority.option("", priority));
            field(FieldNames.RANK);
            values.put(FieldNames.RANK, Integer.toString(nextRank(false, priority)));
            return planned(repository, issue.title().strip(), body, false, issue.labels(), values);
        }

        /**
         * Plans a story in the project's own repository, of the issue type Story, without Status.
         */
        Planned story(final NewIdea idea, final String marker) {
            final String body = NewItemTexts.storyBody(idea, marker);
            final Map<String, String> values = new LinkedHashMap<>();
            values.put(FieldNames.PRIORITY, IssuePriority.option("", idea.priority()));
            field(FieldNames.RANK);
            values.put(FieldNames.RANK, Integer.toString(nextRank(true, idea.priority())));
            return planned(
                    current.config().own(), idea.title().strip(), body, true, List.of(), values);
        }

        private Planned planned(
                final String repository,
                final String title,
                final String body,
                final boolean story,
                final List<String> labels,
                final Map<String, String> fields) {
            if (body.length() > BodySections.LONGEST) {
                throw new StoreException.NotSavable(
                        "", "the body of a new issue is longer than the tracker takes");
            }
            return new Planned(
                    repository, title, body, story, List.copyOf(labels), Map.copyOf(fields));
        }

        /** A select's option, refused when the board's field has none of that name. */
        String option(final String field, final String name) {
            field(field);
            final Map<String, String> options = current.config().optionIds().get(field);
            if (options != null && !options.containsKey(name)) {
                throw new StoreException.NotSavable(
                        "", "the project's field " + field + " has no option " + name);
            }
            return name;
        }

        /** Refuses a field the board does not have. */
        void field(final String field) {
            if (!current.config().fieldIds().containsKey(field)) {
                throw new StoreException.NotSavable("", "the project has no field " + field);
            }
        }

        /** The rank after the last item of a kind and priority, and after those this write gave. */
        int nextRank(final boolean story, final String priority) {
            final String key = story + "\n" + priority;
            final int next =
                    Math.min(
                            ranks.computeIfAbsent(
                                            key,
                                            k ->
                                                    NewItemTexts.highestRank(
                                                            current.items().values(),
                                                            story,
                                                            priority))
                                    + 1,
                            IssueMapping.MOST_RANK);
            ranks.put(key, next);
            return next;
        }

        /** The reference of an issue this write made or took, by its Porelo id, or null. */
        @Nullable String reference(final String id) {
            final TrackerIssue issue = made.get(id);
            return issue == null ? null : issue.reference();
        }

        /** The issue this write made or took, by its reference, as the tracker answered it. */
        TrackerIssue issueMade(final String reference) {
            for (final TrackerIssue issue : made.values()) {
                if (issue.reference().equals(reference)) {
                    return issue;
                }
            }
            throw new IllegalStateException("No issue of this write has that reference");
        }

        /**
         * Makes the issue on the board under the parent with its values, or takes and finishes the
         * one an earlier try left.
         *
         * @param access the tracker's address and the person's token
         * @param planned the issue
         * @param parent the parent's reference, or null for none
         * @return its Porelo id
         */
        String place(
                final ForgeAccess access, final Planned planned, final @Nullable String parent) {
            refusals.lend(access);
            final @Nullable String taken = madeBefore(access, planned, parent);
            if (taken != null) {
                return finish(access, planned, taken, parent);
            }
            final String scope = scopes.apply(planned.repository());
            final org.fuin.porelo.issues.api.NewIssue asked =
                    new org.fuin.porelo.issues.api.NewIssue(
                            planned.title(),
                            planned.body(),
                            planned.story() ? IssueMapping.STORY_TYPE : null,
                            planned.labels(),
                            List.of(),
                            planned.fields(),
                            parent,
                            List.of(),
                            board);
            final TrackerIssue answered;
            try {
                answered = issues.create(access, scope, asked);
            } catch (final ForgeIssuesRefused refused) {
                final @Nullable String reference = refused.reference();
                if (refused.reason() == ForgeIssuesRefused.Reason.REFUSED && reference != null) {
                    // The issue exists: its later steps are finished on it, never made again.
                    touch(reference, null);
                    refusals.written.add(planned.repository());
                    return finish(access, planned, reference, parent);
                }
                throw refusals.failed(refused, "");
            } catch (final RuntimeException e) {
                throw refusals.failed(e, "");
            }
            refusals.written.add(planned.repository());
            touch(answered.reference(), planned.repository() + "#" + answered.number());
            return idOf(planned, answered);
        }

        private String idOf(final Planned planned, final TrackerIssue answered) {
            final Long number = answered.number();
            if (number == null) {
                throw new StoreException.PartlySaved(
                        planned.repository(),
                        List.copyOf(refusals.written),
                        "The tracker made an issue without a number, which the board cannot name");
            }
            final String id = planned.repository() + "#" + number;
            made.put(id, answered);
            return id;
        }

        /**
         * Finishes an issue that exists: places it on the board with its values where it is not,
         * then sets the values and the parent it lacks in one edit at the version read.
         */
        private String finish(
                final ForgeAccess access,
                final Planned planned,
                final String reference,
                final @Nullable String parent) {
            refusals.written.add(planned.repository());
            TrackerIssue now =
                    refusals.call("", planned.repository(), () -> issues.issue(access, reference));
            final boolean placed = !onBoard(current, now);
            if (placed) {
                placeOnBoard(
                        access,
                        "",
                        planned.repository(),
                        reference,
                        planned.fields(),
                        true,
                        BoardChange.Place.ADD);
                now =
                        refusals.call(
                                "", planned.repository(), () -> issues.issue(access, reference));
            }
            final Map<String, String> lacking = new LinkedHashMap<>();
            final TrackerIssue held = now;
            // The add just made set every value, which one issue's read does not answer.
            if (!placed) {
                planned.fields()
                        .forEach(
                                (field, value) -> {
                                    if (!value.equals(held.fields().get(field))) {
                                        lacking.put(field, value);
                                    }
                                });
            }
            if (parent != null && !parent.equals(now.parent())) {
                now =
                        edit(
                                access,
                                "",
                                now,
                                new IssueChanges(
                                        null, null, null, null, null, null, null, parent, null,
                                        null));
            }
            if (!lacking.isEmpty()) {
                // The board's fields are set by a board write alone.
                placeOnBoard(
                        access,
                        "",
                        planned.repository(),
                        reference,
                        lacking,
                        true,
                        BoardChange.Place.KEEP);
                now =
                        refusals.call(
                                "", planned.repository(), () -> issues.issue(access, reference));
            }
            return idOf(planned, now);
        }

        /** Edits an issue this write made or took at the version given; it exists, so it wrote. */
        TrackerIssue edit(
                final ForgeAccess access,
                final String id,
                final TrackerIssue now,
                final IssueChanges changes) {
            refusals.lend(access);
            touch(now.reference(), null);
            refusals.written.add(repositoryOf(now));
            return refusals.write(
                    id,
                    repositoryOf(now),
                    () -> issues.edit(access, now.reference(), changes, now.version()));
        }

        private String repositoryOf(final TrackerIssue issue) {
            for (final String name : current.config().names()) {
                if (scopes.apply(name).equals(issue.scope())) {
                    return name;
                }
            }
            return current.config().own();
        }

        /**
         * Places an issue on the board, or keeps it there, with its values in one board write; an
         * outcome other than done refuses, partly saved when the issue was made by this write.
         */
        void placeOnBoard(
                final ForgeAccess access,
                final String id,
                final String repository,
                final String reference,
                final Map<String, String> fields,
                final boolean made,
                final BoardChange.Place place) {
            refusals.lend(access);
            touch(reference, id.isEmpty() ? null : id);
            final List<BoardOutcome> outcomes =
                    refusals.call(
                            id,
                            repository,
                            () ->
                                    issues.boardWrite(
                                            access,
                                            board,
                                            List.of(new BoardChange(reference, place, fields))));
            // An outcome for another issue than the one sent answers nothing of it.
            final BoardOutcome outcome =
                    outcomes.isEmpty() || !outcomes.get(0).reference().equals(reference)
                            ? null
                            : outcomes.get(0);
            if (outcome != null && outcome.outcome() == BoardOutcome.Outcome.DONE) {
                refusals.written.add(repository);
                return;
            }
            final String what =
                    outcome == null
                            ? "the tracker answered no outcome of the board's write"
                            : switch (outcome.outcome()) {
                                case REFUSED ->
                                        "the tracker would not hold its "
                                                + refusals.words(outcome.field(), "add");
                                case NO_SUCH_ISSUE -> "the tracker knows no such issue";
                                case UNKNOWN ->
                                        "the tracker took the board's write without answering"
                                                + " whether it was made";
                                case DONE -> "";
                            };
            if (outcome == null || outcome.outcome() == BoardOutcome.Outcome.UNKNOWN) {
                // It may stand: never sent again, the store reads the board anew.
                throw new BoardWriter.AfterWriting(
                        new ForgeIssuesRefused(ForgeIssuesRefused.Reason.WRITE_OUTCOME_UNKNOWN));
            }
            if (made || !refusals.written.isEmpty()) {
                throw new StoreException.PartlySaved(
                        repository,
                        List.copyOf(refusals.written),
                        "The board's write of the issue "
                                + refusals.words(reference, "")
                                + " was not done: "
                                + what);
            }
            throw outcome.outcome() == BoardOutcome.Outcome.NO_SUCH_ISSUE
                    ? new StoreException.NoSuchIssue(id)
                    : new StoreException.NotSavable(id, what);
        }

        /**
         * The issue an earlier try of this write left: one open issue of the same repository, title
         * and body, not taken by this write yet, that the board shows under the planned parent, or
         * under none where a parent is planned or values are lacking; for a story, one that lacks
         * values or that an issue planned under it has no complete issue alike under; or one
         * offered outside the board that the person opened. Null when there is none, and partly
         * saved for several alike.
         */
        private @Nullable String madeBefore(
                final ForgeAccess access, final Planned planned, final @Nullable String parent) {
            final List<String> same = new ArrayList<>();
            for (final ItemView item : current.items().values()) {
                if (item.open()
                        && alike(item, planned)
                        && !made.containsKey(boardId(item))
                        && left(item, planned, parent)) {
                    same.add(item.issueId());
                }
            }
            for (final Snapshot.Unlisted listed : current.unlisted()) {
                if (listed.repository().equals(planned.repository())
                        && listed.title().equals(planned.title())
                        && itemOf(current, listed.nodeId()) == null
                        && !made.containsKey(listed.repository() + "#" + listed.number())) {
                    final TrackerIssue read;
                    try {
                        read =
                                refusals.call(
                                        "",
                                        planned.repository(),
                                        () -> issues.issue(access, listed.nodeId()));
                    } catch (final ForgeIssuesRefused gone) {
                        if (gone.reason() == ForgeIssuesRefused.Reason.NO_SUCH_ISSUE) {
                            continue;
                        }
                        throw gone;
                    }
                    final @Nullable String mine = login(access);
                    if (OPEN.equals(read.state())
                            && plain(read.body()).equals(plain(planned.body()))
                            && (mine == null
                                    || read.author() == null
                                    || mine.equals(read.author()))) {
                        same.add(read.reference());
                    }
                }
            }
            if (same.size() > 1) {
                throw new StoreException.PartlySaved(
                        planned.repository(),
                        List.copyOf(refusals.written),
                        "the person holds "
                                + same.size()
                                + " open issues with the title and body of a new one in "
                                + planned.repository()
                                + ", so none of them is taken as an earlier try's");
            }
            return same.isEmpty() ? null : same.get(0);
        }

        /** Whether an item has the planned issue's repository, title and body. */
        private boolean alike(final ItemView item, final Planned planned) {
            return item.repository().equals(planned.repository())
                    && item.title().equals(planned.title())
                    && plain(item.body()).equals(plain(planned.body()))
                    && IssueMapping.isStory(item) == planned.story();
        }

        /** Whether an item holds every value planned. */
        private static boolean complete(final ItemView item, final Planned planned) {
            return planned.fields().entrySet().stream()
                    .allMatch(value -> value.getValue().equals(item.fields().get(value.getKey())));
        }

        /** Whether an alike item stands as an earlier try of this write leaves one. */
        private boolean left(
                final ItemView item, final Planned planned, final @Nullable String parent) {
            if (planned.story()) {
                return !complete(item, planned) || cutOff(item.issueId());
            }
            final @Nullable String held = item.parentIssueId();
            if (parent != null) {
                return parent.equals(held) || held == null;
            }
            return held == null && !complete(item, planned);
        }

        /** Whether an issue planned under a story has no complete issue alike under it. */
        private boolean cutOff(final String story) {
            for (final Planned issue : under) {
                boolean there = false;
                for (final ItemView item : current.items().values()) {
                    if (story.equals(item.parentIssueId())
                            && alike(item, issue)
                            && complete(item, issue)) {
                        there = true;
                        break;
                    }
                }
                if (!there) {
                    return true;
                }
            }
            return false;
        }

        /** The login the token stands for, or null when the tracker does not say. */
        private @Nullable String login(final ForgeAccess access) {
            if (!loginAsked) {
                loginAsked = true;
                try {
                    login = issues.account(access).login();
                } catch (final RuntimeException unknown) {
                    // A tracker that shows no account leaves the issue's author unchecked.
                    login = null;
                }
            }
            return login;
        }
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
}
