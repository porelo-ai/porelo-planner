package org.fuin.porelo.planner.app;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.fuin.porelo.planner.app.answers.BatchSaved;
import org.fuin.porelo.planner.app.answers.ChangedItem;
import org.fuin.porelo.planner.app.answers.CorrectionPreview;
import org.fuin.porelo.planner.app.answers.CorrectionSaved;
import org.fuin.porelo.planner.app.answers.IssueAdded;
import org.fuin.porelo.planner.app.answers.IssueDetail;
import org.fuin.porelo.planner.app.answers.IssueList;
import org.fuin.porelo.planner.app.answers.IssueReply;
import org.fuin.porelo.planner.app.answers.ItemRefreshed;
import org.fuin.porelo.planner.app.answers.ItemResult;
import org.fuin.porelo.planner.app.answers.LabelCall;
import org.fuin.porelo.planner.app.answers.MoveWarning;
import org.fuin.porelo.planner.app.answers.Moved;
import org.fuin.porelo.planner.app.answers.MovedIssue;
import org.fuin.porelo.planner.app.answers.MovedStory;
import org.fuin.porelo.planner.app.answers.OpenCount;
import org.fuin.porelo.planner.app.answers.Phase;
import org.fuin.porelo.planner.app.answers.PlanningStartTask;
import org.fuin.porelo.planner.app.answers.PrioritySaved;
import org.fuin.porelo.planner.app.answers.Problem;
import org.fuin.porelo.planner.app.answers.ReadingReply;
import org.fuin.porelo.planner.app.answers.RuleBreach;
import org.fuin.porelo.planner.app.answers.StageResultReply;
import org.fuin.porelo.planner.app.answers.State;
import org.fuin.porelo.planner.app.answers.StoppedRun;
import org.fuin.porelo.planner.app.answers.StoppedTask;
import org.fuin.porelo.planner.app.answers.StoryDetail;
import org.fuin.porelo.planner.app.answers.StoryList;
import org.fuin.porelo.planner.app.answers.StoryReply;
import org.fuin.porelo.planner.app.answers.StoryWorkOrder;
import org.fuin.porelo.planner.app.answers.StoryWorkProposal;
import org.fuin.porelo.planner.app.answers.StoryWorkReply;
import org.fuin.porelo.planner.app.answers.Target;
import org.fuin.porelo.planner.app.answers.TaskEventReply;
import org.fuin.porelo.planner.app.answers.Tracker;
import org.fuin.porelo.planner.app.answers.WorkerSaved;
import org.fuin.porelo.planner.core.AgentReads;
import org.fuin.porelo.planner.core.Corrections;
import org.fuin.porelo.planner.core.Edits;
import org.fuin.porelo.planner.core.HandedResults;
import org.fuin.porelo.planner.core.IdeaDiscussion;
import org.fuin.porelo.planner.core.MoveIssues;
import org.fuin.porelo.planner.core.MovePreview;
import org.fuin.porelo.planner.core.Moves;
import org.fuin.porelo.planner.core.NewIssues;
import org.fuin.porelo.planner.core.OpenWork;
import org.fuin.porelo.planner.core.Operation;
import org.fuin.porelo.planner.core.Priorities;
import org.fuin.porelo.planner.core.ReadingCycle;
import org.fuin.porelo.planner.core.Rules;
import org.fuin.porelo.planner.core.StoryRules;
import org.fuin.porelo.planner.core.Targets;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.WorkRules;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.Workers;
import org.fuin.porelo.planner.core.WrittenVersions;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.RepositoryWarning;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.UnlistedIssue;
import org.fuin.porelo.planner.store.WorkRule;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.git.LogText;
import org.fuin.porelo.planner.store.github.BodySections;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * Serves a project's board as {@code openapi/planner.yaml} describes it; each answer is read from
 * one board, so its parts and its revision agree.
 */
@RestController
public class BoardController {

    private static final Pattern WHAT_MUST_BE_TRUE =
            Pattern.compile(
                    "(?m)^\\*\\*What must be true\\.\\*\\*[ \\t]*(.+(?:\\r?\\n(?!\\s*\\n).+)*)");

    /** A preview's digest as the planner answers it. */
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");

    /** The most moves one batch may hold. */
    private static final int MOST_MOVES = 200;

    /** A warning's kind as a store names one. */
    private static final Pattern WARNING_KIND = Pattern.compile("[A-Z][A-Za-z]{0,63}");

    /** A state's name as a refusal may repeat it; anything else is never echoed. */
    static final Pattern STATE = Pattern.compile("[A-Za-z][A-Za-z0-9 _-]{0,63}");

    private static final Logger LOG = LoggerFactory.getLogger(BoardController.class);

    private final Projects projects;

    private final ChangesRegistry changes;

    private final CommandQueues queues;

    private final ReportReading reading;

    private final TaskHelds helds;

    private PageReads pages = PageReads.plain();

    /** Uses the application's HTTP mapper for complete page measurements. */
    @Autowired
    void pageReads(final PageReads reads) {
        pages = reads;
    }

    /**
     * Makes the controller, its saves written by calling each project's store directly.
     *
     * @param projects the projects the window has given
     * @param changes tells a followed project's windows of a save
     */
    public BoardController(final Projects projects, final ChangesRegistry changes) {
        this(projects, changes, CommandQueues.DIRECT);
    }

    /**
     * Makes the controller, which reads no task's reports.
     *
     * @param projects the projects the window has given
     * @param changes tells a followed project's windows of a save
     * @param queues gives each project's saves the queue that writes their commands
     */
    public BoardController(
            final Projects projects, final ChangesRegistry changes, final CommandQueues queues) {
        this(projects, changes, queues, ReportReading.idle(), new TaskHelds());
    }

    /**
     * Makes the controller.
     *
     * @param projects the projects the window has given
     * @param changes tells a followed project's windows of a save
     * @param queues gives each project's saves the queue that writes their commands
     * @param reading reads a project's task reports soon after one of its tasks' events
     * @param helds the held items of the tasks, as the place watch read them
     */
    @Autowired
    public BoardController(
            final Projects projects,
            final ChangesRegistry changes,
            final CommandQueues queues,
            final ReportReading reading,
            final TaskHelds helds) {
        this.projects = projects;
        this.changes = changes;
        this.queues = queues;
        this.reading = reading;
        this.helds = helds;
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
            final Recheck recheck) {
        return CommandGroups.saved(
                queues.queue(name, store).submit(CommandGroups.of(writes, seen, recheck)), store);
    }

    /**
     * Keeps a failed read-back distinct from the store's older held board. The versions answered
     * are those of the targets and, of a story that holds a written issue, only one the caller's
     * own versions seen name.
     */
    private BoardEdits.Saved submitted(
            final String name,
            final PlanningStore store,
            final Writes writes,
            final Basis seen,
            final Recheck recheck,
            final Board before,
            final Set<String> targets,
            final Basis named) {
        final var done =
                CommandGroups.done(
                        queues.queue(name, store).submit(CommandGroups.of(writes, seen, recheck)),
                        store);
        final @Nullable Board after = done.board();
        return new BoardEdits.Saved(
                after == null ? store.board() : after,
                after == null ? Map.of() : WrittenVersions.of(before, after, targets, named));
    }

    /**
     * A batch of moves as the window sends it.
     *
     * @param seen the versions the person saw, by item id: the preview's targets
     * @param moves the moves, in order
     * @param digest the digest of the batch's preview
     * @param confirm whether a story may stand where its issues do not fit
     */
    public record MovesBody(
            @Nullable Map<String, String> seen,
            @Nullable List<@Nullable MoveBody> moves,
            @Nullable String digest,
            @Nullable Boolean confirm) {}

    /**
     * A batch of moves to preview, as the window sends it.
     *
     * @param moves the moves, in order
     */
    public record PreviewBody(@Nullable List<@Nullable MoveBody> moves) {}

    /**
     * One move as the window sends it, naming a story or an issue.
     *
     * @param story the story's id, or null
     * @param issue the issue's id, or null
     * @param to the state it moves to
     * @param reason the person's one sentence why the item is closed, or null
     */
    public record MoveBody(
            @Nullable String story,
            @Nullable String issue,
            @Nullable String to,
            @Nullable String reason) {

        /**
         * One plain move.
         *
         * @param story the story's id, or null
         * @param issue the issue's id, or null
         * @param to the state it moves to
         */
        public MoveBody(
                final @Nullable String story,
                final @Nullable String issue,
                final @Nullable String to) {
            this(story, issue, to, null);
        }
    }

    /**
     * Answers what a batch of moves would do and what it can do harm by, writing nothing.
     *
     * @param project the project's name
     * @param body the batch
     * @return the preview with its digest
     */
    @PostMapping("/projects/{project}/moves/preview")
    public org.fuin.porelo.planner.app.answers.MovePreview previewMoves(
            @PathVariable("project") final String project, @RequestBody final PreviewBody body) {
        final String name = name(project);
        final List<Moves.Move> moves = moves(name, body.moves());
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
                preview.issues().stream().map(BoardController::movedIssue).toList(),
                preview.stories().stream()
                        .map(story -> new MovedStory(story.id(), story.from(), story.to()))
                        .toList(),
                preview.warnings().stream().map(BoardController::warning).toList());
    }

    /** The targets a preview found, each with its version, in their order. */
    private static List<Target> targets(final Map<String, String> targets) {
        return targets.entrySet().stream()
                .map(target -> new Target(target.getKey(), target.getValue()))
                .toList();
    }

    /**
     * The versions a write's body names, refused as a move's body is when they are none.
     *
     * @param item the item a refusal names, or empty
     * @param seen the body's member
     * @return the versions
     */
    private static Basis seen(final String item, final @Nullable Map<String, String> seen) {
        final Basis basis = WorkRequests.seen(seen);
        if (basis == null) {
            throw notAllowed(
                    item, "", "The body names no versions seen by item id, or more than 2000.");
        }
        return basis;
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
                warning.issues().stream().map(BoardController::movedIssue).toList(),
                warning.skipped());
    }

    /**
     * Saves a batch of moves, all or none, and only the batch whose preview the person saw.
     *
     * @param project the project's name
     * @param body the batch
     * @return the revision after the save and the issues moved
     */
    @PostMapping("/projects/{project}/moves")
    public Moved saveMoves(
            @PathVariable("project") final String project, @RequestBody final MovesBody body) {
        final String name = name(project);
        final List<Moves.Move> moves = moves(name, body.moves());
        final Basis basis = seen("", body.seen());
        final Projects.Given given = projects.given(name);
        refuseReasons(given.store(), moves);
        final String named = body.digest();
        final String digest;
        if (named == null && Boolean.TRUE.equals(body.confirm())) {
            // A caller that confirms every warning needs no preview of its own; the planner's
            // preview of the same moves stands for it.
            try {
                digest = given.work().preview(moves).digest(given.repository(), given.branch());
            } catch (final UnsupportedOperationException e) {
                throw movesNotOffered(name);
            }
        } else if (named == null || !DIGEST.matcher(named).matches()) {
            throw notAllowed("", "", "The body names no preview's digest.");
        } else {
            digest = named;
        }
        try {
            final WorkRun.MoveSaved<Moved> saved =
                    given.work()
                            .moves(
                                    moves,
                                    basis,
                                    digest,
                                    Boolean.TRUE.equals(body.confirm()),
                                    given.repository(),
                                    given.branch(),
                                    (board, runs) ->
                                            new Moved(
                                                    board.revision().value(),
                                                    Moves.check(board, moves, runs).moved(),
                                                    List.of()),
                                    runs ->
                                            saveMoves(
                                                    name, given.store(), body, basis, moves, runs));
            final Moved moved = saved.saved();
            return new Moved(moved.revision(), moved.moved(), stopped(saved.stopped()));
        } catch (final UnsupportedOperationException e) {
            throw movesNotOffered(name);
        } finally {
            changes.saved(name);
        }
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
     * The correction of one warning, as the window sends it to preview.
     *
     * @param story the story's id, or null
     * @param issue the issue's id, or null
     * @param repository the repository's name, or null
     * @param warning the kind of the warning it sets right
     * @param choice what the person picked among the correction's choices, or null for a correction
     *     that offers none
     */
    public record CorrectionRequest(
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable String story,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable String issue,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable String repository,
            @Nullable String warning,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable String choice) {}

    /**
     * A correction the person confirmed, as the window sends it to save.
     *
     * @param seen the versions the person saw, by item id: the preview's targets
     * @param story the story's id, or null
     * @param issue the issue's id, or null
     * @param repository the repository's name, or null
     * @param warning the kind of the warning it sets right
     * @param choice what the person picked among the correction's choices, or null for a correction
     *     that offers none
     * @param digest the preview's digest
     */
    public record CorrectionConfirm(
            @Nullable Map<String, String> seen,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable String story,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable String issue,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable String repository,
            @Nullable String warning,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable String choice,
            @Nullable String digest) {}

    /**
     * Answers what the correction of one warning would write, writing nothing.
     *
     * @param project the project's name
     * @param body the correction
     * @return the preview with its digest
     */
    @PostMapping("/projects/{project}/corrections/preview")
    public CorrectionPreview previewCorrection(
            @PathVariable("project") final String project,
            @RequestBody final CorrectionRequest body) {
        final String name = name(project);
        final Corrections.@Nullable Repository labels =
                repository(
                        name,
                        body.story(),
                        body.issue(),
                        body.repository(),
                        body.warning(),
                        body.choice());
        if (labels != null) {
            return labelsPreview(name, labels);
        }
        final Corrections.Asked asked =
                asked(name, body.story(), body.issue(), body.warning(), body.choice());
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
     * it stops no run.
     *
     * @param project the project's name
     * @param body the confirmed correction
     * @return the revision after the save
     */
    @PostMapping("/projects/{project}/corrections")
    public CorrectionSaved saveCorrection(
            @PathVariable("project") final String project,
            @RequestBody final CorrectionConfirm body) {
        final String name = name(project);
        final Corrections.@Nullable Repository labels =
                repository(
                        name,
                        body.story(),
                        body.issue(),
                        body.repository(),
                        body.warning(),
                        body.choice());
        if (labels != null) {
            return labels(name, labels, body.seen(), body.digest());
        }
        final Corrections.Asked asked =
                asked(name, body.story(), body.issue(), body.warning(), body.choice());
        final Basis basis = seen(asked.id(), body.seen());
        final String digest = body.digest();
        if (digest == null || !DIGEST.matcher(digest).matches()) {
            throw notAllowed(asked.id(), "", "The body names no preview's digest.");
        }
        final Projects.Given given = projects.given(name);
        try {
            final BoardEdits.Saved saved =
                    given.work()
                            .correction(
                                    asked,
                                    basis,
                                    digest,
                                    given.repository(),
                                    given.branch(),
                                    (before, after) ->
                                            new BoardEdits.Saved(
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
            throw notAllowed(e.subject(), "", String.valueOf(e.getMessage()), asked.choice());
        } catch (final UnsupportedOperationException e) {
            throw correctionNotOffered(name);
        } finally {
            changes.saved(name);
        }
    }

    /**
     * A repository's correction checked: exactly one repository and no item, spelled as a name, a
     * warning's kind and a choice spelled as one, if any; whether the correction takes it is
     * checked on the board. Null for a body that names no repository.
     */
    private static Corrections.@Nullable Repository repository(
            final String project,
            final @Nullable String story,
            final @Nullable String issue,
            final @Nullable String repository,
            final @Nullable String warning,
            final @Nullable String choice) {
        if (repository == null) {
            return null;
        }
        if (story != null || issue != null) {
            throw notAllowed("", "", EXACTLY_ONE);
        }
        final String named = checked(project, () -> Ids.name(repository), "repository");
        if (warning == null || !WARNING_KIND.matcher(warning).matches()) {
            throw notAllowed(named, "", "The body names no warning's kind.");
        }
        if (choice != null && !STATE.matcher(choice).matches()) {
            throw notAllowed(named, "", "The choice must be a state's or a priority's name.");
        }
        return new Corrections.Repository(named, warning, choice);
    }

    /** Answers the calls a repository's correction would make, writing nothing. */
    private CorrectionPreview labelsPreview(final String name, final Corrections.Repository asked) {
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
                preview.calls().stream().map(BoardController::labelCall).toList());
    }

    /**
     * Makes the calls of a repository's correction whose preview the person confirmed; it has no
     * targets, so the versions seen must be sent as every write's are, and exactly as none.
     */
    private CorrectionSaved labels(
            final String name,
            final Corrections.Repository asked,
            final @Nullable Map<String, String> seen,
            final @Nullable String digest) {
        if (!seen(asked.repository(), seen).items().isEmpty()) {
            throw notAllowed(asked.repository(), "", SEEN_NONE);
        }
        if (digest == null || !DIGEST.matcher(digest).matches()) {
            throw notAllowed(asked.repository(), "", "The body names no preview's digest.");
        }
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
            throw notAllowed(e.subject(), "", String.valueOf(e.getMessage()));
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

    /**
     * A repository's warning as the board answers it.
     *
     * @param warning the warning
     * @return the answer
     */
    static org.fuin.porelo.planner.app.answers.RepositoryWarning repositoryWarning(
            final RepositoryWarning warning) {
        final org.fuin.porelo.planner.store.@Nullable Correction correction = warning.correction();
        return new org.fuin.porelo.planner.app.answers.RepositoryWarning(
                warning.repository(),
                warning.kind(),
                warning.missing(),
                warning.defaults(),
                warning.differing(),
                correction == null
                        ? null
                        : new org.fuin.porelo.planner.app.answers.Correction(
                                correction.kind(), correction.choices()));
    }

    /**
     * A correction's body checked: exactly one item, a warning's kind and a choice spelled as a
     * state's or a priority's name; whether the correction offers the choice is checked on the
     * board.
     */
    private static Corrections.Asked asked(
            final String project,
            final @Nullable String story,
            final @Nullable String issue,
            final @Nullable String warning,
            final @Nullable String choice) {
        if ((story == null) == (issue == null)) {
            throw notAllowed("", "", EXACTLY_ONE);
        }
        final String id =
                story != null
                        ? checked(project, () -> Ids.story(story), "story")
                        : checked(project, () -> Ids.issue(String.valueOf(issue)), "issue");
        if (warning == null || !WARNING_KIND.matcher(warning).matches()) {
            throw notAllowed(id, "", "The body names no warning's kind.");
        }
        if (choice == null || !STATE.matcher(choice).matches()) {
            throw notAllowed(id, "", "The choice must be a state's or a priority's name.");
        }
        return new Corrections.Asked(story != null, id, warning, choice);
    }

    private static final String EXACTLY_ONE =
            "A correction must name exactly one story, one issue or one repository.";

    private static final String SEEN_NONE =
            "A repository's correction sends its versions seen as {}.";

    private static Refusal correctionNotOffered(final String name) {
        return new Refusal(
                "NotOffered",
                HttpStatus.NOT_IMPLEMENTED,
                "This planner offers no such correction of the warning.",
                Map.of("project", name));
    }

    private static Refusal movesNotOffered(final String name) {
        return new Refusal(
                "NotOffered",
                HttpStatus.NOT_IMPLEMENTED,
                "This planner does not save moves.",
                Map.of("project", name));
    }

    private Moved saveMoves(
            final String name,
            final PlanningStore store,
            final MovesBody body,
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
                            planned.writes(),
                            basis,
                            new Recheck(
                                    Set.of(Recheck.Need.STORY_ISSUES, Recheck.Need.PARENT),
                                    from,
                                    dependencies -> Rules.moves(dependencies, moves, runs)));
        } catch (final StoreException.PartlySaved e) {
            // The repositories pushed first hold the save, and every window shows what they hold.
            throw e;
        } catch (final StoreException.NotSavable e) {
            final String item = e.subject();
            throw notAllowed(
                    item,
                    board.issue(item)
                            .map(Issue::state)
                            .or(() -> board.story(item).map(Story::state))
                            .orElse(""),
                    String.valueOf(e.getMessage()),
                    moves.stream()
                            .filter(move -> move.id().equals(item))
                            .map(Moves.Move::to)
                            .findFirst()
                            .orElse(""));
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
     * Moves many issues to their states in one call: the batch is previewed, each move the rules
     * refuse is dropped with its refusal, and the rest is saved in one save against the board that
     * was previewed. A board changed between the preview and the save is previewed again once.
     *
     * @param project the project's name
     * @param request the request, whose body is the moves
     * @return the revision after the call and what became of each move
     */
    @PostMapping("/projects/{project}/states")
    public BatchSaved moveIssues(
            @PathVariable("project") final String project, final HttpServletRequest request) {
        final String name = name(project);
        final List<MoveIssues.Ask> asks =
                EditRequests.stateMoves(request, name).moves().stream()
                        .map(
                                move ->
                                        new MoveIssues.Ask(
                                                move.issue(),
                                                move.to(),
                                                move.reason(),
                                                move.through() == null
                                                        ? List.of()
                                                        : move.through()))
                        .toList();
        try {
            return moveMany(name, asks).answer();
        } finally {
            changes.saved(name);
        }
    }

    /**
     * Moves many issues as {@code moveIssues} does, without announcing the save.
     *
     * @param name the project's checked name
     * @param asks the moves
     * @return the revision after the call and what became of each move
     */
    SavedMoves moveMany(final String name, final List<MoveIssues.Ask> asks) {
        return moveMany(name, projects.given(name), asks);
    }

    /**
     * Moves many issues on the entry of the project the caller took once.
     *
     * @param name the project's checked name
     * @param given the project's entry
     * @param asks the moves
     * @return the revision after the call and what became of each move
     */
    SavedMoves moveMany(
            final String name, final Projects.Given given, final List<MoveIssues.Ask> asks) {
        try {
            return given.work()
                    .movingIssues(
                            (running, runs) ->
                                    asks.stream().allMatch(ask -> ask.through().isEmpty())
                                            ? movedIssues(name, given.store(), asks, running, runs)
                                            : staged(name, given.store(), asks, running, runs));
        } catch (final UnsupportedOperationException e) {
            throw movesNotOffered(name);
        }
    }

    /**
     * Moves issues through their stages: the whole batch is judged first, every step of each move
     * on the board the steps before it leave, so a step the rules refuse saves nothing of its
     * issue; then each issue's stages are saved one after another as moves of their own, so the
     * store's history shows each, and the targets last in one batch. A step the store fails after
     * an earlier one of the issue stood answers the issue as PartlySaved, and the issues after it
     * are not tried against that store.
     */
    private SavedMoves staged(
            final String name,
            final PlanningStore store,
            final List<MoveIssues.Ask> asks,
            final MovePreview.Running running,
            final Moves.Runs runs) {
        final Board board = store.board();
        final MoveIssues.Judged judged =
                MoveIssues.judge(board, asks, store.keepsReasons(), running, runs);
        final Map<Integer, ItemResult> answered = new java.util.HashMap<>();
        final Map<Integer, List<String>> stood = new java.util.HashMap<>();
        final Map<String, String> versions = new java.util.TreeMap<>();
        final List<MoveIssues.Ask> targets = new ArrayList<>();
        final List<Integer> targetAt = new ArrayList<>();
        @Nullable Problem stopped = null;
        for (int at = 0; at < asks.size(); at++) {
            final MoveIssues.Ask ask = asks.get(at);
            final MoveIssues.Item item = judged.items().get(at);
            if (item.refusal() != null) {
                answered.put(at, itemResult(item, Map.of()));
                continue;
            }
            if (stopped != null) {
                answered.put(at, refused(ask.issue(), stopped));
                continue;
            }
            final List<String> steps = new ArrayList<>();
            stood.put(at, steps);
            final String repository = board.issue(ask.issue()).map(Issue::repository).orElse("");
            @Nullable Problem failed = null;
            for (final String state : ask.through()) {
                try {
                    final SavedMoves step =
                            movedIssues(
                                    name,
                                    store,
                                    List.of(new MoveIssues.Ask(ask.issue(), state, null)),
                                    running,
                                    runs);
                    final ItemResult result = step.answer().results().getFirst();
                    if (result.refusal() != null) {
                        failed = result.refusal();
                        break;
                    }
                    versions.putAll(step.answer().versions());
                    steps.add(state);
                } catch (final StoreException failure) {
                    failed = Problems.answer(failure, changed -> List.of());
                    stopped = failed;
                    break;
                }
            }
            if (failed == null) {
                targets.add(new MoveIssues.Ask(ask.issue(), ask.to(), ask.reason()));
                targetAt.add(at);
            } else {
                answered.put(
                        at, refused(ask.issue(), partly(ask.issue(), repository, steps, failed)));
                unknown(versions, store, ask.issue());
            }
        }
        SavedMoves last = null;
        if (!targets.isEmpty() && stopped == null) {
            try {
                last = movedIssues(name, store, targets, running, runs);
                versions.putAll(last.answer().versions());
            } catch (final StoreException failure) {
                stopped = Problems.answer(failure, changed -> List.of());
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
            } else {
                results.add(
                        refused(
                                ask.issue(),
                                partly(
                                        ask.issue(),
                                        repository,
                                        steps,
                                        java.util.Objects.requireNonNull(refusal))));
                unknown(versions, store, ask.issue());
            }
        }
        final Board after = last == null ? store.board() : last.board();
        return new SavedMoves(
                after, new BatchSaved(after.revision().value(), results, Map.copyOf(versions)));
    }

    /** A refusal of an issue some steps of which stood is PartlySaved, naming those steps. */
    private static Problem partly(
            final String issue,
            final String repository,
            final List<String> steps,
            final Problem failure) {
        return steps.isEmpty() || "PartlySaved".equals(failure.title())
                ? failure
                : Problems.partlySaved(issue, repository, steps, failure);
    }

    private static ItemResult refused(final String issue, final Problem refusal) {
        return new ItemResult(
                issue, null, ItemResult.OutcomeEnum.REFUSED, null, null, null, refusal);
    }

    /**
     * Leaves an issue whose move stopped part way out of the versions answered, with every story
     * that holds it, since what stands of them is not known from a completed save.
     */
    private static void unknown(
            final Map<String, String> versions, final PlanningStore store, final String issue) {
        versions.remove(issue);
        for (final Story story : store.board().stories()) {
            if (story.issues().contains(issue)) {
                versions.remove(story.id());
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
        Board board = store.board();
        for (int attempt = 0; ; attempt++) {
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
                final BoardEdits.Saved saved =
                        submitted(
                                name,
                                store,
                                judged.planned().writes(),
                                preview.basis(),
                                new Recheck(
                                        Set.of(Recheck.Need.STORY_ISSUES, Recheck.Need.PARENT),
                                        from,
                                        dependencies -> Rules.moves(dependencies, moves, runs)),
                                board,
                                moveTargets(judged),
                                Basis.none());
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
    private static BatchSaved batch(
            final Board before, final Board after, final MoveIssues.Judged judged) {
        return batch(
                after,
                judged,
                WrittenVersions.of(before, after, moveTargets(judged), Basis.none()));
    }

    /** Answers only the versions known from the completed save. */
    private static BatchSaved batch(
            final Board after, final MoveIssues.Judged judged, final Map<String, String> versions) {
        return new BatchSaved(
                after.revision().value(),
                judged.items().stream()
                        .map(item -> itemResult(after, judged, item, versions))
                        .toList(),
                versions);
    }

    /** An item judged but not saved, so no story was raised with it. */
    private static ItemResult itemResult(
            final MoveIssues.Item item, final Map<String, String> versions) {
        final @Nullable RuntimeException refusal = item.refusal();
        return new ItemResult(
                item.issue(),
                null,
                ItemResult.OutcomeEnum.valueOf(item.outcome().name()),
                item.state(),
                refusal == null ? versions.get(item.issue()) : null,
                null,
                refusal == null ? null : Problems.answer(refusal));
    }

    private static ItemResult itemResult(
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
                refusal == null ? null : Problems.answer(refusal));
    }

    /**
     * Adds an issue with its requested placement, saved as a move is saved.
     *
     * @param project the project's name
     * @param request the request, whose body is the new issue
     * @return the new issue's id and the revision after the save, as created
     */
    @PostMapping("/projects/{project}/issues")
    public ResponseEntity<IssueAdded> createIssue(
            @PathVariable("project") final String project, final HttpServletRequest request) {
        final String name = name(project);
        final WorkRequests.IssueRequest body = WorkRequests.issue(request);
        final AddedIssue added;
        try {
            added = addIssue(name, body);
        } finally {
            changes.saved(name);
        }
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(
                        new IssueAdded(
                                added.id(),
                                added.board().revision().value(),
                                added.versions(),
                                added.raised().isEmpty() ? null : added.raised()));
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
        return addIssue(name, projects.given(name), body);
    }

    /**
     * Adds an issue on the entry of the project the caller took once.
     *
     * @param name the project's checked name
     * @param given the project's entry
     * @param body the new issue
     * @return the new issue's id and the board after the save
     */
    AddedIssue addIssue(
            final String name, final Projects.Given given, final WorkRequests.IssueRequest body) {
        final Basis seen = body.seen();
        if (seen == null) {
            throw NewIssues.refused("seen", "The body names no versions seen.");
        }
        try {
            return given.work()
                    .withRuns(runs -> createIssue(name, given.store(), seen, body, runs));
        } catch (final StoreException.NotSavable e) {
            throw NewIssues.refused(e.field(), String.valueOf(e.getMessage()));
        } catch (final UnsupportedOperationException e) {
            throw new Refusal(
                    "NotOffered",
                    HttpStatus.NOT_IMPLEMENTED,
                    "This planner does not add issues.",
                    Map.of("project", name));
        }
    }

    private AddedIssue createIssue(
            final String name,
            final PlanningStore store,
            final Basis seen,
            final WorkRequests.IssueRequest body,
            final Moves.Runs runs) {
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
        final String priority = body.priority();
        if (priority != null && !Story.PRIORITIES.contains(priority)) {
            throw NewIssues.refused("priority", "The priority must be Highest to Lowest.");
        }
        if (!body.labels().isEmpty() && !store.setsLabels()) {
            // Refused before anything is made, so no issue stands without the labels asked.
            throw new Refusal(
                    "NotOffered",
                    HttpStatus.NOT_IMPLEMENTED,
                    "This planner does not set labels.",
                    Map.of("project", name));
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
                        body.labels());
        // An open issue made above its story's priority raises the story in the same save.
        final Map<String, String> raised =
                Edits.raisedByNewIssue(board, story, priority, createsInState ? state : null);
        final CommandGroups.Written written =
                CommandGroups.one(
                        queues.queue(name, store),
                        store,
                        id -> new Command.CreateIssue(id, asked, seen, Recheck.none()),
                        raised,
                        Basis.of(board));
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
        final BoardEdits.Saved moved;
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
                            new Writes(planned.issues(), planned.stories()),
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
     * Sets who works an issue, saved as a move is saved.
     *
     * @param project the project's name
     * @param issue the issue's id
     * @param request the request, whose body is the new worker and the versions seen
     * @return the revision after the save, unchanged when the issue had that worker already
     */
    @PutMapping("/projects/{project}/issues/{issue}/worker")
    public WorkerSaved setWorker(
            @PathVariable("project") final String project,
            @PathVariable("issue") final String issue,
            final HttpServletRequest request) {
        final String checked = checked(project, () -> Ids.issue(issue), "issue");
        final String name = name(project);
        final WorkRequests.WorkerRequest body = WorkRequests.worker(request, checked);
        try {
            final BoardEdits.Saved saved = workerOf(name, checked, body);
            return new WorkerSaved(saved.revision(), saved.versions());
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
    BoardEdits.Saved workerOf(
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
    BoardEdits.Saved workerOf(
            final String name,
            final Projects.Given given,
            final String issue,
            final WorkRequests.WorkerRequest body) {
        return given.work().worker(issue, () -> saveWorker(name, given.store(), issue, body));
    }

    private BoardEdits.Saved saveWorker(
            final String name,
            final PlanningStore store,
            final String issue,
            final WorkRequests.WorkerRequest body) {
        final Board board = store.board();
        Edits.unchanged(board, body.seen(), Targets.of(board, new Operation.SetWorker(issue)));
        final Writes writes = Workers.check(board, issue, body.worker());
        if (writes.none()) {
            // Nothing changes, so no repository is locked or asked.
            return new BoardEdits.Saved(
                    board, WrittenVersions.of(board, board, Set.of(issue), body.seen()));
        }
        try {
            final BoardEdits.Saved saved =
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
            throw new Refusal(
                    "NotOffered",
                    HttpStatus.NOT_IMPLEMENTED,
                    "This planner does not save workers.",
                    Map.of("project", name));
        }
    }

    /**
     * Sets a story's priority, saved as a move is saved: its head and the stories index in one
     * commit that starts no build.
     *
     * @param project the project's name
     * @param story the story's id
     * @param request the request, whose body is the new priority and the versions seen
     * @return the revision after the save, unchanged when the story had that priority already
     */
    @PutMapping("/projects/{project}/stories/{story}/priority")
    public PrioritySaved setPriority(
            @PathVariable("project") final String project,
            @PathVariable("story") final String story,
            final HttpServletRequest request) {
        final String checked = storyId(project, story);
        final String name = name(project);
        final WorkRequests.PriorityRequest body = WorkRequests.priority(request, checked);
        try {
            // The priority touches no issue, so a running work does not hold it back.
            final Projects.Given given = projects.given(name);
            return given.work().alone(() -> savePriority(name, given.store(), checked, body));
        } finally {
            changes.saved(name);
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
            final BoardEdits.Saved saved =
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
            throw new Refusal(
                    "NotOffered",
                    HttpStatus.NOT_IMPLEMENTED,
                    "This planner does not save priorities.",
                    Map.of("project", name));
        }
    }

    private static List<Moves.Move> moves(
            final String project, final @Nullable List<@Nullable MoveBody> given) {
        if (given == null || given.size() > MOST_MOVES) {
            throw notAllowed("", "", "Moves must be a list of at most " + MOST_MOVES + ".");
        }
        final List<Moves.Move> moves = new ArrayList<>();
        for (final MoveBody move : given) {
            if (move == null || (move.story() == null) == (move.issue() == null)) {
                throw notAllowed("", "", "Each move must name exactly one item, once.");
            }
            final String story = move.story();
            final String id =
                    story != null
                            ? checked(project, () -> Ids.story(story), "story")
                            : checked(
                                    project,
                                    () -> Ids.issue(String.valueOf(move.issue())),
                                    "issue");
            final String to = move.to();
            if (to == null || !STATE.matcher(to).matches()) {
                throw notAllowed(id, "", "The destination must be a state's name.");
            }
            moves.add(new Moves.Move(story != null, id, to, move.reason()));
        }
        return moves;
    }

    static Refusal notAllowed(final String item, final String from, final String reason) {
        return notAllowed(item, from, reason, "");
    }

    private static Refusal notAllowed(
            final String item, final String from, final String reason, final String to) {
        final Map<String, String> parameters = new java.util.LinkedHashMap<>();
        parameters.put("item", item);
        parameters.put("from", from);
        parameters.put("to", to);
        parameters.put("reason", reason);
        return new Refusal("MoveNotAllowed", HttpStatus.UNPROCESSABLE_CONTENT, reason, parameters);
    }

    /**
     * The project's own repository, as the window reads it from Porelo.
     *
     * @param repository its clone URL
     * @param branch its branch, or null for the remote's default
     */
    public record ProjectSource(@Nullable String repository, @Nullable String branch) {}

    /**
     * Gives the planner a project.
     *
     * @param project the project's name
     * @param source its own repository
     * @return no content
     */
    @PutMapping("/projects/{project}")
    public ResponseEntity<Void> putProject(
            @PathVariable("project") final String project,
            @RequestBody final ProjectSource source) {
        final String name = name(project);
        final String repository = source.repository();
        if (repository == null) {
            throw new Refusal(
                    "NotACloneUrl",
                    HttpStatus.BAD_REQUEST,
                    "The body names no repository",
                    Map.of("project", name));
        }
        projects.put(name, repository, source.branch());
        // The repository's address may carry a credential; the project's name says which it is.
        LOG.info("The window gave project {}", LogText.of(name));
        return ResponseEntity.noContent().build();
    }

    /**
     * Answers the workflow, each state's kind and the sound work rules.
     *
     * @param project the project's name
     * @return the workflow
     */
    @GetMapping("/projects/{project}/workflow")
    public org.fuin.porelo.planner.app.answers.Workflow workflow(
            @PathVariable("project") final String project) {
        final PlanningStore store = projects.store(name(project));
        return workflowOf(store.board(), store.keepsReasons(), store.tracker());
    }

    /**
     * Maps where a store keeps a project's stories and issues, as the window is told it.
     *
     * @param tracker the store's tracker
     * @return the answer
     */
    static Tracker tracker(final org.fuin.porelo.planner.store.Tracker tracker) {
        return new Tracker(
                switch (tracker.kind()) {
                    case GITHUB -> Tracker.KindEnum.GITHUB;
                    case GIT -> Tracker.KindEnum.GIT;
                    case LOCAL -> Tracker.KindEnum.LOCAL;
                },
                tracker.items(),
                tracker.defaultItems());
    }

    /**
     * Maps a board's workflow, with its states' kinds and its sound work rules.
     *
     * @param board the board
     * @param reasons whether the board's store keeps a move's reason
     * @param tracker where the board's store keeps the stories and issues
     * @return the workflow's answer
     */
    static org.fuin.porelo.planner.app.answers.Workflow workflowOf(
            final Board board,
            final boolean reasons,
            final org.fuin.porelo.planner.store.Tracker tracker) {
        final Workflow workflow = board.workflow();
        final WorkRules.Checked checked = WorkRules.check(workflow, board.work());
        final List<org.fuin.porelo.planner.app.answers.WorkRule> work = new ArrayList<>();
        checked.rules().forEach((state, rule) -> work.add(rule(state, rule)));
        return new org.fuin.porelo.planner.app.answers.Workflow(
                board.revision().value(),
                tracker(tracker),
                workflow.states().stream()
                        .map(
                                state ->
                                        new State(
                                                state,
                                                State.KindEnum.fromValue(
                                                        kind(workflow, checked, state)),
                                                workflow.measured().contains(state)))
                        .toList(),
                workflow.phases().stream()
                        .map(phase -> new Phase(phase.name(), phase.states()))
                        .toList(),
                work,
                Stream.concat(board.faults().stream(), checked.faults().stream()).toList(),
                reasons);
    }

    /**
     * Maps the whole board with its local work, as an event of the changes stream carries it.
     *
     * @param held the held items of the project's tasks
     * @param board the board
     * @param snapshot the local work generation
     * @param reasons whether the board's store keeps a move's reason
     * @param tracker where the board's store keeps the stories and issues
     * @param heldSaves the saves the project's outbox keeps for the person
     * @return the workflow's answer and every story in one
     */
    static org.fuin.porelo.planner.app.answers.Board boardOf(
            final TaskHelds.Counts held,
            final Board board,
            final WorkRun.Snapshot snapshot,
            final boolean reasons,
            final org.fuin.porelo.planner.store.Tracker tracker,
            final List<org.fuin.porelo.planner.app.answers.HeldSave> heldSaves) {
        final org.fuin.porelo.planner.app.answers.Workflow workflow =
                workflowOf(board, reasons, tracker);
        final OpenWork.Counter counter = new OpenWork.Counter(board);
        final Map<String, String> least = StoryRules.leastPriorities(board);
        return new org.fuin.porelo.planner.app.answers.Board(
                workflow.revision(),
                workflow.tracker(),
                board.names(),
                board.repositoryWarnings().stream()
                        .map(BoardController::repositoryWarning)
                        .toList(),
                workflow.states(),
                workflow.phases(),
                workflow.work(),
                workflow.faults(),
                reasons,
                board.stories().stream()
                        .map(
                                story ->
                                        story(
                                                held,
                                                board,
                                                story,
                                                snapshot,
                                                counter,
                                                least.get(story.id())))
                        .toList(),
                board.unlisted().stream().map(BoardController::unlistedIssue).toList(),
                open(counter.board()),
                StoryRules.of(board).stream()
                        .map(
                                breach ->
                                        new RuleBreach(
                                                breach.item(),
                                                RuleBreach.RuleEnum.fromValue(
                                                        breach.rule().spelled()),
                                                breach.words()))
                        .toList(),
                heldSaves,
                noStory(board, snapshot, counter.minutes(), issue -> true));
    }

    /**
     * Answers each target an ItemChanged refusal names as the board holds it now: the one issue,
     * story or unlisted issue of its id, or gone when the board holds no one item by it.
     *
     * @param counts the held items of the project's tasks
     * @param work the project's work, whose board and runs the items are read with
     * @param ids the targets named
     * @return each target, in the order named
     */
    static List<ChangedItem> changed(
            final TaskHelds.Counts counts, final WorkRun work, final List<String> ids) {
        return work.view(
                (board, snapshot) -> {
                    final OpenWork.Counter counter = new OpenWork.Counter(board);
                    final Map<String, String> least = StoryRules.leastPriorities(board);
                    final List<ChangedItem> items = new ArrayList<>();
                    for (final String id : ids) {
                        final List<Issue> issues =
                                board.issues().stream().filter(i -> i.id().equals(id)).toList();
                        final List<Story> stories =
                                board.stories().stream().filter(s -> s.id().equals(id)).toList();
                        final List<UnlistedIssue> unlisted =
                                board.unlisted().stream().filter(u -> u.id().equals(id)).toList();
                        final int held = issues.size() + stories.size() + unlisted.size();
                        if (held != 1) {
                            items.add(new ChangedItem(id, true, null, null, null));
                        } else if (!issues.isEmpty()) {
                            items.add(
                                    new ChangedItem(
                                            id,
                                            false,
                                            issue(board, issues.getFirst(), snapshot),
                                            null,
                                            null));
                        } else if (!stories.isEmpty()) {
                            items.add(
                                    new ChangedItem(
                                            id,
                                            false,
                                            null,
                                            story(
                                                    counts,
                                                    board,
                                                    stories.getFirst(),
                                                    snapshot,
                                                    counter,
                                                    least.get(id)),
                                            null));
                        } else {
                            items.add(
                                    new ChangedItem(
                                            id,
                                            false,
                                            null,
                                            null,
                                            unlistedIssue(unlisted.getFirst())));
                        }
                    }
                    return items;
                });
    }

    /** Maps an open issue that is no item of the project, which the window only shows. */
    private static org.fuin.porelo.planner.app.answers.UnlistedIssue unlistedIssue(
            final UnlistedIssue issue) {
        return new org.fuin.porelo.planner.app.answers.UnlistedIssue(
                issue.version().value(),
                issue.id(),
                issue.repository(),
                issue.title(),
                issue.kind() == UnlistedIssue.Kind.STORY ? "story" : "issue",
                issue.link(),
                issue.author(),
                issue.authorAssociation() == null
                        ? null
                        : org.fuin.porelo.planner.app.answers.UnlistedIssue.AuthorAssociationEnum
                                .fromValue(issue.authorAssociation()));
    }

    /**
     * Answers the stories, all or those of the given states, without their descriptions.
     *
     * @param project the project's name
     * @param request the page and repeated filters
     * @return the stories
     */
    @GetMapping("/projects/{project}/stories")
    public StoryList stories(
            @PathVariable("project") final String project, final HttpServletRequest request) {
        final String name = name(project);
        final AgentReads.Filters filters = PageReads.filters(request, true, name);
        final WorkRun work = projects.work(name);
        return work.view(
                (board, snapshot) -> {
                    final OpenWork.Counter counter = new OpenWork.Counter(board);
                    final Map<String, String> least = StoryRules.leastPriorities(board);
                    final List<org.fuin.porelo.planner.app.answers.Story> stories =
                            board.stories().stream()
                                    .filter(story -> filters.matches(board, story))
                                    .map(
                                            story ->
                                                    story(
                                                            helds.in(name),
                                                            board,
                                                            story,
                                                            snapshot,
                                                            counter,
                                                            least.get(story.id())))
                                    .toList();
                    final var open = open(counter.board());
                    return pages.read(
                            board,
                            name,
                            "stories",
                            filters,
                            List.of(),
                            request,
                            stories,
                            page ->
                                    new StoryList(
                                            board.revision().value(),
                                            page.items(),
                                            open,
                                            page.next()));
                });
    }

    /**
     * Answers one story with its description.
     *
     * @param project the project's name
     * @param id the story's id
     * @return the story
     */
    @GetMapping("/projects/{project}/stories/{story}")
    public StoryReply story(
            @PathVariable("project") final String project, @PathVariable("story") final String id) {
        final String checked = storyId(project, id);
        final Projects.Given given = projects.given(name(project));
        final String format = given.store().textFormat().name();
        final WorkRun work = given.work();
        return work.view(
                (board, snapshot) ->
                        storyDetail(helds.in(name(project)), board, snapshot, checked, format));
    }

    private static StoryReply storyDetail(
            final TaskHelds.Counts held,
            final Board board,
            final WorkRun.Snapshot snapshot,
            final String checked,
            final String format) {
        final Story story = found(board, checked);
        final OpenWork.Counter counter = new OpenWork.Counter(board);
        return new StoryReply(
                board.revision().value(),
                new StoryDetail(
                        story.version().value(),
                        story.id(),
                        story.title(),
                        story.state(),
                        closedAt(story),
                        story.priority(),
                        StoryRules.leastPriorities(board).get(story.id()),
                        story.size(),
                        story.labels(),
                        story.link(),
                        issues(board, story, snapshot, counter.minutes()),
                        WorkAnswers.work(board, snapshot.runs().get(story.id()), held),
                        storyOpen(counter.story(story)),
                        WorkAnswers.warnings(
                                story.warnings(),
                                StoryRules.leastPriorities(board).get(story.id())),
                        story.description(),
                        format));
    }

    /**
     * Answers exactly the issues of one story, in its order.
     *
     * @param project the project's name
     * @param id the story's id
     * @return the issues
     */
    @GetMapping("/projects/{project}/stories/{story}/issues")
    public IssueList storyIssues(
            @PathVariable("project") final String project, @PathVariable("story") final String id) {
        final String checked = storyId(project, id);
        return projects.work(name(project))
                .view(
                        (board, snapshot) ->
                                new IssueList(
                                        board.revision().value(),
                                        issues(
                                                board,
                                                found(board, checked),
                                                snapshot,
                                                OpenWork.minutesLeft(board)),
                                        null));
    }

    /**
     * Answers the board's issues that belong to no story, directly or through a parent.
     *
     * @param project the project's name
     * @param story the required filter, whose only value is {@code none}
     * @param request the page and repeated filters
     * @return the issues and the board's revision
     */
    @GetMapping("/projects/{project}/issues")
    public IssueList issues(
            @PathVariable("project") final String project,
            @RequestParam(name = "story", required = false) final @Nullable String story,
            final HttpServletRequest request) {
        final String name = name(project);
        if (!"none".equals(story)) {
            throw Refusal.invalidName(
                    "The story query parameter must be none.", Map.of("project", name));
        }
        final AgentReads.Filters filters = PageReads.filters(request, false, name);
        return projects.work(name)
                .view(
                        (board, snapshot) ->
                                pages.read(
                                        board,
                                        name,
                                        "issues",
                                        filters,
                                        List.of(),
                                        request,
                                        noStory(
                                                board,
                                                snapshot,
                                                OpenWork.minutesLeft(board),
                                                filters::matches),
                                        page ->
                                                new IssueList(
                                                        board.revision().value(),
                                                        page.items(),
                                                        page.next())));
    }

    /** Shares the unassigned rows and their order between the list and the stream. */
    private static List<org.fuin.porelo.planner.app.answers.Issue> noStory(
            final Board board,
            final WorkRun.Snapshot snapshot,
            final Map<String, Double> minutes,
            final java.util.function.Predicate<Issue> selected) {
        final Set<String> assigned = StoryRules.inStories(board);
        return board.issues().stream()
                .filter(issue -> !assigned.contains(issue.id()) && selected.test(issue))
                // A stable state sort keeps the store's priority and rank within each state.
                .sorted(Comparator.comparingInt(issue -> place(board, issue.state())))
                .map(issue -> WorkAnswers.issue(board, issue, snapshot, minutes))
                .toList();
    }

    /** A state's place in the workflow's order; one the workflow lacks comes after them all. */
    private static int place(final Board board, final String state) {
        final int place = board.workflow().states().indexOf(state);
        return place < 0 ? Integer.MAX_VALUE : place;
    }

    /**
     * Answers one issue with its text and sub-issues.
     *
     * @param project the project's name
     * @param id the issue's id
     * @return the issue
     */
    @GetMapping("/projects/{project}/issues/{issue}")
    public IssueReply issue(
            @PathVariable("project") final String project, @PathVariable("issue") final String id) {
        final String checked = checked(project, () -> Ids.issue(id), "issue");
        final Projects.Given given = projects.given(name(project));
        final String format = given.store().textFormat().name();
        return given.work()
                .view((board, snapshot) -> issueDetail(board, snapshot, checked, format));
    }

    /**
     * Reads one issue, or one story with its issues, from the tracker anew, tells every stream of
     * the project the board with it, and answers it as {@link #issue} or {@link #story} does.
     *
     * @param project the project's name
     * @param id the issue's or story's id
     * @return the item as the tracker holds it now
     */
    @PostMapping("/projects/{project}/items/{item}/refresh")
    public ItemRefreshed refreshItem(
            @PathVariable("project") final String project, @PathVariable("item") final String id) {
        final String checked = checked(project, () -> Ids.issue(id), "item");
        final String name = name(project);
        final Projects.Given given = projects.given(name);
        try {
            given.store().refreshItem(checked);
        } catch (final UnsupportedOperationException e) {
            throw new Refusal(
                    "NotOffered",
                    HttpStatus.NOT_IMPLEMENTED,
                    "This planner reads no single item anew; refreshProject reads the project"
                            + " whole.",
                    Map.of("project", name));
        } finally {
            // Also after a refusal: an item found gone is dropped from the board the streams show.
            changes.saved(name);
        }
        final String format = given.store().textFormat().name();
        return given.work()
                .view(
                        (board, snapshot) -> {
                            if (board.story(checked).isPresent()) {
                                return new ItemRefreshed(
                                        board.revision().value(),
                                        storyDetail(
                                                        helds.in(name),
                                                        board,
                                                        snapshot,
                                                        checked,
                                                        format)
                                                .story(),
                                        null);
                            }
                            return new ItemRefreshed(
                                    board.revision().value(),
                                    null,
                                    issueDetail(board, snapshot, checked, format).issue());
                        });
    }

    /**
     * What must be true as an issue's text holds it: the paragraph its lead opens, or, in a
     * tracker's body, a section of its own for a text of several paragraphs.
     */
    private static @Nullable String whatMustBeTrue(final String text) {
        final Matcher lead = WHAT_MUST_BE_TRUE.matcher(text);
        if (lead.find()) {
            return lead.group(1).strip();
        }
        try {
            return BodySections.read(text)
                    .section(BodySections.WHAT_MUST_BE_TRUE_SECTION)
                    .orElse(null);
        } catch (final IllegalArgumentException e) {
            // A text longer than any body a tracker holds has no section to read.
            return null;
        }
    }

    private static IssueReply issueDetail(
            final Board board,
            final WorkRun.Snapshot snapshot,
            final String checked,
            final String format) {
        final Issue issue =
                board.issue(checked).orElseThrow(() -> new StoreException.NoSuchIssue(checked));
        final org.fuin.porelo.planner.app.answers.Issue view = issue(board, issue, snapshot);
        return new IssueReply(
                board.revision().value(),
                new IssueDetail(
                        issue.version().value(),
                        issue.id(),
                        issue.repository(),
                        issue.title(),
                        issue.state(),
                        view.stateSince(),
                        issue.size(),
                        issue.priority(),
                        issue.labels(),
                        view.minutesLeft(),
                        issue.blockedBy(),
                        view.waitsOn(),
                        issue.parent(),
                        issue.link(),
                        view.worker(),
                        view.rounds(),
                        view.roundsMost(),
                        view.atWork(),
                        view.needsYou(),
                        view.readingStopped(),
                        view.noRunHere(),
                        IssueDetail.AttentionEnum.fromValue(view.attention().getValue()),
                        view.findings(),
                        view.warnings(),
                        issue.text(),
                        format,
                        board.issues().stream()
                                .filter(other -> issue.id().equals(other.parent()))
                                .map(Issue::id)
                                .toList(),
                        whatMustBeTrue(issue.text())));
    }

    /**
     * Offers one task that discusses an idea over every repository of the project; it records only
     * the offer, so the reports of the task started with it are read and its idea saved, and saves
     * or announces nothing.
     */
    @PostMapping("/projects/{project}/ideas/discussion")
    public PlanningStartTask discussIdea(
            @PathVariable("project") final String project, final HttpServletRequest request) {
        final String name = name(project);
        final String idea = WorkRequests.idea(WorkRequests.read(request));
        final Projects.Given given = projects.given(name);
        final IdeaDiscussion discussion = IdeaDiscussion.offer(given.store().board(), idea);
        final String offer = java.util.UUID.randomUUID().toString();
        try {
            given.work().discussed(offer);
        } catch (final UnsupportedOperationException unavailable) {
            throw notOffered(name);
        }
        return WorkAnswers.discussion(offer, discussion);
    }

    /** Computes the proposal from one board without starting or recording work. */
    @PostMapping("/projects/{project}/stories/{story}/proposal")
    public StoryWorkProposal proposeStoryWork(
            @PathVariable("project") final String project,
            @PathVariable("story") final String id,
            final HttpServletRequest request) {
        final String checked = storyId(project, id);
        final WorkRequests.Proposal body = WorkRequests.proposal(WorkRequests.read(request));
        return WorkAnswers.proposal(
                projects.work(name(project)).propose(checked, body.to(), body.issues()));
    }

    /**
     * Answers the validated arguments the window starts, leaving board state and revision alone.
     */
    @PostMapping("/projects/{project}/stories/{story}/work")
    public StoryWorkOrder orderStoryWork(
            @PathVariable("project") final String project,
            @PathVariable("story") final String id,
            final HttpServletRequest request) {
        final String checked = storyId(project, id);
        final JsonNode json = WorkRequests.read(request);
        final Projects.Given given = projects.given(name(project));
        final Board board = given.store().board();
        final Story story = found(board, checked);
        final String to = WorkRequests.target(json);
        if (!board.workflow().states().contains(to)) {
            throw WorkRefusal.invalidSettings();
        }
        final WorkRequests.Request body =
                WorkRequests.request(json, story.state(), to, board.work().roles());
        if (!project.equals(body.project()) || !checked.equals(body.story())) {
            throw WorkRefusal.invalidSettings();
        }
        try {
            final WorkRun.Order order =
                    given.work()
                            .order(
                                    checked,
                                    to,
                                    WorkRequests.decision(body),
                                    WorkRequests.start(body));
            LOG.info(
                    "Offered {} tasks for story {} of project {} toward {}",
                    order.tasks().size(),
                    LogText.of(checked),
                    LogText.of(name(project)),
                    LogText.of(to));
            return WorkAnswers.order(order);
        } finally {
            changes.saved(name(project));
        }
    }

    /** Records a report against its saved offer and answers still-valid next Start arguments. */
    @PostMapping("/projects/{project}/tasks/{task}/events")
    public TaskEventReply taskEvent(
            @PathVariable("project") final String project,
            @PathVariable("task") final String task,
            final HttpServletRequest request) {
        final String name = name(project);
        final WorkRun.Report report = WorkRequests.event(WorkRequests.read(request, 131072));
        WorkRun.checkedReport(task, report);
        try {
            final WorkRun.Answer answer = projects.work(name).report(task, report);
            LOG.info(
                    "Task {} of project {} reported {}{}",
                    LogText.of(task),
                    LogText.of(name),
                    report.event(),
                    report.ended() == null
                            ? ""
                            : report.ended().finished() ? ", finished" : ", not finished");
            // A task's event may follow a report of its own, so its reports are read soon.
            reading.soon(name);
            return new TaskEventReply(
                    answer.revision(),
                    WorkAnswers.knownWork(answer.board(), answer.work(), helds.in(name)),
                    WorkAnswers.starts(answer.tasks(), answer.work().places()));
        } catch (final UnsupportedOperationException unavailable) {
            throw notOffered(name);
        } finally {
            changes.saved(name);
            // Where an issue's work waits is read again after each event of the project's tasks.
            changes.taskReported(name);
        }
    }

    /**
     * Takes the result a stage's task wrote, or why it left none, once per offer: a sound result is
     * saved and moves its issues to the rule's done state, those a readiness check found not ready
     * back to the rule's from state.
     *
     * @param project the project's name
     * @param task the task's name
     * @param request the request, whose body is the offer and the result or why it is missing
     * @return the offer's outcome and its issues as they stand
     */
    @PostMapping("/projects/{project}/tasks/{task}/result")
    public StageResultReply handStageResult(
            @PathVariable("project") final String project,
            @PathVariable("task") final String task,
            final HttpServletRequest request) {
        final String name = name(project);
        final WorkRequests.ResultHandIn handIn = WorkRequests.stageResult(request);
        try {
            final WorkRun work = projects.work(name);
            final HandedResults.Answer answer = work.result(task, handIn.offer(), handIn.handIn());
            LOG.info(
                    "Task {} of project {} handed in its result: {}",
                    LogText.of(task),
                    LogText.of(name),
                    answer.outcome());
            final WorkRun.Snapshot snapshot = work.snapshot();
            final List<org.fuin.porelo.planner.app.answers.Issue> issues = new ArrayList<>();
            for (final String id : answer.issues()) {
                answer.board()
                        .issue(id)
                        .ifPresent(issue -> issues.add(issue(answer.board(), issue, snapshot)));
            }
            return new StageResultReply(
                    StageResultReply.OutcomeEnum.fromValue(answer.outcome()),
                    answer.board().revision().value(),
                    issues);
        } catch (final UnsupportedOperationException unavailable) {
            throw new Refusal(
                    "NotOffered",
                    HttpStatus.NOT_IMPLEMENTED,
                    "This planner does not save a stage's result.",
                    Map.of("project", name));
        } finally {
            changes.saved(name);
        }
    }

    /** Reads the current run, preserving null when no local record exists. */
    @GetMapping("/projects/{project}/stories/{story}/work")
    public StoryWorkReply getStoryWork(
            @PathVariable("project") final String project,
            @PathVariable("story") final String story) {
        final String checked = storyId(project, story);
        return projects.work(name(project))
                .view(
                        (board, snapshot) -> {
                            final Story found = found(board, checked);
                            return new StoryWorkReply(
                                    WorkAnswers.work(
                                            board,
                                            snapshot.runs().get(found.id()),
                                            helds.in(name(project))));
                        });
    }

    /** Cancels follow-ups while leaving active tasks for the window to stop and report. */
    @PostMapping("/projects/{project}/stories/{story}/work/stop")
    public StoryWorkReply stopStoryWork(
            @PathVariable("project") final String project,
            @PathVariable("story") final String story,
            final HttpServletRequest request) {
        final String checked = storyId(project, story);
        final String run = WorkRequests.stop(request);
        final Projects.Given given = projects.given(name(project));
        try {
            final WorkRun.Run stopped = given.work().stop(checked, run);
            LOG.info(
                    "Stopped the work on story {} of project {}",
                    LogText.of(checked),
                    LogText.of(name(project)));
            return new StoryWorkReply(
                    WorkAnswers.work(given.store().board(), stopped, helds.in(name(project))));
        } finally {
            changes.saved(name(project));
        }
    }

    /** Applies a choice to the exact stopped reading the window saw. */
    @PostMapping("/projects/{project}/issues/{issue}/reading")
    public ReadingReply chooseReading(
            @PathVariable("project") final String project,
            @PathVariable("issue") final String issue,
            final HttpServletRequest request) {
        final String checked = checked(project, () -> Ids.issue(issue), "issue");
        final WorkRequests.ReadingRequest body = WorkRequests.reading(WorkRequests.read(request));
        final String story = storyId(project, body.story());
        final String name = name(project);
        try {
            final WorkRun.Answer answer =
                    projects.work(name)
                            .choose(
                                    story,
                                    checked,
                                    body.round(),
                                    ReadingCycle.Choice.valueOf(body.choice()),
                                    body.comment(),
                                    body.seen(),
                                    body.settings());
            final WorkRun.Snapshot snapshot = new WorkRun.Snapshot(0, Map.of(story, answer.work()));
            return new ReadingReply(
                    issue(answer.board(), answer.board().issue(checked).orElseThrow(), snapshot),
                    WorkAnswers.knownWork(answer.board(), answer.work(), helds.in(name)),
                    answer.revision(),
                    WorkAnswers.starts(answer.tasks(), answer.work().places()));
        } catch (final UnsupportedOperationException unavailable) {
            throw notOffered(name);
        } finally {
            changes.saved(name);
        }
    }

    private static Refusal notOffered(final String project) {
        return new Refusal(
                "NotOffered",
                HttpStatus.NOT_IMPLEMENTED,
                "This store does not save work.",
                Map.of("project", project));
    }

    /**
     * Checks a project's name.
     *
     * @param project the name as given
     * @return the name
     * @throws Refusal {@code InvalidName} for a name the planner does not take
     */
    static String name(final String project) {
        try {
            return Ids.name(project);
        } catch (final IllegalArgumentException e) {
            throw Refusal.invalidName("The project " + e.getMessage(), Map.of());
        }
    }

    private static String storyId(final String project, final String id) {
        return checked(project, () -> Ids.story(id), "story");
    }

    private static Story found(final Board board, final String id) {
        return board.story(id).orElseThrow(() -> new StoreException.NoSuchStory(id));
    }

    // The project's name is checked first, so a refusal never names one the planner does not take.
    private static String checked(
            final String project, final Supplier<String> check, final String kind) {
        final String name = name(project);
        try {
            return check.get();
        } catch (final IllegalArgumentException e) {
            throw Refusal.invalidName("The " + kind + " id is invalid.", Map.of("project", name));
        }
    }

    private static String kind(
            final Workflow workflow, final WorkRules.Checked checked, final String state) {
        if (workflow.closed().contains(state)) {
            return "CLOSED";
        }
        return checked.rules().containsKey(state) ? "WORKING" : "WAITING";
    }

    private static org.fuin.porelo.planner.app.answers.WorkRule rule(
            final String state, final WorkRule rule) {
        return new org.fuin.porelo.planner.app.answers.WorkRule(
                state,
                rule.from(),
                rule.done(),
                rule.then(),
                rule.blocked(),
                org.fuin.porelo.planner.app.answers.WorkRule.PerEnum.fromValue(
                        rule.per().name().toLowerCase(Locale.ROOT)),
                rule.modes(),
                rule.order(),
                rule.models());
    }

    private static org.fuin.porelo.planner.app.answers.Story story(
            final TaskHelds.Counts held,
            final Board board,
            final Story story,
            final WorkRun.Snapshot snapshot,
            final OpenWork.Counter counter,
            final @Nullable String leastPriority) {
        return new org.fuin.porelo.planner.app.answers.Story(
                story.version().value(),
                story.id(),
                story.title(),
                story.state(),
                closedAt(story),
                story.priority(),
                leastPriority,
                story.size(),
                story.labels(),
                story.link(),
                issues(board, story, snapshot, counter.minutes()),
                WorkAnswers.work(board, snapshot.runs().get(story.id()), held),
                storyOpen(counter.story(story)),
                WorkAnswers.warnings(story.warnings(), leastPriority));
    }

    /** The day a story's test passed, as the time it closed as done, or null while it is not. */
    private static @Nullable String closedAt(final Story story) {
        final java.time.Instant at = story.closedAt();
        return at == null ? null : at.toString();
    }

    private static org.fuin.porelo.planner.app.answers.@Nullable OpenWork storyOpen(
            final @Nullable OpenWork open) {
        return open == null ? null : open(open);
    }

    private static org.fuin.porelo.planner.app.answers.OpenWork open(final OpenWork open) {
        return new org.fuin.porelo.planner.app.answers.OpenWork(
                open.states().stream().map(BoardController::count).toList(),
                open.blocked(),
                open.sizes().stream().map(BoardController::count).toList(),
                open.unsized(),
                open.left(),
                WorkAnswers.decimal(open.minutes()),
                open.unestimated(),
                open.review());
    }

    private static OpenCount count(final OpenWork.Count count) {
        return new OpenCount(count.name(), count.issues());
    }

    private static List<org.fuin.porelo.planner.app.answers.Issue> issues(
            final Board board,
            final Story story,
            final WorkRun.Snapshot snapshot,
            final Map<String, Double> minutes) {
        final List<org.fuin.porelo.planner.app.answers.Issue> issues = new ArrayList<>();
        for (final String id : story.issues()) {
            // An id on two issues shows each, warned, so neither is hidden.
            board.issues().stream()
                    .filter(issue -> issue.id().equals(id))
                    .forEach(
                            issue ->
                                    issues.add(WorkAnswers.issue(board, issue, snapshot, minutes)));
        }
        return issues;
    }

    private static org.fuin.porelo.planner.app.answers.Issue issue(
            final Board board, final Issue issue, final WorkRun.Snapshot snapshot) {
        return WorkAnswers.issue(board, issue, snapshot);
    }

    /** A store's words cut to the bound the description sets on a fault. */
    static String bounded(final String words) {
        final int most = 1000;
        return words.codePointCount(0, words.length()) <= most
                ? words
                : words.substring(0, words.offsetByCodePoints(0, most - 1)) + "…";
    }
}
