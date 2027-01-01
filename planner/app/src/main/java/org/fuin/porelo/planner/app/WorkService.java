package org.fuin.porelo.planner.app;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.fuin.porelo.contracts.planner.AssistantStarted;
import org.fuin.porelo.contracts.planner.MovesOverWork;
import org.fuin.porelo.contracts.planner.PlanStock;
import org.fuin.porelo.contracts.planner.ProjectWorkReply;
import org.fuin.porelo.contracts.planner.ProjectWorkTask;
import org.fuin.porelo.contracts.planner.ReadingReply;
import org.fuin.porelo.contracts.planner.RunAtWork;
import org.fuin.porelo.contracts.planner.StartedTask;
import org.fuin.porelo.contracts.planner.StoryWorkOrder;
import org.fuin.porelo.contracts.planner.StoryWorkProposal;
import org.fuin.porelo.contracts.planner.StoryWorkProposalRequest;
import org.fuin.porelo.contracts.planner.StoryWorkReply;
import org.fuin.porelo.contracts.planner.TaskEventReply;
import org.fuin.porelo.planner.analysis.Open;
import org.fuin.porelo.planner.core.BoardAssistant;
import org.fuin.porelo.planner.core.BoardAssistants;
import org.fuin.porelo.planner.core.HandedResults;
import org.fuin.porelo.planner.core.MinutesLeft;
import org.fuin.porelo.planner.core.Moves;
import org.fuin.porelo.planner.core.PreAnalysis;
import org.fuin.porelo.planner.core.ReadingCycle;
import org.fuin.porelo.planner.core.ResultTaking;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.RunOverMoves;
import org.fuin.porelo.planner.core.RunStops;
import org.fuin.porelo.planner.core.ShownRun;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.WorkOrder;
import org.fuin.porelo.planner.core.WorkProposal;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.deputy.DeputyKeys;
import org.fuin.porelo.planner.core.porelo.KeyStocks;
import org.fuin.porelo.planner.core.porelo.ReleaseRepositories;
import org.fuin.porelo.planner.core.porelo.RepositoryKeys;
import org.fuin.porelo.planner.core.porelo.StartResult;
import org.fuin.porelo.planner.core.porelo.StockEnds;
import org.fuin.porelo.planner.core.porelo.StockPurposes;
import org.fuin.porelo.planner.core.porelo.ToolReleases;
import org.fuin.porelo.planner.core.work.Answer;
import org.fuin.porelo.planner.core.work.BoardStart;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Order;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.RunKeys;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.Start;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.LogText;
import org.fuin.porelo.planner.store.PlanStore;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Story;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/** Runs the work use cases and reads board answers from their run snapshots without HTTP. */
@Service
public class WorkService {
    private static final Logger LOG = LoggerFactory.getLogger(WorkService.class);
    private final WorkProjects projects;
    private final ChangesRegistry changes;
    private final TaskHelds helds;
    private final RunStops stops;
    private final KeyStocks stocks;
    private final StockEnds ends;
    private volatile OfferHandover handover = OfferHandover.NONE;

    /** The assistants' offers recorded and not handed to Porelo yet, while their stories move. */
    private final java.util.Set<String> entering =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** The agents of this machine that take no model, as Porelo lists them. */
    private volatile java.util.function.Supplier<java.util.Set<String>> noModel = java.util.Set::of;

    /** The standing tasks a proposed start goes on in. */
    private volatile ReworkTasks reworkTasks = ReworkTasks.NONE;

    private volatile java.util.function.Consumer<String> owing = project -> {};

    /** Why each offer whose result waits waits, so a line is logged when it changes. */
    private final Map<String, String> waitingResults =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Makes the use cases over the supplied projects and announcements. */
    public WorkService(final WorkProjects projects, final ChangesRegistry changes) {
        this(projects, changes, new TaskHelds());
    }

    /** Makes the use cases with held task counts, stopping no task. */
    public WorkService(
            final WorkProjects projects, final ChangesRegistry changes, final TaskHelds helds) {
        this(projects, changes, helds, RunStops.unavailable());
    }

    /** Makes the use cases with the stop of the tasks a run started. */
    public WorkService(
            final WorkProjects projects,
            final ChangesRegistry changes,
            final TaskHelds helds,
            final RunStops stops) {
        this(projects, changes, helds, stops, KeyStocks.unavailable());
    }

    /** Makes the use cases with the key stocks the person certified ahead, read for each run. */
    @Autowired
    public WorkService(
            final WorkProjects projects,
            final ChangesRegistry changes,
            final TaskHelds helds,
            final RunStops stops,
            final KeyStocks stocks) {
        this.stocks = stocks;
        this.ends =
                new StockEnds(
                        stocks,
                        (project, purpose, reason) ->
                                LOG.warn(
                                        "The key stock {} of {} could not be ended and is tried again: {}",
                                        LogText.of(purpose),
                                        LogText.of(project),
                                        LogText.of(reason)));
        this.projects = projects;
        this.changes = changes;
        this.helds = helds;
        this.stops = stops;
    }

    /** The project's analyses that are neither accepted nor ended, none until they are given. */
    private volatile java.util.function.Function<String, List<Open>> analyses = none -> List.of();

    /**
     * Gives the analyses, each of which asks the person as one item.
     *
     * @param open answers the open analyses of a project by its name
     */
    void analyses(final java.util.function.Function<String, List<Open>> open) {
        this.analyses = open;
    }

    /**
     * Tells who asks Porelo again for a stop it did not answer.
     *
     * @param follow takes the project's name
     */
    void owingStops(final java.util.function.Consumer<String> follow) {
        this.owing = follow;
    }

    /**
     * Gives the planner's own start the offers of each order and assistant.
     *
     * @param starter hands the offers on and tells what became of their starts
     */
    void handingOver(final OfferHandover starter) {
        this.handover = starter;
        changes.preAnalyses(this::preAnalyses);
    }

    /** As {@link #preAnalyses}, by story. */
    Map<String, PreAnalysisStart> preAnalysisStarts(
            final String project, final org.fuin.porelo.planner.store.Board board) {
        return byStory(preAnalyses(project, board));
    }

    private static Map<String, PreAnalysisStart> byStory(final List<PreAnalysisStart> starts) {
        return starts.stream()
                .collect(
                        java.util.stream.Collectors.toUnmodifiableMap(
                                PreAnalysisStart::story, each -> each));
    }

    /**
     * What became of the start of each pre-analysis that stands on a board, told by the newest
     * start the record keeps for its story; a story the record names no start for carries none.
     *
     * @param project the project's checked name
     * @param board the board
     * @return the starts, in the board's order
     */
    List<PreAnalysisStart> preAnalyses(
            final String project, final org.fuin.porelo.planner.store.Board board) {
        if (board.workflow().preAnalysis() == null) {
            return List.of();
        }
        final Map<String, String> offers;
        try {
            offers =
                    BoardAssistants.ofStories(
                            projects.openWork(project).snapshot().boardAssistants());
        } catch (final WorkRefusal unread) {
            // The board never waits for its work; it is told again once that is open.
            return List.of();
        }
        final List<PreAnalysisStart> starts = new java.util.ArrayList<>();
        for (final Story story : board.stories()) {
            if (PreAnalysis.under(board, story)) {
                final String offer = offers.get(story.id());
                starts.add(
                        new PreAnalysisStart(
                                story.id(),
                                offer == null
                                        ? null
                                        : WorkAnswers.startedTask(
                                                offer, assistantStart(project, offer))));
            }
        }
        return starts;
    }

    /**
     * Gives the proposal the agents of this machine that take no model.
     *
     * @param agents names them, none where Porelo cannot say
     */
    void takingNoModel(final java.util.function.Supplier<java.util.Set<String>> agents) {
        this.noModel = agents;
    }

    /**
     * Gives the proposal the standing tasks its work goes on in.
     *
     * @param tasks names them
     */
    void goingOnIn(final ReworkTasks tasks) {
        this.reworkTasks = tasks;
    }

    /** A checked start body whose repository role names still need the project's definitions. */
    public record StartBody(
            PlanRequests.Request request, @Nullable List<RepositoryChoice> repositories) {
        /** Copies the checked repository choices so they stay as they were checked. */
        public StartBody {
            repositories = repositories == null ? null : List.copyOf(repositories);
        }
    }

    /** A repository's checked choices with only the name supplied for its main's role. */
    public record RepositoryChoice(
            String repository,
            List<String> issues,
            String name,
            String role,
            String agent,
            String model,
            String brief,
            @Nullable String effort) {
        /** Copies the choices so they remain stable while the start is checked. */
        public RepositoryChoice {
            issues = List.copyOf(issues);
        }

        /** Resolves the role from the board, never from role rights supplied by a caller. */
        WorkProposal.Repository resolve(final Map<String, Role> roles) {
            final Role defined = roles.get(role);
            if (defined == null) {
                throw WorkRefusal.invalidSettings();
            }
            return new WorkProposal.Repository(
                    repository,
                    issues,
                    new WorkProposal.Main(name, defined, agent, model, brief, effort, ""));
        }
    }

    /**
     * Makes the orders of a released plan that a stop cut off and a missing function kept unmade,
     * once Porelo offers all they need, and announces the board they changed.
     *
     * @param project the project's name
     * @return whether such orders still wait
     */
    boolean ordersLeft(final String project) {
        final org.fuin.porelo.planner.core.PlanReleases releases =
                projects.work(project).releases();
        final List<org.fuin.porelo.planner.core.PlanReleases.Ordered> made =
                releases.resumeLeft(project);
        if (!made.isEmpty()) {
            Projects.resumed(project, made);
            changes.saved(project);
        }
        if (made.stream().anyMatch(order -> order.order() != null)) {
            changes.keepRunning(project);
        }
        return releases.ordersWait();
    }

    /** Writes one issue's Findings section for a start, as a text edit of the person's own. */
    @FunctionalInterface
    public interface FindingsWrite {

        /** Writes no findings: a start that needs them is refused as not offered. */
        FindingsWrite NONE =
                (given, project, issue, seen, edit) -> {
                    throw WorkRefusal.notOffered(project, "This planner writes no findings.");
                };

        /**
         * Writes the edit.
         *
         * @param given the project's entry, taken once by the caller
         * @param project the project's checked name
         * @param issue the issue's id
         * @param seen the versions the person saw
         * @return the versions after the write, the issue's and its story's among them
         */
        BoardService.Saved write(
                WorkProjects.Given given,
                String project,
                String issue,
                Basis seen,
                org.fuin.porelo.planner.store.TextEdit edit);
    }

    /**
     * Offers tasks after checking the board's target and resolving the main roles; the run's record
     * takes the project's lock itself, so the board read before it decides nothing. The person's
     * findings of a rework from outside its reading are written first, as each such issue's
     * Findings section, one write per issue, so the person's words stand on the issue whatever
     * becomes of the task.
     *
     * @param project the project's name
     * @param story the story's checked id
     * @param body the start's body
     * @param findings writes one issue's Findings section
     * @return the offers and what became of each start
     */
    public StoryWorkOrder orderStoryWork(
            final String project,
            final String story,
            final Supplier<StartBody> body,
            final FindingsWrite findings) {
        final WorkProjects.Given given = projects.given(project);
        final Board board = given.store().board();
        BoardViews.found(board, story);
        final StartBody start = body.get();
        final PlanRequests.Request request = start.request();
        if (!board.workflow().states().contains(request.to())) {
            throw WorkRefusal.invalidSettings();
        }
        named(request.analysis());
        final WorkOrder.Decision parsed = PlanRequests.decision(request);
        final List<RepositoryChoice> repositories = start.repositories();
        final Map<String, Role> roles = given.work().rules().current().roles();
        final WorkOrder.Decision chosen =
                new WorkOrder.Decision(
                        parsed.mode(),
                        given.store().followed(parsed.seen()),
                        repositories == null
                                ? null
                                : repositories.stream()
                                        .map(repository -> repository.resolve(roles))
                                        .toList(),
                        parsed.comment(),
                        parsed.readingRounds(),
                        parsed.issueReadingRounds(),
                        parsed.issues(),
                        parsed.findings(),
                        parsed.analysis());
        final Start begun = PlanRequests.start(request);
        // Before the findings, so a machine that cannot carry the work writes nothing of it.
        given.work().requireFunctions(project, story, begun, request.to());
        projects.tools().order(project, given.work().rules().current(), request.to());
        if (request.findings() != null) {
            // The findings are written to the tracker before the order: a start the installation
            // would refuse writes none of them first.
            final org.fuin.porelo.planner.core.porelo.Installation.Fact installation =
                    projects.installation();
            if (installation.kind()
                    == org.fuin.porelo.planner.core.porelo.Installation.Kind.UNREADABLE) {
                throw org.fuin.porelo.planner.core.WorkRefusal.installationUnreadable(
                        java.util.Objects.requireNonNull(installation.reason()));
            }
        }
        final WorkOrder.Decision decision =
                request.findings() == null
                        ? chosen
                        : new WorkOrder.Decision(
                                chosen.mode(),
                                findingsWritten(
                                        given,
                                        project,
                                        story,
                                        request.to(),
                                        chosen,
                                        begun,
                                        findings),
                                chosen.repositories(),
                                chosen.comment(),
                                chosen.readingRounds(),
                                chosen.issueReadingRounds(),
                                chosen.issues(),
                                chosen.findings(),
                                chosen.analysis());
        final Order order;
        try {
            order = given.work().order(story, request.to(), decision, begun);
        } finally {
            // The windows see the run at once, not after the wait for the first pass.
            changes.saved(project, given.board());
        }
        // The run goes on with no window, so its project stays read and polled.
        changes.keepRunning(project);
        LOG.info(
                "Offered {} tasks for story {} of project {} toward {}",
                order.tasks().size(),
                LogText.of(story),
                LogText.of(project),
                LogText.of(request.to()));
        final OfferHandover starter = handover;
        final Map<String, StartResult> started = starter.order(project, order.tasks());
        return WorkAnswers.order(
                story, order, started, starter.placed(project), RepositoryKeys.of(board));
    }

    /** Refuses an analysis's agent chosen without a model whose program takes one. */
    private void named(final org.fuin.porelo.planner.core.@Nullable AnalysisChoices choices) {
        if (choices == null) {
            return;
        }
        final List<org.fuin.porelo.planner.core.AnalysisChoices.Agent> unnamed =
                choices.agents().stream().filter(agent -> agent.model().isEmpty()).toList();
        if (unnamed.isEmpty()) {
            return;
        }
        final java.util.Set<String> none = noModel.get();
        for (final org.fuin.porelo.planner.core.AnalysisChoices.Agent agent : unnamed) {
            if (!none.contains(agent.agent())) {
                throw WorkRefusal.invalidSettings(
                        "The agent "
                                + agent.name()
                                + " of the analysis is chosen without a model.");
            }
        }
    }

    /**
     * Writes the person's findings as the Findings section of each issue the order would rework
     * from outside its reading, after core judged on the board as it stands that the order takes
     * them, its chosen repositories among them; the order judges them again under the record's
     * lock. Findings written stay on their issues when that order is then refused.
     *
     * @return the versions seen, with those each write answered
     */
    private static Basis findingsWritten(
            final WorkProjects.Given given,
            final String project,
            final String story,
            final String to,
            final WorkOrder.Decision decision,
            final Start start,
            final FindingsWrite write) {
        final String section =
                WorkOrder.findingsSection(java.util.Objects.requireNonNull(decision.findings()));
        Basis seen = decision.seen();
        for (final String issue : given.work().reworkedFromOutside(story, to, decision, start)) {
            final BoardService.Saved saved =
                    write.write(
                            given,
                            project,
                            issue,
                            seen,
                            new org.fuin.porelo.planner.store.TextEdit(
                                    org.fuin.porelo.planner.store.TextEdit.Kind.ISSUE,
                                    null,
                                    Map.of(
                                            org.fuin.porelo.planner.store.TextEdit.Part.FINDINGS,
                                            section),
                                    java.util.Set.of()));
            for (final Map.Entry<String, String> version : saved.versions().entrySet()) {
                seen =
                        seen.with(
                                version.getKey(),
                                new org.fuin.porelo.planner.store.Version(version.getValue()));
            }
        }
        return seen;
    }

    /** What an answer of the project says of its work beside its board, as both stand now. */
    private WorkViews.Beside beside(final String project) {
        return beside(project, projects.work(project));
    }

    private WorkViews.Beside beside(final String project, final WorkRun work) {
        return WorkViews.Beside.of(helds.in(project), work);
    }

    /**
     * Answers the project's sound work rules and what could not be read of them, judged on the
     * workflow of the board.
     */
    public org.fuin.porelo.contracts.planner.WorkRules workRules(final String project) {
        final WorkProjects.Given given = projects.given(project);
        return WorkViews.workRules(
                given.store().board().workflow(), given.work().rules().current());
    }

    /**
     * Reads what the project's file lacks for the person's assistant, by Porelo's own answer.
     *
     * @param project the project's checked name
     * @return the lines, none when Porelo releases every tool
     * @throws Refusal {@code ViewUnavailable} when Porelo or the file cannot say it, never an empty
     *     answer
     */
    public List<String> assistantLines(final String project) {
        final BoardProjects.Given given = projects.given(project).board();
        return switch (projects.tools().assistant(project)) {
            case ToolReleases.Answer.Released released -> List.of();
            case ToolReleases.Answer.NotJudged(String reason) -> throw assistantUnavailable(reason);
            case ToolReleases.Answer.NotReleased(String server, String entry) -> {
                final List<String> lines = lacking(given);
                if (lines.isEmpty()) {
                    // Porelo starts by the organization's file where it has one, whose text it
                    // does not give, so the lines cannot be told. A reason is cut at 200
                    // characters.
                    throw assistantUnavailable(
                            "Porelo's project.yml does not "
                                    + (entry == null
                                            ? "list " + server + " under signed"
                                            : "release " + entry + " of " + server)
                                    + ", but the one in its own repository does. Check the"
                                    + " organization's file, if there is one, and that Porelo took"
                                    + " its last change");
                }
                yield lines;
            }
        };
    }

    /**
     * What became of the newest assistant the planner started for the project, so a window opened
     * anew finds a start that still goes on by its key.
     *
     * @param project the project's checked name
     * @return its start, or null where the project's record names no assistant
     */
    public @Nullable StartedTask lastAssistant(final String project) {
        return projects.work(project).snapshot().boardAssistants().entrySet().stream()
                .max(Map.Entry.comparingByValue(java.util.Comparator.comparing(BoardStart::at)))
                .map(Map.Entry::getKey)
                .map(offer -> WorkAnswers.startedTask(offer, assistantStart(project, offer)))
                .orElse(null);
    }

    /**
     * The words the project's work rules give a pre-analysis.
     *
     * @param project the project
     * @return the words, {@code {story}} in them standing for the story's id, or null for none
     */
    public @Nullable String preAnalysisWords(final String project) {
        return projects.work(project).rules().current().preAnalysisWords();
    }

    private static List<String> lacking(final BoardProjects.Given given) {
        try {
            return given.projectFile().lines(BoardAssistant.SERVICE, BoardAssistant.OPERATIONS);
        } catch (final IllegalArgumentException
                | IllegalStateException
                | org.fuin.porelo.planner.store.StoreException unread) {
            throw assistantUnavailable(
                    "The project's file cannot be read: " + LogText.of(unread.getMessage()));
        }
    }

    private static Refusal assistantUnavailable(final String reason) {
        final String words =
                reason.endsWith(".") ? reason.substring(0, reason.length() - 1) : reason;
        return Refusal.query(
                org.fuin.porelo.planner.core.query.QueryRefusal.viewUnavailable(
                        "assistant", words));
    }

    /**
     * Records the offer of the person's assistant and starts it, without saving or announcing a
     * board; the person's words are judged as a text written to the board, and the project's file
     * as Porelo reads it, before anything is recorded.
     *
     * @param project the project's checked name
     * @param words the person's first words
     * @param confirm whether the caller confirmed the lines that name who asked for them
     * @param agent the agent the person chose, or null for the rules' first
     * @param model the model the person chose, or null for the rules' first
     * @param pre the story whose pre-analysis it is for, or null for none: the story is moved there
     *     before anything is recorded, and back when the start is refused on the call
     * @return the one task and what became of its start
     */
    public AssistantStarted startAssistant(
            final String project,
            final String words,
            final boolean confirm,
            final @Nullable String agent,
            final @Nullable String model,
            final @Nullable ForStory pre) {
        final WorkProjects.Given given = projects.given(project);
        if (pre != null) {
            pre.moves().judge(project, given.board(), pre.story(), pre.seen());
        }
        final BoardAssistant assistant =
                BoardAssistant.offer(
                        given.store().board(),
                        given.work().rules().current(),
                        words,
                        agent,
                        model,
                        pre == null ? null : pre.story());
        BoardTextChecks.judge(BoardTextChecks.assistant(words), confirm);
        final List<String> lines = assistantLines(project);
        if (!lines.isEmpty()) {
            throw WorkRefusal.projectFileLacks(lines);
        }
        final String offer = java.util.UUID.randomUUID().toString();
        if (pre == null) {
            try {
                given.work().boardAssistant(offer, null);
            } catch (final UnsupportedOperationException unavailable) {
                throw WorkRefusal.notOffered(project, "This store does not save work.");
            }
            return started(offer, assistant, handed(project, offer, assistant));
        }
        entering.add(offer);
        try {
            final String from =
                    pre.moves()
                            .enter(
                                    project,
                                    given.board(),
                                    given.work(),
                                    offer,
                                    pre.story(),
                                    pre.seen());
            final StartResult result = handed(project, offer, assistant);
            // Only a refusal says that no assistant comes; any other end may still bring one.
            final @Nullable String stays =
                    result instanceof StartResult.Refused
                            ? pre.moves()
                                    .leave(
                                            project,
                                            given.board(),
                                            given.work(),
                                            offer,
                                            pre.story(),
                                            from)
                            : null;
            return started(
                    offer,
                    assistant,
                    result instanceof StartResult.Refused refused && stays != null
                            ? staying(given, refused, stays)
                            : result);
        } finally {
            entering.remove(offer);
            pre.moves().told(project, given.board());
        }
    }

    /** Porelo's refusal, with the planner's words that the story could not be moved back. */
    private static StartResult.Refused staying(
            final WorkProjects.Given given, final StartResult.Refused refused, final String why) {
        final String stands =
                " The story still stands in "
                        + given.store().board().workflow().preAnalysis()
                        + ": "
                        + why;
        final String words = refused.refusal().detail();
        final int most =
                Math.max(
                        0,
                        org.fuin.porelo.planner.core.work.StartRefusal.MOST_DETAIL
                                - stands.length());
        return new StartResult.Refused(
                new org.fuin.porelo.planner.core.work.StartRefusal(
                        refused.refusal().name(),
                        refused.refusal().parameters(),
                        (words.length() > most ? words.substring(0, most) : words) + stands));
    }

    /**
     * The story a started assistant is for.
     *
     * @param story the story's checked id
     * @param seen the versions the person saw
     * @param moves moves it into the pre-analysis and back
     */
    public record ForStory(
            String story, org.fuin.porelo.planner.store.Basis seen, PreAnalysisMoves moves) {}

    /** Hands an assistant's recorded offer to Porelo. */
    private StartResult handed(
            final String project, final String offer, final BoardAssistant assistant) {
        return handover.assistant(
                project, new org.fuin.porelo.planner.core.work.Offered(offer, assistant.task()));
    }

    private static AssistantStarted started(
            final String offer, final BoardAssistant assistant, final StartResult result) {
        return new AssistantStarted(
                WorkAnswers.assistant(offer, assistant), WorkAnswers.startedTask(offer, result));
    }

    /** What became of an assistant's start; one whose story is still being moved only starts. */
    StartResult assistantStart(final String project, final String offer) {
        return entering.contains(offer)
                ? new StartResult.Starting()
                : handover.assistantStart(project, offer);
    }

    /** Whether the call that moves an assistant's story and starts it is still under way. */
    boolean entering(final String offer) {
        return entering.contains(offer);
    }

    /** Whether this planner was told that an assistant does not start, never only found no task. */
    boolean assistantRefused(final String project, final String offer) {
        return handover.assistantRefused(project, offer);
    }

    /** Proposes work without recording or starting it. */
    public StoryWorkProposal proposeStoryWork(
            final String project, final String checked, final StoryWorkProposalRequest body) {
        final WorkRun.Proposed proposed =
                projects.work(project).proposed(checked, body.to(), body.issues());
        return WorkAnswers.proposal(
                proposed,
                // Asked once the proposal stands, so Porelo is never waited for under the record's
                // lock.
                proposed.analysis() == null
                        ? reworkTasks.of(project, checked, proposed.proposal())
                        : Map.of(),
                noModel.get(),
                RepositoryKeys.of(projects.store(project).board()));
    }

    /** Records a task event and announces its board and report. */
    public TaskEventReply taskEvent(final String project, final String task, final Report report) {
        final Answer answer = reported(project, task, report);
        return new TaskEventReply(
                answer.revision(),
                WorkAnswers.knownWork(answer.board(), answer.work(), beside(project)),
                WorkAnswers.starts(
                        answer.tasks(),
                        answer.work().places(),
                        projects.work(project).snapshot().builds(),
                        RepositoryKeys.of(answer.board())));
    }

    /**
     * Takes the landing of all the work a finished task had left unpushed.
     *
     * @param project the project's name
     * @param task the task's name
     * @param landing the landing
     */
    void landedAfterAll(final String project, final String task, final Report landing) {
        try {
            projects.work(project).landedAfterAll(task, landing);
            LOG.info(
                    "All work task {} of project {} had left unpushed landed",
                    LogText.of(task),
                    LogText.of(project));
        } finally {
            changes.saved(project);
            projects.taskReported(project);
        }
    }

    /** As {@link #taskEvent}, answering the run as the write of the event left it. */
    Answer reported(final String project, final String task, final Report report) {
        try {
            final Answer answer = projects.work(project).report(task, report);
            LOG.info(
                    "Task {} of project {} reported {}{}",
                    LogText.of(task),
                    LogText.of(project),
                    report.event(),
                    report.ended() == null
                            ? ""
                            : report.ended().finished() ? ", finished" : ", not finished");
            return answer;
        } catch (final UnsupportedOperationException unavailable) {
            throw WorkRefusal.notOffered(project, "This store does not save work.");
        } finally {
            changes.saved(project);
            // Where an issue's work waits is read again after each event of the project's tasks.
            projects.taskReported(project);
        }
    }

    /**
     * Takes the result a stage's task handed back for its offer, once per offer, on the path any
     * result takes: judged against the board under the record's lock, saved through the store, its
     * outcome recorded. A result needing a person's confirmation is never confirmed here.
     *
     * @param project the project's name
     * @param task the task's name
     * @param offer the offer
     * @param handIn the result or why it is missing
     * @return whether the offer has its outcome, or its texts are refused, or it is asked again
     */
    public ResultTaking.Taken takeStageResult(
            final String project,
            final String task,
            final String offer,
            final HandedResults.HandIn handIn) {
        boolean recorded = false;
        try {
            final WorkRun work = projects.given(project).work();
            // A readiness check's result writes no text a person could have changed.
            final HandedResults.Answer answer = work.result(task, offer, handIn);
            LOG.info(
                    "Task {} of project {} handed in its result: {}",
                    LogText.of(task),
                    LogText.of(project),
                    answer.outcome());
            recorded = true;
            return ResultTaking.Taken.TAKEN;
        } catch (final WorkRefusal refused) {
            // A result refused for its faults is recorded as the offer's outcome, and an offer that
            // is unknown, void or no longer at work has none to take; a refusal of the moment, such
            // as another save of the story in flight, leaves the offer awaiting and is asked again.
            if (awaitsResult(project, offer)
                    || refused.name().equals("WorkRunning")
                    || refused.name().equals("SavesUnavailable")
                    || refused.name().equals("WorkRecordUnavailable")) {
                return unavailable(task, offer, refused.name());
            }
            LOG.warn(
                    "The result of task {} of project {} was refused: {}",
                    LogText.of(task),
                    LogText.of(project),
                    refused.name());
            recorded = true;
            return ResultTaking.Taken.TAKEN;
        } catch (final Refusal texts) {
            return ResultTaking.Taken.TEXTS_REFUSED;
        } catch (final RuntimeException other) {
            return unavailable(task, offer, String.valueOf(other.getMessage()));
        } finally {
            if (recorded) {
                waitingResults.remove(offer);
                changes.saved(project);
            }
        }
    }

    /**
     * Records that an offer found no certified key for one polling period, or none released for it,
     * so its issues ask the person.
     *
     * @param project the project's name
     * @param offer the offer's id
     * @param on what it waits for: no key left, or none released for it
     */
    void asksForKey(final String project, final String offer, final StartResult.WaitsOn on) {
        final String reason =
                switch (on) {
                    case NO_CERTIFIED_KEY -> WorkRun.NO_CERTIFIED_KEY;
                    case NOT_RELEASED -> WorkRun.NOT_RELEASED;
                    default -> throw new IllegalArgumentException("No wait for a key: " + on);
                };
        final WorkRun work = projects.work(project);
        for (final Run run : work.snapshot().runs().values()) {
            for (final Offer each : run.offers()) {
                if (each.id().equals(offer)) {
                    if (work.keyMissing(RunKeys.of(run), offer, reason) != null) {
                        changes.saved(project);
                    }
                    return;
                }
            }
        }
    }

    /**
     * Keeps on an ended offer why its work never lands, once.
     *
     * @param project the project's name
     * @param offer the offer's id
     * @param why the reason
     * @return whether the reason was written now; false where it stood already or a save of the run
     *     is in flight
     */
    boolean neverLands(final String project, final String offer, final String why) {
        final WorkRun work = projects.work(project);
        for (final Run run : work.snapshot().runs().values()) {
            for (final Offer each : run.offers()) {
                if (each.id().equals(offer)) {
                    if (work.neverLands(RunKeys.of(run), offer, why) != null) {
                        changes.saved(project);
                        return true;
                    }
                    return false;
                }
            }
        }
        return false;
    }

    /** One log line each time the reason an offer's result waits changes, not each try. */
    private ResultTaking.Taken unavailable(
            final String task, final String offer, final String why) {
        if (!why.equals(waitingResults.put(offer, why))) {
            LOG.warn(
                    "The result of task {} could not be taken now, and is asked again: {}",
                    LogText.of(task),
                    LogText.of(why));
        }
        return ResultTaking.Taken.UNAVAILABLE;
    }

    /**
     * Whether the offer's task hands back a result whose outcome is not recorded yet.
     *
     * @param project the project's name
     * @param offer the offer
     * @return true while its end must wait for the result
     */
    public boolean resultAwaited(final String project, final String offer) {
        return awaitsResult(project, offer);
    }

    private boolean awaitsResult(final String project, final String offer) {
        final Snapshot snapshot = projects.work(project).snapshot();
        for (final Run run : snapshot.runs().values()) {
            for (final Offer each : run.offers()) {
                if (each.id().equals(offer)) {
                    return WorkRun.awaitsResult(snapshot, each);
                }
            }
        }
        return false;
    }

    /**
     * The placements of the running plan each run names, which name the groups of each story's
     * work; none of a run whose plan does not run or that belongs to no plan. A plan that cannot be
     * read names no groups, and says so in the log unless its opening told it.
     */
    private List<org.fuin.porelo.planner.core.plan.Placement> placements(
            final String project, final Snapshot snapshot) {
        return placements(project, projects.work(project), snapshot);
    }

    private List<org.fuin.porelo.planner.core.plan.Placement> placements(
            final String project, final WorkRun work, final Snapshot snapshot) {
        final java.util.Set<String> named = new java.util.TreeSet<>();
        snapshot.runs()
                .values()
                .forEach(
                        run -> {
                            final @Nullable String plan = run.plan();
                            if (plan != null) {
                                named.add(plan);
                            }
                        });
        final List<org.fuin.porelo.planner.core.plan.Placement> placed = new ArrayList<>();
        for (final String id : named) {
            final org.fuin.porelo.planner.core.@Nullable Plans plans = work.plans(id);
            if (plans == null) {
                return List.of();
            }
            try {
                final org.fuin.porelo.planner.core.plan.@Nullable Plan plan = plans.plan();
                if (plan != null && plan.running()) {
                    placed.addAll(plan.placements());
                }
            } catch (final UnsupportedOperationException none) {
                return List.of();
            } catch (final RuntimeException unreadable) {
                // The story's work never fails on its plan; only its groups are missing.
                if (PlanStore.Unavailable.toldAtOpening(unreadable)) {
                    continue;
                }
                LOG.warn(
                        "The plan {} of project {} was not read for its groups: {}",
                        LogText.of(id),
                        LogText.of(project),
                        LogText.of(String.valueOf(unreadable)));
            }
        }
        return placed;
    }

    /** Reads the current run, or null when no local record exists. */
    public StoryWorkReply getStoryWork(final String project, final String checked) {
        return projects.work(project)
                .view(
                        checked,
                        (board, snapshot) -> {
                            final Story found = BoardViews.found(board, checked);
                            final @Nullable Run run =
                                    snapshot.runs().get(RunKeys.shown(snapshot, found.id(), null));
                            return new StoryWorkReply(
                                    WorkAnswers.grouped(
                                            WorkAnswers.work(board, run, beside(project)),
                                            run,
                                            placements(project, snapshot)),
                                    resavable(run));
                        });
    }

    /**
     * Reads every run of the project that is at work or asks the person, with its keys wanted and
     * left: judged on the board the project's store holds, or from the work record alone while it
     * holds none, so a project the window does not show is never read for it.
     */
    public ProjectWorkReply getProjectWork(final String project) {
        return ProjectWorks.withAnalyses(ofRuns(project), analyses.apply(project));
    }

    private ProjectWorkReply ofRuns(final String project) {
        final WorkRun work = projects.work(project);
        if (projects.store(project).held().isEmpty()) {
            return projectWork(project, null, work.snapshot(), work.rules().current());
        }
        return work.view(
                (board, snapshot) -> projectWork(project, board, snapshot, work.rules().current()));
    }

    private ProjectWorkReply projectWork(
            final String project,
            final @Nullable Board board,
            final Snapshot snapshot,
            final Work rules) {
        final TaskHelds.Counts held = helds.in(project);
        return ProjectWorks.withSignIns(
                ProjectWorks.of(
                        board,
                        rules,
                        snapshot,
                        held,
                        projects.work(project).endedPlans(snapshot),
                        stocks,
                        project,
                        handover.placed(project),
                        board == null
                                ? null
                                : WorkFacts.of(
                                        board,
                                        snapshot,
                                        WorkingIssues.of(board),
                                        new WorkViews.Beside(held, rules),
                                        placements(project, snapshot)),
                        runningPlan(project),
                        WorkViews.installation(projects.installation()),
                        DeputyKeys.wanted(
                                projects.work(project).allPlans(),
                                snapshot,
                                rules,
                                board == null ? null : ReleaseRepositories.ownRepository(board),
                                Instant.now())),
                handover.signInsWanted(project));
    }

    /**
     * Reads what the runs know of one issue, nothing in it for an issue without work.
     *
     * @param project the project's checked name
     * @param issue the issue's checked id
     * @return its work at the board's revision
     * @throws org.fuin.porelo.planner.store.StoreException.NoSuchIssue for an id the board does not
     *     hold once
     */
    public org.fuin.porelo.contracts.planner.IssueWorkReply getIssueWork(
            final String project, final String issue) {
        return projects.work(project)
                .view(
                        (board, snapshot) -> {
                            if (board.issue(issue).isEmpty()) {
                                throw new org.fuin.porelo.planner.store.StoreException.NoSuchIssue(
                                        issue);
                            }
                            return new org.fuin.porelo.contracts.planner.IssueWorkReply(
                                    board.revision().value(),
                                    IssueWorks.of(board, snapshot, issue));
                        });
    }

    /**
     * Counts the items of the project that ask the person, from the work record alone, reading
     * neither the board nor a key stock, so a list of projects loads no project: each running plan
     * of which an issue waits for a key counts once, and so does each running plan that reached its
     * usage bound at the last pass over the project's starts, and each analysis that waits for the
     * person.
     */
    public int itemsAskingPerson(final String project) {
        final ProjectWorkReply alone =
                ProjectWorks.withAnalyses(recordAlone(project), analyses.apply(project));
        final List<PlanStock> stocks = alone.planStocks();
        // A plan asks once, whether its issues wait for a key, it reached a bound, or both.
        final java.util.Set<String> plans = new java.util.HashSet<>();
        if (stocks != null) {
            stocks.stream().filter(PlanStock::needsYou).forEach(stock -> plans.add(stock.plan()));
        }
        ProjectWorks.overBound(
                        handover.placed(project),
                        projects.work(project).endedPlans(projects.work(project).snapshot()))
                .forEach(over -> plans.add(over.plan()));
        return alone.needsYou().size() + plans.size();
    }

    /**
     * Counts the project's runs with a task at work, from the work record alone, reading neither
     * the board nor a key stock.
     */
    public int runsAtWork(final String project) {
        return (int)
                recordAlone(project).runs().stream()
                        .filter(run -> run.tasks().stream().anyMatch(ProjectWorkTask::atWork))
                        .count();
    }

    private ProjectWorkReply recordAlone(final String project) {
        final WorkRun work = projects.work(project);
        final Snapshot snapshot = work.snapshot();
        return ProjectWorks.of(
                null,
                work.rules().current(),
                snapshot,
                helds.in(project),
                // Only an ask for a key or a release ends with its plan, so no other run's plan
                // is read, which waits for the record's writer.
                work.endedPlans(
                        snapshot.runs().values().stream()
                                .filter(
                                        run ->
                                                run.issues().values().stream()
                                                        .anyMatch(
                                                                each ->
                                                                        WorkRun.forKey(
                                                                                each.reason())))
                                .map(org.fuin.porelo.planner.core.work.Run::plan)
                                .filter(java.util.Objects::nonNull)
                                .collect(java.util.stream.Collectors.toSet())),
                KeyStocks.unavailable(),
                project,
                null,
                null,
                null,
                null);
    }

    /** The ends of the stocks of plans and presses that are over, shared with the starts. */
    public StockEnds stockEnds() {
        return ends;
    }

    /**
     * Answers each run with tasks at work over what a batch of moves touches, writing nothing.
     *
     * @param project the project's checked name
     * @param moves the checked moves, in order
     * @return the runs
     */
    public MovesOverWork movesOverWork(final String project, final List<Moves.Move> moves) {
        final WorkProjects.Given given = projects.given(project);
        MoveService.refuseReasons(given.store(), moves);
        final List<RunOverMoves> runs;
        try {
            runs =
                    given.work()
                            .over(
                                    moves,
                                    PendingBoard.of(
                                            projects.tracker().held(project), MoveService.WINDOW));
        } catch (final UnsupportedOperationException e) {
            throw MoveService.movesNotOffered(project);
        }
        return new MovesOverWork(
                runs.stream()
                        .map(
                                run ->
                                        new RunAtWork(
                                                run.story(),
                                                run.from(),
                                                run.to(),
                                                run.run(),
                                                run.tasks(),
                                                run.offers()))
                        .toList());
    }

    /**
     * Stops follow-ups against the run the person was shown.
     *
     * @param project the project's checked name
     * @param checked the story's checked id
     * @param shown what the person was shown of the run
     * @param judged judges, right before the stop, the moves it is made for and answers the issues
     *     they move; what it throws refuses the stop
     * @return the story's work after the stop
     */
    public StoryWorkReply stopStoryWork(
            final String project,
            final String checked,
            final ShownRun shown,
            final java.util.function.Function<WorkProjects.Given, Set<String>> judged) {
        final WorkProjects.Given given = projects.given(project);
        try {
            Run stopped = given.work().stop(checked, shown, () -> judged.apply(given));
            if (stopped != null) {
                final Stopping stopping = stopTasks(project, given.work(), stopped, true);
                stopped = stopping.run();
                if (stopping.again()) {
                    // The follow asks Porelo again after a pause, with no second press.
                    owing.accept(project);
                }
                // A stopped run draws no more keys, so what its stock still holds is dropped.
                ends.ended(project, StockPurposes.plan(stopped.id()));
                handover.changed(project);
            }
            LOG.info(
                    "Stopped the work on story {} of project {}",
                    LogText.of(checked),
                    LogText.of(project));
            return new StoryWorkReply(
                    WorkAnswers.grouped(
                            WorkAnswers.work(given.store().board(), stopped, beside(project)),
                            stopped,
                            placements(project, given.work().snapshot())),
                    resavable(stopped));
        } finally {
            changes.saved(project, given.board());
        }
    }

    private static List<String> resavable(final @Nullable Run run) {
        return run == null ? List.of() : WorkRun.resavable(run);
    }

    /**
     * Has a story's run save a task's end again that the store refused before it wrote, and drops
     * the refused save from the project's held saves.
     *
     * @param project the project's checked name
     * @param checked the story's checked id
     * @param save the held save's checked id
     * @return the story's work after the save
     * @throws WorkRefusal SaveOfRun when the run is halted or keeps no such save
     */
    public StoryWorkReply resaveWork(
            final String project, final String checked, final String save) {
        final WorkProjects.Given given = projects.given(project);
        try {
            final @Nullable Run run = given.work().work(checked);
            if (run == null || !WorkRun.keeps(run, save)) {
                throw WorkRefusal.saveOfRun(save);
            }
            new OutboxResave(given.work(), changes.held(project)).resave(save);
            LOG.info(
                    "The run of story {} of project {} saved its save {} again",
                    LogText.of(checked),
                    LogText.of(project),
                    LogText.of(save));
            return getStoryWork(project, checked);
        } finally {
            changes.saved(project, given.board());
        }
    }

    /** The offers whose stop was answered for good, so a later pass leaves them alone. */
    private final java.util.Set<String> reckoned =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Stops, for each stopped run of the project, the tasks its offers started and Porelo has not
     * ended, as the planner's own follow asks again: after the person's stop, at each pass and
     * after a restart, since the record says which stops are still owed. A task whose offer was
     * voided before its start was reported is found by its key and stopped too.
     *
     * @param project the project's name
     * @return whether a stop is asked again after a pause, since Porelo did not answer it
     */
    boolean stopsOwed(final String project) {
        final WorkRun work = projects.work(project);
        boolean again = false;
        for (final Run run : work.snapshot().runs().values()) {
            if (run.stopped()) {
                again |= stopTasks(project, work, run, false).again();
            }
        }
        // A stop a deputy's report asked for is owed as well.
        return again | work.deputyReports().resume(project, stops);
    }

    private record Stopping(Run run, boolean again) {}

    /**
     * Stops each task the run started and has not ended, found by its offer's key; a voided offer
     * may have a task whose start was not yet reported, and is looked up once. A task that holds
     * work stays, and its issue asks the person with Porelo's words; a task whose stop is unknown
     * or not yet recorded stays and its issue says so, and the stop is asked again by the follow,
     * which reports its end. A key that names a task of another container stops nothing.
     *
     * @param pressed whether the person pressed for this stop, which asks a held task again
     */
    private Stopping stopTasks(
            final String project, final WorkRun work, final Run run, final boolean pressed) {
        Run current = run;
        boolean again = false;
        final List<Offer> toStop = new ArrayList<>();
        for (final Offer offer : run.offers()) {
            final boolean started = offer.status().equals("STARTED");
            final String mark = project + ' ' + offer.id();
            if (!started && !(offer.status().equals("VOID") && !reckoned.contains(mark))) {
                continue;
            }
            if (started
                    && !pressed
                    && offer.startRefusal() != null
                    && offer.startRefusal().name().equals(WorkRun.HOLDS_WORK)) {
                // A task that holds work waits for the person, who stops again when they choose.
                continue;
            }
            toStop.add(offer);
        }
        if (toStop.isEmpty()) {
            return new Stopping(current, again);
        }
        // One lookup serves every offer of the run, read from before the run's start.
        final List<RunStops.Outcome> outcomes =
                stops.stopAll(
                        project,
                        toStop.stream()
                                .map(
                                        offer ->
                                                new RunStops.Target(
                                                        offer.id(),
                                                        offer.status().equals("STARTED")
                                                                ? offer.containerId()
                                                                : null))
                                .toList(),
                        startedBefore(run));
        for (int at = 0; at < toStop.size(); at++) {
            final Offer offer = toStop.get(at);
            final boolean started = offer.status().equals("STARTED");
            final String mark = project + ' ' + offer.id();
            final RunStops.Outcome outcome = outcomes.get(at);
            LOG.info(
                    "Stopping the task of offer {} of project {}: {}",
                    LogText.of(offer.id()),
                    LogText.of(project),
                    outcome.kind());
            if (!started) {
                if (outcome.kind() == RunStops.Kind.UNREAD
                        || outcome.kind() == RunStops.Kind.LOOK_AGAIN) {
                    again = true;
                } else {
                    reckoned.add(mark);
                }
                continue;
            }
            switch (outcome.kind()) {
                case HOLDS_WORK ->
                        current =
                                held(
                                        work,
                                        run,
                                        offer,
                                        WorkRun.HOLDS_WORK,
                                        outcome.detail(),
                                        current);
                case UNREAD, LOOK_AGAIN -> {
                    again = true;
                    current =
                            held(
                                    work,
                                    run,
                                    offer,
                                    WorkRun.STOP_PENDING,
                                    "Porelo has not answered the stop of this task yet; the planner asks again.",
                                    current);
                }
                case OTHER_TASK ->
                        current =
                                held(
                                        work,
                                        run,
                                        offer,
                                        WorkRun.STOP_PENDING,
                                        "The key names a task other than this offer's own, so nothing was stopped.",
                                        current);
                case NO_TASK -> current = gone(project, work, run, offer, current);
                case STOPPED, HAD_ENDED -> {
                    // The follow of its record reports the end.
                }
            }
        }
        return new Stopping(current, again);
    }

    /** Where a read of Porelo's records for a run's tasks begins: its start less the clock skew. */
    private static Instant startedBefore(final Run run) {
        try {
            return Instant.parse(run.since()).minus(PlaceWatch.SKEW);
        } catch (final DateTimeParseException unreadable) {
            return Instant.EPOCH;
        }
    }

    private static Run held(
            final WorkRun work,
            final Run run,
            final Offer offer,
            final String name,
            final String detail,
            final Run current) {
        final Run held = work.stopHeld(RunKeys.of(run), offer.id(), name, detail);
        return held == null ? current : held;
    }

    /**
     * No task of the key exists any more, whatever its record kept: the offer is ended as stopped
     * by the planner's own report, or the person is told where it holds no container to report.
     */
    private Run gone(
            final String project,
            final WorkRun work,
            final Run run,
            final Offer offer,
            final Run current) {
        final String container = offer.containerId();
        if (container == null || offer.task() == null) {
            return held(
                    work,
                    run,
                    offer,
                    WorkRun.STOP_PENDING,
                    "No task of this offer was found, so it could not be stopped.",
                    current);
        }
        taskEvent(
                project,
                offer.task(),
                new Report(
                        offer.id(),
                        Event.STOPPED,
                        container,
                        offer.machine() == null ? MachineName.get() : offer.machine(),
                        null));
        final Run after = projects.work(project).snapshot().runs().get(RunKeys.of(run));
        return after == null ? current : after;
    }

    /** Applies a choice to the completed reading the caller saw. */
    public ReadingReply chooseReading(
            final String project, final String checked, final PlanRequests.ReadingRequest body) {
        final String story = body.story();
        try {
            final Answer answer =
                    projects.work(project)
                            .choose(
                                    story,
                                    checked,
                                    body.round(),
                                    ReadingCycle.Choice.valueOf(body.choice()),
                                    body.comment(),
                                    body.seen(),
                                    body.settings());
            return new ReadingReply(
                    BoardViews.issue(
                            answer.board().issue(checked).orElseThrow(),
                            MinutesLeft.of(answer.board())),
                    WorkAnswers.knownWork(answer.board(), answer.work(), beside(project)),
                    answer.revision(),
                    WorkAnswers.starts(
                            answer.tasks(),
                            answer.work().places(),
                            projects.work(project).snapshot().builds(),
                            RepositoryKeys.of(answer.board())));
        } catch (final UnsupportedOperationException unavailable) {
            throw WorkRefusal.notOffered(project, "This store does not save work.");
        } finally {
            changes.saved(project);
        }
    }

    /**
     * The id of the project's running plan, read without waiting; none when no plan runs or it
     * cannot be read, so the board answers as it did.
     */
    private @Nullable String runningPlan(final String project) {
        final WorkRun work;
        try {
            work = projects.work(project);
        } catch (final RuntimeException unread) {
            return null;
        }
        return runningPlan(work);
    }

    private static @Nullable String runningPlan(final WorkRun work) {
        try {
            final org.fuin.porelo.planner.core.@Nullable Plans plans = work.plans();
            final org.fuin.porelo.planner.core.plan.@Nullable Plan plan =
                    plans == null ? null : plans.plan();
            return plan != null && plan.running() ? plan.id() : null;
        } catch (final RuntimeException unread) {
            // The board never waits for or fails on its plan; the plan's own read says why.
            return null;
        }
    }

    /** Captures the project's store identity before a stream subscribes asynchronously. */
    public Follow follow(final String project) {
        return new Follow(project, projects.store(project));
    }

    /** A stream's captured project, keeping a replacement project's store out of its reads. */
    public final class Follow {
        private final String project;
        private final PlanningStore store;

        /** The stream's answers, each laid on the one before. */
        private final FrameAnswers frames = new FrameAnswers();

        private @Nullable Digested digested;

        private Follow(final String project, final PlanningStore store) {
            this.project = project;
            this.store = store;
        }

        /** Opens the subscription; a failure is still available to the HTTP adapter. */
        public org.fuin.porelo.planner.core.Changes.Subscription subscribe() {
            return changes.subscribe(project);
        }

        /** Reads progress from the store this stream captured. */
        public java.util.Optional<org.fuin.porelo.planner.store.ReadProgress> reading() {
            return store.reading();
        }

        /** Reads the last failed reload without ending a live subscription. */
        public java.util.Optional<ChangesRegistry.ReadFailure> lastFailure() {
            return changes.lastFailure(project);
        }

        /** Reads how many reads of the project ended, every one and the Reloads' alone. */
        public ChangesRegistry.ReadEnds readEnds() {
            return changes.readEnds(project);
        }

        /**
         * Maps a frame's board with the captured store's tracker, laid on the frame this stream
         * mapped before: frames are mapped in the stream's order, one at a time. The answer tells
         * what its rows changed against the frame's before, for the stream's change.
         */
        FrameAnswers.Answer board(final org.fuin.porelo.planner.core.Changes.Frame frame) {
            return frames.board(
                    frame.board(),
                    frame.reasons(),
                    store.tracker(),
                    BoardAnswers.Freshness.of(store, frame.board()),
                    frame.held().stream()
                            .filter(org.fuin.porelo.contracts.planner.PendingSave.class::isInstance)
                            .map(org.fuin.porelo.contracts.planner.PendingSave.class::cast)
                            .toList(),
                    byStory(
                            frame.held().stream()
                                    .filter(PreAnalysisStart.class::isInstance)
                                    .map(PreAnalysisStart.class::cast)
                                    .toList()));
        }

        /**
         * Reads the planner's own frame against a board already told: the runs, the plan, this
         * computer's installation and the digest of the work rules. What cannot be read is told as
         * unavailable, so the board's stream goes on without it; work that is being opened is told
         * so at once and told again once it is open.
         *
         * @param board the board told last
         * @param working the working issues the board's answer found on it
         * @return the work to tell after that board
         */
        WorkFrames.Read work(
                final org.fuin.porelo.planner.store.Board board,
                final java.util.Set<String> working) {
            final String revision = board.revision().value();
            final org.fuin.porelo.contracts.planner.Installation installation =
                    WorkViews.installation(projects.installation());
            @Nullable String rules = null;
            try {
                final WorkRun work = projects.openWork(project);
                rules = rules(work, board.workflow());
                final Snapshot snapshot = work.snapshot();
                return new WorkFrames.Read(
                        revision,
                        snapshot.generation(),
                        null,
                        WorkFacts.of(
                                board,
                                snapshot,
                                working,
                                beside(project, work),
                                placements(project, work, snapshot)),
                        runningPlan(work),
                        installation,
                        rules);
            } catch (final RuntimeException unread) {
                LOG.warn(
                        "The work of project {} was not read for its windows: {}",
                        LogText.of(project),
                        LogText.of(String.valueOf(unread.getMessage())));
                return new WorkFrames.Read(
                        revision,
                        null,
                        // Any other fault's words may name a path or a secret.
                        unread instanceof WorkRefusal
                                ? String.valueOf(unread.getMessage())
                                : "The work could not be read.",
                        WorkFacts.NONE,
                        null,
                        installation,
                        rules);
            }
        }

        /** The digest of the work rules as getWorkRules answers them, null when not readable. */
        private @Nullable String rules(
                final WorkRun work, final org.fuin.porelo.planner.store.Workflow workflow) {
            try {
                final org.fuin.porelo.planner.core.Work read = work.rules().current();
                final Digested known = digested;
                if (known != null
                        && known.work().equals(read)
                        && known.workflow().equals(workflow)) {
                    return known.digest();
                }
                final String digest =
                        KeptKeys.digest(AnswerJson.write(WorkViews.workRules(workflow, read)));
                digested = new Digested(workflow, read, digest);
                return digest;
            } catch (final RuntimeException unread) {
                LOG.debug("The work rules were not read for their digest", unread);
                return null;
            }
        }
    }

    /** The digest of the work rules made from a workflow and the rules read. */
    private record Digested(
            org.fuin.porelo.planner.store.Workflow workflow,
            org.fuin.porelo.planner.core.Work work,
            String digest) {}
}
