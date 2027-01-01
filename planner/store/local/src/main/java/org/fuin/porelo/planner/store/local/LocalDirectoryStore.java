package org.fuin.porelo.planner.store.local;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.BoardIndex;
import org.fuin.porelo.planner.store.CallPhases;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.NewIdea;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.RunFigures;
import org.fuin.porelo.planner.store.StageEntry;
import org.fuin.porelo.planner.store.StageResult;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.StoryFromIssues;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.TextFormat;
import org.fuin.porelo.planner.store.TopicLabels;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.TrackedStores;
import org.fuin.porelo.planner.store.Tracker;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.files.DiskForce;
import org.fuin.porelo.planner.store.files.FileProjectLock;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.planner.store.files.ProjectLock;
import org.fuin.porelo.planner.store.issues.BodySections;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.fuin.porelo.planner.store.issues.FiguresChange;
import org.fuin.porelo.planner.store.issues.FiguresEntry;
import org.fuin.porelo.planner.store.issues.IssueMapping;
import org.fuin.porelo.planner.store.issues.ItemView;
import org.fuin.porelo.planner.store.issues.NewItemTexts;
import org.fuin.porelo.planner.store.issues.PriorityOptions;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A project's stories and issues as Markdown files in one directory on the person's computer,
 * outside every repository: one file {@code <repository>-<number>.md} per item, with the fields,
 * body sections and stage entries a tracker's item has. Nothing is committed and no forge is asked.
 *
 * <p>Every read and every write checks the directory again - absolute, the account's alone, reached
 * through no link - and never makes it. Reads and writes hold a lock file inside it, so two
 * planners never interleave; a write reads the files again under the lock and refuses a save whose
 * revision no longer matches, writes every changed file to a temporary one first, forces it to the
 * disk and then moves each into place, and forces the directory before it answers, so a save told
 * as saved survives a power cut. The revision is the digest of the item files' names, sizes, times
 * and contents, so a change by hand is seen even when it keeps a file's size and time.
 *
 * <p>The board's {@link Board#owner()} is null: no tracker keeps the items, and an id such as
 * {@code engine#4} names no issue on any forge, so it must never reach Porelo's Start as a forge's
 * reference.
 */
public final class LocalDirectoryStore implements PlanningStore {

    private static final Logger LOG = LoggerFactory.getLogger(LocalDirectoryStore.class);

    /** How long a call waits for another planner's read or save of the directory. */
    static final Duration LOCK_WAIT = Duration.ofSeconds(30);

    /** How often a look at the directory is made again while an item file is being written. */
    private static final int SETTLE_LOOKS = 3;

    /** The pause before each look made again, under the directory's lock. */
    private static final Duration SETTLE_PAUSE = Duration.ofMillis(25);

    private static final String KIND = "local";

    private static final String ISSUES = "issues";

    private static final String BLOCKED_BY = "blockedBy";

    private final Path directory;

    private final Path standard;

    private final PrivateFiles files;

    private final DiskForce force;

    /**
     * Whether a file may stand in the directory without its entry forced to the disk: so after a
     * force that failed, and after the start, which knows nothing of a planner before it. Written
     * under the directory's lock.
     */
    private volatile boolean unforced = true;

    private final TrackedStores.Source again;

    private final Clock clock;

    private final Duration lockWait;

    private final ProjectLock lock;

    private final String own;

    private final java.util.function.Consumer<String> warn;

    private volatile TrackedProject project;

    private volatile LocalReader.@Nullable Snapshot held;

    private volatile boolean retired;

    /**
     * Makes the store; nothing is read until the board is asked for.
     *
     * @param directory the project's items directory, which must exist
     * @param files the account's checks of the directory and its files
     * @param project the project as its files name it at opening
     * @param again gives the project as its files name it now, asked at each read
     * @param clock tells when a stage's result is saved, which its entry keeps as its end
     */
    public LocalDirectoryStore(
            final Path directory,
            final PrivateFiles files,
            final TrackedProject project,
            final TrackedStores.Source again,
            final Clock clock) {
        this(directory, files, project, again, clock, LOCK_WAIT);
    }

    /**
     * Makes the store with its own wait for the directory's lock.
     *
     * @param directory the project's items directory, which must exist
     * @param files the account's checks of the directory and its files
     * @param project the project as its files name it at opening
     * @param again gives the project as its files name it now, asked at each read
     * @param clock tells when a stage's result is saved, which its entry keeps as its end
     * @param lockWait how long a call waits for the lock before it is refused as busy
     */
    public LocalDirectoryStore(
            final Path directory,
            final PrivateFiles files,
            final TrackedProject project,
            final TrackedStores.Source again,
            final Clock clock,
            final Duration lockWait) {
        this(directory, directory, files, project, again, clock, lockWait);
    }

    /**
     * Makes the store over a directory beside the project's default one, which the window is told.
     *
     * @param directory the project's items directory, which must exist
     * @param standard the project's default items directory
     * @param files the account's checks of the directory and its files
     * @param project the project as its files name it at opening
     * @param again gives the project as its files name it now, asked at each read
     * @param clock tells when a stage's result is saved, which its entry keeps as its end
     * @param lockWait how long a call waits for the lock before it is refused as busy
     */
    LocalDirectoryStore(
            final Path directory,
            final Path standard,
            final PrivateFiles files,
            final TrackedProject project,
            final TrackedStores.Source again,
            final Clock clock,
            final Duration lockWait) {
        this(
                directory,
                standard,
                files,
                project,
                again,
                clock,
                lockWait,
                message -> LOG.warn("{}", message),
                new DiskForce());
    }

    /**
     * Makes the store with its own sink for the warning of a wait and its own steps to the disk.
     *
     * @param directory the project's items directory, which must exist
     * @param standard the project's default items directory
     * @param files the account's checks of the directory and its files
     * @param project the project as its files name it at opening
     * @param again gives the project as its files name it now, asked at each read
     * @param clock tells when a stage's result is saved, which its entry keeps as its end
     * @param lockWait how long a call waits for the lock before it is refused as busy
     * @param warn takes a warning said while a call waits
     * @param force the steps that let a save survive a power cut
     */
    LocalDirectoryStore(
            final Path directory,
            final Path standard,
            final PrivateFiles files,
            final TrackedProject project,
            final TrackedStores.Source again,
            final Clock clock,
            final Duration lockWait,
            final java.util.function.Consumer<String> warn,
            final DiskForce force) {
        this.warn = warn;
        this.force = force;
        this.directory = directory;
        this.standard = standard;
        this.files = files;
        this.project = checked(project);
        this.again = again;
        this.clock = clock;
        this.lockWait = lockWait;
        this.lock = new FileProjectLock(directory);
        this.own = project.repositories().getFirst().name();
    }

    /** The board held, its directory checked again, so a directory moved away is never shown. */
    @Override
    public Board board() {
        final LocalReader.Snapshot current = held;
        if (current == null) {
            return refresh();
        }
        ItemsDirectories.check(files, directory);
        return current.board();
    }

    /** Local item files keep states but no close times, so no complete release cut is known. */
    @Override
    public List<org.fuin.porelo.planner.store.FinishedStory> finishedStories(
            final java.time.LocalDate after) {
        throw new UnsupportedOperationException(
                "The local directory store keeps no story close times.");
    }

    @Override
    public Tracker tracker() {
        return Tracker.local(directory.toString(), standard.toString());
    }

    @Override
    public Board refresh() {
        return locked(() -> readNow().board());
    }

    /** Reads the directory again; an unchanged digest answers the board held, read no further. */
    @Override
    public Board poll() {
        return refresh();
    }

    /** A look at the directory is cheap, so it is polled as often as a probed store. */
    @Override
    public Duration pollDelay(final Duration fetched, final Duration probed) {
        return probed;
    }

    @Override
    public Board save(final Revision revision, final Writes writes) {
        return write(
                        revision,
                        plan -> {
                            if (writes.reasons()) {
                                throw new StoreException.NotSavable(
                                        "", "this store keeps no reason with a move");
                            }
                            // No plan holds an issue of this store: it keeps no field Plan.
                            if (!writes.plans().isEmpty()) {
                                throw new StoreException.NotSavable(
                                        writes.plans().keySet().iterator().next(),
                                        "this store keeps no field Plan, which a released plan"
                                                + " marks its issues in",
                                        FieldNames.PLAN);
                            }
                            final Workflow workflow = plan.now.board().workflow();
                            writes.issues()
                                    .forEach(
                                            (id, state) ->
                                                    plan.edit(issue(plan.now, id))
                                                            .choice(
                                                                    FieldNames.STATUS,
                                                                    known(workflow, id, state)));
                            writes.workers()
                                    .forEach(
                                            (id, worker) ->
                                                    plan.edit(issue(plan.now, id))
                                                            .choice(
                                                                    FieldNames.WORKER,
                                                                    worker(worker)));
                            // A closed state closes a story, and one with no issue left keeps its
                            // open state before building; any other follows its issues again.
                            writes.stories()
                                    .forEach(
                                            (id, state) ->
                                                    plan.edit(story(plan.now, id))
                                                            .choice(
                                                                    FieldNames.STATUS,
                                                                    ownState(
                                                                                    plan.now
                                                                                            .board(),
                                                                                    id,
                                                                                    known(
                                                                                            workflow,
                                                                                            id,
                                                                                            state))
                                                                            ? state
                                                                            : null));
                            writes.priorities()
                                    .forEach(
                                            (id, priority) ->
                                                    plan.edit(story(plan.now, id))
                                                            .choice(FieldNames.PRIORITY, priority));
                            return "";
                        })
                .board();
    }

    /** Whether a story moved into a state holds it itself, as the board reads it back. */
    private static boolean ownState(final Board board, final String id, final String state) {
        final Workflow workflow = board.workflow();
        return workflow.closed().contains(state)
                || workflow.keepsOwnState(state, board.noIssueLeft(id));
    }

    /** Sets the topic labels of an issue or a story and keeps every other label it carries. */
    @Override
    public boolean setsLabels() {
        return true;
    }

    /** A new issue is written in its requested state at once. */
    @Override
    public boolean createsInState() {
        return true;
    }

    @Override
    public NewIssue.Added createIssue(final Revision revision, final NewIssue issue) {
        final Written<String> written =
                write(
                        revision,
                        plan -> {
                            final String storyId = issue.story();
                            final LocalItem story =
                                    storyId == null ? null : plan.edit(story(plan.now, storyId));
                            if (story != null
                                    && issue.raises(
                                            plan.now
                                                    .board()
                                                    .story(story.id())
                                                    .map(Story::priority)
                                                    .orElse(null))) {
                                story.choice(FieldNames.PRIORITY, issue.storyPriority());
                            }
                            return made(
                                    plan,
                                    issue,
                                    Objects.requireNonNullElse(issue.priority(), "Medium"),
                                    story);
                        });
        return new NewIssue.Added(written.answer(), written.board());
    }

    @Override
    public NewIdea.Added createIdea(final Revision revision, final NewIdea idea) {
        final Written<List<String>> written =
                write(
                        revision,
                        plan -> {
                            final Set<String> named = new LinkedHashSet<>();
                            for (final NewIssue issue : idea.issues()) {
                                if (!named.add(issue.repository())) {
                                    throw new StoreException.NotSavable(
                                            "", "the idea names " + issue.repository() + " twice");
                                }
                            }
                            final LocalItem story = plan.make(idea, "");
                            if (idea.issues().isEmpty()) {
                                // No issue gives the story its state.
                                story.choice(
                                        FieldNames.STATUS,
                                        plan.now.board().workflow().states().getFirst());
                            }
                            final List<String> ids = new ArrayList<>();
                            ids.add(story.id());
                            for (final NewIssue issue : idea.issues()) {
                                ids.add(made(plan, issue, idea.priority(), story));
                            }
                            return ids;
                        });
        final List<String> ids = written.answer();
        return new NewIdea.Added(ids.getFirst(), ids.subList(1, ids.size()), written.board());
    }

    @Override
    public boolean makesStoriesFromIssues() {
        return true;
    }

    /**
     * Makes the story, or takes the one an earlier try of the same request made, as its body's
     * marker tells, and hangs each issue under it that it does not hold yet, in the request's
     * order; an issue another story or issue holds is refused before anything is written.
     */
    @Override
    public NewIdea.Added createStoryFromIssues(
            final Revision revision, final StoryFromIssues story) {
        final Written<String> written =
                write(
                        revision,
                        plan -> {
                            final Workflow workflow = plan.now.board().workflow();
                            final String marker = story.marker();
                            LocalItem taken = null;
                            for (final LocalItem item : plan.now.items().values()) {
                                if (item.story()
                                        && item.repository().equals(own)
                                        && item.body().contains(marker)
                                        && plan.now.board().story(item.id()).isPresent()) {
                                    taken = item;
                                }
                            }
                            final String takenId = taken == null ? null : taken.id();
                            for (int index = 0; index < story.existing().size(); index++) {
                                final String id = story.existing().get(index);
                                final LocalItem item = issue(plan.now, id);
                                final Issue issue = plan.now.board().issue(id).orElseThrow();
                                if (workflow.closed().contains(issue.state())) {
                                    throw new StoreException.NotSavable(
                                            id,
                                            "the issue "
                                                    + id
                                                    + " is closed; a new story takes open issues"
                                                    + " only");
                                }
                                if (!workflow.states().contains(issue.state())) {
                                    throw new StoreException.NotSavable(
                                            id,
                                            "the issue "
                                                    + id
                                                    + " stands outside the workflow; a new story"
                                                    + " takes issues of the workflow only");
                                }
                                alsoNeeded(plan.now, id, takenId, "");
                                final String holder = holder(plan.now, item);
                                if (holder != null
                                        && !holder.equals(takenId)
                                        && !leaves(plan, holder, id)) {
                                    throw new StoreException.InStory(
                                            id, holder, "existing[" + index + "]");
                                }
                            }
                            final LocalItem made =
                                    taken == null
                                            ? plan.make(
                                                    new NewIdea(
                                                            story.title(),
                                                            story.gain(),
                                                            story.test(),
                                                            story.priority(),
                                                            List.of()),
                                                    marker)
                                            : plan.edit(taken);
                            final List<String> list = new ArrayList<>(made.links(ISSUES));
                            for (final String id : story.existing()) {
                                if (!list.contains(id)) {
                                    list.add(id);
                                }
                                plan.edit(issue(plan.now, id)).parent(made.id());
                            }
                            made.links(ISSUES, list);
                            return made.id();
                        });
        return new NewIdea.Added(written.answer(), story.existing(), written.board());
    }

    @Override
    public Board setFields(final Revision revision, final String issue, final Fields fields) {
        return write(
                        revision,
                        plan -> {
                            final LocalItem item = plan.edit(issue(plan.now, issue));
                            for (final Fields.Field field : fields.named()) {
                                switch (field) {
                                    case SIZE -> item.choice(FieldNames.SIZE, fields.size());
                                    case ESTIMATE ->
                                            item.number(
                                                    FieldNames.ESTIMATE,
                                                    number(fields.estimateMinutes()));
                                    case PRIORITY ->
                                            item.choice(FieldNames.PRIORITY, fields.priority());
                                    case RANK ->
                                            item.number(FieldNames.RANK, number(fields.rank()));
                                }
                            }
                            return "";
                        })
                .board();
    }

    /**
     * Sets the issues the story's head lists; an issue the story holds only under {@code Also
     * needs} in its body keeps its place after them and is refused taken out, since this write does
     * not change the body.
     */
    @Override
    public Board setStoryIssues(
            final Revision revision, final String story, final List<String> issues) {
        return write(
                        revision,
                        plan -> {
                            final LocalItem parent = story(plan.now, story);
                            final Story found = plan.now.board().story(story).orElseThrow();
                            final List<String> listed = parent.links(ISSUES);
                            final List<String> also =
                                    found.issues().stream()
                                            .filter(id -> !listed.contains(id))
                                            .toList();
                            for (final String id : also) {
                                if (!issues.contains(id)) {
                                    throw new StoreException.NotSavable(
                                            story,
                                            "the issue "
                                                    + id
                                                    + " stands under Also needs in the story's"
                                                    + " body, which this write does not change");
                                }
                            }
                            if (!issues.subList(issues.size() - also.size(), issues.size())
                                    .equals(also)) {
                                throw new StoreException.NotSavable(
                                        story,
                                        "the issues under Also needs in the story's body stand"
                                                + " after its other issues, in their order, which"
                                                + " this write does not change");
                            }
                            final List<String> wanted =
                                    issues.subList(0, issues.size() - also.size());
                            for (final String id : wanted) {
                                final LocalItem child = issue(plan.now, id);
                                alsoNeeded(plan.now, id, story, story);
                                final String holder = holder(plan.now, child);
                                if (holder != null
                                        && !holder.equals(story)
                                        && !leaves(plan, holder, id)) {
                                    throw new StoreException.NotSavable(
                                            story, "the issue " + id + " stands under " + holder);
                                }
                            }
                            final List<String> list = new ArrayList<>(wanted);
                            for (final String id : listed) {
                                if (!found.issues().contains(id) && !list.contains(id)) {
                                    // An entry the board does not place stays, warned as it is.
                                    list.add(id);
                                } else if (!wanted.contains(id)) {
                                    final LocalItem out = plan.now.items().get(id);
                                    if (out != null && story.equals(out.parent())) {
                                        plan.edit(out).parent(null);
                                    }
                                }
                            }
                            if (!list.equals(listed)) {
                                plan.edit(parent).links(ISSUES, list);
                            }
                            for (final String id : wanted) {
                                final LocalItem child = issue(plan.now, id);
                                if (!story.equals(child.parent())) {
                                    plan.edit(child).parent(story);
                                }
                            }
                            return "";
                        })
                .board();
    }

    @Override
    public Board setBlockedBy(
            final Revision revision, final String issue, final List<String> blockedBy) {
        return write(
                        revision,
                        plan -> {
                            final LocalItem item = issue(plan.now, issue);
                            final Issue found = plan.now.board().issue(issue).orElseThrow();
                            blockedBy.forEach(id -> issue(plan.now, id));
                            final List<String> list = new ArrayList<>(blockedBy);
                            for (final String id : item.links(BLOCKED_BY)) {
                                // A blocker the board does not place stays, warned as it is.
                                if (!found.blockedBy().contains(id) && !list.contains(id)) {
                                    list.add(id);
                                }
                            }
                            if (!list.equals(item.links(BLOCKED_BY))) {
                                plan.edit(item).links(BLOCKED_BY, list);
                            }
                            return "";
                        })
                .board();
    }

    /** Judged on the item held: an edit that cannot be told is left to its write. */
    @Override
    public boolean textChanges(final String id, final TextEdit edit) {
        final LocalReader.Snapshot current = held;
        final LocalItem item = current == null ? null : current.items().get(id);
        if (item == null || edit.labels() != null) {
            return true;
        }
        final String title = edit.title();
        try {
            return title != null && !title.strip().equals(item.title())
                    || !BodySections.edited(id, item.body(), edit).equals(item.body());
        } catch (final RuntimeException refused) {
            return true;
        }
    }

    @Override
    public Board setText(final Revision revision, final String id, final TextEdit edit) {
        return write(
                        revision,
                        plan -> {
                            final LocalItem item =
                                    edit.kind() == TextEdit.Kind.STORY
                                            ? story(plan.now, id)
                                            : issue(plan.now, id);
                            final String body = BodySections.edited(id, item.body(), edit);
                            if (body.contains(LocalItem.STAGES_LINE)) {
                                throw new TextEdit.Refused(
                                        id,
                                        "",
                                        TextEdit.Fault.SECTIONS,
                                        "",
                                        "the text holds the line the stages start with");
                            }
                            final String title = edit.title();
                            if (title != null && !title.equals(item.title())) {
                                NewItemTexts.line(title, "the title");
                                plan.edit(item).title(title);
                            }
                            if (!body.equals(item.body())) {
                                plan.edit(item).body(body);
                            }
                            final List<String> labels = edit.labels();
                            if (labels != null
                                    && !TopicLabels.topicOf(item.labels()).equals(labels)) {
                                plan.edit(item).labels(TopicLabels.after(item.labels(), labels));
                            }
                            return "";
                        })
                .board();
    }

    @Override
    public Map<String, String> stood(final org.fuin.porelo.planner.store.Issue issue) {
        return org.fuin.porelo.planner.store.issues.ResultParts.stood(issue);
    }

    @Override
    public List<String> taken(
            final org.fuin.porelo.planner.store.Issue now,
            final StageResult result,
            final Map<String, String> stood) {
        return org.fuin.porelo.planner.store.issues.ResultParts.taken(now, result, stood);
    }

    /**
     * Saves a stage's result into its issues, and, for a result of one issue, its stage: added to
     * the issue's stages once, a stage of the same key kept already counting as saved.
     */
    @Override
    public Board saveResult(
            final Revision revision, final StageResult result, final @Nullable StageEntry stage) {
        return write(
                        revision,
                        plan -> {
                            final Workflow workflow = plan.now.board().workflow();
                            for (final StageResult.Verdict verdict : result.verdicts()) {
                                verdict(plan, workflow, verdict);
                            }
                            for (final StageResult.ForIssue given : result.issues()) {
                                final String id = given.id();
                                final LocalItem item = issue(plan.now, id);
                                final Issue issue = plan.now.board().issue(id).orElseThrow();
                                completes(issue, given.from(), given.to());
                                if (!workflow.states().contains(given.to())
                                        || workflow.closed().contains(given.to())) {
                                    throw new StoreException.NotSavable(
                                            id,
                                            "a result moves it to an open state of the workflow"
                                                    + " only");
                                }
                                final LocalItem changed = plan.edit(item);
                                changed.choice(FieldNames.STATUS, given.to());
                                changed.choice(FieldNames.SIZE, given.size());
                                if (given.estimateMinutes() != null) {
                                    changed.number(
                                            FieldNames.ESTIMATE, number(given.estimateMinutes()));
                                }
                                try {
                                    changed.body(
                                            BodySections.read(item.body())
                                                    .withResult(result.kind(), given)
                                                    .text());
                                } catch (final BodySections.Ambiguous e) {
                                    // Never written over a guess; the board names the body.
                                } catch (final IllegalArgumentException e) {
                                    throw new StoreException.NotSavable(
                                            id,
                                            "its body cannot hold the result: " + e.getMessage());
                                }
                            }
                            if (stage != null && result.ids().size() == 1) {
                                final String id = result.ids().getFirst();
                                staged(plan.edit(issue(plan.now, id)), id, stage);
                            }
                            return "";
                        })
                .board();
    }

    /**
     * Refuses an issue neither in the state the stage completes nor where a try before moved it.
     */
    private static void completes(final Issue issue, final String from, final String to) {
        if (!issue.state().equals(from) && !issue.state().equals(to)) {
            throw new StoreException.NotSavable(
                    issue.id(),
                    "it stands in " + issue.state() + ", not in the state the stage completes");
        }
    }

    /**
     * Moves an issue as a readiness check found it, and keeps why it is not ready as one finding of
     * its body, added once; a body whose sections cannot be told apart refuses the save, so no
     * reason is lost.
     */
    private void verdict(
            final Plan plan, final Workflow workflow, final StageResult.Verdict verdict) {
        final String id = verdict.id();
        final LocalItem item = issue(plan.now, id);
        final Issue issue = plan.now.board().issue(id).orElseThrow();
        completes(issue, verdict.from(), verdict.to());
        if (!workflow.states().contains(verdict.to()) || workflow.closed().contains(verdict.to())) {
            throw new StoreException.NotSavable(
                    id, "a result moves it to an open state of the workflow only");
        }
        final LocalItem changed = plan.edit(item);
        changed.choice(FieldNames.STATUS, verdict.to());
        final String reason = verdict.reason();
        if (reason != null) {
            try {
                changed.body(BodySections.read(item.body()).withFinding(reason).text());
            } catch (final IllegalArgumentException e) {
                throw new StoreException.NotSavable(
                        id, "its body cannot keep why it is not ready: " + e.getMessage());
            }
        }
    }

    /** Adds a stage, unless one of its key is kept already. */
    private void staged(final LocalItem item, final String id, final StageEntry entry) {
        if (item.hasStage(entry.key())) {
            return;
        }
        if (!item.stagesWhole()) {
            throw new StoreException.NotSavable(
                    id, "its stages cannot be read, so no stage is saved over them");
        }
        final LocalStage.Entry stage = new LocalStage.Entry(entry, clock.instant());
        try {
            LocalStage.write(stage);
        } catch (final IllegalArgumentException e) {
            throw new StoreException.NotSavable(
                    id, "its stage cannot be written: " + e.getMessage());
        }
        item.append(stage);
    }

    /**
     * Adds a run's figures to an issue and keeps them among its stages, in one write of its file;
     * nothing is written when nothing is left to add.
     */
    @Override
    public Board addFigures(final Revision revision, final String id, final RunFigures figures) {
        return write(
                        revision,
                        plan -> {
                            final LocalItem item = issue(plan.now, id);
                            if (!item.stagesWhole()) {
                                throw new StoreException.NotSavable(
                                        id,
                                        "its stages cannot be read, so no figures are added beside"
                                                + " them");
                            }
                            final FiguresChange change =
                                    FiguresChange.of(id, item.figures(), item.fields(), figures);
                            final Map<String, Double> sums = new LinkedHashMap<>(change.settled());
                            sums.putAll(change.sums());
                            final FiguresEntry entry = change.entry();
                            if (entry != null) {
                                plan.edit(item).append(entry);
                            }
                            sums.forEach((field, sum) -> plan.edit(item).number(field, sum));
                            return "";
                        })
                .board();
    }

    @Override
    public @Nullable String storyState(final List<String> issueStates) {
        return project.storyStates().storyState(issueStates);
    }

    @Override
    public TextFormat textFormat() {
        return TextFormat.MARKDOWN;
    }

    /** Makes a new issue in its requested state, or the first, after the last of its priority. */
    private String made(
            final Plan plan,
            final NewIssue issue,
            final String priority,
            final @Nullable LocalItem story) {
        final Workflow workflow = plan.now.board().workflow();
        if (!plan.now.board().names().contains(issue.repository())) {
            throw new StoreException.NotSavable(
                    "", issue.repository() + " is no repository of the project");
        }
        final String body = NewItemTexts.issueBody(issue);
        final String asked = issue.state();
        final String state = asked == null ? workflow.states().getFirst() : asked;
        if (!workflow.states().contains(state) || workflow.closed().contains(state)) {
            throw new StoreException.NotSavable(
                    "", "a new issue starts in an open state of the workflow");
        }
        final LocalItem item = plan.make(issue.repository(), false, issue.title().strip(), body);
        item.labels(issue.labels());
        item.choice(FieldNames.STATUS, state);
        item.choice(FieldNames.SIZE, issue.size());
        if (issue.estimateMinutes() != null) {
            item.number(FieldNames.ESTIMATE, number(issue.estimateMinutes()));
        }
        item.choice(FieldNames.WORKER, worker(issue.worker()));
        item.choice(FieldNames.PRIORITY, NewItemTexts.priority(priority));
        item.number(FieldNames.RANK, (double) plan.rank(false, priority));
        if (story != null) {
            item.parent(story.id());
            final List<String> list = new ArrayList<>(story.links(ISSUES));
            list.add(item.id());
            story.links(ISSUES, list);
        }
        return item.id();
    }

    /**
     * Takes an issue out of the list of the story it stands under, for a story it moves to; an
     * issue it stands under is no story, and it stays there.
     *
     * @return whether the holder is a story the issue left
     */
    private static boolean leaves(final Plan plan, final String holder, final String issue) {
        final LocalItem from = plan.now.items().get(holder);
        if (from == null || !from.story()) {
            return false;
        }
        final List<String> list = new ArrayList<>(plan.edit(from).links(ISSUES));
        if (list.remove(issue)) {
            plan.edit(from).links(ISSUES, list);
        }
        return true;
    }

    /**
     * Refuses an issue that another story's board lists only under {@code Also needs} in its body,
     * where no head link places it, since this write does not change that body.
     *
     * @param except the story the issue goes to, or an earlier try's, which may list it, or null
     * @param refused the item the refusal names, empty for a story not made yet
     */
    private static void alsoNeeded(
            final LocalReader.Snapshot now,
            final String issue,
            final @Nullable String except,
            final String refused) {
        for (final Story other : BoardIndex.of(now.board()).stories(issue)) {
            final LocalItem item = now.items().get(other.id());
            if (!other.id().equals(except)
                    && (item == null || !item.links(ISSUES).contains(issue))) {
                throw new StoreException.NotSavable(
                        refused,
                        "the issue "
                                + issue
                                + " stands under Also needs in the body of "
                                + other.id()
                                + ", which this write does not change",
                        "",
                        issue);
            }
        }
    }

    /** The story or issue an issue stands under, by its head or a story's list, or null. */
    private static @Nullable String holder(final LocalReader.Snapshot now, final LocalItem issue) {
        final String parent = issue.parent();
        if (parent != null) {
            return parent;
        }
        for (final LocalItem item : now.items().values()) {
            if (item.story() && item.links(ISSUES).contains(issue.id())) {
                return item.id();
            }
        }
        return null;
    }

    private static String known(final Workflow workflow, final String id, final String state) {
        if (!workflow.states().contains(state)) {
            throw new StoreException.NotSavable(id, "its state is none of the workflow");
        }
        return state;
    }

    private static String worker(final Worker worker) {
        return worker == Worker.MANUAL ? "Manual" : "Agent";
    }

    private static @Nullable Double number(final @Nullable Integer value) {
        return value == null ? null : value.doubleValue();
    }

    /** The item of an issue on the board, or the refusal that it has none. */
    private static LocalItem issue(final LocalReader.Snapshot now, final String id) {
        final LocalItem item = now.items().get(id);
        if (item == null || now.board().issue(id).isEmpty()) {
            throw new StoreException.NoSuchIssue(id);
        }
        return item;
    }

    /** The item of a story on the board, or the refusal that it has none. */
    private static LocalItem story(final LocalReader.Snapshot now, final String id) {
        final LocalItem item = now.items().get(id);
        if (item == null || now.board().story(id).isEmpty()) {
            throw new StoreException.NoSuchStory(id);
        }
        return item;
    }

    /** Refuses a project whose tracker is of another kind. */
    private static TrackedProject checked(final TrackedProject project) {
        if (!KIND.equals(project.kind())) {
            throw new StoreException.Unreadable(
                    project.repositories().getFirst().name(),
                    "planner.yml names a tracker of another kind than a local directory");
        }
        return project;
    }

    /**
     * Reads the directory under the lock held, checked when the lock was taken; the board held is
     * answered when the digest did not change.
     *
     * <p>An item file written, emptied or replaced while it was read is looked at again, it alone,
     * up to 3 times after a pause of 25 ms each, still under the directory's lock, so the board
     * read holds it whole. One still being written after the last look keeps the item the board
     * held, with that item's part of the revision, so an unchanged board keeps its revision; it is
     * a fault where the board held none, or held it kept already.
     */
    private LocalReader.Snapshot readNow() {
        final TrackedProject now =
                checked(CallPhases.during(CallPhases.Part.FILES, again::current));
        project = now;
        LocalReader.Scan scan;
        try {
            scan = LocalReader.scan(directory, files, now);
            for (int look = 0; !scan.unsettled().isEmpty() && look < SETTLE_LOOKS; look++) {
                try {
                    Thread.sleep(SETTLE_PAUSE);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                scan = LocalReader.again(scan, directory, files);
            }
        } catch (final UncheckedIOException e) {
            throw new StoreException.Unreadable(
                    own, "the project's items directory cannot be read");
        }
        final LocalReader.Snapshot current = held;
        if (current != null
                && current.kept().isEmpty()
                && scan.unsettled().isEmpty()
                && current.board().revision().equals(scan.revision())) {
            return current;
        }
        final LocalReader.Snapshot read = LocalReader.read(scan, now, current);
        // A board whose revision did not change is the one held, so its readers see no change.
        held =
                current != null && current.board().revision().equals(read.board().revision())
                        ? read.over(current.board())
                        : read;
        return held;
    }

    /**
     * Runs a call under the directory's lock, the directory checked once before the lock is taken.
     */
    private <T> T locked(final Supplier<T> call) {
        ItemsDirectories.check(files, directory);
        final Optional<ProjectLock.Held> taken;
        try {
            taken = lock.acquireTimed(lockWait);
        } catch (final UncheckedIOException e) {
            throw new StoreException.Unreadable(own, "the items directory's lock cannot be taken");
        }
        try (ProjectLock.Held hold = taken.orElseThrow(() -> new StoreException.Busy(own))) {
            if (retired) {
                // The project's store was opened anew, on another directory perhaps: a call
                // based on this store's board is answered as one that lost to another save.
                throw new StoreException.StaleRevision("");
            }
            return call.get();
        }
    }

    /**
     * Retires the store: a call that takes the lock after this is refused, and one that holds it
     * now ends before this returns, however long it takes, unless the thread is interrupted, which
     * ends the wait with {@link StoreException.Busy} and leaves the interrupt flag set.
     */
    @Override
    public void retire() {
        retired = true;
        try {
            ItemsDirectories.check(files, directory);
            // A call that holds the lock ends on its own, so wait for it in slices of the lock
            // wait until the lock is ours: retire never returns while a save still writes.
            Optional<ProjectLock.Held> taken = lock.acquire(lockWait);
            while (taken.isEmpty()) {
                if (Thread.currentThread().isInterrupted()) {
                    // The wait was cancelled: the flag stays set and the retire fails loudly.
                    throw new StoreException.Busy(own);
                }
                warn.accept(
                        "Retiring the local store of repository "
                                + own
                                + " still waits for "
                                + lock.holder().orElse("another call")
                                + " that holds its lock");
                taken = lock.acquire(lockWait);
            }
            taken.get().close();
        } catch (final StoreException.ItemsDirectoryRefused | UncheckedIOException e) {
            // The directory is gone or refused: no call gets past its check to hold the lock.
        }
    }

    /**
     * What a write answers: what it made, and the board after it.
     *
     * @param answer what it made
     * @param board the board after it
     * @param <T> what it made
     */
    private record Written<T>(T answer, Board board) {}

    /**
     * Writes under the lock: reads the directory again, refuses a revision that no longer matches
     * when one is given, plans the change on what it read, and writes every file it changes.
     */
    private <T> Written<T> write(
            final @Nullable Revision revision, final Function<Plan, T> planned) {
        return locked(
                () -> {
                    final LocalReader.Snapshot now = readNow();
                    if (revision != null && !now.board().revision().equals(revision)) {
                        throw new StoreException.StaleRevision(now.board().revision().value());
                    }
                    final Plan plan = new Plan(now);
                    final T answer = planned.apply(plan);
                    final boolean wrote;
                    try {
                        wrote = plan.commit();
                    } catch (final StoreException.StaleRevision e) {
                        // A name taken since the read: the window is told the revision on disk.
                        throw new StoreException.StaleRevision(
                                readNow().board().revision().value(),
                                Objects.requireNonNull(e.changed()));
                    } catch (final StoreException.PartlySaved e) {
                        try {
                            // The board held and its revision show what is on disk now.
                            readNow();
                        } catch (final RuntimeException unread) {
                            // Only this answer tells which items stand.
                            e.addSuppressed(unread);
                        }
                        throw e;
                    }
                    if (wrote) {
                        return new Written<>(answer, readNow().board());
                    }
                    return new Written<>(answer, now.board());
                });
    }

    @Override
    public void force(final java.util.Collection<String> items) {
        if (items.isEmpty() || !unforced) {
            return;
        }
        locked(
                () -> {
                    if (unforced) {
                        forceDirectory(List.copyOf(items), Set.of());
                    }
                    return true;
                });
    }

    /**
     * Forces the directory after a save, or tells that the items named may not last.
     *
     * @param standing the items that stand
     * @param made those of them the save made
     */
    private void forceDirectory(final List<String> standing, final Set<String> made) {
        unforced = true;
        try {
            force.directory(directory);
            unforced = false;
        } catch (final IOException e) {
            final StoreException.Unreachable cause =
                    new StoreException.Unreachable(
                            own, "the items directory could not be forced to the disk");
            cause.initCause(e);
            final StoreException.PartlySaved partly =
                    StoreException.PartlySaved.unforced(
                            own,
                            standing.stream().map(LocalItem::repositoryOf).distinct().toList(),
                            standing,
                            mayBeLost(standing, made));
            partly.initCause(cause);
            throw partly;
        }
    }

    private static String mayBeLost(final List<String> standing, final Set<String> made) {
        return StoreException.PartlySaved.mayBeLost(standing)
                + (standing.stream().noneMatch(made::contains)
                        ? ""
                        : standing.size() > 1
                                ? " Do not make them again."
                                : " Do not make it again.");
    }

    /** The items one write changes or makes, written together once every part is planned. */
    private final class Plan {

        private final LocalReader.Snapshot now;

        /** The items changed or made, by their ids, in the order first named. */
        private final Map<String, LocalItem> changed = new LinkedHashMap<>();

        private final Set<String> made = new LinkedHashSet<>();

        private final Map<String, Integer> numbers = new HashMap<>();

        private final Map<String, Integer> ranks = new HashMap<>();

        Plan(final LocalReader.Snapshot now) {
            this.now = now;
        }

        /**
         * The item's copy this write changes, the same one each time it is named; an item whose
         * file is still being written is refused as absent, so no write builds on it.
         */
        LocalItem edit(final LocalItem item) {
            if (now.kept().contains(item.fileName())) {
                if (item.story()) {
                    throw new StoreException.NoSuchStory(item.id());
                }
                throw new StoreException.NoSuchIssue(item.id());
            }
            return changed.computeIfAbsent(item.id(), id -> item.copy());
        }

        /** A new item, numbered after the highest number of its repository's files. */
        LocalItem make(
                final String repository,
                final boolean story,
                final String title,
                final String body) {
            final int number =
                    numbers.compute(
                            repository,
                            (name, last) ->
                                    (last != null
                                                    ? last
                                                    : now.numbers()
                                                            .getOrDefault(
                                                                    name.toLowerCase(Locale.ROOT),
                                                                    0))
                                            + 1);
            final LocalItem item = LocalItem.fresh(repository, number, story, title, body);
            changed.put(item.id(), item);
            made.add(item.id());
            return item;
        }

        /** A new story in the project's own repository, its body as a tracker's story's. */
        LocalItem make(final NewIdea idea, final String marker) {
            final String body = NewItemTexts.storyBody(idea, marker);
            final LocalItem story = make(own, true, idea.title().strip(), body);
            story.choice(FieldNames.PRIORITY, idea.priority());
            story.number(FieldNames.RANK, (double) rank(true, idea.priority()));
            return story;
        }

        /** The rank after the last item of a kind and priority, and after those this write made. */
        int rank(final boolean story, final String priority) {
            final List<ItemView> views =
                    now.items().values().stream()
                            .map(item -> item.view(now.board().workflow(), List.of()))
                            .toList();
            return ranks.compute(
                    story + "\n" + priority,
                    (key, last) ->
                            Math.min(
                                    (last != null
                                                    ? last
                                                    : NewItemTexts.highestRank(
                                                            views,
                                                            PriorityOptions.WORDS,
                                                            story,
                                                            priority))
                                            + 1,
                                    IssueMapping.MOST_RANK));
        }

        /**
         * Writes every changed item: each new file is claimed by its name first, then every
         * temporary file is written and forced to the disk, then each is moved into place, and the
         * directory is forced last.
         *
         * @return whether anything was written
         * @throws StoreException.PartlySaved when a later file could not be moved, or when every
         *     file stands but the directory could not be forced; the second has an {@link
         *     StoreException.Unreachable} as its cause, since such a save may stand
         */
        boolean commit() {
            final Map<String, byte[]> texts = new LinkedHashMap<>();
            for (final LocalItem item : changed.values()) {
                final String text;
                try {
                    text = item.text();
                } catch (final IllegalArgumentException e) {
                    throw new StoreException.NotSavable(item.id(), String.valueOf(e.getMessage()));
                }
                final LocalItem before = now.items().get(item.id());
                if (before != null && !made.contains(item.id()) && text.equals(before.text())) {
                    continue;
                }
                final byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
                if (bytes.length > LocalReader.MOST_BYTES) {
                    throw new StoreException.NotSavable(
                            item.id(), "its file would be larger than 1 MiB");
                }
                texts.put(item.id(), bytes);
            }
            if (texts.isEmpty()) {
                // The files may stand from a try whose directory could not be forced.
                forceDirectory(List.copyOf(changed.keySet()), made);
                return false;
            }
            final List<Path> claimed = new ArrayList<>();
            final Map<String, Path> temporary = new LinkedHashMap<>();
            try {
                for (final String id : made) {
                    final Path target = target(id);
                    try {
                        create(target, new byte[0]);
                    } catch (final FileAlreadyExistsException e) {
                        // A file of its name was placed since the directory was read; the write
                        // reads the directory again for the revision it answers.
                        throw new StoreException.StaleRevision(now.board().revision().value(), id);
                    }
                    claimed.add(target);
                }
                for (final Map.Entry<String, byte[]> text : texts.entrySet()) {
                    final Path file =
                            directory.resolve(
                                    "."
                                            + Objects.requireNonNull(changed.get(text.getKey()))
                                                    .fileName()
                                            + "."
                                            + UUID.randomUUID()
                                            + ".tmp");
                    create(file, text.getValue());
                    temporary.put(text.getKey(), file);
                    force.file(file);
                }
            } catch (final IOException e) {
                clean(temporary.values(), claimed);
                throw new StoreException.NotSavable(
                        texts.keySet().iterator().next(), "its file cannot be written");
            } catch (final RuntimeException e) {
                clean(temporary.values(), claimed);
                throw e;
            }
            final List<String> written = new ArrayList<>();
            for (final Map.Entry<String, Path> file : temporary.entrySet()) {
                final String id = file.getKey();
                try {
                    // An atomic move replaces the file in place, by rename(2). With ATOMIC_MOVE,
                    // Files.move ignores every other option, so REPLACE_EXISTING would add nothing.
                    Files.move(file.getValue(), target(id), StandardCopyOption.ATOMIC_MOVE);
                } catch (final IOException e) {
                    final List<Path> left = new ArrayList<>(temporary.values());
                    left.removeIf(path -> !Files.exists(path, LinkOption.NOFOLLOW_LINKS));
                    final List<Path> empty = new ArrayList<>();
                    for (final Path path : claimed) {
                        if (written.stream().noneMatch(done -> target(done).equals(path))) {
                            empty.add(path);
                        }
                    }
                    clean(left, empty);
                    if (written.isEmpty()) {
                        throw new StoreException.NotSavable(id, "its file cannot be written");
                    }
                    final StoreException.PartlySaved partly =
                            new StoreException.PartlySaved(
                                    LocalItem.repositoryOf(id),
                                    written.stream()
                                            .map(LocalItem::repositoryOf)
                                            .distinct()
                                            .toList(),
                                    "The files of "
                                            + String.join(", ", written)
                                            + " were written, but not the file of "
                                            + id);
                    unforced = true;
                    try {
                        force.directory(directory);
                        unforced = false;
                    } catch (final IOException failed) {
                        partly.addSuppressed(failed);
                    }
                    throw partly;
                }
                written.add(id);
            }
            forceDirectory(written, made);
            return true;
        }

        private Path target(final String id) {
            return directory.resolve(Objects.requireNonNull(changed.get(id)).fileName());
        }

        /** Makes a new file of the account's alone, never over one that exists. */
        private void create(final Path file, final byte[] content) throws IOException {
            try (SeekableByteChannel channel =
                    Files.newByteChannel(
                            file,
                            Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE),
                            files.ownerOnlyFile())) {
                final ByteBuffer buffer = ByteBuffer.wrap(content);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
            }
        }

        /** Removes the temporary files and the empty files claimed for new items. */
        private static void clean(
                final java.util.Collection<Path> temporary, final List<Path> claimed) {
            for (final Path path : temporary) {
                deleteQuietly(path);
            }
            for (final Path path : claimed) {
                try {
                    final BasicFileAttributes attributes =
                            Files.readAttributes(
                                    path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    // Only the empty file the save made; a link put in its place is not it.
                    if (attributes.isRegularFile() && attributes.size() == 0) {
                        Files.delete(path);
                    }
                } catch (final IOException e) {
                    // An empty file left is a fault the next read names; the refusal stands.
                }
            }
        }

        private static void deleteQuietly(final Path path) {
            try {
                Files.deleteIfExists(path);
            } catch (final IOException e) {
                // A temporary file left is ignored by every read; the refusal stands.
            }
        }
    }
}
