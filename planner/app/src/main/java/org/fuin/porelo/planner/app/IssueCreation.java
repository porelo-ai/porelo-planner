package org.fuin.porelo.planner.app;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.app.BoardService.AddedIssue;
import org.fuin.porelo.planner.core.Edits;
import org.fuin.porelo.planner.core.Moves;
import org.fuin.porelo.planner.core.NewIssues;
import org.fuin.porelo.planner.core.Operation;
import org.fuin.porelo.planner.core.PreAnalysis;
import org.fuin.porelo.planner.core.Rules;
import org.fuin.porelo.planner.core.Targets;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.WrittenVersions;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.ItemNames;
import org.fuin.porelo.planner.store.LogText;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Takes;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The creation of an issue with its requested placement: its checks, its save and the move into the
 * state asked, in its turn among the project's saves.
 */
@Service
public class IssueCreation {

    /** The id an issue not saved yet stands under while its move is judged; no answer shows it. */
    private static final String PLACEHOLDER = "new-issue-not-saved-yet";

    private static final Logger LOG = LoggerFactory.getLogger(IssueCreation.class);

    private final BoardProjects projects;

    private final ChangesRegistry changes;

    private final CommandQueues queues;

    /**
     * Makes the service.
     *
     * @param projects the projects the planner plans
     * @param changes tells a followed project's windows of a save
     * @param queues gives each project's edits the queue that writes their commands
     */
    public IssueCreation(
            final BoardProjects projects,
            final ChangesRegistry changes,
            final CommandQueues queues) {
        this.projects = projects;
        this.changes = changes;
        this.queues = queues;
    }

    /**
     * Adds an issue with its requested placement, as {@link #addIssue(String,
     * TrackerRequests.IssueRequest)} does, and tells the project's windows of it. A task's new
     * issue in a state only the person sets is refused as PersonOnly before anything else is
     * judged.
     *
     * @param name the project's checked name
     * @param body the new issue
     * @param caller who asks: a task, or the window
     * @return the new issue's id and the board after the save
     */
    public AddedIssue createIssue(
            final String name, final TrackerRequests.IssueRequest body, final Caller caller) {
        try {
            if (caller.principal() != null) {
                final Refusal refused =
                        PersonOnly.of(
                                caller,
                                projects.given(name).store().board(),
                                projects.readingStates(name),
                                "",
                                body.state(),
                                List.of());
                if (refused != null) {
                    throw refused;
                }
                AssistantIssues.check(
                        caller, projects.given(name).store().board(), body.repository());
            }
            final AddedIssue added =
                    addIssue(
                            name,
                            caller.preAnalyzes(body.story(), body.state())
                                    ? body.in(
                                            PreAnalysis.stateOfNew(
                                                    projects.given(name).store().board(),
                                                    body.story(),
                                                    null,
                                                    true))
                                    : body);
            if (added.storyLeft()) {
                throw CommandGroups.untold(List.of(added.id()));
            }
            return added;
        } finally {
            changes.saved(name);
        }
    }

    /**
     * Adds an issue as {@code createIssue} does, without announcing the save, for a caller that
     * adds several in one call.
     *
     * @param name the project's checked name
     * @param body the new issue
     * @return the new issue's id and the board after the save
     */
    AddedIssue addIssue(final String name, final TrackerRequests.IssueRequest body) {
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
            final BoardProjects.Given given,
            final TrackerRequests.IssueRequest body,
            final boolean textConfirmed,
            final Map<TextEdit.Part, String> parts,
            final java.util.function.Consumer<String> told) {
        return addIssue(
                name,
                given,
                body,
                textConfirmed,
                parts,
                java.util.UUID.randomUUID().toString(),
                told);
    }

    /**
     * As {@link #addIssue(String, BoardProjects.Given, TrackerRequests.IssueRequest, boolean, Map,
     * java.util.function.Consumer)}, saved under an id the caller keeps, so the queue can be asked
     * later what became of it.
     *
     * @param group the id of the save that makes the issue
     */
    AddedIssue addIssue(
            final String name,
            final BoardProjects.Given given,
            final TrackerRequests.IssueRequest body,
            final boolean textConfirmed,
            final Map<TextEdit.Part, String> parts,
            final String group,
            final java.util.function.Consumer<String> told) {
        final Basis seen = body.seen();
        if (seen == null) {
            throw NewIssues.refused("seen", "The body names no versions seen.");
        }
        try {
            return given.saves()
                    .inTurn(
                            board ->
                                    SaveNames.made(
                                            board,
                                            java.util.Collections.singleton(body.repository()),
                                            body.story() == null ? Set.of() : Set.of(body.story())),
                            turn ->
                                    turn.free(
                                            () ->
                                                    createIssue(
                                                            name,
                                                            given.store(),
                                                            SaveNames.seen(
                                                                    queues.queue(
                                                                            name, given.store()),
                                                                    given.store(),
                                                                    seen),
                                                            body,
                                                            textConfirmed,
                                                            parts,
                                                            group,
                                                            told)));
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
            final TrackerRequests.IssueRequest body,
            final boolean textConfirmed,
            final Map<TextEdit.Part, String> parts,
            final String group,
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
                        body.proposedBy());
        // The title and What must be true are judged as they are made, before anything is written.
        BoardTextChecks.judge(BoardTextChecks.newIssue(issue), textConfirmed);
        if (!parts.isEmpty()) {
            Edits.text(board.takes(), "", new TextEdit(TextEdit.Kind.ISSUE, null, parts, Set.of()));
        }
        final String priority = body.priority();
        if (priority != null && !Story.PRIORITIES.contains(priority)) {
            throw NewIssues.refused("priority", "The priority must be Highest to Lowest.");
        }
        if (priority != null) {
            board.takes()
                    .lacks(priority)
                    .ifPresent(
                            why -> {
                                throw NewIssues.refused("priority", why);
                            });
        }
        if (!body.labels().isEmpty() && !store.setsLabels()) {
            // Refused before anything is made, so no issue stands without the labels asked.
            throw WorkRefusal.notOffered(name, "This planner does not set labels.");
        }
        if (!body.labels().isEmpty()) {
            try {
                Edits.labels(board.takes(), "", List.of(), body.labels());
            } catch (final Moves.Refused e) {
                // The issue is not made yet, so it is the new issue that is refused.
                throw NewIssues.refused("labels", String.valueOf(e.getMessage()));
            }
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
        if (story != null) {
            NewIssues.joins(board, story);
        }
        final String state = PreAnalysis.stateOfNew(board, story, body.state(), false);
        // Refused on every store before anything is made, so no answer ever repeats it.
        if (state != null && !board.workflow().states().contains(state)) {
            throw NewIssues.notAnInitialState(board);
        }
        final boolean createsInState = store.createsInState();
        if (createsInState) {
            checkInitialState(board, issue, story, state, body.confirm(), store);
        }
        final NewIssue asked =
                new NewIssue(
                        issue.repository(),
                        issue.title(),
                        issue.mustBeTrue(),
                        issue.size(),
                        issue.worker(),
                        issue.proposedBy(),
                        priority,
                        story,
                        createsInState ? state : null,
                        body.labels(),
                        body.estimateMinutes(),
                        parts);
        // An open issue made above its story's priority raises the story in the same save, one
        // without a priority by the one the store fills in where the tracker has it.
        final Map<String, String> raised =
                Edits.raisedByNewIssue(
                        board,
                        story,
                        priority == null && board.takes().lacks(Takes.FILLED_IN).isEmpty()
                                ? Takes.FILLED_IN
                                : priority,
                        createsInState ? state : null);
        final CommandGroups.Written written =
                CommandGroups.one(
                        group,
                        queues.queue(name, store),
                        store,
                        id -> new Command.CreateIssue(id, asked, seen, Recheck.none()),
                        raised,
                        Basis.of(board),
                        made -> told.accept(made.item()));
        final Board created = written.afterCreate(store);
        final Set<String> targets =
                new java.util.LinkedHashSet<>(Targets.of(board, new Operation.CreateIssue(story)));
        targets.add(written.made().item());
        final AddedIssue added =
                new AddedIssue(
                        written.made().item(),
                        created,
                        WrittenVersions.of(board, created, targets, seen),
                        List.copyOf(raised.keySet()),
                        written.storyLeft());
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
        // Nobody saw the new issue yet, so its move is saved as the window's without a preview.
        final BoardService.Saved moved;
        try {
            final Placing placing = Placing.of(made, added.id(), state);
            placing.judged().unchanged(store.board(), Set.of(added.id()));
            moved =
                    BoardSaves.submitted(
                            queues,
                            name,
                            store,
                            placing.writes(),
                            placing.judged(),
                            placing.recheck(),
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
        return new AddedIssue(
                added.id(), moved.board(), moved.versions(), added.raised(), added.storyLeft());
    }

    /**
     * The move of a new issue into the state asked, judged on the issue's version on the board that
     * shows it, as a window's move is judged on the versions it saw, never on the board's revision.
     */
    private record Placing(Writes writes, Basis judged, Recheck recheck) {

        static Placing of(final Board made, final String issue, final String state) {
            final List<Moves.Move> move = List.of(new Moves.Move(false, issue, state));
            final Moves.Planned planned = Moves.check(made, move);
            final Set<String> from = new java.util.TreeSet<>(Moves.touched(made, move));
            from.addAll(Moves.stories(made, move));
            return new Placing(
                    new Writes(planned.issues(), planned.stories()).landed(made),
                    new Basis(Map.of(issue, made.issue(issue).orElseThrow().version())),
                    new Recheck(
                            Set.of(Recheck.Need.STORY_ISSUES, Recheck.Need.PARENT),
                            from,
                            dependencies -> Rules.moves(dependencies, move)));
        }
    }

    /**
     * Moves an issue made before into a state, as the create does on a store that makes none in a
     * state, under an id the caller keeps.
     *
     * @param name the project's checked name
     * @param store the project's store
     * @param made a board that shows the issue
     * @param issue the issue's id
     * @param state the state
     * @param group the id of the move's save
     */
    void place(
            final String name,
            final PlanningStore store,
            final Board made,
            final String issue,
            final String state,
            final String group) {
        final Placing placing = Placing.of(made, issue, state);
        CommandGroups.saved(
                queues.queue(name, store)
                        .submit(
                                CommandGroups.of(
                                        group,
                                        placing.writes(),
                                        placing.judged(),
                                        placing.recheck(),
                                        made)),
                store);
    }

    private static void checkInitialState(
            final Board board,
            final NewIssue issue,
            final @Nullable String storyId,
            final @Nullable String state,
            final boolean confirm,
            final PlanningStore store) {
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
        // The issue has no id before its tracker made it; this one lets the move rules judge it.
        String unused = PLACEHOLDER;
        while (board.issue(unused).isPresent()
                || board.story(unused).isPresent()
                || board.twice(unused).isPresent()) {
            unused += "-x";
        }
        final String placeholder = unused;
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
                                Risk.ORDINARY)
                        .withNames(new ItemNames(placeholder, placeholder, placeholder)));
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
                                                    story.warnings())
                                            .withNames(story.names());
                                })
                        .toList();
        final Board withNew =
                new Board(
                        board.revision(),
                        board.workflow(),
                        stories,
                        issues,
                        board.repositories(),
                        board.faults(),
                        board.tracked(),
                        board.unlisted(),
                        List.of(),
                        board.takes());
        try {
            Moves.check(withNew, List.of(new Moves.Move(false, placeholder, state)));
        } catch (final Moves.Refused refused) {
            final Map<String, String> parameters = new LinkedHashMap<>(refused.parameters());
            parameters.put("item", "");
            throw new Moves.Refused(
                    refused.name(), String.valueOf(refused.getMessage()), parameters);
        }
    }
}
