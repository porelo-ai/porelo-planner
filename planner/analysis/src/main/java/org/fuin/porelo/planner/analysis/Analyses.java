package org.fuin.porelo.planner.analysis;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.fuin.porelo.planner.analysis.AnalysisRefusal.Code;
import org.fuin.porelo.planner.analysis.AnalysisView.Live;
import org.fuin.porelo.planner.analysis.AnalysisView.Standing;
import org.fuin.porelo.planner.analysis.Event.Kind;
import org.jspecify.annotations.Nullable;

/**
 * Analyzes sets of stories, the same way whether a plan names them or not: an agent per lane and
 * each whole-set reviewer the work rules name give findings, proposals and questions; the person
 * answers them and accepts the analysis; each accepted change forms a new revision every agent
 * reads anew; the analysis stops its agents at its end time or usage bound until the person extends
 * it or analyzes again. Each event is journaled right after the port call it records, so a restart
 * reads back everything a port did; where several port calls are made, each is tried and the first
 * failure is thrown after the parts done are journaled.
 */
public final class Analyses {

    /** The name of the result file every agent writes. */
    public static final String RESULT_FILE = "analysis-result.json";

    /** The fixed first line of a revision notice in an agent's inbox. */
    static final String NOTICE = "Revision %d of the %s, from the planner:";

    /** The fixed last line of a revision notice: an agent it does not touch owes a result too. */
    private static final String NOTICE_ASKS =
            "Hand in your result again with `revision` %d, changed or not: the analysis waits for a"
                    + " result of every agent to this revision.";

    /** How often an agent that rests is asked again for its result to a revision. */
    private static final int MOST_ASKED = 2;

    /** The poll in a row that finds an agent at rest at which it is asked, or given up on. */
    private static final int REST_POLLS = 3;

    /** The poll in a row that cannot read the agents' usage at which they are stopped. */
    private static final int UNREAD_POLLS = 3;

    /** What the person does about two points that cannot stand together. */
    private static final String AGAIN = ", then accept the analysis again.";

    private static final String ONE_OF = " Reject one of them" + AGAIN;

    private static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9-]{0,38}");

    /**
     * Whether a text can name an analysis: 1 to 39 lower-case letters, digits and hyphens, the
     * first no hyphen.
     *
     * @param id the text
     * @return true where it can
     */
    public static boolean named(final String id) {
        return ID.matcher(id).matches();
    }

    private final Board board;
    private final WorkRules rules;
    private final AgentTasks agents;
    private final IssueWrites writes;
    private final Journal journal;
    private final Clock clock;
    private final Supplier<String> ids;
    private final Function<String, @Nullable Extension> extensions;
    private final Consumer<String> changes;
    private final Map<String, State> analyses = new LinkedHashMap<>();

    /** What an acceptance writes under, so no two write side by side; no other call takes it. */
    private final Object writing = new Object();

    /** Why each analysis whose journal cannot be read was left out, by its id. */
    private final Map<String, String> unreadable = new LinkedHashMap<>();

    /**
     * Analyses over their ports, restored from the journal. An analysis whose events cannot be read
     * is left out, and every call that names it fails; the others are read as ever.
     *
     * @param board the board
     * @param rules the work rules
     * @param agents the agents' tasks
     * @param writes the issue writes
     * @param journal the journal
     * @param clock the clock
     * @param ids makes a new analysis's id: 1 to 39 lower-case letters, digits and hyphens
     * @param extensions finds an extension by its key after a restart
     * @param changes told the id of an analysis each time its view changed; it is told while the
     *     analysis is held, so it hands the id on and returns at once
     * @throws IllegalStateException where the journal names an extension nobody finds
     */
    public Analyses(
            final Board board,
            final WorkRules rules,
            final AgentTasks agents,
            final IssueWrites writes,
            final Journal journal,
            final Clock clock,
            final Supplier<String> ids,
            final Function<String, @Nullable Extension> extensions,
            final Consumer<String> changes) {
        this.board = board;
        this.rules = rules;
        this.agents = agents;
        this.writes = writes;
        this.journal = journal;
        this.clock = clock;
        this.ids = ids;
        this.extensions = extensions;
        this.changes = changes;
        for (final String id : journal.analyses()) {
            final List<Event> events;
            try {
                events = journal.events(id);
            } catch (final RuntimeException unread) {
                unreadable.put(id, String.valueOf(unread.getMessage()));
                continue;
            }
            final State state = new State(id);
            for (final Event event : events) {
                state.apply(event);
            }
            analyses.put(id, state);
        }
    }

    /**
     * Makes an analysis of stories at the versions the person saw, and starts nothing: its agents,
     * one per lane and each whole-set reviewer, are known so their keys can be released first.
     *
     * @param scope the stories and the extension
     * @param seen the versions the person saw
     * @return the analysis made
     * @throws AnalysisRefusal where a story changed since it was seen
     */
    public synchronized Made make(final Scope scope, final Seen seen) {
        return make(scope, seen, false);
    }

    /** Makes one that gives plans, and sizes and estimates with them or none. */
    synchronized Made make(final Scope scope, final Seen seen, final boolean sized) {
        final List<Story> stories = board.stories(scope.stories());
        final Map<String, String> shown = new HashMap<>();
        for (final Story story : stories) {
            shown.put(story.id(), story.version());
            story.issues().forEach(issue -> shown.put(issue.id(), issue.version()));
        }
        final Set<String> changed = new TreeSet<>();
        seen.versions()
                .forEach(
                        (item, version) -> {
                            if (!version.equals(shown.get(item))) {
                                changed.add(item);
                            }
                        });
        if (!changed.isEmpty()) {
            throw new AnalysisRefusal(
                    Code.CHANGED,
                    "Stories or issues changed since they were seen.",
                    List.copyOf(changed));
        }
        final String id = ids.get();
        unused(id);
        final Extension extension = scope.extension();
        final String chat = extension == null ? "analysis-" + id : extension.chat();
        final List<Agent> made = agentsOf(stories, rules.analysis(), rules.own());
        final State state = new State(id);
        state.extension = extension;
        record(
                state,
                new Event.Made(
                        now(),
                        stories,
                        seen.versions(),
                        made,
                        chat,
                        extension == null ? null : extension.key(),
                        null,
                        sized,
                        true));
        analyses.put(id, state);
        return new Made(id, chat, made);
    }

    /**
     * The analysis the run of a story would get with the work rules' values. It makes nothing.
     *
     * @param story the story
     * @param issues the issues of the run's order, the only ones it analyzes
     * @return its agents and bounds
     */
    public Proposed proposed(final String story, final List<String> issues) {
        final Rules now = rules.analysis();
        return new Proposed(
                agentsOf(ordered(board.stories(List.of(story)), issues), now, rules.own()),
                now.hoursOrBuiltIn(),
                now.tokensPerIssueOrBuiltIn(),
                now.offers());
    }

    /**
     * Checks the person's choices for the analysis of a story's run and draws its id, making
     * nothing yet.
     *
     * @param story the story
     * @param issues the issues of the run's order
     * @param choices the choices, or null for the proposal as it is
     * @return an id {@link #makeOfRun} takes
     * @throws AnalysisRefusal where the choices do not fit the proposal
     */
    public String checked(
            final String story, final List<String> issues, final @Nullable Choices choices) {
        chosen(proposed(story, issues), choices, issues.size());
        final String id = ids.get();
        synchronized (this) {
            unused(id);
        }
        return id;
    }

    /**
     * Makes the analysis of a story's run under an id drawn before, and starts nothing. It reads
     * the issues of the run's order as the board holds them now, after the run moved them.
     *
     * @param id the id {@link #checked} drew
     * @param story the story
     * @param issues the issues of the run's order, the only ones it analyzes
     * @param choices the person's choices, or null for the proposal as it is
     * @param comment the person's words to every agent, empty for none
     * @param sized whether its agents give each issue's size and estimate and no plan, as an
     *     estimation's do, or its plan and acceptance and no size, as an analysis's do
     * @return the analysis made
     * @throws AnalysisRefusal where the choices do not fit the proposal
     */
    public Made makeOfRun(
            final String id,
            final String story,
            final List<String> issues,
            final @Nullable Choices choices,
            final String comment,
            final boolean sized) {
        final List<Story> stories = ordered(board.stories(List.of(story)), issues);
        final List<Agent> made = chosen(proposed(story, issues), choices, issues.size());
        final String chat = "analysis-" + id;
        synchronized (this) {
            unused(id);
            final State state = new State(id);
            record(
                    state,
                    new Event.Made(
                            now(),
                            stories,
                            Map.of(),
                            made,
                            chat,
                            null,
                            new Event.Order(
                                    choices == null ? null : choices.hours(),
                                    choices == null ? null : choices.tokensPerIssue(),
                                    comment.strip()),
                            sized,
                            !sized));
            analyses.put(id, state);
        }
        return new Made(id, chat, made);
    }

    private void unused(final String id) {
        if (!ID.matcher(id).matches() || analyses.containsKey(id) || unreadable.containsKey(id)) {
            throw new IllegalStateException("The id " + id + " cannot name a new analysis.");
        }
    }

    /** The stories with the named issues alone. */
    private static List<Story> ordered(final List<Story> stories, final Collection<String> issues) {
        return stories.stream()
                .map(
                        story ->
                                new Story(
                                        story.id(),
                                        story.title(),
                                        story.version(),
                                        story.issues().stream()
                                                .filter(issue -> issues.contains(issue.id()))
                                                .toList()))
                .toList();
    }

    /** The proposed agents with the person's choices put over them by name. */
    private static List<Agent> chosen(
            final Proposed proposed, final @Nullable Choices choices, final int issues) {
        if (choices == null) {
            return proposed.agents();
        }
        bounds(choices.hours(), choices.tokensPerIssue());
        bound(choices.tokensPerIssue(), issues);
        final Map<String, Choices.Choice> byName = new HashMap<>();
        for (final Choices.Choice choice : choices.agents()) {
            if (byName.put(choice.name(), choice) != null) {
                throw new AnalysisRefusal(
                        Code.AGENTS, "The agent " + choice.name() + " is chosen twice.");
            }
        }
        final List<Agent> agents = new ArrayList<>();
        for (final Agent agent : proposed.agents()) {
            final Choices.Choice choice = byName.remove(agent.name());
            if (choice == null) {
                throw new AnalysisRefusal(
                        Code.AGENTS, "The choices leave out the agent " + agent.name() + ".");
            }
            if (proposed.offered(agent).stream()
                    .noneMatch(offer -> offer.agent().equals(choice.agent()))) {
                throw new AnalysisRefusal(
                        Code.NOT_OFFERED,
                        "The project names no agent "
                                + choice.agent()
                                + ", which was chosen for "
                                + agent.name()
                                + ".");
            }
            agents.add(
                    new Agent(
                            agent.name(),
                            agent.kind(),
                            agent.repositories(),
                            agent.wholeProject(),
                            agent.role(),
                            choice.agent(),
                            choice.model(),
                            choice.effort()));
        }
        if (!byName.isEmpty()) {
            throw new AnalysisRefusal(
                    Code.AGENTS,
                    "The analysis has no agent " + byName.keySet().iterator().next() + ".");
        }
        return agents;
    }

    private static void bounds(final int hours, final long tokensPerIssue) {
        if (hours < 1 || hours > 168 || tokensPerIssue < 1) {
            throw new AnalysisRefusal(
                    Code.BOUNDS, "The hours are 1 to 168 and the tokens per issue above 0.");
        }
    }

    private static long bound(final long tokensPerIssue, final int issues) {
        try {
            return Math.multiplyExact(tokensPerIssue, Math.max(1, issues));
        } catch (final ArithmeticException tooLarge) {
            throw new AnalysisRefusal(
                    Code.BOUNDS, "The usage bound is too large for the analysis's issues.");
        }
    }

    /**
     * How long a start of the analysis's agents runs now: what the person chose for its run, else
     * the work rules' hours.
     *
     * @param id the analysis
     * @return the hours
     */
    public int startHours(final String id) {
        final Rules now = rules.analysis();
        synchronized (this) {
            return state(id).ownBounds(now).hours();
        }
    }

    /**
     * How the analysis stands for the person: the one answer every page gives.
     *
     * @param id the analysis
     * @return its standing, or null once it is accepted or ended
     */
    public synchronized @Nullable AnalysisStanding standing(final String id) {
        return state(id).standing();
    }

    /**
     * Every analysis neither accepted nor ended.
     *
     * @return them, in the order they were made
     */
    public synchronized List<Open> open() {
        final List<Open> open = new ArrayList<>();
        for (final State state : analyses.values()) {
            final AnalysisStanding standing = state.standing();
            if (standing != null) {
                open.add(
                        new Open(
                                state.id,
                                state.storyIds(),
                                standing,
                                state.since,
                                state.order != null,
                                List.copyOf(state.tasks.values()),
                                state.extensionKey));
            }
        }
        return open;
    }

    /**
     * An agent's task.
     *
     * @param task the task
     * @param since when its analysis first started its agents
     * @param over whether its agent ended
     */
    public record Ran(Task task, Instant since, boolean over) {}

    /**
     * The task of each agent of every analysis, also of those accepted or ended.
     *
     * @return the tasks, in the order their analyses were made
     */
    public synchronized List<Ran> ran() {
        final List<Ran> ran = new ArrayList<>();
        for (final State state : analyses.values()) {
            state.tasks.forEach(
                    (agent, task) ->
                            ran.add(
                                    new Ran(
                                            task,
                                            state.firstStart,
                                            state.live(agent) == AnalysisView.Live.ENDED)));
        }
        return ran;
    }

    /**
     * Refuses a call on an analysis whose agents are being started, for a caller that asks for more
     * before its start; the start itself judges it again, since another can begin in between.
     *
     * @param id the analysis
     * @throws AnalysisRefusal {@code STARTED} while its agents are being started
     */
    public synchronized void requireNotStarting(final String id) {
        state(id).requireNotStarting();
    }

    /**
     * Whether the agents of any analysis are being started now.
     *
     * @return true while a start goes on
     */
    public synchronized boolean starting() {
        return analyses.values().stream().anyMatch(state -> state.starting);
    }

    /**
     * Starts every agent of a made analysis in its chat, with the bounds the person chose for its
     * run, else the work rules'.
     *
     * @param id the analysis
     * @return each agent's task, by the agent's name
     */
    public Map<String, Task> start(final String id) {
        return startAll(
                id,
                Event.Why.START,
                state -> {
                    if (state.started) {
                        throw new AnalysisRefusal(
                                Code.STARTED, "The analysis's agents were started already.");
                    }
                    return state.ownBounds(rules.analysis());
                });
    }

    /**
     * Reads every agent's newest result and checks the bounds: at the end time or the usage bound
     * every agent's task is stopped. The bounds are checked even where a task could not be read. A
     * poll that cannot read the usage leaves the agents running until the end time; the third such
     * poll in a row stops them as at the usage bound. Porelo is read and the tasks are stopped
     * while the analysis is not held, so a slow answer keeps nobody from reading or answering it;
     * what was read is taken only where the analysis's agents were neither replaced nor accepted
     * meanwhile. While an acceptance writes, a poll records and stops nothing of the analysis, but
     * a bound whose stops went out as the acceptance began is recorded. Each task whose Stop failed
     * before is stopped again. An agent whose task ended by itself without a finished result is no
     * longer called running; a poll that cannot read which tasks ended changes nothing of that. One
     * that rests without a result to a revision formed since its newest one is asked for it again.
     *
     * @param id the analysis
     */
    public void poll(final String id) {
        finishEnd(id);
        final Failures failures = new Failures();
        final boolean over;
        final boolean writing;
        synchronized (this) {
            final State state = state(id);
            over = state.closed();
            writing = !over && (state.accepting || state.stopping);
        }
        if (!writing) {
            settleStarts(id, failures);
            stopLeft(id, failures);
        }
        if (over) {
            failures.throwFirst();
            return;
        }
        final Map<String, Task> tasks;
        final List<Task> counted;
        final int starts;
        final Instant since;
        final boolean bounded;
        final int revision;
        final Set<String> uncovered;
        synchronized (this) {
            final State state = state(id);
            if (!state.started
                    || state.closed()
                    || state.accepting
                    || state.starting
                    || state.stopping) {
                failures.throwFirst();
                return;
            }
            tasks = new LinkedHashMap<>(state.tasks);
            counted = state.counted();
            starts = state.starts;
            since = state.firstStart;
            bounded = state.stoppedBy == null;
            revision = state.revision;
            uncovered = state.uncovered();
        }
        settleLeft(id, failures);
        // Before the results, so one handed in just before the end is taken in the same poll.
        final Gone gone = new Gone();
        if (bounded) {
            failures.run(() -> gone.doing = agents.doing(tasks.values()));
        }
        final Map<String, AgentTasks.Newest> read = new LinkedHashMap<>();
        tasks.forEach((agent, task) -> failures.run(() -> read.put(agent, agents.newest(task))));
        final Closed closed = new Closed();
        failures.run(() -> closed.issues = closed(uncovered));
        final Usage usage = new Usage();
        if (bounded) {
            failures.run(() -> usage.all = agents.usage(counted, since));
        }
        final List<Runnable> tells = new ArrayList<>();
        Event.@Nullable Bound reached = null;
        long reachedAt = 0;
        synchronized (this) {
            final State state = state(id);
            if (state.starts == starts
                    && !state.closed()
                    && !state.accepting
                    && !state.starting
                    && !state.stopping) {
                final Set<String> closedNow = closed.issues;
                boolean found = closedNow != null && !closedNow.equals(state.closedIssues);
                if (closedNow != null) {
                    state.closedIssues = closedNow;
                }
                for (final Map.Entry<String, AgentTasks.Newest> entry : read.entrySet()) {
                    final String agent = entry.getKey();
                    final AgentTasks.Newest newest = entry.getValue();
                    found |= !Objects.equals(state.found.get(agent), newest.found());
                    if (newest.found() == null) {
                        state.found.remove(agent);
                    } else {
                        state.found.put(agent, newest.found());
                    }
                    final String content = newest.content();
                    if (content != null) {
                        failures.run(() -> taken(state, agent, content, tells));
                    }
                }
                final AgentTasks.Doing doing = gone.doing;
                final Set<Task> goneNow = doing == null ? null : doing.ended();
                if (goneNow != null && state.stoppedBy == null && !goneNow.equals(state.over)) {
                    state.over = Set.copyOf(goneNow);
                    state.stands(now());
                    found = true;
                }
                if (state.stoppedBy == null) {
                    state.missed.keySet().stream()
                            .filter(task -> !state.over.contains(task))
                            .forEach(back -> tells.add(() -> tellMissed(state, back)));
                }
                if (bounded && state.stoppedBy == null) {
                    // Porelo owes an answer while it restarts, or a record of a task just started,
                    // so one miss stops nobody; a usage that stays unread is no proof the bound
                    // holds.
                    final Long all = usage.all;
                    state.unreadPolls = all == null ? state.unreadPolls + 1 : 0;
                    final long now = all == null ? state.usage : all - Math.max(0, state.base);
                    found |= now != state.usage;
                    state.usage = now;
                    reached =
                            !now().isBefore(state.end)
                                    ? Event.Bound.END_TIME
                                    : state.unreadPolls >= UNREAD_POLLS || now >= state.bound
                                            ? Event.Bound.USAGE
                                            : null;
                    reachedAt = now;
                }
                // A revision formed by this poll reached no agent before its rest was read.
                if (doing != null
                        && reached == null
                        && state.stoppedBy == null
                        && state.revision == revision) {
                    found |= askResting(state, doing.resting(), tells);
                }
                if (found) {
                    changes.accept(id);
                }
            }
        }
        tells.forEach(failures::run);
        if (reached != null) {
            final Event.Bound bound = reached;
            final long at = reachedAt;
            final List<Task> left = stopOnce(id, tasks.values(), failures);
            failures.run(
                    () -> {
                        synchronized (this) {
                            final State state = state(id);
                            if (state.starts == starts
                                    && !state.closed()
                                    && state.stoppedBy == null) {
                                // Also while an acceptance writes: the agents are stopped, which
                                // must show where that acceptance fails.
                                record(state, new Event.BoundReached(now(), bound, at, left));
                            }
                        }
                    });
        }
        failures.throwFirst();
    }

    /** Polls every analysis that runs; one that fails does not keep the others from their poll. */
    public void pollAll() {
        final Failures failures = new Failures();
        for (final String id : ids()) {
            failures.run(() -> poll(id));
        }
        failures.throwFirst();
    }

    /**
     * Takes an agent's newest result: a newer one replaces its older one, and a refused one is kept
     * as that agent's refused result with its faults, which the agent is told. One given while an
     * acceptance writes is kept, the newest of each agent, and taken once the acceptance failed;
     * one given while the agents are started is taken once that is over, unless they were started
     * anew, whose results the next poll reads.
     *
     * @param id the analysis
     * @param agent the agent's name
     * @param file the result file's text
     */
    public synchronized void resultGiven(final String id, final String agent, final String file) {
        final State state = state(id);
        if (state.starting && state.agents.stream().anyMatch(each -> each.name().equals(agent))) {
            state.meanwhile.put(agent, file);
            return;
        }
        if (!state.started) {
            throw new AnalysisRefusal(Code.NOT_STARTED, "The analysis's agents are not started.");
        }
        if (state.closed() || state.stopping) {
            return;
        }
        if (state.accepting) {
            known(state, agent);
            state.meanwhile.put(agent, file);
            return;
        }
        final List<Runnable> tells = new ArrayList<>();
        taken(state, agent, file, tells);
        final Failures failures = new Failures();
        tells.forEach(failures::run);
        failures.throwFirst();
    }

    /**
     * The person's answer to one point; Discuss also takes a question to the person. A blocking
     * finding once accepted may still be rejected, which lifts it, and so may an issue's analysis,
     * also one its agent left out of a newer result, which the acceptance then leaves out. An
     * accepted proposal is written while the analysis is not held.
     *
     * @param id the analysis
     * @param key the point's or question's key, as the view names it
     * @param answer the answer
     */
    public void answer(final String id, final String key, final Answer answer) {
        final PointRef proposal = answered(id, key, answer);
        if (proposal != null) {
            savePoints(id, List.of(proposal), false);
        }
    }

    /** Takes an answer; one that accepts a proposal is answered with it, to be written. */
    private synchronized @Nullable PointRef answered(
            final String id, final String key, final Answer answer) {
        final State state = open(id);
        final PointRef point = point(state, key);
        if (point == null) {
            final QuestionRef question = question(state, key);
            if (question == null || !(answer instanceof Answer.Discuss)) {
                throw new AnalysisRefusal(
                        Code.UNKNOWN_POINT, "The analysis has no point " + key + ".");
            }
            if (state.answerOf(question) != null) {
                throw new AnalysisRefusal(Code.ANSWERED, "The question was answered already.");
            }
            discuss(state, question.agent(), question.key(), question(question), null);
            return null;
        }
        final Event.Answered earlier = state.answerOf(point);
        final boolean liftable =
                earlier != null
                        && earlier.kind() == Kind.ACCEPTED
                        && answer instanceof Answer.Reject
                        && (point.point() instanceof Result.IssueAnalysis
                                || point.point() instanceof Result.Finding finding
                                        && finding.blocks());
        if (earlier != null && earlier.kind() != Kind.DISCUSSED && !liftable) {
            throw new AnalysisRefusal(Code.ANSWERED, "The point was answered already.");
        }
        if (state.saves(point.key())) {
            throw new AnalysisRefusal(
                    Code.NOT_ACCEPTABLE,
                    "The point was accepted, and nobody can tell yet whether it is saved.");
        }
        switch (answer) {
            case Answer.Accept accept -> {
                if (point.point() instanceof Result.Proposal) {
                    begin(state, null);
                    return point;
                }
                accepted(state, new Event.Taken(point.key(), point.point()), null, null);
            }
            case Answer.Reject reject ->
                    record(
                            state,
                            new Event.Answered(
                                    now(),
                                    point.key(),
                                    Kind.REJECTED,
                                    reject.reason().strip(),
                                    null,
                                    null,
                                    point.point()));
            case Answer.Discuss discuss ->
                    discuss(state, point.agent(), point.key(), words(point.point()), point.point());
        }
        return null;
    }

    /**
     * The person's answers to one block of questions: each goes to the journal and into the asking
     * agent's inbox; a question left out stays open. An answer is written into its question's
     * issues at the acceptance and cannot be changed later, so what it would write is judged first.
     * Answers that did not reach their agent go to it with the next block.
     *
     * @param id the analysis
     * @param answers the answers
     * @param judge refuses, by throwing, a question's key and the decision its answer would write;
     *     nothing of the block is recorded then
     * @return the keys of the questions answered already, in the order given: what the block says
     *     to them is dropped, and the answer given before stands
     */
    public synchronized List<String> answerQuestions(
            final String id,
            final List<QuestionAnswer> answers,
            final BiConsumer<String, String> judge) {
        final State state = open(id);
        final Set<String> keys = new HashSet<>();
        final List<String> already = new ArrayList<>();
        final List<QuestionAnswer> taken = new ArrayList<>();
        final Map<String, List<String>> told = new TreeMap<>();
        for (final QuestionAnswer answer : answers) {
            final QuestionRef question = question(state, answer.question());
            if (question == null) {
                throw new AnalysisRefusal(
                        Code.UNKNOWN_POINT,
                        "The analysis has no question " + answer.question() + ".");
            }
            if (!keys.add(answer.question())) {
                throw new AnalysisRefusal(
                        Code.ANSWERED,
                        "The question " + answer.question() + " is answered already.");
            }
            Result.Choice choice = null;
            if (answer.choice() != null) {
                choice =
                        question.question().choices().stream()
                                .filter(offered -> offered.id().equals(answer.choice()))
                                .findFirst()
                                .orElse(null);
                if (choice == null) {
                    throw new AnalysisRefusal(
                            Code.UNKNOWN_CHOICE,
                            "The question "
                                    + answer.question()
                                    + " offers no choice "
                                    + answer.choice()
                                    + ".");
                }
            }
            if (state.answerOf(question) != null) {
                already.add(answer.question());
                continue;
            }
            // What is copied from the issue's own text is no new prose, the person's words are.
            final List<String> copied =
                    question.question().open().stream().map(Result.Open::words).toList();
            final String said =
                    decision(question.question(), answer, own -> Quote.without(own, copied));
            judge.accept(answer.question(), said);
            // An open code fence hides what follows it only while the lines stand apart.
            final String written = oneLine(said);
            if (!written.equals(said)) {
                judge.accept(answer.question(), written);
            }
            taken.add(new QuestionAnswer(question.key(), answer.choice(), answer.words()));
            told.computeIfAbsent(question.agent(), any -> new ArrayList<>())
                    .add(answered(question.question(), choice, answer.words()));
        }
        if (!taken.isEmpty()) {
            record(state, new Event.QuestionsAnswered(now(), taken));
        }
        if (state.running()) {
            state.tasks.forEach(
                    (agent, task) -> {
                        final List<String> owed = state.untold.remove(task);
                        if (owed != null) {
                            told.computeIfAbsent(agent, any -> new ArrayList<>()).addAll(0, owed);
                        }
                    });
            final Failures failures = new Failures();
            told.forEach(
                    (agent, lines) ->
                            failures.run(
                                    () -> {
                                        final Task task =
                                                Objects.requireNonNull(state.tasks.get(agent));
                                        state.untold.put(task, lines);
                                        tell(
                                                state,
                                                task,
                                                "The person answered your questions:\n"
                                                        + String.join("\n", lines));
                                        state.untold.remove(task);
                                    }));
            failures.throwFirst();
        }
        return already;
    }

    /**
     * Accepts every point not yet accepted or rejected, of the issues and across issues. They are
     * judged together first, the issue analyses among them, and one that cannot be applied refuses
     * the call with nothing written; then the proposals are written as one save, and those that
     * stand form one new revision. A next try writes only what is missing.
     *
     * @param id the analysis
     */
    public void acceptAll(final String id) {
        final List<PointRef> points;
        synchronized (this) {
            final State state = open(id);
            points =
                    state.points().stream()
                            .filter(
                                    point -> {
                                        final Event.Answered earlier = state.answerOf(point);
                                        return earlier == null || earlier.kind() == Kind.DISCUSSED;
                                    })
                            .toList();
            begin(state, null);
        }
        savePoints(id, points, true);
    }

    /**
     * Writes accepted points as one save, before the acceptance, while the analysis is marked and
     * not held.
     */
    private void savePoints(final String id, final List<PointRef> points, final boolean judged) {
        final State state;
        synchronized (this) {
            state = state(id);
        }
        final Failures failures = new Failures();
        final List<Runnable> tells = new ArrayList<>();
        try {
            final boolean partly = partly(state);
            settledFirst(state, tells);
            final List<Event.Taken> open;
            final Map<String, IssueWrites.Accepted> plans = new LinkedHashMap<>();
            final List<String> cannot = new ArrayList<>();
            synchronized (this) {
                open =
                        points.stream()
                                .filter(point -> !accepted(state, point))
                                .map(point -> new Event.Taken(point.key(), point.point()))
                                .toList();
                if (judged) {
                    cannot.addAll(conflicts(state, points));
                    // Only the acceptance writes an analysis; one it could not is refused here.
                    for (final Event.Taken point : open) {
                        if (point.point() instanceof Result.IssueAnalysis plan) {
                            plans.put(
                                    plan.issue(),
                                    new IssueWrites.Accepted(plan, List.of(), List.of()));
                        }
                    }
                }
            }
            synchronized (writing) {
                if (judged) {
                    final IssueWrites.Whole whole = whole(state, plans, open);
                    if (!whole.changes().isEmpty() || !plans.isEmpty()) {
                        cannot.addAll(writes.check(whole));
                    }
                    refusePoints(cannot, partly);
                }
                final PointSave save =
                        new PointSave(
                                open, Map.of(), state.stands, Set.of(), journal, Analyses::marked);
                saved(state, save, open, null, true, judged, tells);
            }
        } catch (final RuntimeException failed) {
            failures.run(
                    () -> {
                        throw failed;
                    });
        } finally {
            settle(state, failures, tells);
        }
        tells.forEach(failures::run);
        failures.throwFirst();
    }

    private static boolean accepted(final State state, final PointRef point) {
        final Event.Answered answer = state.answers.get(point.key());
        return answer != null
                && answer.kind() == Kind.ACCEPTED
                && point.point().equals(answer.point());
    }

    /** What is judged before a save: the proposals, blockers taken out before those added. */
    private static IssueWrites.Whole whole(
            final State state,
            final Map<String, IssueWrites.Accepted> issues,
            final List<Event.Taken> points) {
        final Extension extension = state.extension;
        return new IssueWrites.Whole(
                issues,
                points.stream()
                        .filter(point -> point.point() instanceof Result.Proposal)
                        .sorted(Comparator.comparingInt(Analyses::order))
                        .map(
                                point ->
                                        new IssueWrites.Change(
                                                point.key(), (Result.Proposal) point.point()))
                        .toList(),
                extension == null ? Map.of() : extension.blockers());
    }

    /**
     * Writes a save and takes each point as accepted of which nothing is missing. The save is
     * journaled with the id of each write before it goes out, so a stop at any moment leaves enough
     * to find out what became of it.
     *
     * @param shown what the save may write over, or null to ask nothing
     * @param named whether a refusal names each write that does not stand; otherwise the board's
     *     own refusal is thrown
     */
    private void saved(
            final State state,
            final PointSave save,
            final List<Event.Taken> points,
            final IssueWrites.@Nullable Shown shown,
            final boolean forming,
            final boolean named,
            final List<Runnable> tells) {
        if (save.writes().isEmpty()) {
            synchronized (this) {
                state.missing.clear();
                stand(state, points, forming, tells);
            }
            return;
        }
        final Event.Saving saving = save.saving(now(), forming);
        synchronized (this) {
            record(state, saving);
        }
        final IssueWrites.Saved done = writes.save(save.id(), save.writes(), shown);
        if (!done.differences().isEmpty()) {
            final boolean partly;
            synchronized (this) {
                record(state, new Event.Settled(now(), saving.save(), done.outcomes()));
                partly = partly(state);
            }
            throw changed(done.differences(), partly);
        }
        synchronized (this) {
            settled(state, saving, done.outcomes(), tells);
        }
        final RuntimeException refusal = done.refusal();
        if (done.outcomes().stream().allMatch(each -> each.fate() == IssueWrites.Fate.SAVED)) {
            return;
        }
        if (!named && refusal != null) {
            throw refusal;
        }
        throw new AnalysisRefusal(
                Code.NOT_ACCEPTABLE,
                "Not all of it is saved; accept again, and only what is missing is written.",
                PointSave.reasons(saving, saving.writes(), done.outcomes()));
    }

    /** Journals what became of writes, then takes the points of which nothing is missing. */
    private void settled(
            final State state,
            final Event.Saving saving,
            final List<IssueWrites.Outcome> outcomes,
            final List<Runnable> tells) {
        record(state, new Event.Settled(now(), saving.save(), outcomes));
        stand(state, saving.points(), saving.forming(), tells);
    }

    /** Journals each point as accepted of which every write stands; their changes form one. */
    private void stand(
            final State state,
            final List<Event.Taken> points,
            final boolean forming,
            final List<Runnable> tells) {
        boolean changed = false;
        try {
            for (final Event.Taken point : points) {
                final List<PointSave.Place> places = PointSave.places(point, forming);
                if (accepted(state, new PointRef(point.key(), "", point.point()))
                        || places.stream().anyMatch(state.missing::contains)) {
                    continue;
                }
                final PointSave.Stand made =
                        places.isEmpty() ? null : state.stands.get(places.getFirst());
                final String filed = made == null ? null : made.filed();
                final boolean change = forming && point.point() instanceof Result.Proposal;
                accepted(state, point, change ? state.revision + 1 : null, filed);
                changed |= change;
            }
        } finally {
            if (changed) {
                formAnswered(state, tells);
            }
        }
    }

    /** Forms the revision that answers name and that is not formed yet, if there is one. */
    private void formAnswered(final State state, final List<Runnable> tells) {
        if (!state.unformed.isEmpty() && !state.closed()) {
            revise(state, List.copyOf(state.unformed), true, tells);
        }
    }

    /** Finds out first what became of an earlier save, and refuses while nobody can tell. */
    private void settledFirst(final State state, final List<Runnable> tells) {
        final List<String> reasons = settleLeft(state, tells);
        if (!reasons.isEmpty()) {
            throw new AnalysisRefusal(
                    Code.NOT_ACCEPTABLE,
                    "An earlier save of this analysis has not ended yet; try again in a moment.",
                    reasons);
        }
    }

    /** Asks what became of the writes of an earlier save; answers why any of them is open. */
    private List<String> settleLeft(final State state, final List<Runnable> tells) {
        // A poll and an acceptance may both ask; what the first to come back left open is asked
        // anew, while nothing is held.
        List<String> reasons = null;
        while (reasons == null) {
            reasons = settleOnce(state, tells);
        }
        return reasons;
    }

    /**
     * Asks once what became of the writes of an earlier save; answers why any of them is open, or
     * null where another call settled a part meanwhile and the rest is to be asked anew.
     */
    private @Nullable List<String> settleOnce(final State state, final List<Runnable> tells) {
        final Event.Saving left;
        final Map<String, java.util.Optional<Result.Proposal>> asked = new LinkedHashMap<>();
        final Set<String> others = new HashSet<>();
        synchronized (this) {
            left = state.saving;
            if (left == null) {
                return List.of();
            }
            for (final Event.Sent sent : state.unsettled.values()) {
                asked.put(
                        sent.id(),
                        left.points().stream()
                                .filter(point -> sent.part() == Event.Part.NEW_ISSUE)
                                .filter(point -> point.key().equals(sent.target()))
                                .map(point -> (Result.Proposal) point.point())
                                .findFirst());
            }
            state.stories.forEach(story -> story.issues().forEach(issue -> others.add(issue.id())));
            others.addAll(state.filed);
        }
        final List<IssueWrites.Outcome> found = writes.settled(left.save(), asked, others);
        synchronized (this) {
            final boolean told =
                    state.saving != left || !state.unsettled.keySet().equals(asked.keySet());
            if (told) {
                return state.saving == null ? List.of() : null;
            }
            final boolean news =
                    found.stream()
                            .anyMatch(
                                    each ->
                                            each.fate() == IssueWrites.Fate.SAVED
                                                    || each.fate() == IssueWrites.Fate.REFUSED);
            if (news) {
                settled(state, left, found, tells);
            }
            return state.saving == null
                    ? List.of()
                    : PointSave.reasons(
                            left,
                            List.copyOf(state.unsettled.values()),
                            found.stream()
                                    .filter(each -> state.unsettled.containsKey(each.write()))
                                    .toList());
        }
    }

    /** A poll's look for what became of a save a stop cut off, while no call writes. */
    private void settleLeft(final String id, final Failures failures) {
        final State state;
        synchronized (this) {
            state = state(id);
            if (state.accepting || state.starting || state.saving == null) {
                return;
            }
        }
        final List<Runnable> tells = new ArrayList<>();
        failures.run(() -> settleLeft(state, tells));
        tells.forEach(failures::run);
    }

    /** Ends an analysis whose end was asked before a stop, while points of it were written. */
    private void finishEnd(final String id) {
        synchronized (this) {
            if (!state(id).ending) {
                return;
            }
        }
        end(id);
    }

    /**
     * The analysis for a call of the person. One that comes while points are being written waits
     * for them, holding nothing; one that comes while the analysis is being accepted is refused.
     */
    private State open(final String id) {
        final State state = state(id);
        // Refuses it at once where it is accepted, ended or being accepted.
        state.open();
        while (state.accepting) {
            try {
                wait();
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AnalysisRefusal(
                        Code.NOT_ACCEPTABLE, "The call was stopped before it was taken.");
            }
            state.open();
        }
        return state;
    }

    /** Marks the analysis, so no second call writes it, and keeps its view as it stands. */
    private void begin(final State state, final AnalysisView.@Nullable Accepting progress) {
        state.before = view(state.id);
        state.accepting = true;
        state.progress = progress;
        if (progress != null) {
            changes.accept(state.id);
        }
    }

    /** Tells the step an acceptance is at. */
    private synchronized void at(
            final State state,
            final List<AnalysisView.Step> steps,
            final AnalysisView.StepName name) {
        state.progress = new AnalysisView.Accepting(steps, name);
        changes.accept(state.id);
    }

    /**
     * The line a person's answer leaves under the issue's Operator decisions: the question, the
     * choice taken with its line, and the person's words.
     *
     * @param told how the agent's own words are told
     */
    private static String decision(
            final Result.Question question,
            final QuestionAnswer answer,
            final UnaryOperator<String> told) {
        final StringBuilder line = new StringBuilder(told.apply(question.text().strip()));
        final Result.Choice choice =
                question.choices().stream()
                        .filter(offered -> offered.id().equals(answer.choice()))
                        .findFirst()
                        .orElse(null);
        if (choice != null) {
            line.append(' ')
                    .append(told.apply(choice.text()))
                    .append(": ")
                    .append(told.apply(choice.line()));
        }
        final String words = answer.words();
        if (words != null && !words.isBlank()) {
            line.append(choice == null ? " " : "; ").append(words.strip());
        }
        return line.toString();
    }

    /**
     * The decision as one issue is told it: with the words of each entry it settles there that the
     * question does not repeat, so none is lost with its entry.
     */
    private static String decision(
            final Result.Question question, final QuestionAnswer answer, final String issue) {
        final StringBuilder line =
                new StringBuilder(oneLine(decision(question, answer, UnaryOperator.identity())));
        for (final Result.Open open : question.open()) {
            if (open.issue().equals(issue) && !Quote.holds(question.text(), open.words())) {
                line.append(" (settles the open question: ")
                        .append(Quote.plain(open.words()))
                        .append(')');
            }
        }
        return line.toString();
    }

    /**
     * The decision as the issue holds it: its line breaks as blanks, so no heading or code fence in
     * the person's words begins a line, which the board would refuse.
     */
    static String oneLine(final String decision) {
        return decision.replaceAll("\\s*\\R\\s*", " ");
    }

    /**
     * Accepts the analysis with the points the person has not decided. Refused while an agent has
     * no finished result to the current revision or its newest one was refused, while an open issue
     * has no analysis, and while a blocking finding, a question between agents or a question to the
     * person is open; also where the undecided points are not the ones named, so a yes counts for
     * exactly what the person was shown. For the same reason it is refused where a part it writes
     * was changed since the analysis began and that change is not among the ones named.
     *
     * <p>Everything it writes is judged first as a whole, so a point that cannot be applied refuses
     * the acceptance with nothing written and no point accepted. Then all of it is written as one
     * save: the proposals, and each issue's analysis as the person accepted it. A write the board
     * refuses all the same leaves the others standing and the analysis open, its issues where they
     * are and its agents running; the refusal names it, and the next acceptance writes only what is
     * missing, after it found out what became of a save a stop cut off. The points form no
     * revision, since no agent reads one any more.
     *
     * <p>Once all is written the acceptance is journaled with what is left to do: the issues are
     * moved on, then the agents are stopped. A task whose Stop fails keeps nothing from the
     * acceptance: each poll stops it again until it stops.
     *
     * <p>Every call outside is made while the analysis is not held, so it is read meanwhile, with
     * the step it is at; the person's other calls are refused until it is done, and what an agent
     * hands in and an end are kept until then. Two acceptances never write side by side.
     *
     * @param id the analysis
     * @param undecided the keys of the points the person had not decided when they said yes, as the
     *     view names them
     * @param changed the keys of the differences the person was shown and said yes to write over; a
     *     key that stands for none any more changes nothing
     */
    public void accept(
            final String id, final Collection<String> undecided, final Collection<String> changed) {
        final State state;
        synchronized (this) {
            state = open(id);
            begin(
                    state,
                    new AnalysisView.Accepting(
                            List.of(new AnalysisView.Step(AnalysisView.StepName.CHECK)),
                            AnalysisView.StepName.CHECK));
        }
        final Failures failures = new Failures();
        final List<Runnable> tells = new ArrayList<>();
        try {
            accept(state, undecided, Set.copyOf(changed), tells);
        } catch (final RuntimeException failed) {
            failures.run(
                    () -> {
                        throw failed;
                    });
        } finally {
            settle(state, failures, tells);
        }
        tells.forEach(failures::run);
        failures.throwFirst();
    }

    private void accept(
            final State state,
            final Collection<String> undecided,
            final Set<String> changed,
            final List<Runnable> tells) {
        final Set<String> named = new LinkedHashSet<>(undecided);
        final List<PointRef> before;
        synchronized (this) {
            before = state.undecided();
        }
        final boolean partly = partly(state);
        settledFirst(state, tells);
        final Set<String> uncovered;
        synchronized (this) {
            // The person's yes counted for what an earlier save wrote after all, too.
            before.stream()
                    .filter(point -> accepted(state, point))
                    .forEach(point -> named.remove(marked(point)));
            uncovered = state.uncovered();
        }
        final Set<String> closed = closed(uncovered);
        final List<Event.Taken> taken;
        final Map<String, IssueWrites.Accepted> written;
        final List<String> kept;
        final List<Task> running;
        IssueWrites.Moving moving;
        final List<String> cannot;
        final Map<String, Map<IssueWrites.Part, String>> parts;
        final IssueWrites.Shown shown;
        synchronized (this) {
            state.closedIssues = closed;
            refuse(state.waiting());
            final List<PointRef> points = state.undecided();
            refuse(unnamed(points, named));
            cannot = new ArrayList<>(conflicts(state, points));
            written = toWrite(state, points);
            parts = state.parts(points);
            shown = new IssueWrites.Shown(state.known(parts.keySet()), changed);
            taken =
                    points.stream()
                            .map(point -> new Event.Taken(point.key(), point.point()))
                            .toList();
            kept = state.staying(written);
            running = state.running() ? List.copyOf(state.tasks.values()) : List.of();
            moving = state.moving(kept);
        }
        Map<String, String> moves;
        final List<AnalysisView.Step> steps = new ArrayList<>();
        synchronized (writing) {
            final List<IssueWrites.Difference> differences =
                    writes.differences(parts, shown.known());
            final List<IssueWrites.Difference> unnamed = shown.unnamed(differences);
            if (!unnamed.isEmpty()) {
                throw changed(unnamed, partly);
            }
            cannot.addAll(writes.check(whole(state, written, taken)));
            refusePoints(cannot, partly);
            moves = writes.moves(moving);
            final PointSave save =
                    new PointSave(
                            taken,
                            written,
                            state.stands,
                            // Whatever the board does not hold is written, though it was before.
                            writes.differences(parts, Map.of()).stream()
                                    .map(PointSave::place)
                                    .collect(Collectors.toSet()),
                            journal,
                            Analyses::marked);
            steps.add(new AnalysisView.Step(AnalysisView.StepName.CHECK));
            if (!save.writes().isEmpty()) {
                steps.add(save.step());
            }
            if (!moves.isEmpty()) {
                steps.add(
                        new AnalysisView.Step(
                                AnalysisView.StepName.MOVE,
                                null,
                                moves.size(),
                                null,
                                AnalysisView.oneState(moves)));
            }
            if (!running.isEmpty()) {
                steps.add(new AnalysisView.Step(AnalysisView.StepName.STOP));
            }
            if (!save.writes().isEmpty()) {
                at(state, steps, AnalysisView.StepName.SAVE);
            }
            saved(state, save, taken, shown, false, true, tells);
            if (!save.writes().isEmpty()) {
                // A new issue may move with the others.
                synchronized (this) {
                    moving = state.moving(kept);
                }
                moves = writes.moves(moving);
            }
        }
        final boolean moved;
        synchronized (this) {
            record(state, new Event.Accepted(now(), running, kept, moves));
            // A draft whose analysis is to be ended is gone, so its issues stay.
            moved = !state.ending || state.extension == null;
        }
        if (moved) {
            if (steps.stream().anyMatch(step -> step.name() == AnalysisView.StepName.MOVE)) {
                at(state, steps, AnalysisView.StepName.MOVE);
            }
            writes.move(moving);
        }
        if (!running.isEmpty()) {
            at(state, steps, AnalysisView.StepName.STOP);
            // One that fails is stopped again by the next poll.
            stopLeft(state.id, new Failures());
        }
    }

    private static void refuse(final List<String> reasons) {
        if (!reasons.isEmpty()) {
            throw new AnalysisRefusal(
                    Code.NOT_ACCEPTABLE, "The analysis cannot be accepted yet.", reasons);
        }
    }

    /** Refuses where points cannot be taken over, one reason for each; nothing is written. */
    private static void refusePoints(final List<String> reasons, final boolean partly) {
        if (reasons.isEmpty()) {
            return;
        }
        final String points =
                (reasons.size() == 1 ? "1 point" : reasons.size() + " points")
                        + " cannot be taken over.";
        throw new AnalysisRefusal(
                Code.NOT_ACCEPTABLE,
                partly
                        ? "Not accepted: " + points + " What was saved before stands."
                        : "Not accepted, and nothing was saved: " + points,
                reasons);
    }

    /** The refusal that names what would be written over without the person's yes. */
    private static AnalysisRefusal changed(
            final List<IssueWrites.Difference> differences, final boolean partly) {
        final long issues =
                differences.stream().map(IssueWrites.Difference::issue).distinct().count();
        final String said =
                (issues == 1 ? "1 issue was" : issues + " issues were")
                        + " changed since the analysis began.";
        return new AnalysisRefusal(
                Code.NOT_ACCEPTABLE,
                partly
                        ? "Not accepted: " + said + " What was saved before stands."
                        : "Not accepted, and nothing was saved: " + said,
                differences.stream().map(IssueWrites.Difference::words).toList());
    }

    /**
     * What accepting an analysis now would write over that changed since it began.
     *
     * @param id the analysis
     * @return the differences by the board the planner holds; none once it is accepted or ended
     */
    public List<IssueWrites.Difference> differences(final String id) {
        final Map<String, Map<IssueWrites.Part, String>> parts;
        final Map<String, IssueWrites.Known> known;
        synchronized (this) {
            final State state = state(id);
            if (state.closed()) {
                return List.of();
            }
            parts = state.parts(state.undecided());
            known = state.known(parts.keySet());
        }
        return parts.isEmpty() ? List.of() : writes.differences(parts, known);
    }

    /** Whether a try before that did not go through may have saved a part. */
    private synchronized boolean partly(final State state) {
        return state.saving != null
                || state.acceptanceSaved
                || state.lastSaved && !state.missing.isEmpty();
    }

    /** Journals a point as accepted. */
    private void accepted(
            final State state,
            final Event.Taken point,
            final @Nullable Integer revision,
            final @Nullable String filed) {
        record(
                state,
                new Event.Answered(
                        now(), point.key(), Kind.ACCEPTED, null, revision, filed, point.point()));
    }

    /** Blockers are taken out first and added last, so a turned one closes no circle between. */
    private static int order(final Event.Taken point) {
        return switch (((Result.Proposal) point.point()).kind()) {
            case BLOCKER_REMOVED -> 0;
            case NEW_ISSUE, SIZE, ESTIMATE -> 1;
            case BLOCKER_ADDED -> 2;
        };
    }

    /** How the points undecided now differ from the ones the acceptance names. */
    private List<String> unnamed(final List<PointRef> undecided, final Collection<String> named) {
        final Set<String> gone = new HashSet<>(named);
        int missing = 0;
        for (final PointRef point : undecided) {
            if (!gone.remove(marked(point))) {
                missing++;
            }
        }
        final List<String> reasons = new ArrayList<>();
        if (missing > 0) {
            reasons.add(
                    missing
                            + (missing == 1 ? " undecided point is" : " undecided points are")
                            + " not named by the acceptance.");
        }
        if (!gone.isEmpty()) {
            reasons.add(
                    gone.size() == 1
                            ? "1 point the acceptance names is no undecided one any more."
                            : gone.size()
                                    + " points the acceptance names are no undecided ones any"
                                    + " more.");
        }
        return reasons;
    }

    /**
     * The accepted points and those taken along that cannot stand together, each pair named: two
     * that give one issue different values, or one that adds the blocker another takes out.
     */
    private static List<String> conflicts(final State state, final List<PointRef> taken) {
        final List<String> reasons = new ArrayList<>();
        final Map<String, PointRef> plans = new LinkedHashMap<>();
        for (final PointRef plan : state.plans(taken)) {
            final String issue = ((Result.IssueAnalysis) plan.point()).issue();
            final PointRef first = plans.putIfAbsent(issue, plan);
            if (first != null && !sameButId(first, plan)) {
                reasons.add(
                        issue
                                + ": "
                                + first.agent()
                                + " and "
                                + plan.agent()
                                + " give different analyses of it."
                                + ONE_OF);
            }
        }
        for (final Result.ProposalKind kind :
                List.of(Result.ProposalKind.SIZE, Result.ProposalKind.ESTIMATE)) {
            final Map<String, PointRef> setting = new LinkedHashMap<>();
            for (final PointRef point : ofKind(taken, kind)) {
                final PointRef first = setting.putIfAbsent(issue(point), point);
                if (first != null) {
                    differ(reasons, kind, first, point, ONE_OF);
                }
            }
            // One applied already cannot be rejected any more, the analysis against it can.
            final Map<String, PointRef> applied = state.applied(kind);
            plans.forEach(
                    (issue, plan) -> {
                        final PointRef now = setting.get(issue);
                        final PointRef before = applied.get(issue);
                        if (now != null) {
                            differ(reasons, kind, plan, now, ONE_OF);
                        } else if (before != null) {
                            differ(
                                    reasons,
                                    kind,
                                    plan,
                                    before,
                                    " Reject the analysis of " + plan.agent() + AGAIN);
                        }
                    });
        }
        for (final PointRef added : ofKind(taken, Result.ProposalKind.BLOCKER_ADDED)) {
            for (final PointRef removed : ofKind(taken, Result.ProposalKind.BLOCKER_REMOVED)) {
                final String blocker = ((Result.Proposal) added.point()).blocker();
                if (issue(added).equals(issue(removed))
                        && Objects.equals(blocker, ((Result.Proposal) removed.point()).blocker())) {
                    reasons.add(
                            issue(added)
                                    + " waits on "
                                    + blocker
                                    + ": "
                                    + added.agent()
                                    + " adds this blocker and "
                                    + removed.agent()
                                    + " takes it out."
                                    + ONE_OF);
                }
            }
        }
        return reasons;
    }

    private static List<PointRef> ofKind(
            final List<PointRef> points, final Result.ProposalKind kind) {
        return points.stream()
                .filter(
                        point ->
                                point.point() instanceof Result.Proposal proposal
                                        && proposal.kind() == kind)
                .toList();
    }

    private static String issue(final PointRef proposal) {
        return Objects.requireNonNull(((Result.Proposal) proposal.point()).issue());
    }

    private static boolean sameButId(final PointRef one, final PointRef other) {
        final Result.IssueAnalysis first = (Result.IssueAnalysis) one.point();
        final Result.IssueAnalysis second = (Result.IssueAnalysis) other.point();
        return Objects.equals(first.plan(), second.plan())
                && Objects.equals(first.size(), second.size())
                && Objects.equals(first.estimate(), second.estimate())
                && first.toCheck().equals(second.toCheck())
                && Objects.equals(first.acceptance(), second.acceptance());
    }

    /** Names two points that set one issue's size, or its estimate, to different values. */
    private static void differ(
            final List<String> reasons,
            final Result.ProposalKind kind,
            final PointRef one,
            final PointRef other,
            final String advice) {
        final String first = value(kind, one);
        final String second = value(kind, other);
        if (!first.equals(second)) {
            reasons.add(
                    issue(other)
                            + (kind == Result.ProposalKind.SIZE
                                    ? ": its size is set to "
                                    : ": its estimate is set to ")
                            + first
                            + " by "
                            + one.agent()
                            + " and to "
                            + second
                            + " by "
                            + other.agent()
                            + "."
                            + advice);
        }
    }

    private static String value(final Result.ProposalKind kind, final PointRef point) {
        final boolean size = kind == Result.ProposalKind.SIZE;
        return switch (point.point()) {
            case Result.IssueAnalysis analysis ->
                    size ? String.valueOf(analysis.size()) : analysis.estimate() + " min";
            case Result.Proposal proposal ->
                    size ? String.valueOf(proposal.size()) : proposal.estimate() + " min";
            case Result.Finding finding -> "";
        };
    }

    /**
     * Ends the writing of points: where the analysis is not accepted, takes what the agents handed
     * in meanwhile, and ends the analysis where that was asked meanwhile.
     */
    private void settle(final State state, final Failures failures, final List<Runnable> tells) {
        final boolean ending;
        synchronized (this) {
            state.accepting = false;
            state.before = null;
            state.progress = null;
            notifyAll();
            changes.accept(state.id);
            final Map<String, String> meanwhile = new LinkedHashMap<>(state.meanwhile);
            state.meanwhile.clear();
            if (!state.accepted) {
                failures.run(() -> formPending(state, tells));
                meanwhile.forEach(
                        (agent, file) -> failures.run(() -> taken(state, agent, file, tells)));
            }
            ending = state.ending;
        }
        if (ending) {
            failures.run(() -> end(state.id));
        }
    }

    /** Everything the acceptance writes, by issue. */
    private static Map<String, IssueWrites.Accepted> toWrite(
            final State state, final List<PointRef> taken) {
        final Map<String, Result.IssueAnalysis> analyses = state.analyses(taken);
        final Map<String, List<String>> decisions = new LinkedHashMap<>();
        final Map<String, Set<String>> settled = new HashMap<>();
        for (final QuestionRef question : state.shownQuestions()) {
            final QuestionAnswer answer = state.answerOf(question);
            if (answer != null) {
                for (final String issue : question.question().issues()) {
                    decisions
                            .computeIfAbsent(issue, any -> new ArrayList<>())
                            .add(decision(question.question(), answer, issue));
                }
                for (final Result.Open open : question.question().open()) {
                    settled.computeIfAbsent(open.issue(), any -> new LinkedHashSet<>())
                            .add(open.words());
                }
            }
        }
        final Set<String> issues = new LinkedHashSet<>(analyses.keySet());
        issues.addAll(decisions.keySet());
        final Map<String, IssueWrites.Accepted> written = new LinkedHashMap<>();
        for (final String issue : issues) {
            written.put(
                    issue,
                    new IssueWrites.Accepted(
                            analyses.get(issue),
                            decisions.getOrDefault(issue, List.of()),
                            List.copyOf(settled.getOrDefault(issue, Set.of()))));
        }
        return written;
    }

    /**
     * Starts every agent anew at the current revision, with the bounds the person chose for its
     * run, else the work rules' read anew; the person's answers stay and are handed to the new
     * agents. The next poll stops the agents replaced, so the answer waits for no Stop.
     *
     * @param id the analysis
     * @return each agent's new task, by the agent's name
     */
    public Map<String, Task> again(final String id) {
        return startAll(
                id,
                Event.Why.AGAIN,
                state -> {
                    if (!state.started) {
                        throw new AnalysisRefusal(
                                Code.NOT_STARTED, "The analysis's agents are not started.");
                    }
                    return state.ownBounds(rules.analysis());
                });
    }

    /**
     * Extends an analysis a bound stopped: new bounds from now, and every agent started again at
     * the current revision with the person's answers.
     *
     * @param id the analysis
     * @param hours how long it runs from now, 1 to 168
     * @param tokensPerIssue its new usage bound per issue, above 0
     * @return each agent's new task, by the agent's name
     */
    public Map<String, Task> extend(final String id, final int hours, final long tokensPerIssue) {
        return startAll(
                id,
                Event.Why.EXTEND,
                state -> {
                    if (state.stoppedBy == null) {
                        throw new AnalysisRefusal(
                                Code.NOT_STOPPED, "Only an analysis a bound stopped is extended.");
                    }
                    bounds(hours, tokensPerIssue);
                    return new Bounds(hours, tokensPerIssue);
                });
    }

    /**
     * Whether the person accepted the analysis: the gate a plan's release waits on.
     *
     * @param id the analysis
     * @return true once accepted
     */
    public synchronized boolean accepted(final String id) {
        return state(id).accepted;
    }

    /**
     * The issues an accepted analysis leaves in their states, since the person rejected their
     * analysis, or no lane covered them and nobody gave them one.
     *
     * @param id the analysis
     * @return the issues' ids; none before the acceptance
     */
    public synchronized Set<String> kept(final String id) {
        return Set.copyOf(state(id).kept);
    }

    /**
     * The issues that stay in their states at the acceptance: those an accepted analysis kept, or
     * those an acceptance would keep now, as {@link #kept} names them.
     *
     * @param id the analysis
     * @return the issues' ids
     */
    public synchronized Set<String> staying(final String id) {
        final State state = state(id);
        return state.accepted
                ? Set.copyOf(state.kept)
                : Set.copyOf(state.staying(toWrite(state, state.undecided())));
    }

    /**
     * The open issues of the analysis's stories nobody analyzes in it, in the stories' order: those
     * that are not part of it, and those in a repository no lane works that no result gave an
     * analysis. One an accepted proposal of the analysis filed is never named.
     *
     * @param id the analysis
     * @param stories the analysis's stories as the board holds them now, those gone left out
     * @param closed which of their issues the board holds as closed
     * @return the issues' ids, none once the analysis is accepted or ended
     */
    public synchronized List<String> notAnalyzed(
            final String id, final List<Story> stories, final Set<String> closed) {
        final State state = state(id);
        if (state.closed()) {
            return List.of();
        }
        final Set<String> issues = state.issueIds();
        final Set<String> inNoLane = state.inNoLane();
        return stories.stream()
                .flatMap(story -> story.issues().stream())
                .map(Story.Issue::id)
                .filter(issue -> !closed.contains(issue))
                .filter(issue -> !issues.contains(issue) || inNoLane.contains(issue))
                .distinct()
                .toList();
    }

    /**
     * Ends an analysis that is no longer wanted: each agent is stopped as an acceptance stops it,
     * the end is journaled, and the analysis takes no more answers. The agents are stopped while
     * the analysis is not held, so nobody waits for Porelo to read one; every call that would
     * change it is refused as ended meanwhile. Ending an ended one, or one being ended, changes
     * nothing. One asked while points are being written or the agents are started is journaled, and
     * ends the analysis after it, also after a restart; no further agent is started then.
     *
     * @param id the analysis
     */
    public void end(final String id) {
        end(id, false);
    }

    private void end(final String id, final boolean byPerson) {
        final State state;
        final List<Task> running;
        synchronized (this) {
            state = state(id);
            if (byPerson && !state.endable()) {
                throw new AnalysisRefusal(
                        Code.NOT_ENDABLE, "The analysis cannot be ended by itself, or not now.");
            }
            if (state.ended || state.stopping) {
                return;
            }
            final boolean busy = state.accepting || state.starting;
            running = state.running() ? List.copyOf(state.tasks.values()) : List.of();
            // Journaled before the first Stop, so a stop of the planner leaves no agent running.
            if (!state.ending && (busy || !running.isEmpty())) {
                record(state, new Event.EndAsked(now()));
            }
            if (busy) {
                return;
            }
            state.stopping = true;
        }
        List<Task> unstopped = running;
        try {
            unstopped = stopOnce(id, running, new Failures());
        } finally {
            synchronized (this) {
                state.stopping = false;
                record(state, new Event.Ended(now(), unstopped));
            }
        }
    }

    /**
     * Ends an analysis the person no longer wants, as {@link #end} does. It is judged and marked in
     * one hold, so an acceptance that has begun is never ended and none begins in between. One
     * asked while the agents are started ends the analysis after the start.
     *
     * @param id the analysis
     * @throws AnalysisRefusal where it is not {@link AnalysisView#endable}; nothing is changed
     */
    public void endByPerson(final String id) {
        end(id, true);
    }

    /**
     * The analysis made with an extension of the key that is not ended; a new one with that key is
     * made only once the earlier one ended, so at most one stands.
     *
     * @param key the extension's key
     * @return its id, or null for none
     */
    public synchronized @Nullable String ofExtension(final String key) {
        for (final State state : analyses.values()) {
            if (!state.ended && !state.ending && key.equals(state.extensionKey)) {
                return state.id;
            }
        }
        return null;
    }

    /**
     * The analyses accepted or ended since a time, by which the app ends what is left of theirs
     * also after a restart.
     *
     * @param since the time
     * @return their ids, in the order they were made
     */
    public synchronized List<String> closedSince(final Instant since) {
        return analyses.values().stream()
                .filter(state -> state.closed() && !state.since.isBefore(since))
                .map(state -> state.id)
                .toList();
    }

    /**
     * Forms the revision a stop left unformed: a result taken whose extension members were applied,
     * or not yet, before its revision was journaled. Each such member is applied again, which the
     * extension takes as the one application it may already have written, and the revision is
     * formed. So is one that only the person's answers name, as their changes stand on the board;
     * its notice goes to each running agent then. Called once the analyses are read, outside the
     * extension's own hold.
     */
    public void resume() {
        final Failures failures = new Failures();
        for (final String id : ids()) {
            failures.run(
                    () -> {
                        finishEnd(id);
                        final List<Runnable> tells = new ArrayList<>();
                        synchronized (this) {
                            formAnswered(state(id), tells);
                            formPending(state(id), tells);
                        }
                        tells.forEach(Runnable::run);
                    });
        }
        failures.throwFirst();
    }

    /**
     * Forms the revision of a result taken whose extension members were not yet formed into one.
     */
    private void formPending(final State state, final List<Runnable> tells) {
        final String agent = state.pendingAgent;
        final Extension extension = state.extension;
        final Result result = agent == null ? null : state.results.get(agent);
        // One left while an acceptance writes or the agents are started is formed after it.
        if (agent == null
                || extension == null
                || result == null
                || state.closed()
                || state.accepting
                || state.starting
                || state.stopping) {
            return;
        }
        applyMembers(state, extension, agent, result, tells);
    }

    /**
     * Applies the extension's members of a result taken and forms their revision. A result whose
     * members cannot be applied is refused after all, and the agent's earlier one stands again. One
     * whose application throws stays pending, and the person is told why.
     */
    private void applyMembers(
            final State state,
            final Extension extension,
            final String agent,
            final Result result,
            final List<Runnable> tells) {
        try {
            formMembers(state, extension, agent, result, tells);
        } catch (final RuntimeException failed) {
            heldBack(state, Objects.requireNonNullElse(failed.getMessage(), "no reason was given"));
            throw failed;
        }
        heldBack(state, null);
    }

    /** Keeps why the pending order is not applied yet, null for none, and tells the page of it. */
    private void heldBack(final State state, final @Nullable String why) {
        if (!Objects.equals(why, state.heldBack)) {
            state.heldBack = why;
            state.stands(now());
            changes.accept(state.id);
        }
    }

    private void formMembers(
            final State state,
            final Extension extension,
            final String agent,
            final Result result,
            final List<Runnable> tells) {
        final List<String> lines = new ArrayList<>();
        final List<String> faults = new ArrayList<>();
        result.extension()
                .forEach(
                        (member, value) -> {
                            final Extension.Applied applied =
                                    extension.apply(
                                            state.id,
                                            state.revision,
                                            state.agent(agent),
                                            member,
                                            value);
                            lines.addAll(applied.lines());
                            faults.addAll(applied.faults());
                        });
        if (!faults.isEmpty()) {
            final String content = Objects.requireNonNull(state.lastContent.get(agent));
            record(state, new Event.ResultTaken(now(), agent, content, faults));
            tellRefused(state, agent, faults, tells);
        }
        if (lines.isEmpty()) {
            // Else applied once more later, over what the person changed since; one that threw is
            // still tried again.
            state.pendingAgent = null;
        } else {
            revise(state, lines, false, tells);
        }
    }

    private void tellRefused(
            final State state,
            final String agent,
            final List<String> faults,
            final List<Runnable> tells) {
        if (state.running()) {
            final Task task = Objects.requireNonNull(state.tasks.get(agent));
            final String words =
                    "Your newest result was refused; the planner keeps your earlier one:\n- "
                            + String.join("\n- ", faults);
            tells.add(() -> tell(state, task, words));
        }
    }

    /**
     * The ids of every analysis whose journal was read, so the app finds them after a restart.
     *
     * @return the ids, in the order they were made
     */
    public synchronized List<String> ids() {
        return List.copyOf(analyses.keySet());
    }

    /**
     * The whole state of an analysis, while an acceptance writes the one before it. Its usage is
     * the one read at the last poll, or when a bound stopped it.
     *
     * @param id the analysis
     * @return its view
     */
    public synchronized AnalysisView view(final String id) {
        final State state = state(id);
        if (state.before != null) {
            return state.before.at(state.progress, movedTo(state));
        }
        final List<AnalysisView.AgentView> agentViews = new ArrayList<>();
        for (final Agent agent : state.agents) {
            final Result result = state.results.get(agent.name());
            agentViews.add(
                    new AnalysisView.AgentView(
                            agent,
                            state.tasks.get(agent.name()),
                            state.live(agent.name()),
                            state.counts.getOrDefault(agent.name(), 0),
                            result == null ? 0 : result.revision(),
                            state.refused.getOrDefault(agent.name(), List.of()),
                            state.found.get(agent.name())));
        }
        final List<AnalysisView.PointView> points = new ArrayList<>();
        for (final PointRef point : state.shown()) {
            final Event.Answered answer = state.answerOf(point);
            points.add(
                    new AnalysisView.PointView(
                            marked(point),
                            point.agent(),
                            state.tasks.get(point.agent()),
                            point.point(),
                            standing(answer),
                            answer == null ? null : answer.reason(),
                            answer == null ? null : answer.revision(),
                            answer == null ? null : answer.filed()));
        }
        final List<AnalysisView.QuestionView> questions = new ArrayList<>();
        final Set<QuestionRef> newest = new HashSet<>(state.questions());
        for (final QuestionRef question : state.shownQuestions()) {
            final QuestionAnswer answer = state.answerOf(question);
            final String key = marked(question);
            questions.add(
                    new AnalysisView.QuestionView(
                            key,
                            question.agent(),
                            state.tasks.get(question.agent()),
                            // One its agent dropped settles no finding of the newest result.
                            newest.contains(question)
                                    ? question.question()
                                    : question.question().withoutFinding(),
                            answer != null
                                    ? Standing.ANSWERED
                                    : question.equals(state.discussed.get(question.key()))
                                            ? Standing.IN_DISCUSSION
                                            : Standing.OPEN,
                            answer == null
                                    ? null
                                    : new QuestionAnswer(key, answer.choice(), answer.words())));
        }
        final List<AnalysisView.BetweenView> between = new ArrayList<>();
        state.results.forEach(
                (agent, result) ->
                        result.agentQuestions()
                                .forEach(
                                        asked ->
                                                between.add(
                                                        new AnalysisView.BetweenView(
                                                                agent + "/" + asked.id(),
                                                                agent,
                                                                state.tasks.get(agent),
                                                                asked.to(),
                                                                state.tasks.get(asked.to()),
                                                                asked.text()))));
        return new AnalysisView(
                id,
                state.stories,
                state.chat,
                state.extensionKey,
                state.revision,
                state.ended
                        ? AnalysisView.State.ENDED
                        : state.accepted
                                ? AnalysisView.State.ACCEPTED
                                : !state.started
                                        ? AnalysisView.State.MADE
                                        : state.stoppedBy != null
                                                ? AnalysisView.State.STOPPED
                                                : AnalysisView.State.RUNNING,
                state.stoppedBy,
                state.started ? state.end : null,
                state.started ? state.hours : null,
                state.bound,
                state.usage,
                state.allTasks.size(),
                agentViews,
                points,
                questions,
                between,
                state.changes,
                state.closed() ? List.of() : state.waiting(),
                state.standing(),
                null,
                movedTo(state),
                state.endable());
    }

    /** The one state the acceptance moved the issues to, or null for one that does not stand. */
    private static @Nullable String movedTo(final State state) {
        return state.accepted && !state.ended ? AnalysisView.oneState(state.moves) : null;
    }

    // -- What the calls share --

    /**
     * The key the person names a point by: the plain key, by which everything inside knows it, and
     * a short mark of the point's content, so an answer never counts for a point that reads
     * otherwise than what the person was shown.
     */
    private String marked(final PointRef point) {
        return marked(point.key(), journal.text(point.point()));
    }

    /** The key the person names a question by, marked as a point's is. */
    private String marked(final QuestionRef question) {
        return marked(question.key(), journal.text(question.question()));
    }

    static String marked(final String key, final String content) {
        try {
            final byte[] digest =
                    MessageDigest.getInstance("SHA-256")
                            .digest(content.getBytes(StandardCharsets.UTF_8));
            return key + "~" + HexFormat.of().formatHex(digest, 0, 6);
        } catch (final NoSuchAlgorithmException none) {
            throw new IllegalStateException(none);
        }
    }

    /** The point the person names, or null where none reads as the key says. */
    private @Nullable PointRef point(final State state, final String marked) {
        return state.shown().stream()
                .filter(point -> marked(point).equals(marked))
                .findFirst()
                .orElse(null);
    }

    /** The question the person names, or null where none reads as the key says. */
    private @Nullable QuestionRef question(final State state, final String marked) {
        return state.shownQuestions().stream()
                .filter(question -> marked(question).equals(marked))
                .findFirst()
                .orElse(null);
    }

    /** Which of the issues the board holds as closed; read while no analysis is held. */
    private Set<String> closed(final Set<String> issues) {
        return issues.isEmpty() ? Set.of() : Set.copyOf(board.closed(issues));
    }

    /** The bounds of one start of the agents. */
    private record Bounds(int hours, long tokensPerIssue) {}

    /**
     * Starts every agent at the current revision. The board is read and the agents are started
     * while no analysis is held, so a slow Porelo keeps nobody from the others; the analysis takes
     * no other call of the person until then, a second start among them.
     *
     * @param judge refuses the start by throwing, or gives its bounds; called while the analysis is
     *     held
     */
    private Map<String, Task> startAll(
            final String id, final Event.Why why, final Function<State, Bounds> judge) {
        final State state;
        final Bounds bounds;
        final long bound;
        synchronized (this) {
            state = open(id);
            bounds = judge.apply(state);
            bound = bound(bounds.tokensPerIssue(), state.issueCount());
            state.starting = true;
            changes.accept(id);
        }
        final Map<String, Task> started = new LinkedHashMap<>();
        boolean done = false;
        try {
            // Nothing else changes the state's journaled part while it is being started.
            final long base = why == Event.Why.START ? 0 : usageNow(state);
            final List<Agent> all = state.agents;
            final Map<String, String> texts = new HashMap<>();
            final Map<String, String> given = given(state, texts);
            for (final Agent agent : all) {
                wanted(state);
                final String key = "planner/analysis/" + id + "/" + UUID.randomUUID();
                final AgentTasks.Start start =
                        new AgentTasks.Start(
                                id,
                                state.storyIds(),
                                agent,
                                state.chat,
                                firstTurn(state, agent),
                                given,
                                RESULT_FILE,
                                key);
                synchronized (this) {
                    state.coming.add(key);
                    record(state, new Event.Starting(now(), agent.name(), key));
                }
                final Task task = agents.start(start);
                started.put(agent.name(), task);
                synchronized (this) {
                    state.provisional.add(task);
                    record(state, new Event.AgentStarted(now(), key, task));
                }
            }
            synchronized (this) {
                wanted(state);
                final Instant now = now();
                record(
                        state,
                        new Event.Started(
                                now,
                                why,
                                started,
                                now.plus(Duration.ofHours(bounds.hours())),
                                bound,
                                base,
                                state.running() ? List.copyOf(state.tasks.values()) : List.of()));
                state.coming.clear();
                state.provisional.clear();
                state.given = Map.copyOf(texts);
                done = true;
            }
        } catch (final RuntimeException failed) {
            if (!done) {
                halfway(state, started.values()).suppressInto(failed);
            }
            startOver(state, done && why == Event.Why.AGAIN).suppressInto(failed);
            throw failed;
        } catch (final Error broken) {
            halfway(state, List.of());
            startOver(state, false).suppressInto(new IllegalStateException(broken));
            throw broken;
        }
        startOver(state, why == Event.Why.AGAIN).throwFirst();
        return Map.copyOf(started);
    }

    /**
     * Leaves a start that failed halfway: its tasks are the polls' to stop, and are stopped now; a
     * key without an answer is asked for by the next poll.
     */
    private Failures halfway(final State state, final Collection<Task> started) {
        synchronized (this) {
            state.coming.clear();
            state.provisional.clear();
        }
        final Failures failures = new Failures();
        stopOnce(state.id, started, failures);
        return failures;
    }

    /**
     * Asks Porelo for each start whose answer was never recorded, but those of a start going on
     * now; a task found counts for the usage and is stopped, since its start never stood.
     */
    private void settleStarts(final String id, final Failures failures) {
        final List<String> open;
        final Instant since;
        synchronized (this) {
            final State state = state(id);
            open = state.unanswered.stream().filter(key -> !state.coming.contains(key)).toList();
            since = state.firstStart;
        }
        for (final String key : open) {
            failures.run(
                    () -> {
                        final Task task;
                        switch (agents.became(key, since)) {
                            case AgentTasks.Became.UnderWay going -> {
                                return;
                            }
                            case AgentTasks.Became.Ran ran -> task = ran.task();
                            case AgentTasks.Became.None none -> task = null;
                        }
                        synchronized (this) {
                            final State state = state(id);
                            if (state.unanswered.contains(key)) {
                                record(state, new Event.AgentStarted(now(), key, task));
                            }
                        }
                    });
        }
    }

    /** Refuses to go on with a start whose analysis is to end. */
    private synchronized void wanted(final State state) {
        if (state.ending) {
            throw new AnalysisRefusal(Code.ENDED, "The analysis was ended.");
        }
    }

    /** The files every agent is given at a start; the issues' texts in them go into texts. */
    private Map<String, String> given(final State state, final Map<String, String> texts) {
        final Board.Measured measured = board.measured(state.storyIds());
        final List<Story> read = measured.stories();
        read.forEach(story -> story.issues().forEach(issue -> texts.put(issue.id(), issue.text())));
        final Map<String, String> given = new LinkedHashMap<>();
        // An issue added since the start is none an agent may give an analysis.
        given.put(
                "stories.md",
                Prompts.stories(ordered(read, state.issueIds()), measured.taken(), state.revision));
        given.put("answers.md", Prompts.answers(state));
        given.put("format.md", Prompts.formatGuide(state.planned, state.sized));
        if (state.extension != null) {
            given.putAll(state.extension.given());
        }
        return given;
    }

    private static String firstTurn(final State state, final Agent agent) {
        final String prompt = Prompts.prompt(state.id, agent, state.revision, state.planned);
        return state.order == null || state.order.comment().isEmpty()
                ? prompt
                : prompt + "\n\nThe person adds:\n" + state.order.comment();
    }

    /**
     * Takes what came while the agents were started, and ends the analysis where that was asked.
     */
    private Failures startOver(final State state, final boolean anew) {
        final Failures failures = new Failures();
        final List<Runnable> tells = new ArrayList<>();
        final boolean ending;
        synchronized (this) {
            state.starting = false;
            changes.accept(state.id);
            final Map<String, String> meanwhile = new LinkedHashMap<>(state.meanwhile);
            state.meanwhile.clear();
            failures.run(() -> formPending(state, tells));
            if (!anew && state.started) {
                meanwhile.forEach(
                        (agent, file) -> failures.run(() -> taken(state, agent, file, tells)));
            }
            ending = state.ending;
        }
        if (ending) {
            failures.run(() -> end(state.id));
        }
        tells.forEach(failures::run);
        return failures;
    }

    /**
     * Stops each task the analysis no longer needs and that is not known as stopped, but none of a
     * start going on now.
     */
    private void stopLeft(final String id, final Failures failures) {
        final List<Task> left;
        synchronized (this) {
            final State state = state(id);
            left =
                    state.unstopped.stream()
                            .filter(task -> !state.provisional.contains(task))
                            .toList();
        }
        stopOnce(id, left, failures);
    }

    /**
     * Stops each task outside the hold, but one whose Stop is under way already, and journals those
     * stopped that the analysis still owed a Stop.
     *
     * @return the tasks not known as stopped, one whose Stop is under way elsewhere among them
     */
    private List<Task> stopOnce(
            final String id, final Collection<Task> tasks, final Failures failures) {
        final List<Task> left = new ArrayList<>(tasks);
        final List<Task> mine = new ArrayList<>();
        synchronized (this) {
            final Set<Task> under = state(id).beingStopped;
            tasks.stream().filter(under::add).forEach(mine::add);
        }
        final List<Task> stopped = new ArrayList<>();
        try {
            for (final Task task : mine) {
                failures.run(
                        () -> {
                            agents.stop(task);
                            stopped.add(task);
                        });
            }
        } finally {
            synchronized (this) {
                final State state = state(id);
                mine.forEach(state.beingStopped::remove);
                final List<Task> owed = stopped.stream().filter(state.unstopped::contains).toList();
                if (!owed.isEmpty()) {
                    failures.run(() -> record(state, new Event.Stopped(now(), owed)));
                }
            }
        }
        left.removeAll(stopped);
        return left;
    }

    private static void known(final State state, final String agent) {
        if (!state.tasks.containsKey(agent)) {
            throw new IllegalArgumentException("The analysis has no agent " + agent + ".");
        }
    }

    /** Takes a result; what its agents are to be told goes into tells, for after the hold. */
    private void taken(
            final State state,
            final String agent,
            final String content,
            final List<Runnable> tells) {
        known(state, agent);
        final boolean again = content.equals(state.lastContent.get(agent));
        // An order whose application threw is settled before another agent's result takes its
        // place; only a newer result of its own agent replaces it.
        if (again || !agent.equals(state.pendingAgent)) {
            formPending(state, tells);
        }
        if (again) {
            return;
        }
        final ResultReader.Reading reading = state.read(agent, content);
        final List<String> faults = new ArrayList<>(reading.faults());
        final Result result = reading.result();
        final Extension extension = state.extension;
        if (result != null
                && result.state() == Result.AgentState.DONE
                && state.asks(agent, result)) {
            faults.add("state: A result with an open question to the person is ASKING, not DONE.");
        }
        if (result != null) {
            faults.addAll(misquoted(state, agent, result));
            faults.addAll(refused(result));
        }
        if (result != null && extension != null) {
            result.extension()
                    .forEach(
                            (member, value) ->
                                    faults.addAll(
                                            extension.check(state.agent(agent), member, value)));
        }
        record(state, new Event.ResultTaken(now(), agent, content, faults));
        if (!faults.isEmpty()) {
            tellRefused(state, agent, faults, tells);
            return;
        }
        // An extension's proposals are applied only from a result to the current revision, the
        // one they were worked out on.
        if (result != null && extension != null && result.revision() == state.revision) {
            applyMembers(state, extension, agent, result, tells);
        }
    }

    /**
     * The words a result names as open that are no entry of what the agents were given; none where
     * that is not known, as after a restart, since the acceptance takes out only what stands. A
     * question answered already is not judged again.
     */
    private List<String> misquoted(final State state, final String agent, final Result result) {
        final Map<String, String> given = state.given;
        if (given == null) {
            return List.of();
        }
        final List<String> faults = new ArrayList<>();
        for (int at = 0; at < result.questions().size(); at++) {
            final Result.Question question = result.questions().get(at);
            if (state.answerOf(new QuestionRef(agent + "/" + question.id(), agent, question))
                    != null) {
                continue;
            }
            for (int i = 0; i < question.open().size(); i++) {
                final Result.Open open = question.open().get(i);
                if (!board.standsOpen(given.getOrDefault(open.issue(), ""), open.words())) {
                    faults.add(
                            "questions["
                                    + at
                                    + "].open["
                                    + i
                                    + "].words: They must be one whole entry or paragraph under"
                                    + " the Open questions of "
                                    + open.issue()
                                    + ", word for word as stories.md gives it.");
                }
            }
        }
        return faults;
    }

    /** The proposed new issues the board would refuse, each with its words. */
    private List<String> refused(final Result result) {
        final List<String> faults = new ArrayList<>();
        for (int at = 0; at < result.proposals().size(); at++) {
            final Result.Proposal proposal = result.proposals().get(at);
            if (proposal.kind() == Result.ProposalKind.NEW_ISSUE) {
                final String refusal = board.refusal(proposal);
                if (refusal != null) {
                    faults.add("proposals[" + at + "]: " + refusal);
                }
            }
        }
        return faults;
    }

    /** What a proposal that stands changed, as the revision it forms tells it. */
    private static String line(
            final State state, final Result.Proposal proposal, final @Nullable String filed) {
        final String issue = proposal.issue();
        return switch (proposal.kind()) {
            case NEW_ISSUE ->
                    "New issue "
                            + filed
                            + " \""
                            + proposal.title()
                            + "\" in "
                            + proposal.story()
                            + sizes(", ", proposal.size(), proposal.estimate(), "");
            case SIZE ->
                    issue
                            + ": size "
                            + state.sizeOf(Objects.requireNonNull(issue))
                            + " -> "
                            + proposal.size();
            case ESTIMATE ->
                    issue
                            + ": estimate "
                            + state.estimateOf(Objects.requireNonNull(issue))
                            + " -> "
                            + proposal.estimate()
                            + " min";
            case BLOCKER_ADDED -> issue + " waits on " + proposal.blocker();
            case BLOCKER_REMOVED -> issue + " no longer waits on " + proposal.blocker();
        };
    }

    private void discuss(
            final State state,
            final String agent,
            final String key,
            final String words,
            final Result.@Nullable Point point) {
        if (!state.started) {
            throw new AnalysisRefusal(Code.NOT_STARTED, "The analysis's agents are not started.");
        }
        if (state.stoppedBy != null) {
            throw new AnalysisRefusal(
                    Code.STOPPED,
                    "A bound stopped the analysis's agents; extend it or analyze again first.");
        }
        agents.tell(
                Objects.requireNonNull(state.tasks.get(agent)),
                "The person wants to discuss this with you in your console:\n" + words);
        record(state, new Event.Answered(now(), key, Kind.DISCUSSED, null, null, null, point));
    }

    /** Forms a revision; the notice to each running agent goes into tells. */
    private void revise(
            final State state,
            final List<String> lines,
            final boolean byPerson,
            final List<Runnable> tells) {
        final int revision = state.revision + 1;
        record(state, new Event.Revised(now(), revision, lines, byPerson));
        if (!state.running()) {
            return;
        }
        final Extension extension = state.extension;
        final String notice =
                NOTICE.formatted(revision, extension == null ? "analysis" : extension.noun())
                        + "\n- "
                        + String.join("\n- ", lines)
                        + "\n"
                        + NOTICE_ASKS.formatted(revision);
        for (final Task task : List.copyOf(state.tasks.values())) {
            tells.add(() -> tell(state, task, notice));
        }
    }

    /**
     * Asks each agent for its result again that rests without one to the current revision, every
     * few polls and a bounded number of times.
     *
     * @return whether an agent is given up on now, or no longer is
     */
    private boolean askResting(
            final State state, final Set<Task> resting, final List<Runnable> tells) {
        boolean changed = false;
        for (final Map.Entry<String, Task> entry : state.tasks.entrySet()) {
            final String agent = entry.getKey();
            final Task task = entry.getValue();
            final boolean before = state.silent(agent);
            final Rest rest = state.rests.get(agent);
            final int asked = rest == null || rest.revision() != state.revision ? 0 : rest.asked();
            if (!resting.contains(task) || !state.owesRevision(agent)) {
                state.rests.put(agent, new Rest(state.revision, 0, asked));
            } else {
                final int polls =
                        rest == null || rest.revision() != state.revision ? 1 : rest.polls() + 1;
                if (polls >= REST_POLLS && asked < MOST_ASKED) {
                    // Counted though the Tell may fail, so the person is told in the end.
                    state.rests.put(agent, new Rest(state.revision, 0, asked + 1));
                    final String words =
                            "Your result to revision "
                                    + state.revision
                                    + " is missing. "
                                    + NOTICE_ASKS.formatted(state.revision);
                    tells.add(() -> tell(state, task, words));
                } else {
                    state.rests.put(agent, new Rest(state.revision, polls, asked));
                }
            }
            changed |= before != state.silent(agent);
        }
        return changed;
    }

    /**
     * Tells a task that came back what it missed, in its order; what fails stays for the next poll.
     */
    private void tellMissed(final State state, final Task task) {
        while (true) {
            final List<String> left;
            final String words;
            synchronized (this) {
                left = state.missed.get(task);
                if (left == null || state.over.contains(task)) {
                    return;
                }
                words = left.getFirst();
            }
            agents.tell(task, words);
            synchronized (this) {
                left.removeFirst();
                if (left.isEmpty()) {
                    state.missed.remove(task, left);
                }
            }
        }
    }

    /** Puts words into a task's inbox, or keeps them where the task is known to have ended. */
    private void tell(final State state, final Task task, final String words) {
        synchronized (this) {
            if (state.over.contains(task)) {
                state.missed.computeIfAbsent(task, any -> new ArrayList<>()).add(words);
                return;
            }
        }
        agents.tell(task, words);
    }

    /**
     * The usage so far, from which new bounds count; {@link Event.Started#UNREAD} where it cannot
     * be read now, as after a start whose every request the model refused.
     */
    private long usageNow(final State state) {
        final List<Task> all;
        final Instant since;
        synchronized (this) {
            all = List.copyOf(state.allTasks);
            since = state.firstStart;
        }
        final Long usage = agents.usage(all, since);
        return usage == null ? Event.Started.UNREAD : usage;
    }

    private void record(final State state, final Event event) {
        journal.append(state.id, event);
        state.apply(event);
        changes.accept(state.id);
    }

    private State state(final String id) {
        final State state = analyses.get(id);
        final String unread = unreadable.get(id);
        if (unread != null) {
            throw new IllegalStateException("The analysis " + id + " cannot be read: " + unread);
        }
        if (state == null) {
            throw new AnalysisRefusal(Code.UNKNOWN_ANALYSIS, "No analysis has the id " + id + ".");
        }
        return state;
    }

    private Instant now() {
        return clock.instant();
    }

    /**
     * The agents of an analysis: a lane per owner of the issues' repositories, then the whole-set
     * reviewers. No task works in the project's own repository, so its issues get no lane of their
     * own where a reviewer reads them, and a lane that holds them reads every repository.
     */
    private static List<Agent> agentsOf(
            final List<Story> stories, final Rules rules, final @Nullable String own) {
        final Map<String, Set<String>> lanes = new TreeMap<>();
        final Set<String> repositories = new TreeSet<>();
        for (final Story story : stories) {
            for (final Story.Issue issue : story.issues()) {
                final String repository = issue.repository();
                repositories.add(repository);
                if (repository.equals(own)
                        && !rules.owners().containsKey(repository)
                        && !rules.reviewers().isEmpty()) {
                    continue;
                }
                lanes.computeIfAbsent(
                                rules.owners().getOrDefault(repository, repository),
                                any -> new TreeSet<>())
                        .add(repository);
            }
        }
        final List<Agent> made = new ArrayList<>();
        lanes.forEach(
                (name, owned) ->
                        made.add(
                                new Agent(
                                        name,
                                        Agent.Kind.LANE,
                                        List.copyOf(owned),
                                        own != null && owned.contains(own),
                                        rules.lane().role(),
                                        rules.lane().agent(),
                                        rules.lane().model())));
        for (final Rules.Reviewer reviewer : rules.reviewers()) {
            if (made.stream().anyMatch(agent -> agent.name().equals(reviewer.name()))) {
                throw new IllegalArgumentException(
                        "The reviewer "
                                + reviewer.name()
                                + " has the name of another agent of the analysis.");
            }
            made.add(
                    new Agent(
                            reviewer.name(),
                            Agent.Kind.REVIEWER,
                            List.copyOf(repositories),
                            true,
                            reviewer.role(),
                            reviewer.agent(),
                            reviewer.model()));
        }
        return made;
    }

    private static Standing standing(final Event.@Nullable Answered answer) {
        if (answer == null) {
            return Standing.OPEN;
        }
        return switch (answer.kind()) {
            case ACCEPTED -> Standing.ACCEPTED;
            case REJECTED -> Standing.REJECTED;
            case DISCUSSED -> Standing.IN_DISCUSSION;
        };
    }

    /** A size and an estimate in words, or nothing where an analysis gave none. */
    private static String sizes(
            final String before,
            final @Nullable String size,
            final @Nullable Integer estimate,
            final String after) {
        return size == null || estimate == null
                ? ""
                : before + size + ", " + estimate + " min" + after;
    }

    private static String words(final Result.Point point) {
        return switch (point) {
            case Result.IssueAnalysis analysis ->
                    "Your analysis of "
                            + analysis.issue()
                            + sizes(" (", analysis.size(), analysis.estimate(), ")")
                            + ", point "
                            + analysis.id()
                            + ".";
            case Result.Finding finding ->
                    "Your finding " + finding.id() + " (" + finding.kind() + "): " + finding.text();
            case Result.Proposal proposal ->
                    "Your proposal "
                            + proposal.id()
                            + " ("
                            + proposal.kind()
                            + "): "
                            + proposal.text();
        };
    }

    private static String question(final QuestionRef question) {
        return "Your question " + question.question().id() + ": " + question.question().text();
    }

    private static String answered(
            final Result.Question question,
            final Result.@Nullable Choice choice,
            final @Nullable String words) {
        final StringBuilder line = new StringBuilder("- ").append(question.id()).append(": ");
        if (choice != null) {
            line.append(choice.text());
        }
        if (words != null && !words.isBlank()) {
            line.append(choice == null ? "" : "; ").append(words.strip());
        }
        return line.toString();
    }

    /** The closed issues a poll read, null where they could not be read. */
    private static final class Closed {

        @Nullable Set<String> issues;
    }

    /** What a poll found the tasks doing, null where that could not be read. */
    private static final class Gone {

        AgentTasks.@Nullable Doing doing;
    }

    /**
     * How an agent was found at rest without its result to a revision.
     *
     * @param revision the revision
     * @param polls the polls in a row that found it at rest since it was last asked
     * @param asked how often it was asked again
     */
    private record Rest(int revision, int polls, int asked) {}

    /** The usage a poll read, null where it could not be read. */
    private static final class Usage {

        @Nullable Long all;
    }

    /** Port calls tried one after another, the first failure thrown after all were tried. */
    private static final class Failures {

        private @Nullable RuntimeException first;

        void run(final Runnable call) {
            try {
                call.run();
            } catch (final RuntimeException failed) {
                if (first == null) {
                    first = failed;
                } else {
                    first.addSuppressed(failed);
                }
            }
        }

        void suppressInto(final RuntimeException failed) {
            if (first != null) {
                failed.addSuppressed(first);
            }
        }

        void throwFirst() {
            if (first != null) {
                throw first;
            }
        }
    }

    /**
     * A point of an agent's newest result.
     *
     * @param key the agent's name and the point's id
     * @param agent the agent
     * @param point the point
     */
    record PointRef(String key, String agent, Result.Point point) {}

    /**
     * A question to the person of an agent's newest result.
     *
     * @param key the agent's name and the question's id
     * @param agent the agent
     * @param question the question
     */
    record QuestionRef(String key, String agent, Result.Question question) {}

    /**
     * One analysis's state, which its journal's events change, beside what the polls found and are
     * not journaled.
     */
    final class State {

        final String id;
        List<Story> stories = List.of();
        List<Agent> agents = List.of();
        String chat = "";
        boolean sized;
        boolean planned;
        @Nullable String extensionKey;
        @Nullable Extension extension;
        int revision = 1;
        boolean started;
        int starts;
        Instant firstStart = Instant.EPOCH;
        boolean accepted;
        boolean ended;

        /** What the order of its run says, or null for an analysis no run has. */
        Event.@Nullable Order order;

        /**
         * Whether its agents are being started now. No event holds it, so it is false after a
         * restart of the planner.
         */
        boolean starting;

        /** Where the journaled part stood last, and since when. */
        private @Nullable AnalysisStanding stood;

        Instant since = Instant.EPOCH;

        /** A result taken whose extension members were not yet formed into a revision. */
        @Nullable String pendingAgent;

        /** Why the last try to apply the pending members threw, or null where none did. */
        @Nullable String heldBack;

        /** The result the newest one taken replaced, or null for none. */
        @Nullable Result replaced;

        Instant end = Instant.EPOCH;
        int hours;
        long bound;
        long base;
        long usage;

        /**
         * The polls in a row that could not read the usage. No event holds it, so it is 0 after a
         * restart of the planner, as after each start of the agents.
         */
        int unreadPolls;

        Event.@Nullable Bound stoppedBy;
        final Map<String, Task> tasks = new LinkedHashMap<>();
        final List<Task> allTasks = new ArrayList<>();
        final Map<String, Result> results = new LinkedHashMap<>();
        final Map<String, Integer> counts = new HashMap<>();
        final Map<String, String> lastContent = new HashMap<>();
        final Map<String, List<String>> refused = new HashMap<>();

        /** The answers whose way into a task's inbox failed, kept for the next block. */
        final Map<Task, List<String>> untold = new HashMap<>();

        final Map<String, String> found = new HashMap<>();
        final Map<String, Event.Answered> answers = new LinkedHashMap<>();
        final Map<String, QuestionAnswer> questionAnswers = new LinkedHashMap<>();
        final List<AnalysisView.Change> changes = new ArrayList<>();

        /** The lines of accepted changes whose revision is not formed yet. */
        final List<String> unformed = new ArrayList<>();

        final Set<String> filed = new LinkedHashSet<>();
        final Map<String, @Nullable String> sizes = new HashMap<>();
        final Map<String, @Nullable Integer> estimates = new HashMap<>();

        /**
         * Whether an acceptance of it writes now. No event holds it, so it is false after a restart
         * of the planner, as what was kept meanwhile is gone then.
         */
        boolean accepting;

        /** Its view as it stood when the acceptance that writes now began, or null for none. */
        @Nullable AnalysisView before;

        /** How far the acceptance under way is, or null for none. */
        AnalysisView.@Nullable Accepting progress;

        /** The last save of points, while anybody can still ask what became of it. */
        Event.@Nullable Saving saving;

        /** Its writes whose end is not known, by their ids. */
        final Map<String, Event.Sent> unsettled = new LinkedHashMap<>();

        /** The issues as the analysis began with them, one it filed as it was proposed. */
        final Map<String, Story.Issue> began = new HashMap<>();

        /** What its own saves wrote last, by issue and part. */
        final Map<String, Map<IssueWrites.Part, String>> own = new HashMap<>();

        /** What each write whose end is not known writes, by its id. */
        final Map<String, Map<IssueWrites.Part, String>> sentParts = new HashMap<>();

        /** Whether anything of the last save stands. */
        boolean lastSaved;

        /** Whether an acceptance that did not go through saved anything. */
        boolean acceptanceSaved;

        /** The places of the last save's writes that do not stand. */
        final Set<PointSave.Place> missing = new HashSet<>();

        /** What saves wrote, by place. */
        final Map<PointSave.Place, PointSave.Stand> stands = new HashMap<>();

        /** The state each issue goes to that the acceptance moves. */
        final Map<String, String> moves = new LinkedHashMap<>();

        /**
         * Each agent's newest result given while an acceptance writes or the agents are started.
         */
        final Map<String, String> meanwhile = new LinkedHashMap<>();

        /**
         * Whether its end was asked while points were written or the agents were started, and it is
         * not ended yet.
         */
        boolean ending;

        /** Whether its agents are being stopped for its end, while it is not held. */
        boolean stopping;

        /**
         * The person's answers, each by the question as it read then, so one its agent replaced
         * under the same id stays answered as it was.
         */
        final Map<QuestionRef, QuestionAnswer> answered = new LinkedHashMap<>();

        /**
         * The issues' texts the agents were given at their start, by issue. No event holds them, so
         * they are not known after a restart of the planner.
         */
        @Nullable Map<String, String> given;

        /** The questions as they read when the person put them into discussion, by their keys. */
        final Map<String, QuestionRef> discussed = new HashMap<>();

        /**
         * The issues without an analysis the board held as closed at its last read. No event holds
         * them, so after a restart each holds the acceptance until the board is read again.
         */
        Set<String> closedIssues = Set.of();

        /** The issues the acceptance leaves in their states. */
        final Set<String> kept = new LinkedHashSet<>();

        /** The tasks the analysis no longer needs that are not known as stopped. */
        final Set<Task> unstopped = new LinkedHashSet<>();

        /** The keys of starts no answer is recorded of, by an earlier life of the planner too. */
        final Set<String> unanswered = new LinkedHashSet<>();

        /** The keys of the start going on now. */
        final Set<String> coming = new HashSet<>();

        /** The tasks of the start going on now, which are no poll's to stop. */
        final Set<Task> provisional = new HashSet<>();

        /**
         * The agents' tasks the last poll found ended although nobody of the analysis stopped them.
         * No event holds them: the next poll after a restart finds them again.
         */
        Set<Task> over = Set.of();

        /**
         * The agents' rests, by agent. No event holds them, so after a restart of the planner each
         * agent is asked anew.
         */
        final Map<String, Rest> rests = new HashMap<>();

        /** The revision the agents were started at. */
        private int startedAt = 1;

        /** What those tasks were not told, for one that comes back, as a restart brings it. */
        final Map<Task, List<String>> missed = new HashMap<>();

        /** The tasks whose Stop is under way now, so none is sent a second one beside it. */
        final Set<Task> beingStopped = new HashSet<>();

        State(final String id) {
            this.id = id;
        }

        void apply(final Event event) {
            switch (event) {
                case Event.Made made -> {
                    stories = made.stories();
                    agents = made.agents();
                    chat = made.chat();
                    order = made.order();
                    sized = made.sized();
                    planned = made.planned();
                    extensionKey = made.extension();
                    if (extension == null && extensionKey != null) {
                        extension = extensions.apply(extensionKey);
                        if (extension == null) {
                            throw new IllegalStateException(
                                    "The analysis "
                                            + id
                                            + " names the extension "
                                            + extensionKey
                                            + ", which nobody finds.");
                        }
                    }
                    for (final Story story : stories) {
                        for (final Story.Issue issue : story.issues()) {
                            began.put(issue.id(), issue);
                            sizes.put(issue.id(), issue.size());
                            estimates.put(issue.id(), issue.estimate());
                        }
                    }
                }
                case Event.Starting going -> {
                    unanswered.add(going.key());
                    firstStarted(going.at());
                }
                case Event.AgentStarted came -> {
                    unanswered.remove(came.key());
                    // A line the disk kept although its write failed is written a second time.
                    if (came.task() != null && !allTasks.contains(came.task())) {
                        allTasks.add(came.task());
                        unstopped.add(came.task());
                    }
                }
                case Event.Started started -> {
                    if (started.why() == Event.Why.AGAIN) {
                        results.clear();
                        refused.clear();
                        lastContent.clear();
                    }
                    found.clear();
                    over = Set.of();
                    missed.clear();
                    rests.clear();
                    startedAt = revision;
                    unstopped.addAll(started.replaced());
                    tasks.clear();
                    tasks.putAll(started.tasks());
                    unstopped.removeAll(started.tasks().values());
                    // A start of a journal without AgentStarted names its tasks here alone.
                    started.tasks().values().stream()
                            .filter(task -> !allTasks.contains(task))
                            .forEach(allTasks::add);
                    firstStarted(started.at());
                    this.started = true;
                    starts++;
                    end = started.end();
                    hours = (int) Duration.between(started.at(), started.end()).toHours();
                    bound = started.bound();
                    base = started.base();
                    usage = 0;
                    unreadPolls = 0;
                    stoppedBy = null;
                }
                case Event.ResultTaken taken -> {
                    // The same result once more with faults: its members could not be applied.
                    final boolean takenBack =
                            !taken.faults().isEmpty()
                                    && taken.agent().equals(pendingAgent)
                                    && taken.content().equals(lastContent.get(taken.agent()));
                    if (!takenBack) {
                        counts.merge(taken.agent(), 1, Integer::sum);
                    }
                    lastContent.put(taken.agent(), taken.content());
                    final Result result =
                            taken.faults().isEmpty()
                                    ? read(taken.agent(), taken.content()).result()
                                    : null;
                    pendingAgent =
                            result != null
                                            && extension != null
                                            && result.revision() == revision
                                            && !result.extension().isEmpty()
                                    ? taken.agent()
                                    : null;
                    if (result == null) {
                        refused.put(
                                taken.agent(),
                                taken.faults().isEmpty()
                                        ? List.of("result: It can no longer be read.")
                                        : taken.faults());
                        if (takenBack) {
                            final Result earlier = replaced;
                            if (earlier == null) {
                                results.remove(taken.agent());
                            } else {
                                results.put(taken.agent(), earlier);
                            }
                        }
                    } else {
                        refused.remove(taken.agent());
                        replaced = results.put(taken.agent(), result);
                    }
                }
                case Event.Answered answered -> {
                    if (answered.kind() == Kind.ACCEPTED
                            && answered.point() instanceof Result.Proposal proposal) {
                        final String filedId = answered.filed();
                        final Integer formed = answered.revision();
                        if (formed != null && formed > revision) {
                            // Before the change is taken, as its line names the old value.
                            unformed.add(line(this, proposal, filedId));
                        }
                        if (filedId != null) {
                            filed.add(filedId);
                            began.put(filedId, made(filedId, proposal));
                            sizes.put(filedId, proposal.size());
                            estimates.put(filedId, proposal.estimate());
                        } else if (proposal.kind() == Result.ProposalKind.SIZE) {
                            sizes.put(Objects.requireNonNull(proposal.issue()), proposal.size());
                        } else if (proposal.kind() == Result.ProposalKind.ESTIMATE) {
                            estimates.put(
                                    Objects.requireNonNull(proposal.issue()), proposal.estimate());
                        }
                    }
                    answers.put(answered.key(), answered);
                    if (answered.point() == null) {
                        read(answered.key(), discussed);
                    }
                }
                case Event.QuestionsAnswered answered ->
                        answered.answers()
                                .forEach(
                                        answer -> {
                                            questionAnswers.put(answer.question(), answer);
                                            questions().stream()
                                                    .filter(
                                                            question ->
                                                                    question.key()
                                                                            .equals(
                                                                                    answer
                                                                                            .question()))
                                                    .forEach(
                                                            question ->
                                                                    this.answered.put(
                                                                            question, answer));
                                        });
                case Event.Revised revised -> {
                    pendingAgent = null;
                    unformed.clear();
                    revision = revised.revision();
                    if (revised.byPerson()) {
                        revised.lines()
                                .forEach(
                                        line ->
                                                changes.add(
                                                        new AnalysisView.Change(revision, line)));
                    }
                }
                case Event.BoundReached reached -> {
                    stoppedBy = reached.bound();
                    over = Set.of();
                    usage = reached.usage();
                    unstopped.addAll(reached.unstopped());
                }
                case Event.Saving sent -> {
                    saving = sent;
                    lastSaved = false;
                    missing.clear();
                    final Map<String, Map<IssueWrites.Part, String>> parts = parts(sent);
                    for (final Event.Sent each : sent.writes()) {
                        unsettled.put(each.id(), each);
                        missing.add(new PointSave.Place(each.part(), each.target()));
                        sentParts.put(each.id(), parts(each, parts));
                    }
                }
                case Event.Settled settled -> settled.outcomes().forEach(this::settled);
                case Event.EndAsked asked -> ending = true;
                case Event.Accepted done -> {
                    accepted = true;
                    moves.putAll(done.moves());
                    kept.addAll(done.kept());
                    unstopped.addAll(done.unstopped());
                }
                case Event.Stopped stopped -> stopped.tasks().forEach(unstopped::remove);
                case Event.Ended done -> {
                    ended = true;
                    ending = false;
                    pendingAgent = null;
                    unstopped.addAll(done.unstopped());
                }
            }
            stands(event.at());
        }

        /** Notes since when it stands as it does now. */
        void stands(final Instant at) {
            final AnalysisStanding now = journaled();
            if (now != stood) {
                stood = now;
                since = at;
            }
        }

        /**
         * The tasks whose usage counts: every one of the analysis, less the base; where the usage
         * before this start could not be read, its own tasks and those before it not stopped yet,
         * since a request refused before it would be counted as an average one of its own.
         */
        List<Task> counted() {
            if (base != Event.Started.UNREAD) {
                return List.copyOf(allTasks);
            }
            final Set<Task> own = new LinkedHashSet<>(tasks.values());
            own.addAll(unstopped);
            return List.copyOf(own);
        }

        /** Keeps the time of the first start alone, since the usage is read from it on. */
        private void firstStarted(final Instant at) {
            if (firstStart.equals(Instant.EPOCH)) {
                firstStart = at;
            }
        }

        /** The bounds its order chose, else the work rules'. */
        Bounds ownBounds(final Rules now) {
            final Integer hours = order == null ? null : order.hours();
            final Long tokens = order == null ? null : order.tokensPerIssue();
            return new Bounds(
                    hours == null ? now.hoursOrBuiltIn() : hours,
                    tokens == null ? now.tokensPerIssueOrBuiltIn() : tokens);
        }

        /** The issues it analyzes, those its accepted proposals filed among them. */
        Set<String> issueIds() {
            final Set<String> issues = new HashSet<>(filed);
            stories.forEach(story -> story.issues().forEach(issue -> issues.add(issue.id())));
            return issues;
        }

        /**
         * Whether the person may end it by itself: a run's ends with its run, a draft's with its
         * draft. While its agents are started it may, and the end follows the start.
         */
        boolean endable() {
            return !closed()
                    && order == null
                    && extensionKey == null
                    && !accepting
                    && !stopping
                    && !ending;
        }

        /** How it stands for the person, null once accepted or ended; the first that holds. */
        @Nullable AnalysisStanding standing() {
            return !closed() && (starting || accepting) ? AnalysisStanding.RUNNING : journaled();
        }

        /** How it stands by its events alone, whatever runs beside them. */
        private @Nullable AnalysisStanding journaled() {
            if (closed()) {
                return null;
            }
            if (!started) {
                return AnalysisStanding.NOT_STARTED;
            }
            if (waiting().isEmpty()) {
                return AnalysisStanding.READY;
            }
            // With an agent lost, no answer of the person finishes it.
            if (stoppedBy != null || agents.stream().anyMatch(agent -> lost(agent.name()))) {
                return AnalysisStanding.STOPPED;
            }
            final boolean asked =
                    questions().stream().anyMatch(question -> answerOf(question) == null);
            return asked || !working() && blocked()
                    ? AnalysisStanding.QUESTION
                    : AnalysisStanding.RUNNING;
        }

        private boolean working() {
            return agents.stream()
                    .map(agent -> live(agent.name()))
                    .anyMatch(live -> live == Live.RUNNING || live == Live.REVISING);
        }

        /** Whether a blocking finding waits for the person. */
        private boolean blocked() {
            return points().stream()
                    .anyMatch(
                            point -> {
                                final Event.Answered answer = answerOf(point);
                                return point.point() instanceof Result.Finding finding
                                        && finding.blocks()
                                        && (answer == null || answer.kind() != Kind.REJECTED)
                                        && !settled(point.agent(), finding);
                            });
        }

        /** Takes what became of a write; one held or unknown is asked about again. */
        private void settled(final IssueWrites.Outcome outcome) {
            final Event.Sent sent = unsettled.get(outcome.write());
            if (sent == null
                    || outcome.fate() == IssueWrites.Fate.HELD
                    || outcome.fate() == IssueWrites.Fate.UNKNOWN) {
                return;
            }
            unsettled.remove(outcome.write());
            final Map<IssueWrites.Part, String> parts = sentParts.remove(outcome.write());
            if (outcome.fate() == IssueWrites.Fate.SAVED) {
                lastSaved = true;
                acceptanceSaved |= saving != null && !saving.forming();
                if (parts != null && !parts.isEmpty()) {
                    own.computeIfAbsent(sent.target(), any -> new HashMap<>()).putAll(parts);
                }
                final PointSave.Place place = new PointSave.Place(sent.part(), sent.target());
                stands.put(place, new PointSave.Stand(sent.mark(), outcome.filed()));
                missing.remove(place);
            }
            if (unsettled.isEmpty()) {
                saving = null;
            }
        }

        /** Whether a save whose end is not known writes a point. */
        boolean saves(final String key) {
            final Event.Saving open = saving;
            return open != null
                    && open.points().stream().anyMatch(point -> point.key().equals(key));
        }

        /** What the acceptance moves on, as the board's rules judge it. */
        IssueWrites.Moving moving(final List<String> staying) {
            return new IssueWrites.Moving(
                    id,
                    storyIds(),
                    stories.stream()
                            .flatMap(story -> story.issues().stream())
                            .map(Story.Issue::id)
                            .toList(),
                    extensionKey,
                    Set.copyOf(staying));
        }

        ResultReader.Reading read(final String agent, final String content) {
            final Set<String> storyIds = new HashSet<>();
            final Set<String> issueIds = new HashSet<>(filed);
            for (final Story story : stories) {
                storyIds.add(story.id());
                story.issues().forEach(issue -> issueIds.add(issue.id()));
            }
            final Set<String> names = new HashSet<>();
            agents.forEach(each -> names.add(each.name()));
            return ResultReader.read(
                    content,
                    new ResultReader.Context(
                            agent,
                            names,
                            storyIds,
                            issueIds,
                            revision,
                            extension == null ? Set.of() : extension.members(),
                            sized,
                            planned));
        }

        /**
         * The person's answer that holds for a point: one given to the point as the agent's newest
         * result still gives it. A point the agent changed since is open again.
         */
        Event.@Nullable Answered answerOf(final PointRef point) {
            final Event.Answered answer = answers.get(point.key());
            return answer != null && point.point().equals(answer.point()) ? answer : null;
        }

        /** Keeps a question as it reads now. */
        private void read(final String key, final Map<String, QuestionRef> kept) {
            for (final QuestionRef question : questions()) {
                if (question.key().equals(key)) {
                    kept.put(key, question);
                }
            }
        }

        /** The person's answer that holds for a question: one given to it as it reads now. */
        @Nullable QuestionAnswer answerOf(final QuestionRef question) {
            return answered.get(question);
        }

        /** Refuses a call of the person on an analysis that takes none, now or for good. */
        void open() {
            // An end asked for is never taken back, so nothing begins before it is made up.
            if (ended || stopping || ending && !accepting && !starting) {
                throw new AnalysisRefusal(Code.ENDED, "The analysis was ended.");
            }
            if (accepted) {
                throw new AnalysisRefusal(Code.ACCEPTED, "The analysis was accepted.");
            }
            if (progress != null) {
                throw new AnalysisRefusal(
                        Code.NOT_ACCEPTABLE,
                        "The analysis is being accepted; try again in a moment.");
            }
            requireNotStarting();
        }

        void requireNotStarting() {
            if (starting) {
                throw new AnalysisRefusal(
                        Code.STARTED,
                        "The analysis's agents are being started; try again in a moment.");
            }
        }

        boolean closed() {
            return accepted || ended;
        }

        boolean running() {
            return started && stoppedBy == null && !closed();
        }

        List<String> storyIds() {
            return stories.stream().map(Story::id).toList();
        }

        int issueCount() {
            return stories.stream().mapToInt(story -> story.issues().size()).sum() + filed.size();
        }

        String sizeOf(final String issue) {
            return Objects.requireNonNullElse(sizes.get(issue), "none");
        }

        String estimateOf(final String issue) {
            final Integer estimate = estimates.get(issue);
            return estimate == null ? "none" : String.valueOf(estimate);
        }

        List<PointRef> points() {
            final List<PointRef> points = new ArrayList<>();
            for (final Agent agent : agents) {
                final Result result = results.get(agent.name());
                if (result == null) {
                    continue;
                }
                final List<Result.Point> all = new ArrayList<>(result.issues());
                all.addAll(result.findings());
                all.addAll(result.proposals());
                all.forEach(
                        point ->
                                points.add(
                                        new PointRef(
                                                agent.name() + "/" + point.id(),
                                                agent.name(),
                                                point)));
            }
            return points;
        }

        @Nullable PointRef point(final String key) {
            return points().stream()
                    .filter(point -> point.key().equals(key))
                    .findFirst()
                    .orElse(null);
        }

        /**
         * The accepted analyses an acceptance writes, one for each issue, by their points' keys.
         */
        Map<String, Result.IssueAnalysis> written() {
            final Map<String, String> keys = new LinkedHashMap<>();
            final Map<String, Result.IssueAnalysis> written = new LinkedHashMap<>();
            for (final Event.Answered answer : answers.values()) {
                if (answer.kind() == Kind.ACCEPTED
                        && answer.point() instanceof Result.IssueAnalysis analysis) {
                    // An agent's newer result may leave an accepted analysis out; one it changed is
                    // open again and written only once accepted anew.
                    final PointRef now = point(answer.key());
                    if (now == null || now.point().equals(analysis)) {
                        final String before = keys.put(analysis.issue(), answer.key());
                        if (before != null) {
                            written.remove(before);
                        }
                        written.put(answer.key(), analysis);
                    }
                }
            }
            return written;
        }

        /**
         * The points the person sees: those of the newest results, then each accepted analysis an
         * acceptance would write although its agent left it out since.
         */
        List<PointRef> shown() {
            final List<PointRef> shown = new ArrayList<>(points());
            written()
                    .forEach(
                            (key, analysis) -> {
                                if (point(key) == null) {
                                    final String agent =
                                            key.substring(
                                                    0, key.length() - analysis.id().length() - 1);
                                    shown.add(new PointRef(key, agent, analysis));
                                }
                            });
            return shown;
        }

        /**
         * The points an acceptance takes along: those the person has not decided. A blocking
         * finding is never one, since only its rejection or its questions' answers lift it.
         */
        List<PointRef> undecided() {
            return points().stream()
                    .filter(
                            point -> {
                                final Event.Answered answer = answerOf(point);
                                return (answer == null || answer.kind() == Kind.DISCUSSED)
                                        && !(point.point() instanceof Result.Finding finding
                                                && finding.blocks());
                            })
                    .toList();
        }

        /** The analyses an acceptance writes that also accepts the points given, by issue. */
        Map<String, Result.IssueAnalysis> analyses(final List<PointRef> taken) {
            final Map<String, Result.IssueAnalysis> analyses = new LinkedHashMap<>();
            written().forEach((key, analysis) -> analyses.put(analysis.issue(), analysis));
            for (final PointRef plan : plans(taken)) {
                final Result.IssueAnalysis analysis = (Result.IssueAnalysis) plan.point();
                analyses.put(analysis.issue(), analysis);
            }
            return analyses;
        }

        /**
         * The compared parts an acceptance writes that also accepts the points given, by issue:
         * those of each analysis, and a size or an estimate that a proposal alone writes.
         */
        Map<String, Map<IssueWrites.Part, String>> parts(final List<PointRef> taken) {
            return parts(analyses(taken), taken.stream().map(PointRef::point).toList());
        }

        /** The compared parts a save writes, by issue. */
        private Map<String, Map<IssueWrites.Part, String>> parts(final Event.Saving sent) {
            final List<Result.Point> points =
                    sent.points().stream().map(Event.Taken::point).toList();
            final Map<String, Result.IssueAnalysis> analyses = new LinkedHashMap<>();
            if (!sent.forming()) {
                analyses.putAll(analyses(List.of()));
                for (final Result.Point point : points) {
                    if (point instanceof Result.IssueAnalysis analysis) {
                        analyses.put(analysis.issue(), analysis);
                    }
                }
            }
            return parts(analyses, points);
        }

        private static Map<String, Map<IssueWrites.Part, String>> parts(
                final Map<String, Result.IssueAnalysis> analyses,
                final List<? extends Result.Point> points) {
            final Map<String, Map<IssueWrites.Part, String>> parts = new LinkedHashMap<>();
            analyses.forEach((issue, analysis) -> parts.put(issue, IssueWrites.parts(analysis)));
            for (final Result.Point point : points) {
                if (point instanceof Result.Proposal proposal
                        && (proposal.kind() == Result.ProposalKind.SIZE
                                || proposal.kind() == Result.ProposalKind.ESTIMATE)) {
                    final String issue = Objects.requireNonNull(proposal.issue());
                    if (!analyses.containsKey(issue)) {
                        parts.computeIfAbsent(issue, any -> new HashMap<>())
                                .putAll(
                                        proposal.kind() == Result.ProposalKind.SIZE
                                                ? IssueWrites.sizes(proposal.size(), null)
                                                : IssueWrites.sizes(null, proposal.estimate()));
                    }
                }
            }
            return parts;
        }

        /** The compared parts one write of a save writes. */
        private static Map<IssueWrites.Part, String> parts(
                final Event.Sent sent, final Map<String, Map<IssueWrites.Part, String>> parts) {
            final Map<IssueWrites.Part, String> own =
                    new HashMap<>(parts.getOrDefault(sent.target(), Map.of()));
            final Set<IssueWrites.Part> sizes =
                    Set.of(IssueWrites.Part.SIZE, IssueWrites.Part.ESTIMATE);
            switch (sent.part()) {
                case TEXT -> own.keySet().removeAll(sizes);
                case SIZES -> own.keySet().retainAll(sizes);
                case BLOCKERS, NEW_ISSUE -> own.clear();
            }
            return own;
        }

        /** An issue the analysis filed, which begins with what its proposal says. */
        private static Story.Issue made(final String id, final Result.Proposal proposal) {
            return new Story.Issue(
                    id,
                    Objects.requireNonNullElse(proposal.title(), ""),
                    Objects.requireNonNullElse(proposal.repository(), ""),
                    Objects.requireNonNullElse(proposal.text(), ""),
                    proposal.size(),
                    proposal.estimate(),
                    "");
        }

        /** What each of the issues may hold that is nobody's change. */
        Map<String, IssueWrites.Known> known(final Set<String> issues) {
            final Map<String, IssueWrites.Known> known = new HashMap<>();
            for (final String issue : issues) {
                known.put(
                        issue,
                        new IssueWrites.Known(began.get(issue), own.getOrDefault(issue, Map.of())));
            }
            return known;
        }

        /**
         * The analyses an acceptance writes that also accepts the points given: each accepted one
         * its agent still gives, and one it left out where it gives no other of the same issue.
         */
        List<PointRef> plans(final List<PointRef> taken) {
            final List<PointRef> plans = new ArrayList<>();
            for (final PointRef point : points()) {
                final Event.Answered answer = answerOf(point);
                if (point.point() instanceof Result.IssueAnalysis
                        && (taken.contains(point)
                                || answer != null && answer.kind() == Kind.ACCEPTED)) {
                    plans.add(point);
                }
            }
            final List<PointRef> given = List.copyOf(plans);
            for (final PointRef left : shown()) {
                if (point(left.key()) == null
                        && given.stream()
                                .noneMatch(
                                        plan ->
                                                plan.agent().equals(left.agent())
                                                        && plan.point()
                                                                .issues()
                                                                .equals(left.point().issues()))) {
                    plans.add(left);
                }
            }
            return plans;
        }

        /** The last accepted proposal of a kind for each issue, by the issue. */
        Map<String, PointRef> applied(final Result.ProposalKind kind) {
            final Map<String, PointRef> applied = new LinkedHashMap<>();
            for (final Event.Answered answer : answers.values()) {
                if (answer.kind() == Kind.ACCEPTED
                        && answer.point() instanceof Result.Proposal proposal
                        && proposal.kind() == kind) {
                    applied.put(
                            Objects.requireNonNull(proposal.issue()),
                            new PointRef(answer.key(), "", proposal));
                }
            }
            return applied;
        }

        /**
         * The issues an acceptance leaves in their states: those whose analysis the person rejected
         * and those no lane covers, where it writes no analysis of them.
         */
        List<String> staying(final Map<String, IssueWrites.Accepted> written) {
            final Set<String> staying = new LinkedHashSet<>();
            for (final Event.Answered answer : answers.values()) {
                if (answer.kind() == Kind.REJECTED
                        && answer.point() instanceof Result.IssueAnalysis analysis) {
                    final PointRef now = point(answer.key());
                    if (!planned(written, analysis.issue())
                            && (now == null || now.point().equals(analysis))) {
                        staying.add(analysis.issue());
                    }
                }
            }
            inNoLane().stream().filter(issue -> !planned(written, issue)).forEach(staying::add);
            return List.copyOf(staying);
        }

        /** Whether an acceptance writes an analysis of the issue, not its decisions alone. */
        private static boolean planned(
                final Map<String, IssueWrites.Accepted> written, final String issue) {
            final IssueWrites.Accepted accepted = written.get(issue);
            return accepted != null && accepted.analysis() != null;
        }

        /**
         * The issues the analysis was made for that a lane works and no analysis covers, closed
         * ones among them: neither one of a newest result nor one the person decided and its agent
         * left out since. An issue filed since is not among them, as its proposal carried its text,
         * size and estimate.
         */
        Set<String> uncovered() {
            return !started || closed() ? Set.of() : unanalyzed(true);
        }

        /**
         * The issues the analysis was made for that no lane works and no analysis covers. One an
         * accepted proposal filed is not among them.
         */
        Set<String> inNoLane() {
            return unanalyzed(false);
        }

        /** The issues it was made for without an analysis, in repositories a lane works or not. */
        private Set<String> unanalyzed(final boolean laned) {
            final Set<String> worked = new HashSet<>();
            for (final Agent agent : agents) {
                if (agent.kind() == Agent.Kind.LANE) {
                    worked.addAll(agent.repositories());
                }
            }
            final Set<String> unanalyzed = new LinkedHashSet<>();
            for (final Story story : stories) {
                for (final Story.Issue issue : story.issues()) {
                    if (worked.contains(issue.repository()) == laned) {
                        unanalyzed.add(issue.id());
                    }
                }
            }
            for (final PointRef point : points()) {
                if (point.point() instanceof Result.IssueAnalysis analysis) {
                    unanalyzed.remove(analysis.issue());
                }
            }
            for (final Event.Answered answer : answers.values()) {
                if (answer.kind() != Kind.DISCUSSED
                        && answer.point() instanceof Result.IssueAnalysis analysis
                        && point(answer.key()) == null) {
                    unanalyzed.remove(analysis.issue());
                }
            }
            return unanalyzed;
        }

        /** The open issues that still need an analysis. */
        private List<String> owed() {
            return uncovered().stream().filter(issue -> !closedIssues.contains(issue)).toList();
        }

        /** Whether an agent's result holds a question to the person that no answer holds for. */
        boolean asks(final String agent, final Result result) {
            return result.questions().stream()
                    .anyMatch(
                            question ->
                                    answerOf(
                                                    new QuestionRef(
                                                            agent + "/" + question.id(),
                                                            agent,
                                                            question))
                                            == null);
        }

        /** Why an agent's work is not finished, or null where it is or an open question says it. */
        private @Nullable String unfinished(final String agent) {
            if (lost(agent)) {
                return "The task of " + agent + " ended without a finished result.";
            }
            // Worded to follow "waits for", as the page puts a line it does not know.
            return silent(agent)
                    ? agent
                            + ", which rests without a result to revision "
                            + revision
                            + " though it was asked for it again; Analyze again starts every agent"
                            + " anew and keeps your answers."
                    : open(agent);
        }

        /**
         * Whether an agent owes a result to a revision formed since its newest one, or since its
         * start where it gave none; one with a question open to the person owes none yet.
         */
        boolean owesRevision(final String agent) {
            final Result result = results.get(agent);
            if (result == null) {
                return revision > startedAt;
            }
            final boolean asking =
                    result.state() == Result.AgentState.ASKING && asks(agent, result);
            return result.revision() < revision && !asking;
        }

        /** Whether an agent still rests without the result it was asked for the last time. */
        boolean silent(final String agent) {
            final Rest rest = rests.get(agent);
            return running()
                    && rest != null
                    && rest.revision() == revision
                    && rest.asked() >= MOST_ASKED
                    && rest.polls() >= REST_POLLS
                    && owesRevision(agent);
        }

        /** Whether an agent's task ended by itself although its work is not finished. */
        private boolean lost(final String agent) {
            final Task task = tasks.get(agent);
            return running() && task != null && over.contains(task) && !finished(agent);
        }

        /** Whether an agent's newest result finishes its work at this revision. */
        private boolean finished(final String agent) {
            final Result result = results.get(agent);
            return result != null
                    && open(agent) == null
                    && !asks(agent, result)
                    && result.agentQuestions().isEmpty()
                    && !owes(agent);
        }

        /** What an agent's newest result lacks, whatever became of its task. */
        private @Nullable String open(final String agent) {
            if (refused.containsKey(agent)) {
                return "The newest result of " + agent + " was refused.";
            }
            final String unusable = found.get(agent);
            if (unusable != null) {
                return "The newest result of " + agent + " cannot be used: " + unusable + ".";
            }
            final Result result = results.get(agent);
            if (result == null
                    || result.revision() != revision
                            && !(result.state() == Result.AgentState.ASKING
                                    && result.questions().isEmpty())) {
                return agent + " has no result to revision " + revision + ".";
            }
            if (result.state() == Result.AgentState.DONE
                    || asks(agent, result)
                    || !result.agentQuestions().isEmpty()) {
                return null;
            }
            if (result.state() != Result.AgentState.ASKING) {
                return agent + " has no finished result to revision " + revision + ".";
            }
            return result.questions().isEmpty()
                    ? agent + " asks without a question; it waits in its console."
                    : agent + " has no finished result since your answer.";
        }

        /** Whether the person answered every question that carries the agent's finding. */
        private boolean settled(final String agent, final Result.Finding finding) {
            final List<QuestionRef> carrying =
                    questions().stream()
                            .filter(question -> question.agent().equals(agent))
                            .filter(question -> finding.id().equals(question.question().finding()))
                            .toList();
            return !carrying.isEmpty()
                    && carrying.stream().allMatch(question -> answerOf(question) != null);
        }

        List<QuestionRef> questions() {
            final List<QuestionRef> questions = new ArrayList<>();
            for (final Agent agent : agents) {
                final Result result = results.get(agent.name());
                if (result != null) {
                    result.questions()
                            .forEach(
                                    question ->
                                            questions.add(
                                                    new QuestionRef(
                                                            agent.name() + "/" + question.id(),
                                                            agent.name(),
                                                            question)));
                }
            }
            return questions;
        }

        /**
         * The questions the person sees: those of the newest results, then each answered one an
         * acceptance writes as a decision although its agent left it out or replaced it since.
         */
        List<QuestionRef> shownQuestions() {
            final Set<QuestionRef> shown = new LinkedHashSet<>(questions());
            shown.addAll(answered.keySet());
            return List.copyOf(shown);
        }

        Live live(final String agent) {
            if (!started) {
                return Live.WAITING;
            }
            // An agent is as it was until its own task was stopped.
            if (!running() && !unstopped.contains(tasks.get(agent))) {
                return Live.ENDED;
            }
            if (lost(agent)) {
                return Live.ENDED;
            }
            final Result result = results.get(agent);
            if (result == null) {
                return Live.RUNNING;
            }
            if (result.revision() < revision) {
                return Live.REVISING;
            }
            if (result.state() == Result.AgentState.ASKING) {
                return Live.ASKING;
            }
            return finished(agent) ? Live.RESULT_GIVEN : Live.RUNNING;
        }

        /** The agent of a name, as it was recorded when the analysis was made. */
        private Agent agent(final String name) {
            return agents.stream()
                    .filter(agent -> agent.name().equals(name))
                    .findFirst()
                    .orElseThrow(
                            () ->
                                    new IllegalStateException(
                                            "The analysis has no agent " + name + "."));
        }

        /** Whether an open issue of the lane's repositories still needs an analysis. */
        private boolean owes(final String name) {
            final List<String> owed = owed();
            return agents.stream()
                    .filter(agent -> agent.name().equals(name) && agent.kind() == Agent.Kind.LANE)
                    .anyMatch(
                            agent ->
                                    stories.stream()
                                            .flatMap(story -> story.issues().stream())
                                            .anyMatch(
                                                    issue ->
                                                            owed.contains(issue.id())
                                                                    && agent.repositories()
                                                                            .contains(
                                                                                    issue
                                                                                            .repository())));
        }

        List<String> waiting() {
            final List<String> waiting = new ArrayList<>();
            if (!started) {
                waiting.add("The agents are not started yet.");
                return waiting;
            }
            for (final Agent agent : agents) {
                final String unfinished = unfinished(agent.name());
                if (unfinished != null) {
                    waiting.add(unfinished);
                }
            }
            final String unset = pendingAgent;
            final String why = heldBack;
            if (unset != null && why != null && extension != null && results.containsKey(unset)) {
                waiting.add(
                        unset
                                + "'s order, which could not be set on the "
                                + extension.noun()
                                + "'s draft yet and is tried again by itself: "
                                + (why.endsWith(".") ? why : why + "."));
            }
            owed().forEach(issue -> waiting.add("The issue " + issue + " has no analysis."));
            for (final PointRef point : points()) {
                final Event.Answered answer = answerOf(point);
                if (point.point() instanceof Result.Finding finding
                        && finding.blocks()
                        && (answer == null || answer.kind() != Kind.REJECTED)
                        && !settled(point.agent(), finding)) {
                    waiting.add("The finding " + point.key() + " blocks.");
                }
            }
            for (final QuestionRef question : questions()) {
                if (answerOf(question) == null) {
                    waiting.add("The question " + question.key() + " to you is open.");
                }
            }
            results.forEach(
                    (agent, result) ->
                            result.agentQuestions()
                                    .forEach(
                                            asked ->
                                                    waiting.add(
                                                            agent
                                                                    + " asks "
                                                                    + asked.to()
                                                                    + " ("
                                                                    + agent
                                                                    + "/"
                                                                    + asked.id()
                                                                    + ").")));
            return waiting;
        }
    }
}
