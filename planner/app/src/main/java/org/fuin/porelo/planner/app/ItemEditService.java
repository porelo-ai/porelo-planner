package org.fuin.porelo.planner.app;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.fuin.porelo.planner.app.BoardService.Added;
import org.fuin.porelo.planner.app.BoardService.Saved;
import org.fuin.porelo.planner.app.answers.PrioritySaved;
import org.fuin.porelo.planner.core.Edits;
import org.fuin.porelo.planner.core.NewIdeas;
import org.fuin.porelo.planner.core.Operation;
import org.fuin.porelo.planner.core.Priorities;
import org.fuin.porelo.planner.core.Rules;
import org.fuin.porelo.planner.core.StoryRules;
import org.fuin.porelo.planner.core.Targets;
import org.fuin.porelo.planner.core.WorkRecordGate;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.Workers;
import org.fuin.porelo.planner.core.WrittenVersions;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.NewIdea;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Recheck;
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
 * The edits of one story or issue by hand, each a whole use case: the project's lock, the check of
 * the versions seen and of core's rule, the store's write and the windows told of it.
 */
@Service
public class ItemEditService {

    private static final Logger LOG = LoggerFactory.getLogger(ItemEditService.class);

    private final Projects projects;

    private final ChangesRegistry changes;

    private final CommandQueues queues;

    /**
     * Makes the service.
     *
     * @param projects the projects the planner plans
     * @param changes tells a followed project's windows of a save
     * @param queues gives each project's edits the queue that writes their commands
     */
    public ItemEditService(
            final Projects projects, final ChangesRegistry changes, final CommandQueues queues) {
        this.projects = projects;
        this.changes = changes;
        this.queues = queues;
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

    /** Includes the created ids beside the operation's targets, using only the saved board. */
    private static Added added(
            final Board before,
            final Set<String> targets,
            final CommandGroups.Written written,
            final PlanningStore store,
            final Basis seen) {
        final CommandOutcome.Created made = written.made();
        final Board after = written.afterCreate(store);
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
                            .gate()
                            .inTurn(
                                    board ->
                                            SaveNames.made(
                                                    board,
                                                    idea.issues().stream()
                                                            .map(
                                                                    each ->
                                                                            each == null
                                                                                    ? null
                                                                                    : each
                                                                                            .repository())
                                                            .toList(),
                                                    Set.of()),
                                    gate ->
                                            gate.newStory(
                                                    board -> {
                                                        Edits.unchanged(
                                                                board,
                                                                seen,
                                                                Targets.of(
                                                                        board,
                                                                        new Operation
                                                                                .StoryFromIdea()));
                                                        final NewIdea checked =
                                                                NewIdeas.check(board, idea, shape);
                                                        BoardTextChecks.judge(
                                                                BoardTextChecks.idea(checked),
                                                                confirm);
                                                        return checked;
                                                    },
                                                    (board, checked) ->
                                                            added(
                                                                    board,
                                                                    Targets.of(
                                                                            board,
                                                                            new Operation
                                                                                    .StoryFromIdea()),
                                                                    written(
                                                                            project,
                                                                            given.store(),
                                                                            id ->
                                                                                    new Command
                                                                                            .CreateIdea(
                                                                                            id,
                                                                                            checked,
                                                                                            seen,
                                                                                            Recheck
                                                                                                    .none())),
                                                                    given.store(),
                                                                    seen)));
            LOG.info(
                    "Made story {} in project {} as revision {}",
                    LogText.of(added.story()),
                    LogText.of(project),
                    LogText.of(added.board().revision().value()));
            return added;
        } finally {
            changes.saved(project, given);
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
                            .gate()
                            .inTurn(
                                    board -> SaveNames.newStory(board, existing),
                                    gate ->
                                            gate.newStory(
                                                    existing,
                                                    board -> {
                                                        final Basis judged =
                                                                SaveNames.seen(
                                                                        queues.queue(
                                                                                project,
                                                                                given.store()),
                                                                        given.store(),
                                                                        seen);
                                                        final StoryFromIssues checked =
                                                                NewIdeas.checkFromIssues(
                                                                        board, story, existing,
                                                                        shape);
                                                        Edits.unchanged(
                                                                board,
                                                                judged,
                                                                Targets.of(
                                                                        board,
                                                                        new Operation
                                                                                .CreateStoryFromIssues(
                                                                                checked)));
                                                        BoardTextChecks.judge(
                                                                BoardTextChecks.story(checked),
                                                                confirm);
                                                        return checked;
                                                    },
                                                    (board, checked) -> {
                                                        final Basis judged =
                                                                SaveNames.seen(
                                                                        queues.queue(
                                                                                project,
                                                                                given.store()),
                                                                        given.store(),
                                                                        seen);
                                                        return added(
                                                                board,
                                                                Targets.of(
                                                                        board,
                                                                        new Operation
                                                                                .CreateStoryFromIssues(
                                                                                checked)),
                                                                written(
                                                                        project,
                                                                        given.store(),
                                                                        id ->
                                                                                new Command
                                                                                        .CreateStory(
                                                                                        id,
                                                                                        checked,
                                                                                        judged,
                                                                                        Recheck
                                                                                                .none())),
                                                                given.store(),
                                                                judged);
                                                    }));
            LOG.info(
                    "Made story {} of {} issues in project {} as revision {}",
                    LogText.of(added.story()),
                    added.issues().size(),
                    LogText.of(project),
                    LogText.of(added.board().revision().value()));
            return added;
        } finally {
            changes.saved(project, given);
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
                    .gate()
                    .inTurn(
                            board -> SaveNames.fields(board, issue, fields),
                            gate ->
                                    gate.aloneBeside(
                                            Set.of(issue),
                                            Set.of(),
                                            () -> {
                                                final PlanningStore store = given.store();
                                                final Board board = store.board();
                                                final Basis judged =
                                                        SaveNames.seen(
                                                                queues.queue(
                                                                        project, given.store()),
                                                                given.store(),
                                                                seen);
                                                Edits.unchanged(
                                                        board,
                                                        judged,
                                                        Targets.of(
                                                                board,
                                                                new Operation.SetFields(issue)));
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
                                                                                new Command
                                                                                        .SetFields(
                                                                                        id,
                                                                                        issue,
                                                                                        fields,
                                                                                        judged,
                                                                                        Recheck
                                                                                                .none()),
                                                                        raised,
                                                                        Basis.of(board)),
                                                                store,
                                                                new Operation.SetFields(issue),
                                                                judged,
                                                                raised.keySet());
                                                BoardSaves.logged(
                                                        "the fields of issue",
                                                        issue,
                                                        project,
                                                        saved.revision());
                                                return saved;
                                            }));
        } finally {
            changes.saved(project, given);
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
                    .gate()
                    .inTurn(
                            board -> SaveNames.storyIssues(board, story, issues),
                            gate ->
                                    gate.storyIssues(
                                            story,
                                            issues,
                                            board -> {
                                                final Basis judged =
                                                        SaveNames.seen(
                                                                queues.queue(
                                                                        project, given.store()),
                                                                given.store(),
                                                                seen);
                                                Edits.unchanged(
                                                        board,
                                                        judged,
                                                        Targets.of(
                                                                board,
                                                                new Operation.SetStoryIssues(
                                                                        story, issues)));
                                                Edits.storyIssues(board, story, issues);
                                            },
                                            board -> {
                                                final Basis judged =
                                                        SaveNames.seen(
                                                                queues.queue(
                                                                        project, given.store()),
                                                                given.store(),
                                                                seen);
                                                if (board.story(story)
                                                        .map(Story::issues)
                                                        .orElseThrow()
                                                        .equals(issues)) {
                                                    return saved(
                                                            board,
                                                            board,
                                                            new Operation.SetStoryIssues(
                                                                    story, issues),
                                                            judged);
                                                }
                                                final Map<String, String> raised =
                                                        Edits.raisedByStoryIssues(
                                                                board, story, issues);
                                                final CommandGroups.Written wrote =
                                                        written(
                                                                project,
                                                                given.store(),
                                                                id ->
                                                                        new Command.SetStoryIssues(
                                                                                id,
                                                                                story,
                                                                                issues,
                                                                                judged,
                                                                                Recheck.none()),
                                                                raised,
                                                                Basis.of(board));
                                                final Saved saved =
                                                        saved(
                                                                board,
                                                                wrote,
                                                                given.store(),
                                                                new Operation.SetStoryIssues(
                                                                        story, issues),
                                                                judged,
                                                                raised.keySet());
                                                BoardSaves.logged(
                                                        "the issues of story",
                                                        story,
                                                        project,
                                                        saved.revision());
                                                return saved;
                                            }));
        } finally {
            changes.saved(project, given);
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
                    .gate()
                    .inTurn(
                            board -> SaveNames.blockers(board, issue, blockedBy),
                            gate ->
                                    gate.alone(
                                            () -> {
                                                final PlanningStore store = given.store();
                                                final Board board = store.board();
                                                final Basis judged =
                                                        SaveNames.seen(
                                                                queues.queue(
                                                                        project, given.store()),
                                                                given.store(),
                                                                seen);
                                                Edits.unchanged(
                                                        board,
                                                        judged,
                                                        Targets.of(
                                                                board,
                                                                new Operation.SetBlockedBy(issue)));
                                                if (!Edits.blockedBy(board, issue, blockedBy)) {
                                                    return saved(
                                                            board,
                                                            board,
                                                            new Operation.SetBlockedBy(issue),
                                                            judged);
                                                }
                                                final Recheck blockers =
                                                        new Recheck(
                                                                Set.of(Recheck.Need.BLOCKERS),
                                                                Set.of(issue),
                                                                dependencies ->
                                                                        Rules.blockedBy(
                                                                                dependencies,
                                                                                issue,
                                                                                blockedBy));
                                                final Saved saved =
                                                        saved(
                                                                board,
                                                                written(
                                                                        project,
                                                                        given.store(),
                                                                        id ->
                                                                                new Command
                                                                                        .SetBlockers(
                                                                                        id, issue,
                                                                                        blockedBy,
                                                                                        judged,
                                                                                        blockers)),
                                                                store,
                                                                new Operation.SetBlockedBy(issue),
                                                                judged);
                                                BoardSaves.logged(
                                                        "the blockers of issue",
                                                        issue,
                                                        project,
                                                        saved.revision());
                                                return saved;
                                            }));
        } finally {
            changes.saved(project, given);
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
                    .gate()
                    .inTurn(
                            board -> SaveNames.items(board, Set.of(id)),
                            gate ->
                                    gate.aloneBeside(
                                            story ? Set.of() : Set.of(id),
                                            story ? Set.of(id) : Set.of(),
                                            () -> {
                                                final PlanningStore store = given.store();
                                                final Board board = store.board();
                                                final Basis judged =
                                                        SaveNames.seen(
                                                                queues.queue(
                                                                        project, given.store()),
                                                                given.store(),
                                                                seen);
                                                Edits.unchanged(
                                                        board,
                                                        judged,
                                                        Targets.of(
                                                                board,
                                                                edit.kind() == TextEdit.Kind.STORY
                                                                        ? new Operation
                                                                                .SetStoryText(id)
                                                                        : new Operation
                                                                                .SetIssueText(id)));
                                                final TextEdit checked =
                                                        Edits.text(board, id, edit);
                                                // Only the lines the edit adds are judged, against
                                                // the board read
                                                // under the lock, before anything is written.
                                                BoardTextChecks.judge(
                                                        BoardTextChecks.edit(board, id, checked),
                                                        confirm);
                                                final Saved saved;
                                                try {
                                                    saved =
                                                            saved(
                                                                    board,
                                                                    written(
                                                                            project,
                                                                            given.store(),
                                                                            command ->
                                                                                    new Command
                                                                                            .SetText(
                                                                                            command,
                                                                                            id,
                                                                                            checked,
                                                                                            judged,
                                                                                            Recheck
                                                                                                    .none())),
                                                                    store,
                                                                    edit.kind()
                                                                                    == TextEdit.Kind
                                                                                            .STORY
                                                                            ? new Operation
                                                                                    .SetStoryText(
                                                                                    id)
                                                                            : new Operation
                                                                                    .SetIssueText(
                                                                                    id),
                                                                    judged);
                                                } catch (final TextEdit.Refused refused) {
                                                    throw Edits.refused(refused, "");
                                                }
                                                BoardSaves.logged(
                                                        edit.kind() == TextEdit.Kind.STORY
                                                                ? "the text of story"
                                                                : "the text of issue",
                                                        id,
                                                        project,
                                                        saved.revision());
                                                return saved;
                                            }));
        } finally {
            changes.saved(project, given);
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
                    .gate()
                    .inTurn(
                            board -> SaveNames.items(board, Set.of(issue)),
                            gate ->
                                    gate.alone(
                                            () -> {
                                                final PlanningStore store = given.store();
                                                if (!store.addsUnlistedIssues()) {
                                                    throw new UnsupportedOperationException(
                                                            PlanningStore.NOT_OFFERED);
                                                }
                                                final Board board = store.board();
                                                final Basis judged =
                                                        SaveNames.seen(
                                                                queues.queue(
                                                                        project, given.store()),
                                                                given.store(),
                                                                seen);
                                                Edits.unlisted(board, issue);
                                                Edits.unchanged(
                                                        board,
                                                        judged,
                                                        Targets.of(
                                                                board,
                                                                new Operation.AddUnlistedIssue(
                                                                        issue)));
                                                final Saved saved;
                                                try {
                                                    saved =
                                                            saved(
                                                                    board,
                                                                    written(
                                                                            project,
                                                                            given.store(),
                                                                            id ->
                                                                                    new Command
                                                                                            .AddUnlisted(
                                                                                            id,
                                                                                            issue,
                                                                                            judged,
                                                                                            Recheck
                                                                                                    .none())),
                                                                    store,
                                                                    new Operation.AddUnlistedIssue(
                                                                            issue),
                                                                    judged);
                                                } catch (final StoreException.NoSuchIssue gone) {
                                                    throw Edits.notUnlisted(issue);
                                                } catch (final StoreException.NotSavable refused) {
                                                    // The store's words are fixed and never repeat
                                                    // the tracker's.
                                                    throw Edits.refused(
                                                            issue,
                                                            "issue",
                                                            String.valueOf(refused.getMessage()));
                                                }
                                                BoardSaves.logged(
                                                        "the issue made outside the project",
                                                        issue,
                                                        project,
                                                        saved.revision());
                                                return saved;
                                            }));
        } finally {
            changes.saved(project, given);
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
                .gate()
                .inTurn(
                        board -> SaveNames.items(board, Set.of(issue)),
                        gate ->
                                gate.alone(
                                        () -> {
                                            final PlanningStore store = given.store();
                                            final Board board = store.board();
                                            Edits.comment(board, issue, text);
                                            if (caller.task() && text.contains("<!--")) {
                                                // A record line or words hidden from the person, in
                                                // a task's
                                                // own words: refused, never rewritten behind its
                                                // back.
                                                throw Edits.refused(
                                                        issue,
                                                        "text",
                                                        "A task's comment does not hold an HTML comment.");
                                            }
                                            // A task's comment opens with its name, so a reader of
                                            // the tracker
                                            // tells it from the person's; checked again with it,
                                            // for its length.
                                            final String body =
                                                    caller.task()
                                                            ? caller.name() + "\n\n" + text
                                                            : text;
                                            Edits.comment(board, issue, body);
                                            written(
                                                    project,
                                                    given.store(),
                                                    id -> new Command.Comment(id, issue, body));
                                            // Its words are the person's, so only that it was
                                            // written is logged.
                                            LOG.info(
                                                    "Wrote a comment on issue {} of project {}",
                                                    LogText.of(issue),
                                                    LogText.of(project));
                                            return issue;
                                        }));
    }

    /**
     * Sets who works an issue, as {@link #workerOf(String, String, TrackerRequests.WorkerRequest)}
     * does, and tells the project's windows of it.
     *
     * @param name the project's checked name
     * @param issue the issue's checked id
     * @param body the new worker and the versions seen
     * @return the revision after the save, unchanged when the issue had that worker already
     */
    public BoardService.Saved setWorker(
            final String name, final String issue, final TrackerRequests.WorkerRequest body) {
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
            final String name, final String story, final TrackerRequests.PriorityRequest body) {
        try {
            final Projects.Given given = projects.given(name);
            // A stage result's save is matched through its issues, so the story's are named with
            // their sub-issues, read under the lock.
            return given.work()
                    .gate()
                    .inTurn(
                            board -> SaveNames.items(board, Set.of(story)),
                            gate ->
                                    gate.aloneBeside(
                                            board ->
                                                    new WorkRecordGate.Items(
                                                            StoryRules.issuesOf(board, story),
                                                            Set.of(story)),
                                            () -> savePriority(name, given.store(), story, body)));
        } finally {
            changes.saved(name);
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
            final String name, final String issue, final TrackerRequests.WorkerRequest body) {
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
            final TrackerRequests.WorkerRequest body) {
        return given.work()
                .gate()
                .inTurn(
                        board -> SaveNames.items(board, Set.of(issue)),
                        gate ->
                                gate.worker(
                                        issue, () -> saveWorker(name, given.store(), issue, body)));
    }

    private BoardService.Saved saveWorker(
            final String name,
            final PlanningStore store,
            final String issue,
            final TrackerRequests.WorkerRequest body) {
        final Board board = store.board();
        final Basis judged = SaveNames.seen(queues.queue(name, store), store, body.seen());
        Edits.unchanged(board, judged, Targets.of(board, new Operation.SetWorker(issue)));
        final Writes writes = Workers.check(board, issue, body.worker());
        if (writes.none()) {
            // Nothing changes, so no repository is locked or asked.
            return new BoardService.Saved(
                    board, WrittenVersions.of(board, board, Set.of(issue), judged));
        }
        try {
            final BoardService.Saved saved =
                    BoardSaves.submitted(
                            queues,
                            name,
                            store,
                            writes,
                            judged,
                            Rules.workerRecheck(issue, body.worker()),
                            board,
                            Set.of(issue),
                            judged,
                            Map.of());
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
            final TrackerRequests.PriorityRequest body) {
        final Board board = store.board();
        final Basis judged = SaveNames.seen(queues.queue(name, store), store, body.seen());
        Edits.unchanged(board, judged, Targets.of(board, new Operation.SetStoryPriority(story)));
        final Writes writes = Priorities.check(board, story, body.priority());
        if (writes.none()) {
            // Nothing changes, so no repository is locked or asked.
            return new PrioritySaved(
                    board.revision().value(),
                    WrittenVersions.of(board, board, Set.of(story), judged));
        }
        try {
            final BoardService.Saved saved =
                    BoardSaves.submitted(
                            queues,
                            name,
                            store,
                            writes,
                            judged,
                            Recheck.none(),
                            board,
                            Set.of(story),
                            judged,
                            Map.of());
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
