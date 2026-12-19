package org.fuin.porelo.planner.app;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.fuin.porelo.planner.app.answers.ChangedItem;
import org.fuin.porelo.planner.app.answers.CorrectionPreview;
import org.fuin.porelo.planner.app.answers.CorrectionSaved;
import org.fuin.porelo.planner.app.answers.IssueAdded;
import org.fuin.porelo.planner.app.answers.IssueList;
import org.fuin.porelo.planner.app.answers.IssueReply;
import org.fuin.porelo.planner.app.answers.ItemRefreshed;
import org.fuin.porelo.planner.app.answers.PrioritySaved;
import org.fuin.porelo.planner.app.answers.Refreshed;
import org.fuin.porelo.planner.app.answers.StoryList;
import org.fuin.porelo.planner.app.answers.StoryReply;
import org.fuin.porelo.planner.app.answers.Tracker;
import org.fuin.porelo.planner.app.answers.WorkerSaved;
import org.fuin.porelo.planner.core.AgentReads;
import org.fuin.porelo.planner.core.Corrections;
import org.fuin.porelo.planner.core.MoveIssues;
import org.fuin.porelo.planner.core.Moves;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Ids;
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

/**
 * Serves a project's board as {@code openapi/planner.yaml} describes it; each answer is read from
 * one board, so its parts and its revision agree.
 */
@RestController
public class BoardController {

    /** A preview's digest as the planner answers it. */
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");

    /** The most moves one batch may hold. */
    private static final int MOST_MOVES = 200;

    /** A warning's kind as a store names one. */
    private static final Pattern WARNING_KIND = Pattern.compile("[A-Z][A-Za-z]{0,63}");

    /** A state's name as a refusal may repeat it; anything else is never echoed. */
    static final Pattern STATE = Pattern.compile("[A-Za-z][A-Za-z0-9 _-]{0,63}");

    private static final Logger LOG = LoggerFactory.getLogger(BoardController.class);

    private final BoardService boardService;

    private final BoardItemReads reads;

    private PageReads pages = PageReads.plain();

    /** Uses the application's HTTP mapper for complete page measurements. */
    @Autowired
    void pageReads(final PageReads reads) {
        pages = reads;
    }

    /**
     * Makes the controller, its saves written by calling each project's store directly.
     *
     * @param projects the projects the planner plans
     * @param changes tells a followed project's windows of a save
     */
    public BoardController(final BoardProjects projects, final ChangesRegistry changes) {
        this(projects, changes, CommandQueues.DIRECT);
    }

    /**
     * Makes the controller.
     *
     * @param projects the projects the planner plans
     * @param changes tells a followed project's windows of a save
     * @param queues gives each project's saves the queue that writes their commands
     */
    public BoardController(
            final BoardProjects projects,
            final ChangesRegistry changes,
            final CommandQueues queues) {
        this(
                BoardService.of(projects, changes, queues, Problems.ITEMS, CallBudget.DEFAULT),
                new BoardItemReads(projects));
    }

    /**
     * Makes the controller.
     *
     * @param boardService the board's write use cases
     * @param reads the board's reads
     */
    @Autowired
    public BoardController(final BoardService boardService, final BoardItemReads reads) {
        this.boardService = boardService;
        this.reads = reads;
    }

    /**
     * A batch of moves as the window sends it.
     *
     * @param seen the versions the person saw, by item id: the preview's targets
     * @param moves the moves, in order
     * @param digest the digest of the batch's preview
     * @param confirm whether the person confirmed the preview's warnings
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
        return boardService.previewMoves(name, moves(name, body.moves()));
    }

    /**
     * The versions a write's body names, refused as a move's body is when they are none.
     *
     * @param item the item a refusal names, or empty
     * @param seen the body's member
     * @return the versions
     */
    private static Basis seen(final String item, final @Nullable Map<String, String> seen) {
        final Basis basis = TrackerRequests.seen(seen);
        if (basis == null) {
            throw notAllowed(
                    item, "", "The body names no versions seen by item id, or more than 2000.");
        }
        return basis;
    }

    /**
     * Takes a batch of moves into the project's queue, and only the batch whose preview the person
     * saw; the project's worker writes it later.
     *
     * @param project the project's name
     * @param body the batch
     * @return the save queued, and the issues it moves, as accepted
     */
    @PostMapping("/projects/{project}/moves")
    public ResponseEntity<org.fuin.porelo.planner.app.answers.SaveQueued> saveMoves(
            @PathVariable("project") final String project, @RequestBody final MovesBody body) {
        final String name = name(project);
        final MoveService.Batch batch = batch(name, body);
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(
                        boardService.saveMoves(
                                name,
                                batch.moves(),
                                batch.seen(),
                                batch.digest(),
                                batch.confirm()));
    }

    /** Checks a batch of moves as the window sends it to save. */
    static MoveService.Batch batch(final String name, final MovesBody body) {
        return new MoveService.Batch(
                moves(name, body.moves()),
                seen("", body.seen()),
                body.digest(),
                Boolean.TRUE.equals(body.confirm()));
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
            return boardService.previewLabels(name, labels);
        }
        return boardService.previewCorrection(
                name, asked(name, body.story(), body.issue(), body.warning(), body.choice()));
    }

    /**
     * Saves the correction of one warning whose preview the person confirmed, in its turn among the
     * project's saves, writing nothing for a stale, changed or repeated confirm; it writes no
     * state, so it stops no run.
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
            if (!seen(labels.repository(), body.seen()).items().isEmpty()) {
                throw notAllowed(labels.repository(), "", SEEN_NONE);
            }
            final String digest = body.digest();
            if (digest == null || !DIGEST.matcher(digest).matches()) {
                throw notAllowed(labels.repository(), "", "The body names no preview's digest.");
            }
            return boardService.saveLabels(name, labels, digest);
        }
        final Corrections.Asked asked =
                asked(name, body.story(), body.issue(), body.warning(), body.choice());
        final Basis basis = seen(asked.id(), body.seen());
        final String digest = body.digest();
        if (digest == null || !DIGEST.matcher(digest).matches()) {
            throw notAllowed(asked.id(), "", "The body names no preview's digest.");
        }
        return boardService.saveCorrection(name, asked, basis, digest);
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

    /**
     * Takes many issues' moves into the project's queue in one call: the batch is judged by the
     * rules at once, each move they refuse is answered with its refusal, and the rest is queued as
     * one save, which getSave reads.
     *
     * @param project the project's name
     * @param request the request, whose body is the moves
     * @return the save queued, if any, and what became of each move, as accepted
     */
    @PostMapping("/projects/{project}/states")
    public ResponseEntity<org.fuin.porelo.planner.app.answers.MovesQueued> moveIssues(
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
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(boardService.moveIssues(name, asks, AccessFilter.caller(request)));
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
        final TrackerRequests.IssueRequest body = TrackerRequests.issue(request);
        final BoardService.AddedIssue added =
                boardService.createIssue(name, body, AccessFilter.caller(request));
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(
                        new IssueAdded(
                                added.id(),
                                added.board().revision().value(),
                                added.versions(),
                                added.raised().isEmpty() ? null : added.raised()));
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
        final TrackerRequests.WorkerRequest body = TrackerRequests.worker(request, checked);
        final BoardService.Saved saved = boardService.setWorker(name, checked, body);
        return new WorkerSaved(saved.revision(), saved.versions());
    }

    /**
     * Sets a story's priority, saved as a move is saved.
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
        final TrackerRequests.PriorityRequest body = TrackerRequests.priority(request, checked);
        return boardService.setPriority(name, checked, body);
    }

    static List<Moves.Move> moves(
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
     * Answers the workflow and each state's kind.
     *
     * @param project the project's name
     * @return the workflow
     */
    @GetMapping("/projects/{project}/workflow")
    public org.fuin.porelo.planner.app.answers.Workflow workflow(
            @PathVariable("project") final String project) {
        return reads.workflow(name(project));
    }

    /**
     * Maps where a store keeps a project's stories and issues, as the window is told it.
     *
     * @param tracker the store's tracker
     * @return the answer
     */
    static Tracker tracker(final org.fuin.porelo.planner.store.Tracker tracker) {
        return BoardAnswers.tracker(tracker);
    }

    /**
     * Maps a board's workflow, with its states' kinds.
     *
     * @param board the board
     * @param reasons whether the board's store keeps a move's reason
     * @param tracker where the board's store keeps the stories and issues
     * @param freshness when the board's source confirmed it, and why its last look failed
     * @return the workflow's answer
     */
    static org.fuin.porelo.planner.app.answers.Workflow workflowOf(
            final Board board,
            final boolean reasons,
            final org.fuin.porelo.planner.store.Tracker tracker,
            final BoardAnswers.Freshness freshness) {
        return BoardAnswers.workflowOf(board, reasons, tracker, freshness);
    }

    /**
     * Maps the whole board, as an event of the changes stream carries it.
     *
     * @param board the board
     * @param reasons whether the board's store keeps a move's reason
     * @param tracker where the board's store keeps the stories and issues
     * @param freshness when the board's source confirmed it, and why its last look failed
     * @return the workflow's answer and every story in one
     */
    static org.fuin.porelo.planner.app.answers.Board boardOf(
            final Board board,
            final boolean reasons,
            final org.fuin.porelo.planner.store.Tracker tracker,
            final BoardAnswers.Freshness freshness) {
        return BoardAnswers.boardOf(
                board,
                reasons,
                tracker,
                freshness,
                List.of(),
                org.fuin.porelo.planner.core.MinutesLeft.of(board));
    }

    /**
     * Answers each target an ItemChanged refusal names as the board holds it now: the one issue,
     * story or unlisted issue of its id, or gone when the board holds no one item by it.
     *
     * @param store the project's store, whose board the items are read from
     * @param ids the targets named
     * @return each target, in the order named
     */
    static List<ChangedItem> changed(
            final org.fuin.porelo.planner.store.PlanningStore store, final List<String> ids) {
        return BoardViews.changed(store.board(), ids);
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
        final BoardItemReads.Stories read = reads.stories(name, filters);
        return pages.read(
                read.board(),
                name,
                "stories",
                filters,
                List.of(),
                request,
                read.stories(),
                page ->
                        new StoryList(
                                read.board().revision().value(),
                                page.items().stream().map(read.mapped()).toList(),
                                page.next()));
    }

    /**
     * Answers a release cut, refusing a missing or ambiguous date before reading the store.
     *
     * @param project the project's name
     * @param request the query holding exactly one after day
     * @return the currently completed stories after that UTC day
     */
    @GetMapping("/projects/{project}/stories/finished")
    public List<org.fuin.porelo.planner.app.answers.FinishedStory> finishedStories(
            @PathVariable("project") final String project, final HttpServletRequest request) {
        final String name = name(project);
        final String[] values = request.getParameterValues("after");
        if (values == null
                || values.length != 1
                || !values[0].matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
            throw invalidAfter(name);
        }
        final java.time.LocalDate after;
        try {
            after = java.time.LocalDate.parse(values[0]);
        } catch (final java.time.format.DateTimeParseException invalid) {
            throw invalidAfter(name);
        }
        return reads.finishedStories(name, after);
    }

    /** Names the repair without echoing the caller's untrusted date. */
    private static Refusal invalidAfter(final String project) {
        return new Refusal(
                "InvalidAfter",
                HttpStatus.BAD_REQUEST,
                "Exactly one valid after day as yyyy-mm-dd is required.",
                Map.of("project", project));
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
        return reads.story(name(project), checked);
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
        return reads.storyIssues(name(project), checked);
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
        final BoardItemReads.Issues read = reads.issues(name, filters);
        return pages.read(
                read.board(),
                name,
                "issues",
                filters,
                List.of(),
                request,
                read.issues(),
                page -> new IssueList(read.board().revision().value(), page.items(), page.next()));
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
        return reads.issue(name(project), checked);
    }

    /**
     * Fetches the project's repositories now.
     *
     * @param project the project's name
     * @return the revision after the fetch
     */
    @PostMapping("/projects/{project}/refresh")
    public Refreshed refresh(@PathVariable("project") final String project) {
        return new Refreshed(boardService.refresh(name(project)));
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
        boardService.refreshItem(name, checked);
        return reads.refreshed(name, checked);
    }

    /**
     * Checks a project's name.
     *
     * @param project the name as given
     * @return the name
     * @throws Refusal {@code InvalidName} for a name the planner does not take
     */
    static String name(final String project) {
        return ProjectName.checked(project);
    }

    static String storyId(final String project, final String id) {
        return checked(project, () -> Ids.story(id), "story");
    }

    // The project's name is checked first, so a refusal never names one the planner does not take.
    static String checked(final String project, final Supplier<String> check, final String kind) {
        final String name = name(project);
        try {
            return check.get();
        } catch (final IllegalArgumentException e) {
            throw Refusal.invalidName("The " + kind + " id is invalid.", Map.of("project", name));
        }
    }

    /** A store's words cut to the bound the description sets on a fault. */
    static String bounded(final String words) {
        final int most = 1000;
        return words.codePointCount(0, words.length()) <= most
                ? words
                : words.substring(0, words.offsetByCodePoints(0, most - 1)) + "…";
    }
}
