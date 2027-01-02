package org.fuin.porelo.planner.app;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import org.fuin.porelo.contracts.planner.Analysis;
import org.fuin.porelo.contracts.planner.AnalysisAnswered;
import org.fuin.porelo.contracts.planner.AnalysisMade;
import org.fuin.porelo.contracts.planner.AnalysisRelease;
import org.fuin.porelo.contracts.planner.AnalysisStarted;
import org.fuin.porelo.contracts.planner.ReleaseRepository;
import org.fuin.porelo.planner.analysis.Agent;
import org.fuin.porelo.planner.analysis.Analyses;
import org.fuin.porelo.planner.analysis.AnalysisRefusal;
import org.fuin.porelo.planner.analysis.AnalysisView;
import org.fuin.porelo.planner.analysis.Answer;
import org.fuin.porelo.planner.analysis.Choices;
import org.fuin.porelo.planner.analysis.IssueWrites;
import org.fuin.porelo.planner.analysis.Made;
import org.fuin.porelo.planner.analysis.Open;
import org.fuin.porelo.planner.analysis.Proposed;
import org.fuin.porelo.planner.analysis.QuestionAnswer;
import org.fuin.porelo.planner.analysis.Result;
import org.fuin.porelo.planner.analysis.Rules;
import org.fuin.porelo.planner.analysis.Scope;
import org.fuin.porelo.planner.analysis.Seen;
import org.fuin.porelo.planner.analysis.Story;
import org.fuin.porelo.planner.analysis.Taken;
import org.fuin.porelo.planner.analysis.WorkRules;
import org.fuin.porelo.planner.app.porelo.AnalysisStartRefused;
import org.fuin.porelo.planner.core.Edits;
import org.fuin.porelo.planner.core.Moves;
import org.fuin.porelo.planner.core.NearestIssue;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.StoryAnalyses;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.Velocity;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.porelo.KeyStocks;
import org.fuin.porelo.planner.core.porelo.ReleaseNeed;
import org.fuin.porelo.planner.core.porelo.ReleaseRepositories;
import org.fuin.porelo.planner.core.porelo.RepositoryKeys;
import org.fuin.porelo.planner.core.porelo.StockPurposes;
import org.fuin.porelo.planner.core.porelo.TaskNames;
import org.fuin.porelo.planner.core.work.StartRefusal;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.LogText;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.issues.BodySections;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * The analyses of each project, each project's run by the analysis module over its board, its work
 * rules, Porelo and its journal; answers them as the description names them and maps the module's
 * refusals to the planner's.
 */
@Service
public class AnalysisService implements OpenAnalysesOf {

    private static final Logger LOG = LoggerFactory.getLogger(AnalysisService.class);

    /** The longest a start of an analysis's agents runs, and so the longest its keys last. */
    private static final int MAX_HOURS = 168;

    /** The heading of the section an issue's Operator decisions stand under. */
    static final String OPERATOR_DECISIONS = "Operator decisions";

    private final WorkProjects projects;
    private final ChangesRegistry changes;
    private final BoardService board;
    private final AnalysisPorts ports;
    private final Clock clock;
    private final Map<String, Analyses> held = new ConcurrentHashMap<>();

    /** What each project's draft analyses are made under, one at a time. */
    private final Map<String, Object> makes = new ConcurrentHashMap<>();

    /** The projects whose analyses formed the revisions a stop left unformed, once each. */
    private final java.util.Set<String> resumed = ConcurrentHashMap.newKeySet();

    private RunlessTasks runless = new RunlessTasks();

    /** Hands each changed analysis's project to its streams, so the module is never held up. */
    private final Executor told = Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());

    /**
     * Makes the service.
     *
     * @param projects the projects the planner plans
     * @param changes the projects' change streams, told of each analysis that changed
     * @param board the board's writes, which an accepted analysis writes through
     * @param ports Porelo and the journals
     */
    @Autowired
    public AnalysisService(
            final WorkProjects projects,
            final ChangesRegistry changes,
            final BoardService board,
            final AnalysisPorts ports) {
        this(projects, changes, board, ports, Clock.systemUTC());
    }

    AnalysisService(
            final WorkProjects projects,
            final ChangesRegistry changes,
            final BoardService board,
            final AnalysisPorts ports,
            final Clock clock) {
        this.projects = projects;
        this.changes = changes;
        this.board = board;
        this.ports = ports;
        this.clock = clock;
    }

    /**
     * Takes what was read of the tasks that stand in no run, the analyses' agents among them.
     *
     * @param read the tasks
     */
    @Autowired
    void runless(final RunlessTasks read) {
        this.runless = read;
    }

    /**
     * Refuses every analysis operation, a task's tool among them, without the Matrix homeserver,
     * which carries an analysis's chat, and in the mock mode.
     *
     * @param project the project's checked name
     * @throws Refusal AnalysisNeedsChat without the homeserver
     * @throws org.fuin.porelo.planner.core.WorkRefusal InstallationUnreadable while the
     *     installation cannot be read
     */
    public void requireChat(final String project) {
        if (ports.mock() || !projects.installationForPlans().plansAllowed()) {
            throw new Refusal(
                    "AnalysisNeedsChat",
                    HttpStatus.FORBIDDEN,
                    "The Matrix homeserver, which carries an analysis's chat, is not installed on"
                            + " this computer.",
                    Map.of("project", project));
        }
    }

    /**
     * Makes an analysis of stories at the versions the person saw; starts nothing.
     *
     * @param project the project's checked name
     * @param stories the stories' ids
     * @param seen the versions seen, by item
     * @return the analysis made with its release
     */
    public AnalysisMade make(
            final String project, final List<String> stories, final Map<String, String> seen) {
        final Made made =
                refused(
                        project,
                        null,
                        () -> {
                            haveIssues(projects.given(project).store().board(), stories);
                            return analyses(project)
                                    .make(new Scope(stories), judged(project, seen));
                        });
        return AnalysisAnswers.made(
                made,
                release(
                        made.id(),
                        made.agents(),
                        fromNow(project, made.id()),
                        () -> keys(project)));
    }

    /** The person's own moves since they saw the stories are no change to refuse for. */
    private Seen judged(final String project, final Map<String, String> seen) {
        final PlanningStore store = projects.given(project).store();
        final Map<String, Version> versions = new java.util.HashMap<>();
        seen.forEach((id, version) -> versions.put(id, new Version(version)));
        final Map<String, String> judged = new java.util.HashMap<>();
        SaveNames.seen(board.queue(project, store), store, new Basis(versions))
                .items()
                .forEach((id, version) -> judged.put(id, version.value()));
        return new Seen(judged);
    }

    /**
     * Answers an analysis as it stands.
     *
     * @param project the project's checked name
     * @param id the analysis's id
     * @return the analysis
     */
    public Analysis get(final String project, final String id) {
        return answer(project, id);
    }

    /**
     * Answers each analysis of a project as it stands, for its streams.
     *
     * @param project the project's checked name
     * @return the analyses by id, none where they cannot be read now
     */
    Map<String, Analysis> all(final String project) {
        return answers(project, Analyses::ids);
    }

    private Map<String, Analysis> answers(
            final String project, final Function<Analyses, List<String>> which) {
        final Map<String, Analysis> all = new LinkedHashMap<>();
        if (ports.mock()) {
            return all;
        }
        try {
            final Analyses analyses = analyses(project);
            for (final String id : which.apply(analyses)) {
                all.put(id, answer(project, id));
            }
        } catch (final RuntimeException unread) {
            LOG.warn(
                    "The analyses of {} cannot be read now: {}",
                    LogText.of(project),
                    LogText.of(String.valueOf(unread.getMessage())));
        }
        return all;
    }

    /**
     * Answers each open analysis of a project as it stands, for a new board on its streams, which
     * changes none that is accepted or ended.
     *
     * @param project the project's checked name
     * @return the open analyses by id, none where they cannot be read now
     */
    Map<String, Analysis> allOpen(final String project) {
        return answers(project, analyses -> analyses.open().stream().map(Open::id).toList());
    }

    /**
     * Starts a made analysis's agents, each drawing a key of its own stock.
     *
     * @param project the project's checked name
     * @param id the analysis's id
     * @return each agent with its task
     */
    public AnalysisStarted start(final String project, final String id) {
        requireNotStarting(project, id);
        final AnalysisView view = view(project, id);
        if (view.state() == AnalysisView.State.MADE) {
            requireTools(project, view);
            requireKeys(project, view, fromNow(project, id));
        }
        refused(project, id, () -> analyses(project).start(id));
        return AnalysisAnswers.started(view(project, id), protections(project));
    }

    /**
     * Answers one point.
     *
     * @param project the project's checked name
     * @param id the analysis's id
     * @param point the point's or question's key
     * @param answer the answer
     * @return the analysis after it
     */
    public Analysis answer(
            final String project, final String id, final String point, final Answer answer) {
        refused(
                project,
                id,
                () -> {
                    analyses(project).answer(id, point, answer);
                    return null;
                });
        return answer(project, id);
    }

    /**
     * Answers a block of questions.
     *
     * @param project the project's checked name
     * @param id the analysis's id
     * @param answers the answers
     * @return the analysis after them, and the questions answered already
     * @throws Refusal TextDated for an answer that would write a dated line into an issue
     */
    public AnalysisAnswered questions(
            final String project, final String id, final List<QuestionAnswer> answers) {
        final List<String> already =
                refused(
                        project,
                        id,
                        () ->
                                analyses(project)
                                        .answerQuestions(
                                                id,
                                                answers,
                                                (question, decision) ->
                                                        BoardTextChecks.judge(
                                                                BoardTextChecks.answer(
                                                                        question, decision),
                                                                true)));
        return new AnalysisAnswered(answer(project, id), already);
    }

    /**
     * Accepts every open point.
     *
     * @param project the project's checked name
     * @param id the analysis's id
     * @return the analysis after it
     */
    public Analysis acceptAll(final String project, final String id) {
        refused(
                project,
                id,
                () -> {
                    analyses(project).acceptAll(id);
                    return null;
                });
        return answer(project, id);
    }

    /**
     * Accepts the analysis with the points the person has not decided, and ends its key stock.
     *
     * @param project the project's checked name
     * @param id the analysis's id
     * @param undecided the keys of the undecided points the person said yes to
     * @param changed the keys of the changed parts the person said yes to write over
     * @return the analysis accepted
     */
    public Analysis accept(
            final String project,
            final String id,
            final Collection<String> undecided,
            final Collection<String> changed) {
        refused(
                project,
                id,
                () -> {
                    analyses(project).accept(id, undecided, changed);
                    return null;
                });
        endStock(project, id);
        return answer(project, id);
    }

    /**
     * Ends an analysis the person no longer wants without accepting it, and its key stock.
     *
     * @param project the project's checked name
     * @param id the analysis's id
     * @return the analysis ended, or as it stood before while its agents are being started
     */
    public Analysis endByPerson(final String project, final String id) {
        refused(
                project,
                id,
                () -> {
                    analyses(project).endByPerson(id);
                    return null;
                });
        endStock(project, id);
        return answer(project, id);
    }

    /**
     * Starts every agent anew at the current revision.
     *
     * @param project the project's checked name
     * @param id the analysis's id
     * @return each agent with its new task
     */
    public AnalysisStarted again(final String project, final String id) {
        requireNotStarting(project, id);
        final AnalysisView view = view(project, id);
        if (view.state() == AnalysisView.State.RUNNING
                || view.state() == AnalysisView.State.STOPPED) {
            requireTools(project, view);
            requireKeys(project, view, fromNow(project, id));
        }
        refused(project, id, () -> analyses(project).again(id));
        return AnalysisAnswers.started(view(project, id), protections(project));
    }

    /**
     * Extends an analysis a bound stopped.
     *
     * @param project the project's checked name
     * @param id the analysis's id
     * @param hours the hours from now
     * @param tokensPerIssue the tokens per issue
     * @return each agent with its new task
     */
    public AnalysisStarted extend(
            final String project, final String id, final int hours, final long tokensPerIssue) {
        requireNotStarting(project, id);
        final AnalysisView view = view(project, id);
        if (view.state() == AnalysisView.State.STOPPED
                && hours >= 1
                && hours <= MAX_HOURS
                && tokensPerIssue >= 1) {
            requireTools(project, view);
            requireKeys(project, view, fromNow(hours));
        }
        refused(project, id, () -> analyses(project).extend(id, hours, tokensPerIssue));
        return AnalysisAnswers.started(view(project, id), protections(project));
    }

    /**
     * Polls every analysis of the projects named, and moves on the issues of each run whose
     * accepted analysis's moves did not stand yet; a project whose poll fails keeps no other from
     * its poll. Then ends the key stock of each analysis accepted or ended within the longest time
     * its keys can last, and each stock Porelo did not answer for before.
     *
     * @param names the projects' names
     */
    public void tick(final Collection<String> names) {
        if (ports.mock()) {
            return;
        }
        for (final String project : names) {
            try {
                analyses(project).pollAll();
            } catch (final RuntimeException failed) {
                LOG.warn(
                        "Polling the analyses of {} failed: {}",
                        LogText.of(project),
                        LogText.of(String.valueOf(failed.getMessage())));
            }
            try {
                // What waited is known by the journal alone after a restart; each stock is asked
                // for once in a life of the planner.
                analyses(project)
                        .closedSince(clock.instant().minus(Duration.ofHours(MAX_HOURS)))
                        .forEach(id -> ports.stocks().ended(project, StockPurposes.analysis(id)));
            } catch (final RuntimeException failed) {
                LOG.warn(
                        "Reading the ended analyses of {} failed: {}",
                        LogText.of(project),
                        LogText.of(String.valueOf(failed.getMessage())));
            }
            try {
                projects.work(project).analysesAccepted();
            } catch (final RuntimeException failed) {
                LOG.warn(
                        "Moving on the issues of the accepted analyses of {} failed: {}",
                        LogText.of(project),
                        LogText.of(String.valueOf(failed.getMessage())));
            }
            try {
                projects.work(project).draftAnalysesAccepted();
            } catch (final RuntimeException failed) {
                LOG.warn(
                        "Moving on the issues of the accepted draft analyses of {} failed: {}",
                        LogText.of(project),
                        LogText.of(String.valueOf(failed.getMessage())));
            }
        }
        try {
            ports.stocks().pass();
        } catch (final RuntimeException failed) {
            LOG.warn(
                    "Ending the key stocks that are over failed: {}",
                    LogText.of(String.valueOf(failed.getMessage())));
        }
    }

    /**
     * Whether no analysis of a loaded project starts its agents now, which a restart of the planner
     * would cut off.
     *
     * @return true while none is being started
     */
    boolean idle() {
        return held.values().stream().noneMatch(Analyses::starting);
    }

    // -- The release and the keys --

    /** Refuses a second start before its keys are counted, which the first one draws from. */
    private void requireNotStarting(final String project, final String id) {
        refused(
                project,
                id,
                () -> {
                    analyses(project).requireNotStarting(id);
                    return null;
                });
    }

    /** Refuses a start while the project does not release the tools of a role of its agents. */
    private void requireTools(final String project, final AnalysisView view) {
        final Work work = work(project);
        final List<Role> roles = new ArrayList<>();
        for (final Agent agent : agents(view)) {
            final @Nullable Role role = role(work, agent.role());
            if (role != null) {
                roles.add(role);
            }
        }
        projects.tools().roles(project, roles);
    }

    /**
     * Refuses a start while the stock's keys left cannot be drawn one by each agent to start: each
     * key a release names fits only the starts it covers, as a plan's keys do.
     */
    private void requireKeys(final String project, final AnalysisView view, final Instant until) {
        final KeyStocks.StockLeft left =
                ports.stocks().left(project, StockPurposes.analysis(view.id()));
        if (!(left instanceof KeyStocks.StockLeft.Count count)) {
            throw poreloUnreachable(project, "Porelo did not say how many keys the stock holds.");
        }
        if (!fits(count, agents(view))) {
            // A start that began since the first check may have drawn the keys missing here.
            requireNotStarting(project, view.id());
            final Map<String, Object> parameters = new LinkedHashMap<>();
            parameters.put("project", project);
            parameters.put("analysis", view.id());
            parameters.put("release", release(view.id(), agents(view), until, () -> keys(project)));
            throw new Refusal(
                    "AnalysisKeysNotReleased",
                    HttpStatus.CONFLICT,
                    "The analysis's key stock holds "
                            + count.keys()
                            + " keys left, which do not fit its "
                            + view.agents().size()
                            + " agents one each; release it first.",
                    parameters);
        }
    }

    /**
     * Whether each agent finds a key of its own among those left: a key without a release fits
     * every start, one with a release only the starts it covers.
     */
    static boolean fits(final KeyStocks.StockLeft.Count count, final List<Agent> agents) {
        final List<ReleaseNeed> needs = agents.stream().map(AnalysisService::need).toList();
        if (count.keys() < needs.size()) {
            return false;
        }
        final List<KeyStocks.Release> released = count.released();
        final int[] holder = new int[released.size()];
        java.util.Arrays.fill(holder, -1);
        int matched = 0;
        for (int agent = 0; agent < needs.size(); agent++) {
            if (match(agent, needs, released, holder, new boolean[released.size()])) {
                matched++;
            }
        }
        return needs.size() - matched <= count.keys() - released.size();
    }

    /** Finds a released key for an agent, moving another agent to a key of its own if it must. */
    private static boolean match(
            final int agent,
            final List<ReleaseNeed> needs,
            final List<KeyStocks.Release> released,
            final int[] holder,
            final boolean[] tried) {
        for (int key = 0; key < released.size(); key++) {
            if (!tried[key] && released.get(key).covers(needs.get(agent))) {
                tried[key] = true;
                if (holder[key] < 0 || match(holder[key], needs, released, holder, tried)) {
                    holder[key] = agent;
                    return true;
                }
            }
        }
        return false;
    }

    /** What an agent's start needs released: its one repository, else the whole project. */
    private static ReleaseNeed need(final Agent agent) {
        return agent.wholeProject() || agent.repositories().size() != 1
                ? new ReleaseNeed(null, true)
                : new ReleaseNeed(agent.repositories().getFirst(), false);
    }

    /**
     * The values the stock is released with: the unused keys it is to hold, one for each agent a
     * start now starts, those it holds already included. Each repository is named as Porelo calls
     * it, since the window hands the names on; one the project names no more is left out, so no key
     * is released for it.
     */
    static AnalysisRelease release(
            final String id,
            final List<Agent> agents,
            final Instant until,
            final Supplier<RepositoryKeys> keys) {
        final List<ReleaseRepository> repositories = new ArrayList<>();
        boolean whole = false;
        for (final Agent agent : agents) {
            if (agent.wholeProject() || agent.repositories().size() != 1) {
                whole = true;
            } else {
                final @Nullable String key = keys.get().key(agent.repositories().getFirst());
                if (key != null) {
                    repositories.add(new ReleaseRepository(key, 1, null));
                }
            }
        }
        return new AnalysisRelease(
                StockPurposes.analysis(id), agents.size(), repositories, whole, until.toString());
    }

    /** The end an analysis gets when it starts now: the hours of its order, else the rules'. */
    private Instant fromNow(final String project, final String id) {
        return fromNow(refused(project, id, () -> analyses(project).startHours(id)));
    }

    private Instant fromNow(final int hours) {
        return clock.instant().plus(Duration.ofHours(hours));
    }

    private static List<Agent> agents(final AnalysisView view) {
        return view.agents().stream().map(AnalysisView.AgentView::agent).toList();
    }

    // -- The module and its ports --

    private Analysis answer(final String project, final String id) {
        final AnalysisView view = view(project, id);
        // The release a start now asks for: Start and Analyze again both end at now and the
        // hours of its order, else of the rules; the analysis's own end stays its own.
        return AnalysisAnswers.analysis(
                view,
                release(id, agents(view), fromNow(project, id), () -> keys(project)),
                movesTo(project, view),
                notAnalyzed(project, view),
                analyses(project).differences(id),
                protections(project));
    }

    private java.util.function.Function<
                    org.fuin.porelo.planner.analysis.Task,
                    org.fuin.porelo.planner.core.TaskProtection>
            protections(final String project) {
        return task -> runless.of(project, task);
    }

    /**
     * The open issues of an open analysis's stories nobody analyzes in it, by the board the store
     * holds, so an answer costs no read of the tracker. A story gone from the board is left out.
     */
    private List<String> notAnalyzed(final String project, final AnalysisView view) {
        if (view.standing() == null) {
            return List.of();
        }
        final Board now = projects.given(project).store().board();
        final List<Story> stories =
                stories(
                        now,
                        view.stories().stream()
                                .map(Story::id)
                                .filter(story -> now.story(story).isPresent())
                                .toList());
        final List<String> issues =
                stories.stream()
                        .flatMap(story -> story.issues().stream())
                        .map(Story.Issue::id)
                        .toList();
        return analyses(project).notAnalyzed(view.id(), stories, closed(now, issues));
    }

    /**
     * The state the acceptance moved the issues to, or would move those of an open analysis to now.
     * It asks the board the store holds and the record's last state alone, so an answer costs no
     * read of the tracker.
     */
    private @Nullable String movesTo(final String project, final AnalysisView view) {
        if (view.standing() == null || view.movesTo() != null) {
            return view.movesTo();
        }
        return AnalysisView.oneState(
                projects.work(project)
                        .acceptedMoves(
                                view.id(),
                                view.extension() == null ? List.of() : issues(view),
                                analyses(project).staying(view.id())));
    }

    private static List<String> issues(final AnalysisView view) {
        return view.stories().stream()
                .flatMap(story -> story.issues().stream())
                .map(Story.Issue::id)
                .toList();
    }

    /** The project's analyses where they were opened already, for the test that asks their lock. */
    @Nullable Analyses opened(final String project) {
        return held.get(project);
    }

    /** What Porelo calls the project's repositories. */
    private RepositoryKeys keys(final String project) {
        return RepositoryKeys.of(projects.given(project).store().board());
    }

    private AnalysisView view(final String project, final String id) {
        return refused(project, id, () -> analyses(project).view(id));
    }

    /**
     * The analysis module as the project's work run uses it for one story.
     *
     * @param project the project's checked name
     * @return the story analyses of the project
     */
    public StoryAnalyses ofStory(final String project) {
        return new StoryAnalysesOver(this, project);
    }

    /**
     * The analysis a Start into a working state whose rule asks for one would make; makes nothing.
     *
     * @param project the project's checked name
     * @param story the story
     * @param issues the issues its order names
     * @return its agents and bounds
     * @throws Refusal AnalysisNeedsChat without the homeserver, or the module's refusal
     */
    Proposed proposedOfRun(final String project, final String story, final List<String> issues) {
        requireChat(project);
        return refused(project, null, () -> analyses(project).proposed(story, issues));
    }

    /**
     * Checks the person's choices for such an analysis and draws its id; makes nothing.
     *
     * @param project the project's checked name
     * @param story the story
     * @param issues the issues its order names
     * @param choices the choices, or null for the proposal
     * @return the id
     * @throws WorkRefusal InvalidSettings where the choices do not fit the proposal
     */
    String checkedOfRun(
            final String project,
            final String story,
            final List<String> issues,
            final @Nullable Choices choices) {
        requireChat(project);
        return refused(
                project,
                null,
                () -> {
                    try {
                        return analyses(project).checked(story, issues, choices);
                    } catch (final AnalysisRefusal refusal) {
                        final String detail = String.valueOf(refusal.getMessage());
                        throw switch (refusal.code()) {
                            case AGENTS, BOUNDS -> WorkRefusal.invalidSettings(detail);
                            case NOT_OFFERED -> new StoryAnalyses.NotOffered(detail);
                            default -> refusal;
                        };
                    }
                });
    }

    /**
     * Makes the analysis of a run under the id drawn before; starts none of its agents.
     *
     * @param project the project's checked name
     * @param id the id
     * @param story the story
     * @param issues the issues the run's order names
     * @param choices the choices, or null for the proposal
     * @param comment the person's words to every agent, empty for none
     * @param sized whether its agents give each issue's size and estimate, as an estimation's do
     */
    void makeOfRun(
            final String project,
            final String id,
            final String story,
            final List<String> issues,
            final @Nullable Choices choices,
            final String comment,
            final boolean sized) {
        requireChat(project);
        refused(
                project,
                id,
                () -> analyses(project).makeOfRun(id, story, issues, choices, comment, sized));
    }

    /**
     * Where the analysis of a run stands.
     *
     * @param project the project's checked name
     * @param id the analysis's id
     * @return its state, unread where the analyses cannot be read now
     */
    StoryAnalyses.State stateOfRun(final String project, final String id) {
        try {
            final Analyses analyses = analyses(project);
            if (analyses.standing(id) != null) {
                return StoryAnalyses.State.OPEN;
            }
            return analyses.accepted(id) ? StoryAnalyses.State.ACCEPTED : StoryAnalyses.State.ENDED;
        } catch (final AnalysisRefusal refusal) {
            return refusal.code() == AnalysisRefusal.Code.UNKNOWN_ANALYSIS
                    ? StoryAnalyses.State.NONE
                    : StoryAnalyses.State.UNREAD;
        } catch (final RuntimeException unread) {
            LOG.warn(
                    "The analysis {} of {} cannot be read now: {}",
                    LogText.of(id),
                    LogText.of(project),
                    LogText.of(String.valueOf(unread.getMessage())));
            return StoryAnalyses.State.UNREAD;
        }
    }

    @Override
    public @Nullable List<Open> openAnalyses(final String project) {
        // Those not held yet are read by the next poll: opening them here could read the board.
        final @Nullable Analyses now = held.get(project);
        return now == null ? null : now.open();
    }

    /**
     * Each analysis of a project that is neither accepted nor ended, whoever made it.
     *
     * @param project the project's checked name
     * @return the analyses with where each stands, none in the mock mode or where they cannot be
     *     read now
     */
    List<Open> open(final String project) {
        if (ports.mock()) {
            return List.of();
        }
        try {
            return analyses(project).open();
        } catch (final RuntimeException unread) {
            LOG.warn(
                    "The open analyses of {} cannot be read now: {}",
                    LogText.of(project),
                    LogText.of(String.valueOf(unread.getMessage())));
            return List.of();
        }
    }

    /**
     * The task of each agent of a project's analyses, as the records of Porelo are asked for it.
     *
     * @param project the project's checked name
     * @return the tasks, none in the mock mode
     */
    List<RunlessTasks.Asked> ran(final String project) {
        return ports.mock() ? List.of() : RunlessTasks.agents(analyses(project).ran());
    }

    /**
     * Answers whether the person accepted an analysis.
     *
     * @param project the project's checked name
     * @param id the analysis's id
     * @return whether it is accepted
     */
    boolean accepted(final String project, final String id) {
        return refused(project, id, () -> analyses(project).accepted(id));
    }

    /**
     * Answers the issues an accepted analysis leaves in their states.
     *
     * @param project the project's checked name
     * @param id the analysis's id
     * @return the issues whose analysis the person rejected, and those nobody analyzed
     */
    java.util.Set<String> kept(final String project, final String id) {
        return refused(project, id, () -> analyses(project).kept(id));
    }

    /**
     * Answers the issues an analysis was made for.
     *
     * @param project the project's checked name
     * @param id the analysis's id
     * @return the issues its stories held when it was made
     */
    List<String> issues(final String project, final String id) {
        return issues(view(project, id));
    }

    /**
     * The analysis module as the project's work run uses it for a plan's draft.
     *
     * @param project the project's checked name
     * @return the module over the project's analyses, none in the mock mode
     */
    public org.fuin.porelo.planner.core.DraftAnalyses ofDraft(final String project) {
        // The mock mode serves the window's mock board alone, with no analysis.
        return ports.mock()
                ? org.fuin.porelo.planner.core.DraftAnalyses.NONE
                : new DraftAnalysesOver(this, project);
    }

    /**
     * Makes the draft's analysis of its stories with its order, ending first the one it had of
     * other stories; starts nothing.
     *
     * @param project the project's checked name
     * @param draft the draft's id
     * @param stories the draft's stories, none for a draft of issues of no story alone
     * @return the analysis's id, or null where the draft holds no story
     */
    @Nullable String makeOfDraft(
            final String project, final String draft, final List<String> stories) {
        // One make at a time per project, so two changes of a draft leave one live analysis.
        synchronized (makes.computeIfAbsent(project, any -> new Object())) {
            return refused(
                    project,
                    null,
                    () -> {
                        final Analyses analyses = analyses(project);
                        final @Nullable String standing =
                                analyses.ofExtension(DraftOrder.keyOf(draft));
                        if (standing != null) {
                            if (covers(project, standing, stories)) {
                                return standing;
                            }
                            end(project, standing);
                        }
                        if (stories.isEmpty()) {
                            return null;
                        }
                        return analyses.make(
                                        new Scope(stories, order(project, draft)),
                                        new Seen(Map.of()))
                                .id();
                    });
        }
    }

    /**
     * The draft's analysis that stands, not ended.
     *
     * @param project the project's checked name
     * @param draft the draft's id
     * @return its id, or null for none
     */
    @Nullable String analysisOfDraft(final String project, final String draft) {
        return refused(project, null, () -> analyses(project).ofExtension(DraftOrder.keyOf(draft)));
    }

    /**
     * Whether an analysis analyzes exactly these stories, in any order.
     *
     * @param project the project's checked name
     * @param id the analysis's id
     * @param stories the stories
     * @return true where it analyzes those and no others
     */
    boolean covers(final String project, final String id, final List<String> stories) {
        final java.util.Set<String> analyzed = new java.util.HashSet<>();
        view(project, id).stories().forEach(story -> analyzed.add(story.id()));
        return analyzed.equals(java.util.Set.copyOf(stories));
    }

    /**
     * Ends an analysis whose run or draft is gone: its agents stop, its key stock ends, and it
     * takes no more answers.
     *
     * @param project the project's checked name
     * @param id the analysis's id
     */
    void end(final String project, final String id) {
        refused(
                project,
                id,
                () -> {
                    analyses(project).end(id);
                    return null;
                });
        endStock(project, id);
    }

    private DraftOrder order(final String project, final String draft) {
        return new DraftOrder(
                draft,
                () -> projects.work(project),
                (analysis, stories) -> covers(project, analysis, stories),
                projects::installationForPlans);
    }

    /** Ends an analysis's key stock now; where Porelo does not answer, the next polls do. */
    private void endStock(final String project, final String id) {
        ports.stocks().ended(project, StockPurposes.analysis(id));
        ports.stocks().pass();
    }

    private Analyses analyses(final String project) {
        final Analyses analyses = held.computeIfAbsent(project, this::opening);
        // Outside the map's hold: a revision left unformed applies the draft's order through the
        // work run, which may itself ask for the project's analyses.
        if (resumed.add(project)) {
            try {
                analyses.resume();
            } catch (final RuntimeException failed) {
                resumed.remove(project);
                LOG.warn(
                        "The analyses of {} could not form the revisions a stop left: {}",
                        LogText.of(project),
                        LogText.of(String.valueOf(failed.getMessage())));
            }
        }
        return analyses;
    }

    private Analyses opening(final String project) {
        // A start reads its stories first, and names the stories and each lane's repository from
        // that same read.
        final AtomicReference<@Nullable Board> read = new AtomicReference<>();
        return new Analyses(
                new org.fuin.porelo.planner.analysis.Board() {
                    @Override
                    public List<Story> stories(final List<String> stories) {
                        final Board now = projects.given(project).store().board();
                        read.set(now);
                        return AnalysisService.stories(now, stories);
                    }

                    @Override
                    public Measured measured(final List<String> ids) {
                        final Board now = projects.given(project).store().board();
                        read.set(now);
                        final List<Story> stories = AnalysisService.stories(now, ids);
                        return new Measured(stories, taken(now, stories));
                    }

                    @Override
                    public java.util.Set<String> closed(final Collection<String> issues) {
                        return AnalysisService.closed(
                                projects.given(project).store().board(), issues);
                    }

                    @Override
                    public boolean standsOpen(final String text, final String words) {
                        return BodySections.read(text).standsOpen(words);
                    }

                    @Override
                    public @Nullable String refusal(
                            final org.fuin.porelo.planner.analysis.Result.Proposal proposal) {
                        // Asked while the analysis is held, so the board its agents were given is
                        // taken, and the tracker asked only where none was read since the start.
                        final @Nullable Board given = read.get();
                        return AnalysisSaves.refusal(
                                given == null ? projects.given(project).store().board() : given,
                                proposal);
                    }
                },
                new WorkRules() {
                    @Override
                    public Rules analysis() {
                        return rules(work(project));
                    }

                    @Override
                    public @Nullable String own() {
                        return ReleaseRepositories.ownRepository(
                                projects.given(project).store().board());
                    }
                },
                ports.tasks(
                        project,
                        name -> role(work(project), name),
                        () -> {
                            final @Nullable Board now = read.get();
                            return now == null ? keys(project) : RepositoryKeys.of(now);
                        },
                        story -> {
                            final @Nullable Board now = read.get();
                            return now == null ? story : TaskNames.number(now, story);
                        }),
                new Writes(project),
                ports.journal(project),
                clock,
                () -> "a" + UUID.randomUUID().toString().replace("-", "").substring(0, 20),
                // Made for any key of a draft's order, also one a restart reads, without asking
                // the work run: the order reaches its draft only when it applies.
                key -> {
                    final @Nullable String draft = DraftOrder.draftOf(key);
                    return draft == null ? null : order(project, draft);
                },
                id ->
                        told.execute(
                                () -> {
                                    changes.changedAside(project);
                                    // An agent may have started, whose record is not read yet.
                                    projects.taskReported(project);
                                }));
    }

    private Work work(final String project) {
        return projects.work(project).rules().current();
    }

    /**
     * The analysis's rules the work rules give, the built-in ones where none were read.
     *
     * @param work the work rules
     * @return the analysis's rules
     */
    static Rules rules(final Work work) {
        final Work.AnalysisRules analysis =
                work.analysis() == null ? WorkReader.builtInAnalysis() : work.analysis();
        final List<Rules.Reviewer> reviewers = new ArrayList<>();
        for (final Work.Reviewer reviewer : analysis.reviewers()) {
            reviewers.add(
                    new Rules.Reviewer(
                            reviewer.name(),
                            reviewer.role().name(),
                            reviewer.agent(),
                            reviewer.model()));
        }
        return new Rules(
                work.plan() == null ? Map.of() : work.plan().owners(),
                new Rules.Agent(
                        analysis.lane().role().name(),
                        analysis.lane().agent(),
                        analysis.lane().model()),
                reviewers,
                analysis.hours(),
                analysis.tokensPerIssue(),
                offers(work, analysis));
    }

    /**
     * Each agent program the project's work rules name, once, with the model first named for it:
     * the analysis's lane and reviewers, then the models of the rules in the file's order.
     */
    private static List<Rules.Offer> offers(final Work work, final Work.AnalysisRules analysis) {
        final Map<String, String> models = new LinkedHashMap<>();
        if (!WorkReader.carried(analysis.lane())) {
            models.put(analysis.lane().agent(), analysis.lane().model());
        }
        analysis.reviewers()
                .forEach(reviewer -> models.putIfAbsent(reviewer.agent(), reviewer.model()));
        for (final org.fuin.porelo.planner.core.WorkRule rule : work.rules().values()) {
            rule.models().forEach(models::putIfAbsent);
        }
        return models.entrySet().stream()
                .map(each -> new Rules.Offer(each.getKey(), each.getValue()))
                .toList();
    }

    /** The role a role name stands for: the analysis's own first, then the project's. */
    static @Nullable Role role(final Work work, final String name) {
        final Work.AnalysisRules analysis =
                work.analysis() == null ? WorkReader.builtInAnalysis() : work.analysis();
        if (analysis.lane().role().name().equals(name)) {
            return analysis.lane().role();
        }
        for (final Work.Reviewer reviewer : analysis.reviewers()) {
            if (reviewer.role().name().equals(name)) {
                return reviewer.role();
            }
        }
        return work.roles().get(name);
    }

    /** Refuses stories with no issue left to analyze, whose pre-analysis finds their first ones. */
    private static void haveIssues(final Board now, final List<String> stories) {
        final List<String> empty = stories.stream().filter(now::noIssueLeft).toList();
        if (!empty.isEmpty()) {
            throw new AnalysisRefusal(
                    AnalysisRefusal.Code.NOT_ACCEPTABLE,
                    "A story with no issue left is not analyzed; its pre-analysis finds its first"
                            + " issues: "
                            + String.join(", ", empty)
                            + ".",
                    empty);
        }
    }

    /** The stories as the board holds them now, each with its issues. */
    private static List<Story> stories(final Board now, final List<String> ids) {
        final List<Story> stories = new ArrayList<>();
        for (final String id : ids) {
            final org.fuin.porelo.planner.store.Story story =
                    now.story(id)
                            .orElseThrow(
                                    () ->
                                            new AnalysisRefusal(
                                                    AnalysisRefusal.Code.UNKNOWN_STORY,
                                                    "The story " + id + " is not on the board.",
                                                    List.of(id)));
            final List<Story.Issue> issues = new ArrayList<>();
            for (final String issueId : story.issues()) {
                now.issue(issueId).map(AnalysisService::given).ifPresent(issues::add);
            }
            stories.add(new Story(story.id(), story.title(), story.version().value(), issues));
        }
        return stories;
    }

    /** What the board's finished issues took, for each of the stories' issues and repositories. */
    private static Taken taken(final Board now, final List<Story> stories) {
        final Map<String, Map<String, List<Double>>> minutes = Velocity.samples(now);
        final Map<String, Map<String, List<Double>>> tokens = Velocity.tokens(now);
        final Map<String, List<Taken.Size>> sizes = new LinkedHashMap<>();
        final Map<String, Taken.Nearest> nearest = new LinkedHashMap<>();
        final NearestIssue like = new NearestIssue(now);
        for (final Story story : stories) {
            for (final Story.Issue issue : story.issues()) {
                sizes.computeIfAbsent(
                        issue.repository(),
                        repository ->
                                Fields.SIZES.stream()
                                        .map(
                                                size ->
                                                        new Taken.Size(
                                                                size,
                                                                figures(minutes, repository, size),
                                                                figures(tokens, repository, size)))
                                        .toList());
                now.issue(issue.id())
                        .flatMap(like::of)
                        .ifPresent(
                                found ->
                                        nearest.put(
                                                issue.id(),
                                                new Taken.Nearest(
                                                        found.id(),
                                                        found.title(),
                                                        found.size(),
                                                        found.minutes(),
                                                        found.tokens())));
            }
        }
        return new Taken(sizes, nearest);
    }

    private static Taken.@Nullable Figures figures(
            final Map<String, Map<String, List<Double>>> samples,
            final String repository,
            final String size) {
        final Velocity.Figures figures = Velocity.figures(samples, repository, size);
        final @Nullable Double median = figures.median();
        final @Nullable Double p80 = figures.p80();
        if (median == null || p80 == null) {
            return null;
        }
        final boolean own = figures.source() == Velocity.Source.REPOSITORY;
        return new Taken.Figures(own, own ? figures.own() : figures.project(), median, p80);
    }

    /** An issue as an analysis is given it: its estimate in whole minutes. */
    private static Story.Issue given(final Issue issue) {
        final Double held = issue.estimate();
        final Integer estimate = held == null ? null : (int) Math.round(held);
        final Double exact = held == null || held == Math.rint(held) ? null : held;
        return new Story.Issue(
                issue.id(),
                issue.title(),
                issue.repository(),
                issue.text(),
                issue.size(),
                estimate,
                issue.version().value(),
                exact);
    }

    /** The issues that stand in a closed state. */
    private static java.util.Set<String> closed(final Board now, final Collection<String> ids) {
        final java.util.Set<String> closed = new java.util.HashSet<>();
        for (final String id : ids) {
            now.issue(id)
                    .filter(issue -> now.workflow().closed().contains(issue.state()))
                    .ifPresent(issue -> closed.add(id));
        }
        return closed;
    }

    /** What the person accepted, written through the board's own writes, each read anew first. */
    private final class Writes implements IssueWrites {

        private final String project;

        Writes(final String project) {
            this.project = project;
        }

        private AnalysisSaves saves() {
            final BoardProjects.Given given = projects.given(project).board();
            return new AnalysisSaves(given, board.queue(project, given.store()), Writes::said);
        }

        @Override
        public List<Difference> differences(
                final Map<String, Map<Part, String>> writes, final Map<String, Known> known) {
            return Differences.of(projects.given(project).store().board(), writes, known);
        }

        @Override
        public Saved save(
                final String save, final List<Write> writes, final @Nullable Shown shown) {
            try {
                return saves().save(save, writes, shown);
            } finally {
                changes.saved(project);
            }
        }

        @Override
        public List<Outcome> settled(
                final String save,
                final Map<String, java.util.Optional<Result.Proposal>> writes,
                final java.util.Set<String> others) {
            return saves().settled(save, writes, others);
        }

        @Override
        public Map<String, String> moves(final Moving moving) {
            try {
                return projects.work(project)
                        .acceptedMoves(
                                moving.analysis(),
                                moving.extension() == null ? List.of() : moving.issues(),
                                moving.kept());
            } catch (final RuntimeException unread) {
                unmoved(moving, unread);
                return Map.of();
            }
        }

        /**
         * Moves on the issues of the runs whose working state asked for the analysis, and those of
         * a draft's analysis that wait where an analysis takes from. Moves that fail are told and
         * tried again on the analyses' poll and at the project's opening.
         */
        @Override
        public void move(final Moving moving) {
            try {
                for (final String story : moving.stories()) {
                    projects.work(project).analysisAccepted(story);
                }
                if (moving.extension() != null) {
                    projects.work(project)
                            .draftAnalysisAccepted(moving.analysis(), moving.issues());
                }
            } catch (final RuntimeException unmoved) {
                unmoved(moving, unmoved);
            }
        }

        private void unmoved(final Moving moving, final RuntimeException why) {
            LOG.warn(
                    "The issues of the accepted analysis {} of {} were not moved on yet: {}",
                    LogText.of(moving.analysis()),
                    LogText.of(project),
                    LogText.of(String.valueOf(why.getMessage())));
        }

        /** The words of a refusal of the board, or that the save failed. */
        private static String said(final Throwable refused) {
            return refused instanceof StoreException
                            || refused instanceof Moves.Refused
                            || refused instanceof Refusal
                            || refused instanceof WorkRefusal
                    ? words((RuntimeException) refused)
                    : HeldReasons.of("NotOffered", "", refused.getClass().getSimpleName());
        }

        /** The code and words of the board's refusal, with the line or part it names. */
        private static String words(final RuntimeException refused) {
            if (refused instanceof AnalysisRefusal) {
                return String.valueOf(refused.getMessage());
            }
            final org.fuin.porelo.contracts.planner.TrackerProblem problem =
                    refused instanceof StoreException store
                            ? Problems.answer(store, changed -> List.of())
                            : Problems.answer(refused);
            final String words = problem.title() + ": " + problem.detail();
            if (refused instanceof Refusal dated && dated.name().equals(BoardTextChecks.DATED)) {
                final Map<String, Object> named = dated.parameters();
                return words
                        + " "
                        + named.get("part")
                        + " line "
                        + named.get("line")
                        + ": "
                        + named.get("text");
            }
            final @Nullable String part =
                    refused instanceof Moves.Refused edit ? edit.parameters().get("part") : null;
            return part == null || part.isEmpty() ? words : words + " (" + part + ")";
        }

        /**
         * Judges, as the board's own writes do, every edit the acceptance writes into each issue,
         * in order and each on the text the one before leaves, and every proposal over the board as
         * the acceptance would leave it, writing nothing: what the board would refuse refuses the
         * acceptance, one reason for each issue and each proposal.
         */
        @Override
        public List<String> check(final IssueWrites.Whole whole) {
            final Board now = projects.given(project).store().board();
            final List<String> refused = new ArrayList<>();
            whole.issues()
                    .forEach(
                            (issue, accepted) -> {
                                final String why = refusal(now, issue, accepted);
                                if (why != null) {
                                    refused.add(issue + ": " + why);
                                }
                            });
            refused.addAll(ProposalChecks.refused(now, whole, Writes::words));
            return refused;
        }

        /**
         * Why an issue does not take what the acceptance writes into it and what helps, or null.
         */
        private static @Nullable String refusal(
                final Board now, final String issue, final IssueWrites.Accepted accepted) {
            final Result.IssueAnalysis analysis = accepted.analysis();
            if (analysis != null) {
                try {
                    judged(now, issue, analysis, List.of(), List.of());
                    if (analysis.size() != null || analysis.estimate() != null) {
                        Edits.fields(
                                now,
                                issue,
                                AnalysisSaves.fields(analysis.size(), analysis.estimate()));
                    }
                } catch (final Moves.Refused | Refusal cannot) {
                    return "its analysis cannot be written into it. "
                            + sentence(cannot)
                            + " Reject this analysis, then accept the analysis again.";
                }
            }
            try {
                judged(now, issue, analysis, accepted.decisions(), accepted.answered());
                return null;
            } catch (final Moves.Refused | Refusal cannot) {
                return "your decision cannot be written into it. "
                        + sentence(cannot)
                        + " Change the issue's text on the board, then accept the analysis again.";
            }
        }

        private static String sentence(final RuntimeException cannot) {
            final String words = words(cannot);
            return words.endsWith(".") ? words : words + ".";
        }

        /** Refuses an edit for all the board's own write of it is refused for. */
        private static void judged(
                final Board now,
                final String issue,
                final Result.@Nullable IssueAnalysis analysis,
                final List<String> decisions,
                final List<String> answered) {
            final String text = now.issue(issue).map(Issue::text).orElse("");
            final TextEdit edit = AnalysisSaves.edit(text, analysis, decisions, answered);
            if (edit == null) {
                return;
            }
            final TextEdit checked = Edits.text(now, issue, edit);
            AnalysisSaves.judge(issue, text, checked, answered);
            try {
                BodySections.edited(issue, text, checked, now.takes().mostText());
            } catch (final TextEdit.Refused cannot) {
                throw Edits.refused(cannot, "");
            }
        }
    }

    // -- Refusals --

    /** Runs a call of the module, its refusals and Porelo's silence answered as the planner's. */
    private <T> T refused(
            final String project,
            final @Nullable String id,
            final java.util.function.Supplier<T> call) {
        try {
            return call.get();
        } catch (final AnalysisRefusal refusal) {
            throw refusal(project, id, refusal);
        } catch (final AnalysisStartRefused refused) {
            throw startRefused(project, id, refused.refusal());
        } catch (final TaskRecords.Unanswered unanswered) {
            throw poreloUnreachable(project, String.valueOf(unanswered.getMessage()));
        }
    }

    static Refusal refusal(
            final String project, final @Nullable String id, final AnalysisRefusal refusal) {
        final Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("project", project);
        final String detail = String.valueOf(refusal.getMessage());
        return switch (refusal.code()) {
            case UNKNOWN_ANALYSIS -> {
                if (id != null) {
                    parameters.put("analysis", id);
                }
                yield new Refusal("NoAnalysis", HttpStatus.NOT_FOUND, detail, parameters);
            }
            case UNKNOWN_STORY -> {
                if (!refusal.reasons().isEmpty()) {
                    parameters.put("story", refusal.reasons().getFirst());
                }
                yield new Refusal("NoStory", HttpStatus.NOT_FOUND, detail, parameters);
            }
            case CHANGED -> {
                parameters.put("reasons", refusal.reasons());
                yield new Refusal("AnalysisChanged", HttpStatus.CONFLICT, detail, parameters);
            }
            default -> {
                if (id != null) {
                    parameters.put("analysis", id);
                }
                parameters.put("code", refusal.code().name());
                if (!refusal.reasons().isEmpty()) {
                    parameters.put("reasons", refusal.reasons());
                }
                yield new Refusal("AnalysisRefused", HttpStatus.CONFLICT, detail, parameters);
            }
        };
    }

    private static Refusal startRefused(
            final String project, final @Nullable String id, final StartRefusal refusal) {
        final Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("project", project);
        if (id != null) {
            parameters.put("analysis", id);
        }
        parameters.put("refusal", WorkAnswers.refusal(refusal));
        return new Refusal(
                "AnalysisStartRefused",
                HttpStatus.CONFLICT,
                "Porelo refused to start an agent of the analysis.",
                parameters);
    }

    private static Refusal poreloUnreachable(final String project, final String detail) {
        return new Refusal(
                "PoreloUnreachable",
                HttpStatus.SERVICE_UNAVAILABLE,
                "Porelo could not be reached: " + detail,
                Map.of("project", project));
    }
}
