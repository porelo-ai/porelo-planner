package org.fuin.porelo.planner.app;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.fuin.porelo.planner.app.answers.BatchSaved;
import org.fuin.porelo.planner.app.answers.ChangedItem;
import org.fuin.porelo.planner.app.answers.CorrectionPreview;
import org.fuin.porelo.planner.app.answers.CorrectionSaved;
import org.fuin.porelo.planner.app.answers.ItemResult;
import org.fuin.porelo.planner.app.answers.LabelCall;
import org.fuin.porelo.planner.app.answers.MoveWarning;
import org.fuin.porelo.planner.app.answers.Moved;
import org.fuin.porelo.planner.app.answers.MovedIssue;
import org.fuin.porelo.planner.app.answers.MovedStory;
import org.fuin.porelo.planner.app.answers.PrioritySaved;
import org.fuin.porelo.planner.app.answers.Problem;
import org.fuin.porelo.planner.app.answers.StoppedRun;
import org.fuin.porelo.planner.app.answers.StoppedTask;
import org.fuin.porelo.planner.app.answers.Target;
import org.fuin.porelo.planner.core.Corrections;
import org.fuin.porelo.planner.core.Edits;
import org.fuin.porelo.planner.core.MoveIssues;
import org.fuin.porelo.planner.core.MovePreview;
import org.fuin.porelo.planner.core.Moves;
import org.fuin.porelo.planner.core.NewIdeas;
import org.fuin.porelo.planner.core.NewIssues;
import org.fuin.porelo.planner.core.Operation;
import org.fuin.porelo.planner.core.Priorities;
import org.fuin.porelo.planner.core.Rules;
import org.fuin.porelo.planner.core.StoryRules;
import org.fuin.porelo.planner.core.Targets;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.Workers;
import org.fuin.porelo.planner.core.WrittenVersions;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.NewIdea;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.RepositoryWarning;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.StoryFromIssues;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.git.LogText;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The edits a person, or an agent acting for them, keeps a project's board with by hand, each a
 * whole use case: the project's lock, the check of the versions seen and of core's rule, the
 * store's write and the windows told of it. It knows no HTTP; every refusal is the core's or the
 * store's.
 */
@Service
public class BoardService {

    private static final Logger LOG = LoggerFactory.getLogger(BoardService.class);

    /** A preview's digest as the planner answers it. */
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");

    private final Projects projects;

    private final ChangesRegistry changes;

    private final CommandQueues queues;

    private final ItemProblems items;

    private final CallBudget budget;

    /**
     * How one refused item of a batch is answered, exactly as the call alone would answer it. The
     * entry points give it, so the service knows no HTTP type.
     */
    public interface ItemProblems {

        /**
         * Answers an item's refusal by the rules or by the planner.
         *
         * @param refusal the refusal
         * @return the problem
         * @throws RuntimeException the refusal itself when it is none of the rules' or the
         *     planner's refusals, so a fault is never answered as an item's refusal
         */
        Problem refused(RuntimeException refusal);

        /**
         * Answers an item the store refused or failed.
         *
         * @param failure the store's refusal
         * @return the problem
         */
        Problem failed(StoreException failure);

        /**
         * Answers an item the store refused or failed, an ItemChanged refusal showing the items it
         * names as the board holds them now.
         *
         * @param failure the store's refusal
         * @param changed the items an ItemChanged refusal names, as the board holds them now
         * @return the problem
         */
        Problem failed(
                StoreException failure,
                Function<StoreException.Changed, List<ChangedItem>> changed);

        /**
         * Answers an item of which a step stands and a later one failed.
         *
         * @param issue the item's id
         * @param repository the repository the item is kept in
         * @param steps the steps that stand, in the order written
         * @param failure the refusal of the step that failed
         * @return the problem
         */
        Problem partlySaved(String issue, String repository, List<String> steps, Problem failure);
    }

    /**
     * Makes the service.
     *
     * @param projects the projects the window has given
     * @param changes tells a followed project's windows of a save
     * @param queues gives each project's edits the queue that writes their commands
     * @param items answers a refused item of a batch as the call alone would
     * @param budget the time a batch of moves may spend before it starts no further move
     */
    public BoardService(
            final Projects projects,
            final ChangesRegistry changes,
            final CommandQueues queues,
            final ItemProblems items,
            final CallBudget budget) {
        this.projects = projects;
        this.changes = changes;
        this.queues = queues;
        this.items = items;
        this.budget = budget;
    }

    /**
     * Hands one edit to the project's queue as a command of its own, under the lock its path holds,
     * and answers what it wrote.
     */
    private CommandGroups.Written written(
            final String project,
            final PlanningStore store,
            final Function<String, Command> command) {
        return CommandGroups.one(queues.queue(project, store), store, command);
    }

    /**
     * As {@link #written}, with the stories the edit raises written in the same group, each judged
     * on the version {@code versions} holds of it.
     */
    private CommandGroups.Written written(
            final String project,
            final PlanningStore store,
            final Function<String, Command> command,
            final Map<String, String> raised,
            final Basis versions) {
        return CommandGroups.one(queues.queue(project, store), store, command, raised, versions);
    }

    /**
     * A saved edit and the versions its targets hold after it, including their holding stories.
     *
     * @param board the board the save returned, or the current board for an equal edit
     * @param versions the versions for the caller's next write
     * @param raised the stories raised with the edit in the same save, by id
     */
    public record Saved(Board board, Map<String, String> versions, Set<String> raised) {

        /** Copies the raised stories. */
        public Saved {
            raised = Set.copyOf(raised);
        }

        /**
         * A saved edit that raised no story.
         *
         * @param board the board the save returned
         * @param versions the versions for the caller's next write
         */
        public Saved(final Board board, final Map<String, String> versions) {
            this(board, versions, Set.of());
        }

        /**
         * Answers the revision of the saved board.
         *
         * @return the revision
         */
        public String revision() {
            return board.revision().value();
        }
    }

    /**
     * A created story, its issues and their versions, including the stories the issues left.
     *
     * @param story the story's id
     * @param issues its issues' ids
     * @param board the board the save returned
     * @param versions the versions for the caller's next write
     */
    public record Added(
            String story, List<String> issues, Board board, Map<String, String> versions) {}

    /** Includes the created ids beside the operation's targets, using only the saved board. */
    private static Added added(
            final Board before,
            final Set<String> targets,
            final CommandGroups.Written written,
            final Basis seen) {
        final CommandOutcome.Created made = written.made();
        final Board after = written.afterCreate();
        final Set<String> ids = new LinkedHashSet<>(targets);
        ids.add(made.item());
        ids.addAll(made.issues());
        return new Added(
                made.item(), made.issues(), after, WrittenVersions.of(before, after, ids, seen));
    }

    /** Keeps the board and versions together so no controller reads again after a save. */
    private static Saved saved(
            final Board before, final Board after, final Operation operation, final Basis seen) {
        return new Saved(
                after, WrittenVersions.of(before, after, Targets.of(before, operation), seen));
    }

    /** A missing read-back must never turn the store's held versions into fresh ones. */
    private static Saved saved(
            final Board before,
            final CommandGroups.Written written,
            final PlanningStore store,
            final Operation operation,
            final Basis seen) {
        return saved(before, written, store, operation, seen, Set.of());
    }

    /** As above, the stories raised with the edit counted among the items written. */
    private static Saved saved(
            final Board before,
            final CommandGroups.Written written,
            final PlanningStore store,
            final Operation operation,
            final Basis seen,
            final Set<String> raised) {
        final Board after = written.judged(store);
        final Set<String> targets = new LinkedHashSet<>(Targets.of(before, operation));
        targets.addAll(raised);
        return new Saved(
                after,
                written.board() == null
                        ? Map.of()
                        : WrittenVersions.of(before, after, targets, seen),
                raised);
    }

    /**
     * Makes a story with its issues from an idea, which changes no item that stands, so the
     * versions seen are not checked.
     *
     * @param project the project's checked name
     * @param seen the versions the caller saw
     * @param idea the idea, each member null where it is missing
     * @param shape the faults of the idea's shape its reader found
     * @param confirm whether the caller confirmed the lines that name who asked for them
     * @return the story's and its issues' ids and the board after the save
     * @throws org.fuin.porelo.planner.core.WorkRefusal {@code IdeaRefused} for a malformed idea,
     *     {@code WorkRunning} while a task of a gone story's run still works
     * @throws Refusal {@code TextDated} for a line that carries a date, {@code TextNeedsConfirm}
     *     for one that names who asked for it while not confirmed
     * @throws UnsupportedOperationException when the store adds no ideas
     */
    public Added createStory(
            final String project,
            final Basis seen,
            final NewIdeas.Idea idea,
            final List<String> shape,
            final boolean confirm) {
        final Projects.Given given = projects.given(project);
        try {
            final Added added =
                    given.work()
                            .newStory(
                                    board -> {
                                        Edits.unchanged(
                                                board,
                                                seen,
                                                Targets.of(board, new Operation.StoryFromIdea()));
                                        final NewIdea checked = NewIdeas.check(board, idea, shape);
                                        BoardTextChecks.judge(
                                                BoardTextChecks.idea(checked), confirm);
                                        return checked;
                                    },
                                    (board, checked) ->
                                            added(
                                                    board,
                                                    Targets.of(
                                                            board, new Operation.StoryFromIdea()),
                                                    written(
                                                            project,
                                                            given.store(),
                                                            id ->
                                                                    new Command.CreateIdea(
                                                                            id,
                                                                            checked,
                                                                            seen,
                                                                            Recheck.none())),
                                                    seen));
            LOG.info(
                    "Made story {} in project {} as revision {}",
                    LogText.of(added.story()),
                    LogText.of(project),
                    LogText.of(added.board().revision().value()));
            return added;
        } finally {
            changes.saved(project);
        }
    }

    /**
     * Answers whether the project's store makes a story over issues that stand.
     *
     * @param project the project's checked name
     * @return true when it does
     */
    public boolean makesStoriesFromIssues(final String project) {
        return projects.store(project).makesStoriesFromIssues();
    }

    /**
     * Makes a story over issues that stand on the board, against the versions the caller saw of
     * them and of the story an earlier attempt made; a started task at work on one of them refuses
     * it.
     *
     * @param project the project's checked name
     * @param seen the versions the caller saw
     * @param story the story, each member null where it is missing; null when it is no object
     * @param existing the issues' checked ids, in the story's order
     * @param shape the faults of the story's shape its reader found
     * @param confirm whether the caller confirmed the lines that name who asked for them
     * @return the story's and its issues' ids and the board after the save
     * @throws org.fuin.porelo.planner.core.WorkRefusal {@code IdeaRefused} naming each issue that
     *     cannot be taken, {@code IssueInStory} for one another story holds, {@code WorkRunning}
     *     while a task works one of them, naming it, or a gone story's run
     * @throws UnsupportedOperationException when the store makes no story from issues
     */
    public Added createStoryFromIssues(
            final String project,
            final Basis seen,
            final NewIdeas.@Nullable Story story,
            final List<String> existing,
            final List<String> shape,
            final boolean confirm) {
        final Projects.Given given = projects.given(project);
        try {
            final Added added =
                    given.work()
                            .newStory(
                                    existing,
                                    board -> {
                                        final StoryFromIssues checked =
                                                NewIdeas.checkFromIssues(
                                                        board, story, existing, shape);
                                        Edits.unchanged(
                                                board,
                                                seen,
                                                Targets.of(
                                                        board,
                                                        new Operation.CreateStoryFromIssues(
                                                                checked)));
                                        BoardTextChecks.judge(
                                                BoardTextChecks.story(checked), confirm);
                                        return checked;
                                    },
                                    (board, checked) ->
                                            added(
                                                    board,
                                                    Targets.of(
                                                            board,
                                                            new Operation.CreateStoryFromIssues(
                                                                    checked)),
                                                    written(
                                                            project,
                                                            given.store(),
                                                            id ->
                                                                    new Command.CreateStory(
                                                                            id,
                                                                            checked,
                                                                            seen,
                                                                            Recheck.none())),
                                                    seen));
            LOG.info(
                    "Made story {} of {} issues in project {} as revision {}",
                    LogText.of(added.story()),
                    added.issues().size(),
                    LogText.of(project),
                    LogText.of(added.board().revision().value()));
            return added;
        } finally {
            changes.saved(project);
        }
    }

    /**
     * Sets an issue's fields, against the version the caller saw of it.
     *
     * @param project the project's checked name
     * @param issue the issue's checked id
     * @param seen the versions the caller saw
     * @param fields the fields to set
     * @return the saved board and versions
     */
    public Saved setFields(
            final String project, final String issue, final Basis seen, final Fields fields) {
        return setFields(projects.given(project), project, issue, seen, fields);
    }

    /**
     * As {@link #setFields} on the entry of the project the caller took once, so a change of
     * several steps reads one store.
     *
     * @param given the project's entry, taken once by the caller
     * @return the saved board and versions
     */
    public Saved setFields(
            final Projects.Given given,
            final String project,
            final String issue,
            final Basis seen,
            final Fields fields) {
        try {
            return given.work()
                    .aloneBeside(
                            Set.of(issue),
                            Set.of(),
                            () -> {
                                final PlanningStore store = given.store();
                                final Board board = store.board();
                                Edits.unchanged(
                                        board,
                                        seen,
                                        Targets.of(board, new Operation.SetFields(issue)));
                                Edits.fields(board, issue, fields);
                                final Map<String, String> raised =
                                        Edits.raisedByFields(board, issue, fields);
                                final Saved saved =
                                        saved(
                                                board,
                                                written(
                                                        project,
                                                        given.store(),
                                                        id ->
                                                                new Command.SetFields(
                                                                        id,
                                                                        issue,
                                                                        fields,
                                                                        seen,
                                                                        Recheck.none()),
                                                        raised,
                                                        Basis.of(board)),
                                                store,
                                                new Operation.SetFields(issue),
                                                seen,
                                                raised.keySet());
                                saved("the fields of issue", issue, project, saved.revision());
                                return saved;
                            });
        } finally {
            changes.saved(project);
        }
    }

    /**
     * Sets a story's whole issue list, against the versions the caller saw of the story and of
     * every issue it gains or loses; a list equal to the story's writes nothing.
     *
     * @param project the project's checked name
     * @param story the story's checked id
     * @param seen the versions the caller saw
     * @param issues the issues' checked ids, in the story's order
     * @return the saved board and versions, current when nothing changed
     */
    public Saved setStoryIssues(
            final String project, final String story, final Basis seen, final List<String> issues) {
        return setStoryIssues(projects.given(project), project, story, seen, issues);
    }

    /**
     * As {@link #setStoryIssues} on the entry of the project the caller took once, so a change of
     * several steps reads one store.
     *
     * @param given the project's entry, taken once by the caller
     * @return the saved board and versions
     */
    public Saved setStoryIssues(
            final Projects.Given given,
            final String project,
            final String story,
            final Basis seen,
            final List<String> issues) {
        try {
            return given.work()
                    .storyIssues(
                            story,
                            issues,
                            board -> {
                                Edits.unchanged(
                                        board,
                                        seen,
                                        Targets.of(
                                                board,
                                                new Operation.SetStoryIssues(story, issues)));
                                Edits.storyIssues(board, story, issues);
                            },
                            board -> {
                                if (board.story(story)
                                        .map(Story::issues)
                                        .orElseThrow()
                                        .equals(issues)) {
                                    return saved(
                                            board,
                                            board,
                                            new Operation.SetStoryIssues(story, issues),
                                            seen);
                                }
                                final Map<String, String> raised =
                                        Edits.raisedByStoryIssues(board, story, issues);
                                final CommandGroups.Written wrote =
                                        written(
                                                project,
                                                given.store(),
                                                id ->
                                                        new Command.SetStoryIssues(
                                                                id,
                                                                story,
                                                                issues,
                                                                seen,
                                                                Recheck.none()),
                                                raised,
                                                Basis.of(board));
                                final Saved saved =
                                        saved(
                                                board,
                                                wrote,
                                                given.store(),
                                                new Operation.SetStoryIssues(story, issues),
                                                seen,
                                                raised.keySet());
                                saved("the issues of story", story, project, saved.revision());
                                return saved;
                            });
        } finally {
            changes.saved(project);
        }
    }

    /**
     * Sets an issue's whole list of blockers, against the version the caller saw of it; whether the
     * blockers lead back to it is checked again on the blockers the store reads at the write. A
     * list equal to the issue's writes nothing.
     *
     * @param project the project's checked name
     * @param issue the issue's checked id
     * @param seen the versions the caller saw
     * @param blockedBy the blockers' checked ids
     * @return the saved board and versions, current when nothing changed
     */
    public Saved setBlockedBy(
            final String project,
            final String issue,
            final Basis seen,
            final List<String> blockedBy) {
        return setBlockedBy(projects.given(project), project, issue, seen, blockedBy);
    }

    /**
     * As {@link #setBlockedBy} on the entry of the project the caller took once, so a change of
     * several steps reads one store.
     *
     * @param given the project's entry, taken once by the caller
     * @return the saved board and versions
     */
    public Saved setBlockedBy(
            final Projects.Given given,
            final String project,
            final String issue,
            final Basis seen,
            final List<String> blockedBy) {
        try {
            return given.work()
                    .alone(
                            () -> {
                                final PlanningStore store = given.store();
                                final Board board = store.board();
                                Edits.unchanged(
                                        board,
                                        seen,
                                        Targets.of(board, new Operation.SetBlockedBy(issue)));
                                if (!Edits.blockedBy(board, issue, blockedBy)) {
                                    return saved(
                                            board, board, new Operation.SetBlockedBy(issue), seen);
                                }
                                final Recheck blockers =
                                        new Recheck(
                                                Set.of(Recheck.Need.BLOCKERS),
                                                Set.of(issue),
                                                dependencies ->
                                                        Rules.blockedBy(
                                                                dependencies, issue, blockedBy));
                                final Saved saved =
                                        saved(
                                                board,
                                                written(
                                                        project,
                                                        given.store(),
                                                        id ->
                                                                new Command.SetBlockers(
                                                                        id, issue, blockedBy, seen,
                                                                        blockers)),
                                                store,
                                                new Operation.SetBlockedBy(issue),
                                                seen);
                                saved("the blockers of issue", issue, project, saved.revision());
                                return saved;
                            });
        } finally {
            changes.saved(project);
        }
    }

    /**
     * Sets a story's or an issue's title and named parts, against the version the caller saw of it;
     * a text equal to the item's writes nothing. A task at work on the issue does not refuse it.
     *
     * @param project the project's checked name
     * @param id the item's checked id
     * @param seen the versions the caller saw
     * @param edit the change
     * @param confirm whether the caller confirmed the lines that name who asked for them
     * @return the saved board and versions, current when nothing changed
     * @throws org.fuin.porelo.planner.core.Moves.Refused {@code EditNotAllowed} for a change core
     *     or the store refuses
     * @throws Refusal {@code TextDated} for a line added or changed that carries a date, {@code
     *     TextNeedsConfirm} for one that names who asked for it while not confirmed
     * @throws org.fuin.porelo.planner.core.WorkRefusal {@code WorkRunning} while a save in flight,
     *     a stage result's among them, writes the item
     */
    public Saved setText(
            final String project,
            final String id,
            final Basis seen,
            final TextEdit edit,
            final boolean confirm) {
        return setText(projects.given(project), project, id, seen, edit, confirm);
    }

    /**
     * As {@link #setText} on the entry of the project the caller took once, so a change of several
     * steps reads one store.
     *
     * @param given the project's entry, taken once by the caller
     * @param confirm whether the caller confirmed the lines that name who asked for them
     * @return the saved board and versions
     */
    public Saved setText(
            final Projects.Given given,
            final String project,
            final String id,
            final Basis seen,
            final TextEdit edit,
            final boolean confirm) {
        final boolean story = edit.kind() == TextEdit.Kind.STORY;
        try {
            // A save in flight of the item, a stage result's among them, refuses the edit: the
            // result was judged against the text the edit would change.
            return given.work()
                    .aloneBeside(
                            story ? Set.of() : Set.of(id),
                            story ? Set.of(id) : Set.of(),
                            () -> {
                                final PlanningStore store = given.store();
                                final Board board = store.board();
                                Edits.unchanged(
                                        board,
                                        seen,
                                        Targets.of(
                                                board,
                                                edit.kind() == TextEdit.Kind.STORY
                                                        ? new Operation.SetStoryText(id)
                                                        : new Operation.SetIssueText(id)));
                                final TextEdit checked = Edits.text(board, id, edit);
                                // Only the lines the edit adds are judged, against the board read
                                // under the lock, before anything is written.
                                BoardTextChecks.judge(
                                        BoardTextChecks.edit(board, id, checked), confirm);
                                final Saved saved;
                                try {
                                    saved =
                                            saved(
                                                    board,
                                                    written(
                                                            project,
                                                            given.store(),
                                                            command ->
                                                                    new Command.SetText(
                                                                            command,
                                                                            id,
                                                                            checked,
                                                                            seen,
                                                                            Recheck.none())),
                                                    store,
                                                    edit.kind() == TextEdit.Kind.STORY
                                                            ? new Operation.SetStoryText(id)
                                                            : new Operation.SetIssueText(id),
                                                    seen);
                                } catch (final TextEdit.Refused refused) {
                                    throw Edits.refused(refused, "");
                                }
                                saved(
                                        edit.kind() == TextEdit.Kind.STORY
                                                ? "the text of story"
                                                : "the text of issue",
                                        id,
                                        project,
                                        saved.revision());
                                return saved;
                            });
        } finally {
            changes.saved(project);
        }
    }

    /**
     * Adds an issue made outside the project from the board's offer, against the version the caller
     * saw of it. A store that adds none is asked first, so it is refused as not offered for any
     * issue; then core checks the offer, and the store checks it again under its save's lock.
     *
     * @param project the project's checked name
     * @param issue the issue's checked tracker reference
     * @param seen the versions the caller saw
     * @return the saved board and versions
     * @throws UnsupportedOperationException when the store adds no issue made outside the project
     * @throws org.fuin.porelo.planner.core.Moves.Refused {@code NotUnlisted} for an issue the board
     *     does not offer or the tracker no longer holds, {@code EditNotAllowed} for one the board
     *     could not hold once added
     */
    public Saved addUnlistedIssue(final String project, final String issue, final Basis seen) {
        final Projects.Given given = projects.given(project);
        try {
            return given.work()
                    .alone(
                            () -> {
                                final PlanningStore store = given.store();
                                if (!store.addsUnlistedIssues()) {
                                    throw new UnsupportedOperationException(
                                            PlanningStore.NOT_OFFERED);
                                }
                                final Board board = store.board();
                                Edits.unlisted(board, issue);
                                Edits.unchanged(
                                        board,
                                        seen,
                                        Targets.of(board, new Operation.AddUnlistedIssue(issue)));
                                final Saved saved;
                                try {
                                    saved =
                                            saved(
                                                    board,
                                                    written(
                                                            project,
                                                            given.store(),
                                                            id ->
                                                                    new Command.AddUnlisted(
                                                                            id,
                                                                            issue,
                                                                            seen,
                                                                            Recheck.none())),
                                                    store,
                                                    new Operation.AddUnlistedIssue(issue),
                                                    seen);
                                } catch (final StoreException.NoSuchIssue gone) {
                                    throw Edits.notUnlisted(issue);
                                } catch (final StoreException.NotSavable refused) {
                                    // The store's words are fixed and never repeat the tracker's.
                                    throw Edits.refused(
                                            issue, "issue", String.valueOf(refused.getMessage()));
                                }
                                saved(
                                        "the issue made outside the project",
                                        issue,
                                        project,
                                        saved.revision());
                                return saved;
                            });
        } finally {
            changes.saved(project);
        }
    }

    /**
     * Writes a comment on an issue with the person's own access; the board shows no comment, so no
     * version is checked and the windows are told nothing. A task's comment opens with the task's
     * name and an empty line, and one holding an HTML comment is refused.
     *
     * @param project the project's checked name
     * @param issue the issue's checked id
     * @param text the comment's text
     */
    public void comment(final String project, final String issue, final String text) {
        final Projects.Given given = projects.given(project);
        final Caller caller = Caller.current();
        given.work()
                .alone(
                        () -> {
                            final PlanningStore store = given.store();
                            final Board board = store.board();
                            Edits.comment(board, issue, text);
                            if (caller.task() && text.contains("<!--")) {
                                // A record line or words hidden from the person, in a task's
                                // own words: refused, never rewritten behind its back.
                                throw Edits.refused(
                                        issue,
                                        "text",
                                        "A task's comment does not hold an HTML comment.");
                            }
                            // A task's comment opens with its name, so a reader of the tracker
                            // tells it from the person's; checked again with it, for its length.
                            final String body =
                                    caller.task() ? caller.name() + "\n\n" + text : text;
                            Edits.comment(board, issue, body);
                            written(
                                    project,
                                    given.store(),
                                    id -> new Command.Comment(id, issue, body));
                            // Its words are the person's, so only that it was written is logged.
                            LOG.info(
                                    "Wrote a comment on issue {} of project {}",
                                    LogText.of(issue),
                                    LogText.of(project));
                            return issue;
                        });
    }

    /** The queue that writes a project's commands. */
    CommandQueue queue(final String project, final PlanningStore store) {
        return queues.queue(project, store);
    }

    static void saved(
            final String what, final String item, final String project, final String revision) {
        LOG.info(
                "Saved {} {} of project {} as revision {}",
                what,
                LogText.of(item),
                LogText.of(project),
                LogText.of(revision));
    }

    /**
     * Hands a save to the project's queue as one command per item, each judged on the version seen
     * of it, and answers the board after it.
     */
    private Board submitted(
            final String name,
            final PlanningStore store,
            final Writes writes,
            final Basis seen,
            final Recheck recheck,
            final Board board) {
        return CommandGroups.saved(
                queues.queue(name, store).submit(CommandGroups.of(writes, seen, recheck, board)),
                store);
    }

    /**
     * Keeps a failed read-back distinct from the store's older held board. The versions answered
     * are those of the targets and, of a story that holds a written issue, only one the caller's
     * own versions seen name.
     */
    private BoardService.Saved submitted(
            final String name,
            final PlanningStore store,
            final Writes writes,
            final Basis seen,
            final Recheck recheck,
            final Board before,
            final Set<String> targets,
            final Basis named) {
        return submitted(name, store, writes, seen, recheck, before, targets, named, false);
    }

    /**
     * Hands a save to the queue as {@link #submitted(String, PlanningStore, Writes, Basis, Recheck,
     * Board, Set, Basis)} does; one whose caller judges it again refused for an item changed since
     * gives its group up and is answered changed, so the caller writes again only what does not
     * stand, and no command of it never sent is kept beside the one sent again.
     */
    private BoardService.Saved submitted(
            final String name,
            final PlanningStore store,
            final Writes writes,
            final Basis seen,
            final Recheck recheck,
            final Board before,
            final Set<String> targets,
            final Basis named,
            final boolean judgedAgain) {
        final CommandQueue queue = queues.queue(name, store);
        final CommandGroup group = CommandGroups.of(writes, seen, recheck, before);
        final CommandOutcome outcome = queue.submit(group);
        if (judgedAgain
                && outcome instanceof CommandOutcome.Refused refused
                && !refused.mayHaveWritten()
                && refused.cause() instanceof StoreException.Changed changed) {
            // What stands is judged a no-op on the board read again; the rest is sent anew.
            queue.forget(group.id());
            throw changed;
        }
        final var done = CommandGroups.done(outcome, store);
        final @Nullable Board after = done.board();
        return new BoardService.Saved(
                after == null ? store.board() : after,
                after == null ? Map.of() : WrittenVersions.of(before, after, targets, named));
    }

    /**
     * Answers what a batch of moves would do and what it can do harm by, writing nothing.
     *
     * @param name the project's checked name
     * @param moves the checked moves, in order
     * @return the preview with its digest
     */
    public org.fuin.porelo.planner.app.answers.MovePreview previewMoves(
            final String name, final List<Moves.Move> moves) {
        final Projects.Given given = projects.given(name);
        refuseReasons(given.store(), moves);
        final MovePreview preview;
        try {
            preview = given.work().preview(moves);
        } catch (final UnsupportedOperationException e) {
            throw movesNotOffered(name);
        }
        return new org.fuin.porelo.planner.app.answers.MovePreview(
                preview.revision(),
                preview.digest(given.repository(), given.branch()),
                targets(preview.targets()),
                preview.issues().stream().map(BoardService::movedIssue).toList(),
                preview.stories().stream()
                        .map(story -> new MovedStory(story.id(), story.from(), story.to()))
                        .toList(),
                preview.warnings().stream().map(BoardService::warning).toList());
    }

    /**
     * Saves a batch of moves, all or none, and only the batch whose preview the person saw, under
     * the project's lock, and tells the project's windows of it.
     *
     * @param name the project's checked name
     * @param moves the checked moves, in order
     * @param basis the versions the person saw
     * @param digest the digest of the batch's preview, or null for a batch that confirms every
     *     warning, which the planner's own preview then stands for
     * @param confirm whether a story may stand where its issues do not fit
     * @return the revision after the save, the issues moved and the runs it stopped
     */
    public Moved saveMoves(
            final String name,
            final List<Moves.Move> moves,
            final Basis basis,
            final @Nullable String digest,
            final boolean confirm) {
        final Projects.Given given = projects.given(name);
        refuseReasons(given.store(), moves);
        if (digest == null && !confirm || digest != null && !DIGEST.matcher(digest).matches()) {
            throw WorkRefusal.moveNotAllowed("", "", "", "The body names no preview's digest.");
        }
        final String judged;
        try {
            // A caller that confirms every warning needs no preview of its own; the planner's
            // preview of the same moves stands for it.
            judged =
                    digest != null
                            ? digest
                            : given.work()
                                    .preview(moves)
                                    .digest(given.repository(), given.branch());
        } catch (final UnsupportedOperationException e) {
            throw movesNotOffered(name);
        }
        try {
            final WorkRun.MoveSaved<Moved> saved =
                    given.work()
                            .moves(
                                    moves,
                                    basis,
                                    judged,
                                    confirm,
                                    given.repository(),
                                    given.branch(),
                                    (board, runs) ->
                                            new Moved(
                                                    board.revision().value(),
                                                    Moves.check(board, moves, runs).moved(),
                                                    List.of()),
                                    runs -> saveMoves(name, given.store(), basis, moves, runs));
            final Moved moved = saved.saved();
            return new Moved(moved.revision(), moved.moved(), stopped(saved.stopped()));
        } catch (final UnsupportedOperationException e) {
            throw movesNotOffered(name);
        } finally {
            changes.saved(name);
        }
    }

    /**
     * Answers what the correction of one warning would write, writing nothing.
     *
     * @param name the project's checked name
     * @param asked the checked correction
     * @return the preview with its digest
     */
    public CorrectionPreview previewCorrection(final String name, final Corrections.Asked asked) {
        final Projects.Given given = projects.given(name);
        final Corrections.Preview preview;
        try {
            preview = given.work().correctionPreview(asked);
        } catch (final UnsupportedOperationException e) {
            throw correctionNotOffered(name);
        }
        return new CorrectionPreview(
                preview.revision(),
                preview.digest(given.repository(), given.branch()),
                targets(preview.targets()),
                asked.story() ? asked.id() : null,
                asked.story() ? null : asked.id(),
                null,
                asked.warning(),
                preview.from(),
                asked.choice(),
                List.of());
    }

    /**
     * Saves the correction of one warning whose preview the person confirmed, under the project's
     * writer lock, writing nothing for a stale, changed or repeated confirm; it writes no state, so
     * it stops no run. The project's windows are told of it.
     *
     * @param name the project's checked name
     * @param asked the checked correction
     * @param basis the versions the person saw
     * @param digest the preview's digest, checked for its form
     * @return the revision after the save and the versions of its targets
     */
    public CorrectionSaved saveCorrection(
            final String name,
            final Corrections.Asked asked,
            final Basis basis,
            final String digest) {
        final Projects.Given given = projects.given(name);
        try {
            final BoardService.Saved saved =
                    given.work()
                            .correction(
                                    asked,
                                    basis,
                                    digest,
                                    given.repository(),
                                    given.branch(),
                                    (before, after) ->
                                            new BoardService.Saved(
                                                    after == null ? given.store().board() : after,
                                                    after == null
                                                            ? Map.of()
                                                            : WrittenVersions.of(
                                                                    before,
                                                                    after,
                                                                    Targets.of(
                                                                            before,
                                                                            new Operation.Correct(
                                                                                    asked)),
                                                                    basis)));
            LOG.info(
                    "Saved a correction of {} in project {} as revision {}",
                    LogText.of(asked.id()),
                    LogText.of(name),
                    LogText.of(saved.revision()));
            return new CorrectionSaved(saved.revision(), saved.versions());
        } catch (final StoreException.NotSavable e) {
            throw WorkRefusal.moveNotAllowed(
                    e.subject(), "", asked.choice(), String.valueOf(e.getMessage()));
        } catch (final UnsupportedOperationException e) {
            throw correctionNotOffered(name);
        } finally {
            changes.saved(name);
        }
    }

    /**
     * Moves many issues to their states in one call, as {@link #moveMany(String, Projects.Given,
     * List, Map)} does within the call's time, and tells the project's windows of it.
     *
     * <p>A task's move into a closed state is refused as PersonOnly before it is judged, and the
     * batch's other moves go on.
     *
     * @param name the project's checked name
     * @param asks the moves
     * @param caller who asks: a task, or the window
     * @return the revision after the call and what became of each move
     */
    public BatchSaved moveIssues(
            final String name, final List<MoveIssues.Ask> asks, final Caller caller) {
        final CallBudget.Started started = budget.start();
        try {
            if (caller.principal() == null) {
                return moveMany(name, projects.given(name), asks, Map.of(), started).answer();
            }
            final Projects.Given given = projects.given(name);
            final Board read = given.store().board();
            final Map<Integer, Refusal> personOnly = new LinkedHashMap<>();
            final List<MoveIssues.Ask> allowed = new ArrayList<>();
            for (int at = 0; at < asks.size(); at++) {
                final MoveIssues.Ask ask = asks.get(at);
                final Refusal refused =
                        PersonOnly.of(
                                caller, read.workflow(), ask.issue(), ask.to(), ask.through());
                if (refused == null) {
                    allowed.add(ask);
                } else {
                    personOnly.put(at, refused);
                }
            }
            if (personOnly.isEmpty()) {
                return moveMany(name, given, asks, Map.of(), started).answer();
            }
            final BatchSaved saved =
                    allowed.isEmpty()
                            ? new BatchSaved(read.revision().value(), List.of(), Map.of())
                            : moveMany(name, given, allowed, Map.of(), started).answer();
            return withPersonOnly(asks, personOnly, saved);
        } finally {
            changes.saved(name);
        }
    }

    /**
     * The answer of the moves that went on, each PersonOnly refusal put back in the place its move
     * was sent at, so the answer names every move once, in the order sent.
     */
    private static BatchSaved withPersonOnly(
            final List<MoveIssues.Ask> asks,
            final Map<Integer, Refusal> personOnly,
            final BatchSaved saved) {
        final List<ItemResult> results = new ArrayList<>();
        final java.util.Iterator<ItemResult> rest = saved.results().iterator();
        for (int at = 0; at < asks.size(); at++) {
            final Refusal refused = personOnly.get(at);
            if (refused != null) {
                results.add(
                        new ItemResult(
                                asks.get(at).issue(),
                                null,
                                ItemResult.OutcomeEnum.REFUSED,
                                null,
                                null,
                                null,
                                Problems.answer(refused)));
            } else if (rest.hasNext()) {
                results.add(rest.next());
            }
        }
        rest.forEachRemaining(results::add);
        return new BatchSaved(saved.revision(), results, saved.versions());
    }

    /**
     * Adds an issue with its requested placement, as {@link #addIssue(String,
     * WorkRequests.IssueRequest)} does, and tells the project's windows of it. A task's new issue
     * in a closed state is refused as PersonOnly before anything else is judged.
     *
     * @param name the project's checked name
     * @param body the new issue
     * @param caller who asks: a task, or the window
     * @return the new issue's id and the board after the save
     */
    public AddedIssue createIssue(
            final String name, final WorkRequests.IssueRequest body, final Caller caller) {
        try {
            if (caller.principal() != null) {
                final Refusal refused =
                        PersonOnly.of(
                                caller,
                                projects.given(name).store().board().workflow(),
                                "",
                                body.state(),
                                List.of());
                if (refused != null) {
                    throw refused;
                }
            }
            return addIssue(name, body);
        } finally {
            changes.saved(name);
        }
    }

    /**
     * Sets who works an issue, as {@link #workerOf(String, String, WorkRequests.WorkerRequest)}
     * does, and tells the project's windows of it.
     *
     * @param name the project's checked name
     * @param issue the issue's checked id
     * @param body the new worker and the versions seen
     * @return the revision after the save, unchanged when the issue had that worker already
     */
    public BoardService.Saved setWorker(
            final String name, final String issue, final WorkRequests.WorkerRequest body) {
        try {
            return workerOf(name, issue, body);
        } finally {
            changes.saved(name);
        }
    }

    /**
     * Sets a story's priority, saved as a move is saved, under the project's lock: the priority
     * touches no issue, so a started task does not hold it back, but a save in flight that writes
     * the story or one of its issues, a stage result's among them, refuses it as WorkRunning. The
     * project's windows are told of it.
     *
     * @param name the project's checked name
     * @param story the story's checked id
     * @param body the new priority and the versions seen
     * @return the revision after the save, unchanged when the story had that priority already
     */
    public PrioritySaved setPriority(
            final String name, final String story, final WorkRequests.PriorityRequest body) {
        try {
            final Projects.Given given = projects.given(name);
            // A stage result's save is matched through its issues, so the story's are named with
            // their sub-issues, read under the lock.
            return given.work()
                    .aloneBeside(
                            board ->
                                    new WorkRun.Items(
                                            StoryRules.issuesOf(board, story), Set.of(story)),
                            () -> savePriority(name, given.store(), story, body));
        } finally {
            changes.saved(name);
        }
    }

    /**
     * Gives the planner a project.
     *
     * @param name the project's checked name
     * @param repository its own repository's clone URL
     * @param branch its branch, or null for the remote's default
     */
    public void giveProject(
            final String name, final String repository, final @Nullable String branch) {
        projects.put(name, repository, branch);
        // The repository's address may carry a credential; the project's name says which it is.
        LOG.info("The window gave project {}", LogText.of(name));
    }

    /**
     * Reads one issue, or one story with its issues, from the tracker anew and tells every stream
     * of the project the board with it, also after a refusal, since an item found gone is dropped
     * from the board the streams show.
     *
     * @param name the project's checked name
     * @param item the issue's or story's checked id
     */
    public void refreshItem(final String name, final String item) {
        final Projects.Given given = projects.given(name);
        try {
            given.store().refreshItem(item);
        } catch (final UnsupportedOperationException e) {
            throw WorkRefusal.notOffered(
                    name,
                    "This planner reads no single item anew; refreshProject reads the project"
                            + " whole.");
        } finally {
            changes.saved(name);
        }
    }

    /** The targets a preview found, each with its version, in their order. */
    private static List<Target> targets(final Map<String, String> targets) {
        return targets.entrySet().stream()
                .map(target -> new Target(target.getKey(), target.getValue()))
                .toList();
    }

    private static MovedIssue movedIssue(final MovePreview.MovedIssue issue) {
        return new MovedIssue(issue.id(), issue.repository(), issue.from(), issue.to());
    }

    private static MoveWarning warning(final MovePreview.Warning warning) {
        return new MoveWarning(
                MoveWarning.KindEnum.fromValue(warning.kind()),
                warning.item(),
                warning.from(),
                warning.to(),
                warning.run(),
                warning.tasks(),
                warning.offers(),
                warning.issues().stream().map(BoardService::movedIssue).toList(),
                warning.skipped());
    }

    /** The runs a confirmed save stopped, as the window ends their tasks. */
    private static List<StoppedRun> stopped(final List<WorkRun.StoppedRun> runs) {
        return runs.stream()
                .map(
                        run ->
                                new StoppedRun(
                                        run.story(),
                                        run.run(),
                                        run.tasks().stream()
                                                .map(t -> new StoppedTask(t.task(), t.container()))
                                                .toList()))
                .toList();
    }

    /**
     * Refuses a batch carrying a reason on a store that keeps none, in its preview and before its
     * save's digest, so a window that offered one anyway learns it before anything is asked.
     */
    private static void refuseReasons(final PlanningStore store, final List<Moves.Move> moves) {
        if (store.keepsReasons()) {
            return;
        }
        for (final Moves.Move move : moves) {
            if (move.reason() != null) {
                throw new StoreException.NotSavable(move.id(), "this store keeps no reason");
            }
        }
    }

    /**
     * Answers the calls a repository's correction would make, writing nothing.
     *
     * @param name the project's checked name
     * @param asked the repository's correction
     * @return the preview with its digest
     */
    public CorrectionPreview previewLabels(final String name, final Corrections.Repository asked) {
        final Projects.Given given = projects.given(name);
        final Corrections.Labels preview;
        try {
            preview = given.work().labelsPreview(asked);
        } catch (final UnsupportedOperationException e) {
            throw correctionNotOffered(name);
        }
        return new CorrectionPreview(
                preview.revision(),
                preview.digest(given.repository(), given.branch()),
                List.of(),
                null,
                null,
                asked.repository(),
                asked.warning(),
                "",
                "",
                preview.calls().stream().map(BoardService::labelCall).toList());
    }

    /**
     * Makes the calls of a repository's correction whose preview the person confirmed, and tells
     * the project's windows of it.
     *
     * @param name the project's checked name
     * @param asked the repository's correction
     * @param digest the preview's digest, checked for its form
     * @return the revision after the calls
     */
    public CorrectionSaved saveLabels(
            final String name, final Corrections.Repository asked, final String digest) {
        final Projects.Given given = projects.given(name);
        try {
            final Board saved =
                    given.work().labels(asked, digest, given.repository(), given.branch());
            LOG.info(
                    "Set the labels of repository {} right in project {}",
                    LogText.of(asked.repository()),
                    LogText.of(name));
            return new CorrectionSaved(saved.revision().value(), Map.of());
        } catch (final StoreException.NotSavable e) {
            throw WorkRefusal.moveNotAllowed(e.subject(), "", "", String.valueOf(e.getMessage()));
        } catch (final UnsupportedOperationException e) {
            throw correctionNotOffered(name);
        } finally {
            changes.saved(name);
        }
    }

    private static LabelCall labelCall(final RepositoryWarning.Call call) {
        return new LabelCall(
                LabelCall.ActionEnum.fromValue(call.action().spelled()),
                call.label(),
                call.color(),
                call.description());
    }

    private static WorkRefusal correctionNotOffered(final String name) {
        return WorkRefusal.notOffered(
                name, "This planner offers no such correction of the warning.");
    }

    private static WorkRefusal movesNotOffered(final String name) {
        return WorkRefusal.notOffered(name, "This planner does not save moves.");
    }

    private Moved saveMoves(
            final String name,
            final PlanningStore store,
            final Basis basis,
            final List<Moves.Move> moves,
            final Moves.Runs runs) {
        final Board board = store.board();
        final Moves.Planned planned;
        final Board saved;
        try {
            planned = Moves.check(board, moves, runs);
            if (planned.none()) {
                // Nothing changes, so no repository is locked or asked.
                return new Moved(board.revision().value(), planned.moved(), List.of());
            }
            // The store checks the targets again where it saves, and the moves' rules on the
            // parents and stories' issues it reads there, so a change between this check and the
            // save refuses it.
            final Set<String> from = new java.util.TreeSet<>(Moves.touched(board, moves));
            from.addAll(Moves.stories(board, moves));
            saved =
                    submitted(
                            name,
                            store,
                            planned.writes().landed(board),
                            basis,
                            new Recheck(
                                    Set.of(Recheck.Need.STORY_ISSUES, Recheck.Need.PARENT),
                                    from,
                                    dependencies -> Rules.moves(dependencies, moves, runs)),
                            board);
        } catch (final StoreException.PartlySaved e) {
            // The repositories pushed first hold the save, and every window shows what they hold.
            throw e;
        } catch (final StoreException.NotSavable e) {
            final String item = e.subject();
            throw WorkRefusal.moveNotAllowed(
                    item,
                    board.issue(item)
                            .map(Issue::state)
                            .or(() -> board.story(item).map(Story::state))
                            .orElse(""),
                    moves.stream()
                            .filter(move -> move.id().equals(item))
                            .map(Moves.Move::to)
                            .findFirst()
                            .orElse(""),
                    String.valueOf(e.getMessage()));
        } catch (final UnsupportedOperationException e) {
            throw movesNotOffered(name);
        }
        LOG.info(
                "Saved {} moves of project {} as revision {}",
                moves.size(),
                LogText.of(name),
                LogText.of(saved.revision().value()));
        return new Moved(saved.revision().value(), planned.moved(), List.of());
    }

    /**
     * Moves many issues on the entry of the project the caller took once, for a caller that wrote
     * other parts of an issue's change before its move: a PartlySaved refusal of a move through
     * stages names those parts before the stages that stood.
     *
     * @param name the project's checked name
     * @param given the project's entry
     * @param asks the moves
     * @param written what of each issue's change stands already, by the issue's id, in order
     * @return the revision after the call and what became of each move
     */
    SavedMoves moveMany(
            final String name,
            final Projects.Given given,
            final List<MoveIssues.Ask> asks,
            final Map<String, List<String>> written) {
        return moveMany(name, given, asks, written, CallBudget.Started.NEVER);
    }

    /**
     * Moves many issues as {@link #moveMany(String, Projects.Given, List, Map)} does within the
     * call's time: the batch is judged as one, so the time is checked once, when the work lock is
     * held and before the first save; spent, nothing is written and every move is answered
     * CallTimeSpent, otherwise the whole batch is saved as judged.
     *
     * @param name the project's checked name
     * @param given the project's entry
     * @param asks the moves
     * @param written what of each issue's change stands already, by the issue's id, in order
     * @param started the call's time, taken when the call began
     * @return the revision after the call and what became of each move
     */
    private SavedMoves moveMany(
            final String name,
            final Projects.Given given,
            final List<MoveIssues.Ask> asks,
            final Map<String, List<String>> written,
            final CallBudget.Started started) {
        try {
            return given.work()
                    .movingIssues(
                            touched(given.store().board(), asks),
                            (running, runs) -> {
                                if (started.spent()) {
                                    // The time went before the lock was had: nothing is written.
                                    return notStarted(given.store().board(), asks);
                                }
                                return asks.stream().allMatch(ask -> ask.through().isEmpty())
                                        ? movedIssues(name, given.store(), asks, running, runs)
                                        : staged(name, given.store(), asks, running, runs, written);
                            });
        } catch (final UnsupportedOperationException e) {
            throw movesNotOffered(name);
        }
    }

    /** Answers every move as not started, the call's time being spent, writing nothing. */
    private SavedMoves notStarted(final Board board, final List<MoveIssues.Ask> asks) {
        return new SavedMoves(
                board,
                new BatchSaved(
                        board.revision().value(),
                        asks.stream().map(ask -> timeSpent(ask.issue())).toList(),
                        Map.of()));
    }

    /** The answer of a move not started because the call's time was spent. */
    private ItemResult timeSpent(final String issue) {
        return refused(issue, items.refused(CallBudget.spent(issue)));
    }

    /** The issues the moves name and the stories that hold them, as a save in flight may own. */
    private static Set<String> touched(final Board board, final List<MoveIssues.Ask> asks) {
        final Set<String> items = new LinkedHashSet<>();
        for (final MoveIssues.Ask ask : asks) {
            items.add(ask.issue());
        }
        items.addAll(StoryRules.holding(board, Set.copyOf(items)));
        return items;
    }

    /**
     * Moves issues through their stages: the whole batch is judged first, every step of each move
     * on the board the steps before it leave, so a step the rules refuse saves nothing of its
     * issue; then the stages are saved step by step, each issue's in its own order, every issue
     * that takes the same step into the same state in one batch, so each issue's stage still stands
     * as a move of its own in the store's history while a step costs one save, not one per issue;
     * the targets last in one batch. Each step is written against the board the batch was judged
     * on, its own items as the steps before left them, so a change of another item between the
     * steps refuses none; only a change of an item a step writes has the step judged again, once,
     * on the board as it stands. The work running was read under the work lock the whole call
     * holds, which no run takes before the call ends, so it is judged once for every step. A step
     * the store fails after an earlier one of the issue stood answers the issue as PartlySaved, and
     * nothing more is tried against that store.
     */
    private SavedMoves staged(
            final String name,
            final PlanningStore store,
            final List<MoveIssues.Ask> asks,
            final MovePreview.Running running,
            final Moves.Runs runs,
            final Map<String, List<String>> written) {
        final Board board = store.board();
        final MoveIssues.Judged judged =
                MoveIssues.judge(board, asks, store.keepsReasons(), running, runs);
        final Map<Integer, ItemResult> answered = new java.util.HashMap<>();
        final Map<Integer, List<String>> stood = new java.util.HashMap<>();
        final Map<String, String> versions = new java.util.TreeMap<>();
        final List<MoveIssues.Ask> targets = new ArrayList<>();
        final List<Integer> targetAt = new ArrayList<>();
        // The items a save of this call stood for, and the issues whose move stopped part way.
        final Set<String> moved = new java.util.HashSet<>();
        final Set<String> failed = new LinkedHashSet<>();
        Board held = board;
        @Nullable Problem stopped = null;
        // The asks still to be saved, in their order; one refused or failed leaves it.
        final Set<Integer> live = new LinkedHashSet<>();
        int most = 0;
        for (int at = 0; at < asks.size(); at++) {
            final MoveIssues.Item item = judged.items().get(at);
            if (item.refusal() != null) {
                answered.put(at, itemResult(item, Map.of()));
                continue;
            }
            stood.put(at, new ArrayList<>());
            live.add(at);
            most = Math.max(most, asks.get(at).through().size());
        }
        for (int step = 0; step < most && stopped == null; step++) {
            // The asks that take this step, by the state it moves them into, in the order named.
            final Map<String, List<Integer>> into = new LinkedHashMap<>();
            for (final int at : live) {
                final List<String> through = asks.get(at).through();
                if (step < through.size()) {
                    into.computeIfAbsent(through.get(step), state -> new ArrayList<>()).add(at);
                }
            }
            for (final Map.Entry<String, List<Integer>> each : into.entrySet()) {
                final String state = each.getKey();
                final List<Integer> at = each.getValue();
                try {
                    final SavedMoves saved =
                            movedIssues(
                                    name,
                                    store,
                                    at.stream()
                                            .map(
                                                    one ->
                                                            new MoveIssues.Ask(
                                                                    asks.get(one).issue(),
                                                                    state,
                                                                    null))
                                            .toList(),
                                    running,
                                    runs,
                                    held,
                                    true);
                    versions.putAll(saved.answer().versions());
                    final Map<String, String> states = new LinkedHashMap<>();
                    for (int i = 0; i < at.size(); i++) {
                        final @Nullable Problem refusal = saved.answer().results().get(i).refusal();
                        final String issue = asks.get(at.get(i)).issue();
                        if (refusal == null) {
                            java.util.Objects.requireNonNull(stood.get(at.get(i))).add(state);
                            moved.add(issue);
                            states.put(issue, state);
                        } else {
                            failedStep(board, asks, at.get(i), stood, refusal, answered, written);
                            live.remove(at.get(i));
                            failed.add(issue);
                        }
                    }
                    held = advanced(held, saved, states);
                } catch (final StoreException failure) {
                    stopped = items.failed(failure);
                    for (final int one : at) {
                        failedStep(board, asks, one, stood, stopped, answered, written);
                        live.remove(one);
                        failed.add(asks.get(one).issue());
                    }
                    break;
                }
            }
        }
        for (final int at : live) {
            final MoveIssues.Ask ask = asks.get(at);
            targets.add(new MoveIssues.Ask(ask.issue(), ask.to(), ask.reason()));
            targetAt.add(at);
        }
        SavedMoves last = null;
        if (!targets.isEmpty() && stopped == null) {
            try {
                last = movedIssues(name, store, targets, running, runs, held, false);
                versions.putAll(last.answer().versions());
            } catch (final StoreException failure) {
                stopped = items.failed(failure);
            }
        }
        final List<ItemResult> results = new ArrayList<>();
        for (int at = 0; at < asks.size(); at++) {
            final @Nullable ItemResult early = answered.get(at);
            if (early != null) {
                results.add(early);
                continue;
            }
            final MoveIssues.Ask ask = asks.get(at);
            final List<String> steps = stood.getOrDefault(at, List.of());
            final String repository = board.issue(ask.issue()).map(Issue::repository).orElse("");
            final @Nullable ItemResult result =
                    last == null ? null : last.answer().results().get(targetAt.indexOf(at));
            final @Nullable Problem refusal = result == null ? stopped : result.refusal();
            if (refusal == null && result != null) {
                results.add(result);
                moved.add(ask.issue());
            } else {
                results.add(
                        refused(
                                ask.issue(),
                                partly(
                                        ask.issue(),
                                        repository,
                                        done(written, ask.issue(), steps),
                                        java.util.Objects.requireNonNull(refusal))));
                failed.add(ask.issue());
            }
        }
        final Board after = last == null ? store.board() : last.board();
        // An issue whose move failed vouches for nothing: a story is answered only when a save
        // that completed for one of its other issues answered it.
        moved.removeAll(failed);
        for (final String issue : failed) {
            unknown(versions, List.of(board, after), issue, moved);
        }
        return new SavedMoves(
                after, new BatchSaved(after.revision().value(), results, Map.copyOf(versions)));
    }

    /** What of an issue's change stands: the parts its caller wrote, then the stages that stood. */
    private static List<String> done(
            final Map<String, List<String>> written, final String issue, final List<String> steps) {
        final List<String> done = new ArrayList<>(written.getOrDefault(issue, List.of()));
        done.addAll(steps);
        return done;
    }

    /**
     * The board a move through stages is written against after a step: the board it was judged on,
     * with each issue the step moved in its new state and each item the step's save answered a
     * version of as that save left it, so the next step's versions seen are those the store holds
     * after this call's own writes, and no other item is read again.
     */
    private static Board advanced(
            final Board held, final SavedMoves saved, final Map<String, String> states) {
        final Set<String> answered = saved.answer().versions().keySet();
        final Board after = saved.board();
        return new Board(
                held.revision(),
                held.workflow(),
                held.stories().stream()
                        .map(
                                story ->
                                        answered.contains(story.id())
                                                ? after.story(story.id()).orElse(story)
                                                : story)
                        .toList(),
                held.issues().stream()
                        .map(
                                issue -> {
                                    final @Nullable String state = states.get(issue.id());
                                    final Issue moved =
                                            state == null ? issue : issue.withState(state);
                                    return answered.contains(issue.id())
                                            ? after.issue(issue.id()).orElse(moved)
                                            : moved;
                                })
                        .toList(),
                held.work(),
                held.repositories(),
                held.faults(),
                held.owner(),
                held.unlisted(),
                held.repositoryWarnings());
    }

    /** Answers an ask whose step was refused or failed, naming the steps of it that stood. */
    private void failedStep(
            final Board board,
            final List<MoveIssues.Ask> asks,
            final int at,
            final Map<Integer, List<String>> stood,
            final Problem failed,
            final Map<Integer, ItemResult> answered,
            final Map<String, List<String>> written) {
        final String issue = asks.get(at).issue();
        final String repository = board.issue(issue).map(Issue::repository).orElse("");
        answered.put(
                at,
                refused(
                        issue,
                        partly(
                                issue,
                                repository,
                                done(written, issue, stood.getOrDefault(at, List.of())),
                                failed)));
    }

    /**
     * A refusal of an issue some steps of which stood is PartlySaved, naming those steps and what
     * of the issue's change its caller wrote before them.
     */
    private Problem partly(
            final String issue,
            final String repository,
            final List<String> steps,
            final Problem failure) {
        return steps.isEmpty() ? failure : items.partlySaved(issue, repository, steps, failure);
    }

    private static ItemResult refused(final String issue, final Problem refusal) {
        return new ItemResult(
                issue, null, ItemResult.OutcomeEnum.REFUSED, null, null, null, refusal);
    }

    /**
     * Leaves an issue whose move stopped part way out of the versions answered, since what stands
     * of it is not known from a completed save, with every story that holds it and no other issue
     * or the story itself that a save of this call stood for; a story's version answered with such
     * a save was read after it and stands.
     */
    private static void unknown(
            final Map<String, String> versions,
            final List<Board> boards,
            final String issue,
            final Set<String> moved) {
        versions.remove(issue);
        for (final Board board : boards) {
            for (final Story story : board.stories()) {
                if (story.issues().contains(issue)
                        && !moved.contains(story.id())
                        && story.issues().stream()
                                .noneMatch(
                                        other -> !other.equals(issue) && moved.contains(other))) {
                    versions.remove(story.id());
                }
            }
        }
    }

    /** Judges and saves a batch, judging it again once on the board a change left. */
    private SavedMoves movedIssues(
            final String name,
            final PlanningStore store,
            final List<MoveIssues.Ask> asks,
            final MovePreview.Running running,
            final Moves.Runs runs) {
        return movedIssues(name, store, asks, running, runs, null, false);
    }

    /**
     * Judges and saves a batch as {@link #movedIssues(String, PlanningStore, List,
     * MovePreview.Running, Moves.Runs)} does, or a step of staged moves: that is written against
     * the board it is given, the one its batch was judged on, with the versions seen of its own
     * items and no rule of the batch checked again in the store, since the batch's judgment holds;
     * only when an item it writes changed since is it judged again, once, on the board as it
     * stands. A stage of staged moves is judged again too when a part of it stood before an item
     * changed since was refused, so only the changed item can fail.
     */
    private SavedMoves movedIssues(
            final String name,
            final PlanningStore store,
            final List<MoveIssues.Ask> asks,
            final MovePreview.Running running,
            final Moves.Runs runs,
            final @Nullable Board held,
            final boolean step) {
        Board board = held == null ? store.board() : held;
        for (int attempt = 0; ; attempt++) {
            final boolean holding = held != null && attempt == 0;
            final MoveIssues.Judged judged =
                    MoveIssues.judge(board, asks, store.keepsReasons(), running, runs);
            final MovePreview preview = judged.preview();
            if (preview == null) {
                // Nothing changes, so no repository is locked or asked.
                return new SavedMoves(board, batch(board, board, judged));
            }
            final List<Moves.Move> moves = judged.moves();
            final Set<String> from = new java.util.TreeSet<>(Moves.touched(board, moves));
            from.addAll(Moves.stories(board, moves));
            try {
                final BoardService.Saved saved =
                        submitted(
                                name,
                                store,
                                judged.planned().writes().landed(board),
                                preview.basis(),
                                holding
                                        ? Recheck.none()
                                        : new Recheck(
                                                Set.of(
                                                        Recheck.Need.STORY_ISSUES,
                                                        Recheck.Need.PARENT),
                                                from,
                                                dependencies ->
                                                        Rules.moves(dependencies, moves, runs)),
                                board,
                                moveTargets(judged),
                                Basis.none(),
                                step);
                LOG.info(
                        "Moved {} issues of project {} as revision {}",
                        moves.size(),
                        LogText.of(name),
                        LogText.of(saved.revision()));
                return new SavedMoves(
                        saved.board(), batch(saved.board(), judged, saved.versions()));
            } catch (final StoreException.Changed changed) {
                if (attempt > 0) {
                    throw changed;
                }
            } catch (final Moves.Refused changed) {
                // The store's own check of the rules, on the board it holds now, found what the
                // judging did not: the board changed since it was read.
                if (attempt > 0) {
                    throw new StoreException.Changed(List.copyOf(from));
                }
            }
            board = store.board();
        }
    }

    /**
     * A batch's saved snapshot kept beside its HTTP answer for composed board changes.
     *
     * @param board the saved board, current when nothing changed
     * @param answer the batch's answer
     */
    record SavedMoves(Board board, BatchSaved answer) {}

    /** Every moved target and each accepted no-op that needs a version for its next write. */
    private static Set<String> moveTargets(final MoveIssues.Judged judged) {
        final Set<String> targets =
                new java.util.LinkedHashSet<>(judged.planned().writes().targets());
        judged.items().stream()
                .filter(item -> item.refusal() == null)
                .forEach(item -> targets.add(item.issue()));
        return targets;
    }

    /** Answers a batch that changed nothing from the board it was judged on. */
    private BatchSaved batch(
            final Board before, final Board after, final MoveIssues.Judged judged) {
        return batch(
                after,
                judged,
                WrittenVersions.of(before, after, moveTargets(judged), Basis.none()));
    }

    /** Answers only the versions known from the completed save. */
    private BatchSaved batch(
            final Board after, final MoveIssues.Judged judged, final Map<String, String> versions) {
        return new BatchSaved(
                after.revision().value(),
                judged.items().stream()
                        .map(item -> itemResult(after, judged, item, versions))
                        .toList(),
                versions);
    }

    /** An item judged but not saved, so no story was raised with it. */
    private ItemResult itemResult(final MoveIssues.Item item, final Map<String, String> versions) {
        final @Nullable RuntimeException refusal = item.refusal();
        return new ItemResult(
                item.issue(),
                null,
                ItemResult.OutcomeEnum.valueOf(item.outcome().name()),
                item.state(),
                refusal == null ? versions.get(item.issue()) : null,
                null,
                refusal == null ? null : items.refused(refusal));
    }

    private ItemResult itemResult(
            final Board after,
            final MoveIssues.Judged judged,
            final MoveIssues.Item item,
            final Map<String, String> versions) {
        final @Nullable RuntimeException refusal = item.refusal();
        final List<String> raised =
                refusal != null || !judged.planned().issues().containsKey(item.issue())
                        ? List.of()
                        : judged.planned().priorities().keySet().stream()
                                .filter(
                                        story ->
                                                StoryRules.openIssues(after, story)
                                                        .contains(item.issue()))
                                .toList();
        return new ItemResult(
                item.issue(),
                null,
                ItemResult.OutcomeEnum.valueOf(item.outcome().name()),
                item.state(),
                refusal == null ? versions.get(item.issue()) : null,
                raised.isEmpty() ? null : raised,
                refusal == null ? null : items.refused(refusal));
    }

    /**
     * A new issue and the versions known after its placement was saved.
     *
     * @param id the issue's id
     * @param board the saved board
     * @param versions the versions known from the save
     */
    record AddedIssue(String id, Board board, Map<String, String> versions, List<String> raised) {}

    /**
     * Adds an issue as {@code createIssue} does, without announcing the save, for a caller that
     * adds several in one call.
     *
     * @param name the project's checked name
     * @param body the new issue
     * @return the new issue's id and the board after the save
     */
    AddedIssue addIssue(final String name, final WorkRequests.IssueRequest body) {
        if (body.seen() == null) {
            // The body is judged before the project is looked up, as ever.
            throw NewIssues.refused("seen", "The body names no versions seen.");
        }
        return addIssue(name, projects.given(name), body, body.confirm(), Map.of(), made -> {});
    }

    /**
     * Adds an issue on the entry of the project the caller took once.
     *
     * @param name the project's checked name
     * @param given the project's entry
     * @param body the new issue
     * @param textConfirmed whether the caller confirmed the lines of its text that name who asked
     *     for them
     * @param parts its parts beside What must be true, made with it
     * @param told takes the new issue's id as soon as it stands, also when a raise of its story
     *     fails then
     * @return the new issue's id and the board after the save
     */
    AddedIssue addIssue(
            final String name,
            final Projects.Given given,
            final WorkRequests.IssueRequest body,
            final boolean textConfirmed,
            final Map<TextEdit.Part, String> parts,
            final java.util.function.Consumer<String> told) {
        final Basis seen = body.seen();
        if (seen == null) {
            throw NewIssues.refused("seen", "The body names no versions seen.");
        }
        try {
            return given.work()
                    .withRuns(
                            runs ->
                                    createIssue(
                                            name,
                                            given.store(),
                                            seen,
                                            body,
                                            runs,
                                            textConfirmed,
                                            parts,
                                            told));
        } catch (final StoreException.NotSavable e) {
            if (e.getCause() instanceof TextEdit.Refused part) {
                throw Edits.refused(part, "");
            }
            throw NewIssues.refused(e.field(), String.valueOf(e.getMessage()));
        } catch (final UnsupportedOperationException e) {
            throw WorkRefusal.notOffered(name, "This planner does not add issues.");
        }
    }

    private AddedIssue createIssue(
            final String name,
            final PlanningStore store,
            final Basis seen,
            final WorkRequests.IssueRequest body,
            final Moves.Runs runs,
            final boolean textConfirmed,
            final Map<TextEdit.Part, String> parts,
            final java.util.function.Consumer<String> told) {
        final Board board = store.board();
        final NewIssue issue =
                NewIssues.check(
                        board,
                        body.repository(),
                        body.title(),
                        body.mustBeTrue(),
                        body.size(),
                        body.worker(),
                        body.task());
        // The title and What must be true are judged as they are made, before anything is written.
        BoardTextChecks.judge(BoardTextChecks.newIssue(issue), textConfirmed);
        if (!parts.isEmpty()) {
            Edits.text("", new TextEdit(TextEdit.Kind.ISSUE, null, parts, Set.of()));
        }
        final String priority = body.priority();
        if (priority != null && !Story.PRIORITIES.contains(priority)) {
            throw NewIssues.refused("priority", "The priority must be Highest to Lowest.");
        }
        if (!body.labels().isEmpty() && !store.setsLabels()) {
            // Refused before anything is made, so no issue stands without the labels asked.
            throw WorkRefusal.notOffered(name, "This planner does not set labels.");
        }
        final String story = body.story();
        Edits.unchanged(board, seen, Targets.of(board, new Operation.CreateIssue(story)));
        if (story != null && board.holdsWork(story).isPresent()) {
            // Its words name both stories for an id named twice, else the warnings holding it.
            throw NewIssues.refused("story", board.holdsWork(story).get());
        }
        if (story != null && board.story(story).isEmpty()) {
            throw NewIssues.refused("story", "The story is no story of the project.");
        }
        final String state = body.state();
        // Refused on every store before anything is made, so no answer ever repeats it.
        if (state != null && !board.workflow().states().contains(state)) {
            throw NewIssues.notAnInitialState(board);
        }
        final boolean createsInState = store.createsInState();
        if (createsInState) {
            checkInitialState(board, issue, story, state, body.confirm(), store, runs);
        }
        final NewIssue asked =
                new NewIssue(
                        issue.repository(),
                        issue.title(),
                        issue.mustBeTrue(),
                        issue.size(),
                        issue.worker(),
                        issue.task(),
                        priority,
                        story,
                        createsInState ? state : null,
                        body.labels(),
                        body.estimateMinutes(),
                        parts);
        // An open issue made above its story's priority raises the story in the same save.
        final Map<String, String> raised =
                Edits.raisedByNewIssue(board, story, priority, createsInState ? state : null);
        final CommandGroups.Written written =
                CommandGroups.one(
                        queues.queue(name, store),
                        store,
                        id -> new Command.CreateIssue(id, asked, seen, Recheck.none()),
                        raised,
                        Basis.of(board),
                        made -> told.accept(made.item()));
        final Board created = written.afterCreate();
        final Set<String> targets =
                new java.util.LinkedHashSet<>(Targets.of(board, new Operation.CreateIssue(story)));
        targets.add(written.made().item());
        final AddedIssue added =
                new AddedIssue(
                        written.made().item(),
                        created,
                        WrittenVersions.of(board, created, targets, seen),
                        List.copyOf(raised.keySet()));
        LOG.info(
                "Added issue {} to project {} as revision {}",
                LogText.of(added.id()),
                LogText.of(name),
                LogText.of(added.board().revision().value()));
        final Board made = added.board();
        if (createsInState
                || state == null
                || made.issue(added.id()).map(Issue::state).filter(state::equals).isPresent()) {
            return added;
        }
        // A new issue has no task at work, so its move is saved as the window's move without
        // a preview.
        final BoardService.Saved moved;
        try {
            final List<Moves.Move> move = List.of(new Moves.Move(false, added.id(), state));
            final Moves.Planned planned = Moves.check(made, move, runs);
            // Judged on the new issue's version on the board its create answered, as a window's
            // move is judged on the versions it saw, never on the board's revision.
            final Basis judged =
                    new Basis(Map.of(added.id(), made.issue(added.id()).orElseThrow().version()));
            judged.unchanged(store.board(), Set.of(added.id()));
            final Set<String> from = new java.util.TreeSet<>(Moves.touched(made, move));
            from.addAll(Moves.stories(made, move));
            moved =
                    submitted(
                            name,
                            store,
                            new Writes(planned.issues(), planned.stories()).landed(made),
                            judged,
                            new Recheck(
                                    Set.of(Recheck.Need.STORY_ISSUES, Recheck.Need.PARENT),
                                    from,
                                    dependencies -> Rules.moves(dependencies, move, runs)),
                            made,
                            targets,
                            seen);
        } catch (final RuntimeException e) {
            final String stands = made.issue(added.id()).map(Issue::state).orElse("");
            throw new StoreException.PartlySaved(
                    issue.repository(),
                    List.of(issue.repository()),
                    List.of(stands.isEmpty() ? added.id() : added.id() + "=" + stands),
                    added.id()
                            + " was added in state "
                            + made.issue(added.id()).map(Issue::state).orElse("")
                            + "; its move to "
                            + state
                            + " was not saved: "
                            + e.getMessage());
        }
        LOG.info(
                "Moved new issue {} of project {} to {} as revision {}",
                LogText.of(added.id()),
                LogText.of(name),
                LogText.of(state),
                LogText.of(moved.revision()));
        return new AddedIssue(added.id(), moved.board(), moved.versions(), added.raised());
    }

    private static void checkInitialState(
            final Board board,
            final NewIssue issue,
            final @Nullable String storyId,
            final @Nullable String state,
            final boolean confirm,
            final PlanningStore store,
            final Moves.Runs runs) {
        final String first = board.workflow().states().get(0);
        if (state == null) {
            return;
        }
        if (board.workflow().closed().contains(state)) {
            throw NewIssues.notAnInitialState(board);
        }
        if (first.equals(state)) {
            return;
        }
        // A valid id absent from all board items lets the move rules judge an issue not saved yet.
        final java.util.Set<String> taken = new java.util.HashSet<>();
        board.issues().forEach(i -> taken.add(i.id()));
        board.stories().forEach(s -> taken.add(s.id()));
        board.unlisted().forEach(i -> taken.add(i.id()));
        int number = 1;
        while (taken.contains(issue.repository() + "#" + number)) {
            number++;
        }
        final String placeholder = issue.repository() + "#" + number;
        final List<Issue> issues = new ArrayList<>(board.issues());
        issues.add(
                new Issue(
                        placeholder,
                        issue.repository(),
                        issue.title(),
                        first,
                        issue.size(),
                        List.of(),
                        null,
                        null,
                        "",
                        issue.worker(),
                        Risk.ORDINARY));
        final List<Story> stories =
                board.stories().stream()
                        .map(
                                story -> {
                                    if (!story.id().equals(storyId)) {
                                        return story;
                                    }
                                    final List<String> under = new ArrayList<>(story.issues());
                                    under.add(placeholder);
                                    return new Story(
                                            story.id(),
                                            story.title(),
                                            story.state(),
                                            story.priority(),
                                            story.size(),
                                            under,
                                            story.description(),
                                            story.link(),
                                            story.issuesWhole(),
                                            story.warnings());
                                })
                        .toList();
        final Board withNew =
                new Board(
                        board.revision(),
                        board.workflow(),
                        stories,
                        issues,
                        board.work(),
                        board.repositories(),
                        board.faults(),
                        board.owner(),
                        board.unlisted());
        try {
            Moves.check(withNew, List.of(new Moves.Move(false, placeholder, state)), runs);
        } catch (final Moves.Refused refused) {
            final Map<String, String> parameters = new LinkedHashMap<>(refused.parameters());
            parameters.put("item", "");
            throw new Moves.Refused(
                    refused.name(), String.valueOf(refused.getMessage()), parameters);
        }
    }

    /**
     * Sets who works an issue as {@code setWorker} does, without announcing the save.
     *
     * @param name the project's checked name
     * @param issue the issue's checked id
     * @param body the new worker and the versions seen
     * @return the revision after the save, unchanged when the issue had that worker already
     */
    BoardService.Saved workerOf(
            final String name, final String issue, final WorkRequests.WorkerRequest body) {
        return workerOf(name, projects.given(name), issue, body);
    }

    /**
     * Sets who works an issue on the entry of the project the caller took once.
     *
     * @param name the project's checked name
     * @param given the project's entry
     * @param issue the issue's checked id
     * @param body the new worker and the versions seen
     * @return the revision after the save
     */
    BoardService.Saved workerOf(
            final String name,
            final Projects.Given given,
            final String issue,
            final WorkRequests.WorkerRequest body) {
        return given.work().worker(issue, () -> saveWorker(name, given.store(), issue, body));
    }

    private BoardService.Saved saveWorker(
            final String name,
            final PlanningStore store,
            final String issue,
            final WorkRequests.WorkerRequest body) {
        final Board board = store.board();
        Edits.unchanged(board, body.seen(), Targets.of(board, new Operation.SetWorker(issue)));
        final Writes writes = Workers.check(board, issue, body.worker());
        if (writes.none()) {
            // Nothing changes, so no repository is locked or asked.
            return new BoardService.Saved(
                    board, WrittenVersions.of(board, board, Set.of(issue), body.seen()));
        }
        try {
            final BoardService.Saved saved =
                    submitted(
                            name,
                            store,
                            writes,
                            body.seen(),
                            Rules.workerRecheck(issue, body.worker()),
                            board,
                            Set.of(issue),
                            body.seen());
            LOG.info(
                    "Saved the worker of issue {} of project {} as revision {}",
                    LogText.of(issue),
                    LogText.of(name),
                    LogText.of(saved.revision()));
            return saved;
        } catch (final UnsupportedOperationException e) {
            throw WorkRefusal.notOffered(name, "This planner does not save workers.");
        }
    }

    private PrioritySaved savePriority(
            final String name,
            final PlanningStore store,
            final String story,
            final WorkRequests.PriorityRequest body) {
        final Board board = store.board();
        Edits.unchanged(
                board, body.seen(), Targets.of(board, new Operation.SetStoryPriority(story)));
        final Writes writes = Priorities.check(board, story, body.priority());
        if (writes.none()) {
            // Nothing changes, so no repository is locked or asked.
            return new PrioritySaved(
                    board.revision().value(),
                    WrittenVersions.of(board, board, Set.of(story), body.seen()));
        }
        try {
            final BoardService.Saved saved =
                    submitted(
                            name,
                            store,
                            writes,
                            body.seen(),
                            Recheck.none(),
                            board,
                            Set.of(story),
                            body.seen());
            LOG.info(
                    "Saved the priority of story {} of project {} as revision {}",
                    LogText.of(story),
                    LogText.of(name),
                    LogText.of(saved.revision()));
            return new PrioritySaved(saved.revision(), saved.versions());
        } catch (final UnsupportedOperationException e) {
            throw WorkRefusal.notOffered(name, "This planner does not save priorities.");
        }
    }
}
