package org.fuin.porelo.planner.app;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.fuin.porelo.contracts.planner.BatchSaved;
import org.fuin.porelo.contracts.planner.ChangedItem;
import org.fuin.porelo.contracts.planner.CorrectionPreview;
import org.fuin.porelo.contracts.planner.CorrectionSaved;
import org.fuin.porelo.contracts.planner.PrioritySaved;
import org.fuin.porelo.contracts.planner.TrackerProblem;
import org.fuin.porelo.planner.core.Corrections;
import org.fuin.porelo.planner.core.MoveIssues;
import org.fuin.porelo.planner.core.Moves;
import org.fuin.porelo.planner.core.NewIdeas;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.TextEdit;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/**
 * The edits a person, or an agent acting for them, keeps a project's board with by hand, each a
 * whole use case. It hands each to the service of its kind and keeps the calls of the project
 * itself; it knows no HTTP, and every refusal is the core's or the store's.
 */
@Service
public class BoardService {

    private final ItemEditService edits;

    private final MoveService moves;

    private final CorrectionService corrections;

    private final IssueCreation creation;

    private final BoardProjects projects;

    private final ChangesRegistry changes;

    private final CommandQueues queues;

    /**
     * Makes the service over the services of the use cases.
     *
     * @param edits the edits of one story or issue
     * @param moves the moves of issues and stories
     * @param corrections the corrections of a board's warnings
     * @param creation the creation of an issue
     * @param projects the projects the planner plans
     * @param changes tells a followed project's windows of a save
     * @param queues gives each project's edits the queue that writes their commands
     */
    public BoardService(
            final ItemEditService edits,
            final MoveService moves,
            final CorrectionService corrections,
            final IssueCreation creation,
            final BoardProjects projects,
            final ChangesRegistry changes,
            final CommandQueues queues) {
        this.edits = edits;
        this.moves = moves;
        this.corrections = corrections;
        this.creation = creation;
        this.projects = projects;
        this.changes = changes;
        this.queues = queues;
    }

    /**
     * Makes the service and the services of its use cases over the same collaborators, for a caller
     * that wires none of them itself.
     *
     * @param projects the projects the planner plans
     * @param changes tells a followed project's windows of a save
     * @param queues gives each project's edits the queue that writes their commands
     * @param items answers a refused item of a batch as the call alone would
     * @param budget the time a batch of moves may spend before it starts no further move
     * @return the service
     */
    public static BoardService of(
            final BoardProjects projects,
            final ChangesRegistry changes,
            final CommandQueues queues,
            final ItemProblems items,
            final CallBudget budget) {
        return new BoardService(
                new ItemEditService(projects, changes, queues),
                new MoveService(projects, changes, queues, items, budget),
                new CorrectionService(projects, changes),
                new IssueCreation(projects, changes, queues),
                projects,
                changes,
                queues);
    }

    /**
     * Tells a followed project's windows a save.
     *
     * @param project the project's checked name
     * @param given the project's entry
     */
    void saved(final String project, final BoardProjects.Given given) {
        changes.saved(project, given);
    }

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
        TrackerProblem refused(RuntimeException refusal);

        /**
         * Answers an item the store refused or failed, an ItemChanged refusal showing the items it
         * names as the board holds them now.
         *
         * @param failure the store's refusal
         * @param changed the items an ItemChanged refusal names, as the board holds them now
         * @return the problem
         */
        TrackerProblem failed(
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
        TrackerProblem partlySaved(
                String issue, String repository, List<String> steps, TrackerProblem failure);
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

    /**
     * A batch's saved snapshot kept beside its HTTP answer for composed board changes.
     *
     * @param board the saved board, current when nothing changed
     * @param answer the batch's answer
     * @param written of a batch through stages, the issues of which a write stands, in the order
     *     sent; empty for any other batch
     * @param stopped of a batch through stages, why the store stopped it part way; null when it did
     *     not, and for any other batch
     */
    record SavedMoves(
            Board board,
            BatchSaved answer,
            List<String> written,
            org.fuin.porelo.planner.core.work.@Nullable SaveFailure stopped) {

        /** Copies the issues written. */
        SavedMoves {
            written = List.copyOf(written);
        }

        /**
         * A batch's snapshot that tells nothing of stages.
         *
         * @param board the saved board, current when nothing changed
         * @param answer the batch's answer
         */
        SavedMoves(final Board board, final BatchSaved answer) {
            this(board, answer, List.of(), null);
        }
    }

    /**
     * A new issue and the versions known after its placement was saved.
     *
     * @param id the issue's id
     * @param board the saved board
     * @param versions the versions known from the save
     * @param raised the stories raised with the issue
     * @param storyLeft whether the tracker did not write the state of the issue's story
     */
    record AddedIssue(
            String id,
            Board board,
            Map<String, String> versions,
            List<String> raised,
            boolean storyLeft) {}

    /**
     * Makes a story with its issues from an idea, which changes no item that stands, so the
     * versions seen are not checked.
     *
     * @param project the project's checked name
     * @param seen the versions the caller saw
     * @param idea the idea, each member null where it is missing
     * @param shape the faults of the idea's shape its reader found
     * @param confirm whether the caller confirmed the lines that name who asked for them
     * @param caller who makes it: a task, or the window
     * @return the story's and its issues' ids and the board after the save
     * @throws org.fuin.porelo.planner.core.WorkRefusal {@code IdeaRefused} for a malformed idea
     * @throws Refusal {@code TextDated} for a line that carries a date, {@code TextNeedsConfirm}
     *     for one that names who asked for it while not confirmed
     * @throws UnsupportedOperationException when the store adds no ideas
     */
    public Added createStory(
            final String project,
            final Basis seen,
            final NewIdeas.Idea idea,
            final List<String> shape,
            final boolean confirm,
            final Caller caller) {
        return edits.createStory(project, seen, idea, shape, confirm, caller);
    }

    /**
     * Answers whether the project's store makes a story over issues that stand.
     *
     * @param project the project's checked name
     * @return true when it does
     */
    public boolean makesStoriesFromIssues(final String project) {
        return edits.makesStoriesFromIssues(project);
    }

    /**
     * Makes a story over issues that stand on the board, against the versions the caller saw of
     * them and of the story an earlier attempt made.
     *
     * @param project the project's checked name
     * @param seen the versions the caller saw
     * @param story the story, each member null where it is missing; null when it is no object
     * @param existing the issues' checked ids, in the story's order
     * @param shape the faults of the story's shape its reader found
     * @param confirm whether the caller confirmed the lines that name who asked for them
     * @return the story's and its issues' ids and the board after the save
     * @throws org.fuin.porelo.planner.core.WorkRefusal {@code IdeaRefused} naming each issue that
     *     cannot be taken, {@code IssueInStory} for one another story holds
     * @throws UnsupportedOperationException when the store makes no story from issues
     */
    public Added createStoryFromIssues(
            final String project,
            final Basis seen,
            final NewIdeas.@Nullable Story story,
            final List<String> existing,
            final List<String> shape,
            final boolean confirm) {
        return edits.createStoryFromIssues(project, seen, story, existing, shape, confirm);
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
        return edits.setFields(project, issue, seen, fields);
    }

    /**
     * As {@link #setFields} on the entry of the project the caller took once, so a change of
     * several steps reads one store.
     *
     * @param given the project's entry, taken once by the caller
     * @return the saved board and versions
     */
    public Saved setFields(
            final BoardProjects.Given given,
            final String project,
            final String issue,
            final Basis seen,
            final Fields fields) {
        return edits.setFields(given, project, issue, seen, fields);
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
        return edits.setStoryIssues(project, story, seen, issues);
    }

    /**
     * As {@link #setStoryIssues} on the entry of the project the caller took once, so a change of
     * several steps reads one store.
     *
     * @param given the project's entry, taken once by the caller
     * @return the saved board and versions
     */
    public Saved setStoryIssues(
            final BoardProjects.Given given,
            final String project,
            final String story,
            final Basis seen,
            final List<String> issues) {
        return edits.setStoryIssues(given, project, story, seen, issues);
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
        return edits.setBlockedBy(project, issue, seen, blockedBy);
    }

    /**
     * As {@link #setBlockedBy} on the entry of the project the caller took once, so a change of
     * several steps reads one store.
     *
     * @param given the project's entry, taken once by the caller
     * @return the saved board and versions
     */
    public Saved setBlockedBy(
            final BoardProjects.Given given,
            final String project,
            final String issue,
            final Basis seen,
            final List<String> blockedBy) {
        return edits.setBlockedBy(given, project, issue, seen, blockedBy);
    }

    /**
     * Sets a story's or an issue's title and named parts, against the version the caller saw of it;
     * a text equal to the item's writes nothing.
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
     */
    public Saved setText(
            final String project,
            final String id,
            final Basis seen,
            final TextEdit edit,
            final boolean confirm) {
        return edits.setText(project, id, seen, edit, confirm);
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
            final BoardProjects.Given given,
            final String project,
            final String id,
            final Basis seen,
            final TextEdit edit,
            final boolean confirm) {
        return edits.setText(given, project, id, seen, edit, confirm);
    }

    /**
     * Adds an issue made outside the project from the board's offer, against the version the caller
     * saw of it. A store that adds none is asked first, so it is refused as not offered for any
     * issue; then core checks the offer, and the store checks it again under its save's lock.
     *
     * @param project the project's checked name
     * @param issue the issue's checked id
     * @param seen the versions the caller saw
     * @return the saved board and versions
     * @throws UnsupportedOperationException when the store adds no issue made outside the project
     * @throws org.fuin.porelo.planner.core.Moves.Refused {@code NotUnlisted} for an issue the board
     *     does not offer or the tracker no longer holds, {@code EditNotAllowed} for one the board
     *     could not hold once added
     */
    public Saved addUnlistedIssue(final String project, final String issue, final Basis seen) {
        return edits.addUnlistedIssue(project, issue, seen);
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
        edits.comment(project, issue, text);
    }

    /** The queue that writes a project's commands. */
    CommandQueue queue(final String project, final PlanningStore store) {
        return queues.queue(project, store);
    }

    /**
     * Answers what a batch of moves would do and what it can do harm by, writing nothing.
     *
     * @param name the project's checked name
     * @param moves the checked moves, in order
     * @return the preview with its digest
     */
    public org.fuin.porelo.contracts.planner.MovePreview previewMoves(
            final String name, final List<Moves.Move> moves) {
        return this.moves.previewMoves(name, moves);
    }

    /**
     * Takes a batch of moves into the project's queue, and only the batch whose preview the person
     * saw, and tells the project's windows of it.
     *
     * @param name the project's checked name
     * @param moves the checked moves, in order
     * @param basis the versions the person saw
     * @param digest the digest of the batch's preview, or null for a batch that confirms every
     *     warning, which the planner's own preview then stands for
     * @param confirm whether the person confirmed the preview's warnings
     * @return the save queued and the issues it moves
     */
    public org.fuin.porelo.contracts.planner.SaveQueued saveMoves(
            final String name,
            final List<Moves.Move> moves,
            final Basis basis,
            final @Nullable String digest,
            final boolean confirm) {
        return this.moves.saveMoves(name, moves, basis, digest, confirm);
    }

    /**
     * Judges a batch of moves as {@link #saveMoves} judges it, writing nothing, for a run stopped
     * for it.
     *
     * @param name the project's checked name
     * @param given the project's entry
     * @param batch the checked batch
     * @return the issues it moves
     */
    Set<String> judged(
            final String name, final BoardProjects.Given given, final MoveService.Batch batch) {
        return moves.judged(name, given, batch);
    }

    /**
     * Answers what the correction of one warning would write, writing nothing.
     *
     * @param name the project's checked name
     * @param asked the checked correction
     * @return the preview with its digest
     */
    public CorrectionPreview previewCorrection(final String name, final Corrections.Asked asked) {
        return corrections.previewCorrection(name, asked);
    }

    /**
     * Saves the correction of one warning whose preview the person confirmed, in its turn among the
     * project's saves, writing nothing for a stale, changed or repeated confirm; it writes no
     * state, so it stops no run. The project's windows are told of it.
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
        return corrections.saveCorrection(name, asked, basis, digest);
    }

    /**
     * Takes many issues' moves into the project's queue in one call, each judged by the rules at
     * once, and tells the project's windows of it.
     *
     * <p>A task's move into a closed state is refused as PersonOnly before it is judged, and the
     * batch's other moves go on.
     *
     * @param name the project's checked name
     * @param asks the moves
     * @param caller who asks: a task, or the window
     * @return the save queued, if any, and what became of each move
     */
    public org.fuin.porelo.contracts.planner.MovesQueued moveIssues(
            final String name, final List<MoveIssues.Ask> asks, final Caller caller) {
        return moves.moveIssues(name, asks, caller);
    }

    /**
     * Adds an issue with its requested placement, as {@link #addIssue(String,
     * TrackerRequests.IssueRequest)} does, and tells the project's windows of it. A task's new
     * issue in a closed state is refused as PersonOnly before anything else is judged.
     *
     * @param name the project's checked name
     * @param body the new issue
     * @param caller who asks: a task, or the window
     * @return the new issue's id and the board after the save
     */
    public AddedIssue createIssue(
            final String name, final TrackerRequests.IssueRequest body, final Caller caller) {
        return creation.createIssue(name, body, caller);
    }

    /**
     * Sets who works an issue, as {@code workerOf} does, and tells the project's windows of it.
     *
     * @param name the project's checked name
     * @param issue the issue's checked id
     * @param body the new worker and the versions seen
     * @return the revision after the save, unchanged when the issue had that worker already
     */
    public BoardService.Saved setWorker(
            final String name, final String issue, final TrackerRequests.WorkerRequest body) {
        return edits.setWorker(name, issue, body);
    }

    /**
     * Sets a story's priority, saved as a move is saved. The project's windows are told of it.
     *
     * @param name the project's checked name
     * @param story the story's checked id
     * @param body the new priority and the versions seen
     * @return the revision after the save, unchanged when the story had that priority already
     */
    public PrioritySaved setPriority(
            final String name, final String story, final TrackerRequests.PriorityRequest body) {
        return edits.setPriority(name, story, body);
    }

    /**
     * Reads the project from its tracker now and tells every stream of it a new revision.
     *
     * @param name the project's checked name
     * @return the revision after the read, or the one held as a read that goes on began
     */
    public @Nullable String refresh(final String name) {
        return changes.refresh(name);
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
        final BoardProjects.Given given = projects.given(name);
        try {
            given.store().refreshItem(item);
        } catch (final UnsupportedOperationException e) {
            throw WorkRefusal.notOffered(
                    name,
                    "This planner reads no single item anew; refreshProject reads the project"
                            + " whole.");
        } finally {
            changes.saved(name, given);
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
        return corrections.previewLabels(name, asked);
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
        return corrections.saveLabels(name, asked, digest);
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
            final BoardProjects.Given given,
            final List<MoveIssues.Ask> asks,
            final Map<String, List<String>> written) {
        return moves.moveMany(name, given, asks, written);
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
        return creation.addIssue(name, body);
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
        return creation.addIssue(name, given, body, textConfirmed, parts, told);
    }
}
