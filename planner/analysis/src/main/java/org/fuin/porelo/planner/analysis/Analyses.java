package org.fuin.porelo.planner.analysis;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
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

    /** The poll in a row that cannot read the agents' usage at which they are stopped. */
    private static final int UNREAD_POLLS = 3;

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
        if (!ID.matcher(id).matches() || analyses.containsKey(id) || unreadable.containsKey(id)) {
            throw new IllegalStateException("The id " + id + " cannot name a new analysis.");
        }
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
                        extension == null ? null : extension.key()));
        analyses.put(id, state);
        return new Made(id, chat, made);
    }

    /**
     * Starts every agent of a made analysis in its chat, with the work rules' bounds.
     *
     * @param id the analysis
     * @return each agent's task, by the agent's name
     */
    public synchronized Map<String, Task> start(final String id) {
        final State state = state(id);
        state.open();
        if (state.started) {
            throw new AnalysisRefusal(Code.STARTED, "The analysis's agents were started already.");
        }
        final Rules now = rules.analysis();
        return startAll(
                state, Event.Why.START, now.hoursOrBuiltIn(), now.tokensPerIssueOrBuiltIn(), 0);
    }

    /**
     * Reads every agent's newest result and checks the bounds: at the end time or the usage bound
     * every agent's task is stopped. The bounds are checked even where a task could not be read. A
     * poll that cannot read the usage leaves the agents running until the end time; the third such
     * poll in a row stops them as at the usage bound. Porelo is read and the tasks are stopped
     * while the analysis is not held, so a slow answer keeps nobody from reading or answering it;
     * what was read is taken only where the analysis's agents were neither replaced nor accepted
     * meanwhile. While an acceptance writes, a poll records and stops nothing of the analysis, but
     * a bound whose stops went out as the acceptance began is recorded. An accepted analysis's poll
     * stops each task whose Stop failed before.
     *
     * @param id the analysis
     */
    public void poll(final String id) {
        final boolean accepted;
        synchronized (this) {
            accepted = state(id).closed();
        }
        if (accepted) {
            stopLeft(id);
            return;
        }
        final Map<String, Task> tasks;
        final List<Task> allTasks;
        final int starts;
        final Instant since;
        final boolean bounded;
        synchronized (this) {
            final State state = state(id);
            if (!state.started || state.closed() || state.accepting) {
                return;
            }
            tasks = new LinkedHashMap<>(state.tasks);
            allTasks = List.copyOf(state.allTasks);
            starts = state.starts;
            since = state.firstStart;
            bounded = state.stoppedBy == null;
        }
        final Failures failures = new Failures();
        final Map<String, AgentTasks.Newest> read = new LinkedHashMap<>();
        tasks.forEach((agent, task) -> failures.run(() -> read.put(agent, agents.newest(task))));
        final Usage usage = new Usage();
        if (bounded) {
            failures.run(() -> usage.all = agents.usage(allTasks, since));
        }
        final List<Runnable> tells = new ArrayList<>();
        Event.@Nullable Bound reached = null;
        long reachedAt = 0;
        synchronized (this) {
            final State state = state(id);
            if (state.starts == starts && !state.closed() && !state.accepting) {
                boolean found = false;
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
                if (bounded && state.stoppedBy == null) {
                    // Porelo owes an answer while it restarts, or a record of a task just started,
                    // so one miss stops nobody; a usage that stays unread is no proof the bound
                    // holds.
                    final Long all = usage.all;
                    state.unreadPolls = all == null ? state.unreadPolls + 1 : 0;
                    final long now = all == null ? state.usage : all - state.base;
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
                if (found) {
                    changes.accept(id);
                }
            }
        }
        tells.forEach(failures::run);
        if (reached != null) {
            final Event.Bound bound = reached;
            final long at = reachedAt;
            final Failures stops = stopAll(tasks.values());
            failures.run(
                    () -> {
                        synchronized (this) {
                            final State state = state(id);
                            if (state.starts == starts
                                    && !state.closed()
                                    && state.stoppedBy == null) {
                                // Also while an acceptance writes: the agents are stopped, which
                                // must show where that acceptance fails.
                                record(state, new Event.BoundReached(now(), bound, at));
                            }
                        }
                        stops.throwFirst();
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
     * acceptance writes is kept, the newest of each agent, and taken once the acceptance failed.
     *
     * @param id the analysis
     * @param agent the agent's name
     * @param file the result file's text
     */
    public synchronized void resultGiven(final String id, final String agent, final String file) {
        final State state = state(id);
        if (!state.started) {
            throw new AnalysisRefusal(Code.NOT_STARTED, "The analysis's agents are not started.");
        }
        if (state.closed()) {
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
     * also one its agent left out of a newer result, which the acceptance then leaves out.
     *
     * @param id the analysis
     * @param key the point's or question's key, as the view names it
     * @param answer the answer
     */
    public synchronized void answer(final String id, final String key, final Answer answer) {
        final State state = state(id);
        state.open();
        final PointRef point = state.shown(key);
        if (point == null) {
            final QuestionRef question = state.question(key);
            if (question == null || !(answer instanceof Answer.Discuss)) {
                throw new AnalysisRefusal(
                        Code.UNKNOWN_POINT, "The analysis has no point " + key + ".");
            }
            if (state.questionAnswers.containsKey(key)) {
                throw new AnalysisRefusal(Code.ANSWERED, "The question was answered already.");
            }
            discuss(state, question.agent(), key, question(question), null);
            return;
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
        switch (answer) {
            case Answer.Accept accept -> {
                final List<String> lines = new ArrayList<>();
                try {
                    acceptOne(state, point, lines);
                } finally {
                    if (!lines.isEmpty()) {
                        revise(state, lines, true);
                    }
                }
            }
            case Answer.Reject reject ->
                    record(
                            state,
                            new Event.Answered(
                                    now(),
                                    key,
                                    Kind.REJECTED,
                                    reject.reason().strip(),
                                    null,
                                    null,
                                    point.point()));
            case Answer.Discuss discuss ->
                    discuss(state, point.agent(), key, words(point.point()), point.point());
        }
    }

    /**
     * The person's answers to one block of questions: each goes to the journal and into the asking
     * agent's inbox; a question left out stays open. An answer to a question that carries a finding
     * is written into an issue at the acceptance and cannot be changed later, so what it would
     * write is judged first. Answers that did not reach their agent go to it with the next block.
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
        final State state = state(id);
        state.open();
        final Set<String> keys = new HashSet<>();
        final List<String> already = new ArrayList<>();
        final List<QuestionAnswer> taken = new ArrayList<>();
        final Map<String, List<String>> told = new TreeMap<>();
        for (final QuestionAnswer answer : answers) {
            final QuestionRef question = state.question(answer.question());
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
            if (state.questionAnswers.containsKey(answer.question())) {
                already.add(answer.question());
                continue;
            }
            if (question.question().finding() != null) {
                final String said = decision(question.question(), answer);
                judge.accept(answer.question(), said);
                // An open code fence hides what follows it only while the lines stand apart.
                final String written = oneLine(said);
                if (!written.equals(said)) {
                    judge.accept(answer.question(), written);
                }
            }
            taken.add(answer);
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
                                        agents.tell(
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
     * Accepts every point not yet accepted or rejected, of the issues and across issues; the
     * changes it applies form one new revision. Each point is journaled as soon as it is applied,
     * so a failure midway leaves the points before it accepted and applies none of them twice.
     *
     * @param id the analysis
     */
    public synchronized void acceptAll(final String id) {
        final State state = state(id);
        state.open();
        final List<String> lines = new ArrayList<>();
        try {
            for (final PointRef point : state.points()) {
                final Event.Answered earlier = state.answerOf(point);
                if (earlier == null || earlier.kind() == Kind.DISCUSSED) {
                    acceptOne(state, point, lines);
                }
            }
        } finally {
            if (!lines.isEmpty()) {
                revise(state, lines, true);
            }
        }
    }

    /**
     * The line a person's answer to a question that carries a SCOPE finding leaves under the
     * issue's Operator decisions: the question, the choice taken with its line, and the person's
     * words.
     */
    private static String decision(final Result.Question question, final QuestionAnswer answer) {
        final StringBuilder line = new StringBuilder(question.text().strip());
        final Result.Choice choice =
                question.choices().stream()
                        .filter(offered -> offered.id().equals(answer.choice()))
                        .findFirst()
                        .orElse(null);
        if (choice != null) {
            line.append(' ').append(choice.text()).append(": ").append(choice.line());
        }
        final String words = answer.words();
        if (words != null && !words.isBlank()) {
            line.append(choice == null ? " " : "; ").append(words.strip());
        }
        return line.toString();
    }

    /**
     * The decision as the issue holds it: its line breaks as blanks, so no heading or code fence in
     * the person's words begins a line, which the board would refuse.
     */
    private static String oneLine(final String decision) {
        return decision.replaceAll("\\s*\\R\\s*", " ");
    }

    /**
     * Accepts the analysis: refused while an agent has no result to the current revision, or a
     * blocking finding, a question between agents or a question to the person is open. Each issue's
     * analysis as the person accepted it is written into the issue, and the agents are stopped;
     * what it writes is checked first as a whole, so an issue that cannot take it refuses the
     * acceptance with nothing written. A write the board refuses all the same ends the acceptance
     * there, and the refusal names the issues written already. A task whose Stop fails keeps
     * nothing from the acceptance: each poll stops it again until it stops.
     *
     * <p>The writes and the stops are made while the analysis is not held, so it is read meanwhile
     * as it stood before; the person's other calls are refused until they are done, and what an
     * agent hands in and an end are kept until then. Two acceptances never write side by side.
     *
     * @param id the analysis
     */
    public void accept(final String id) {
        final State state;
        final Map<String, IssueWrites.Accepted> written;
        final List<Task> running;
        synchronized (this) {
            state = state(id);
            state.open();
            final List<String> waiting = state.waiting();
            if (!waiting.isEmpty()) {
                throw new AnalysisRefusal(
                        Code.NOT_ACCEPTABLE, "The analysis cannot be accepted yet.", waiting);
            }
            written = toWrite(state);
            running = state.running() ? List.copyOf(state.tasks.values()) : List.of();
            state.accepting = true;
        }
        final Failures failures = new Failures();
        final List<Runnable> tells = new ArrayList<>();
        Event.@Nullable Accepted done = null;
        try {
            synchronized (writing) {
                writes.check(written);
                write(written);
            }
            done = new Event.Accepted(now(), stopEach(running));
        } catch (final RuntimeException failed) {
            failures.run(
                    () -> {
                        throw failed;
                    });
        } finally {
            settle(state, done, failures, tells);
        }
        tells.forEach(failures::run);
        failures.throwFirst();
    }

    /**
     * Ends an acceptance's writing: records it once all is written, else takes what the agents
     * handed in meanwhile, and ends the analysis where that was asked meanwhile.
     */
    private synchronized void settle(
            final State state,
            final Event.@Nullable Accepted done,
            final Failures failures,
            final List<Runnable> tells) {
        state.accepting = false;
        if (done != null) {
            failures.run(() -> record(state, done));
        }
        final Map<String, String> meanwhile = new LinkedHashMap<>(state.meanwhile);
        state.meanwhile.clear();
        if (!state.accepted) {
            failures.run(() -> formPending(state, tells));
            meanwhile.forEach(
                    (agent, file) -> failures.run(() -> taken(state, agent, file, tells)));
        }
        if (state.ending) {
            state.ending = false;
            failures.run(() -> end(state.id));
        }
    }

    /** Everything the acceptance writes, by issue. */
    private static Map<String, IssueWrites.Accepted> toWrite(final State state) {
        final Map<String, Result.IssueAnalysis> analyses = new LinkedHashMap<>();
        state.written().forEach((key, analysis) -> analyses.put(analysis.issue(), analysis));
        final Map<String, List<String>> decisions = new LinkedHashMap<>();
        for (final QuestionRef question : state.questions()) {
            final QuestionAnswer answer = state.questionAnswers.get(question.key());
            if (question.question().finding() != null && answer != null) {
                final String decision = oneLine(decision(question.question(), answer));
                question.question()
                        .issues()
                        .forEach(
                                issue ->
                                        decisions
                                                .computeIfAbsent(issue, any -> new ArrayList<>())
                                                .add(decision));
            }
        }
        final Set<String> issues = new LinkedHashSet<>(analyses.keySet());
        issues.addAll(decisions.keySet());
        final Map<String, IssueWrites.Accepted> written = new LinkedHashMap<>();
        for (final String issue : issues) {
            written.put(
                    issue,
                    new IssueWrites.Accepted(
                            analyses.get(issue), decisions.getOrDefault(issue, List.of())));
        }
        return written;
    }

    /** Writes what the acceptance writes; a refusal names what stands on the board already. */
    private void write(final Map<String, IssueWrites.Accepted> issues) {
        final Set<String> standing = new LinkedHashSet<>();
        try {
            issues.forEach(
                    (issue, accepted) -> {
                        final Result.IssueAnalysis analysis = accepted.analysis();
                        if (analysis != null) {
                            writes.analysis(
                                    issue,
                                    analysis.plan(),
                                    analysis.size(),
                                    analysis.estimate(),
                                    analysis.toCheck(),
                                    analysis.acceptance());
                            standing.add(issue);
                        }
                        for (final String decision : accepted.decisions()) {
                            writes.decision(issue, decision);
                            standing.add(issue);
                        }
                    });
        } catch (final AnalysisRefusal refused) {
            if (standing.isEmpty()) {
                throw refused;
            }
            final List<String> reasons = new ArrayList<>(refused.reasons());
            reasons.add(
                    "The acceptance is written already into " + String.join(", ", standing) + ".");
            throw new AnalysisRefusal(
                    refused.code(), String.valueOf(refused.getMessage()), reasons);
        }
    }

    /**
     * Starts every agent anew at the current revision and stops the ones it replaces, with the work
     * rules' bounds read anew; the person's answers stay and are handed to the new agents.
     *
     * @param id the analysis
     * @return each agent's new task, by the agent's name
     */
    public synchronized Map<String, Task> again(final String id) {
        final State state = state(id);
        state.open();
        if (!state.started) {
            throw new AnalysisRefusal(Code.NOT_STARTED, "The analysis's agents are not started.");
        }
        final List<Task> old = state.running() ? List.copyOf(state.tasks.values()) : List.of();
        final Rules now = rules.analysis();
        final Map<String, Task> started =
                startAll(
                        state,
                        Event.Why.AGAIN,
                        now.hoursOrBuiltIn(),
                        now.tokensPerIssueOrBuiltIn(),
                        usageNow(state));
        stopAll(old).throwFirst();
        return started;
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
    public synchronized Map<String, Task> extend(
            final String id, final int hours, final long tokensPerIssue) {
        final State state = state(id);
        state.open();
        if (state.stoppedBy == null) {
            throw new AnalysisRefusal(
                    Code.NOT_STOPPED, "Only an analysis a bound stopped is extended.");
        }
        if (hours < 1 || hours > 168 || tokensPerIssue < 1) {
            throw new AnalysisRefusal(
                    Code.BOUNDS, "The hours are 1 to 168 and the tokens per issue above 0.");
        }
        return startAll(state, Event.Why.EXTEND, hours, tokensPerIssue, usageNow(state));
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
     * Ends an analysis that is no longer wanted: each agent is stopped as an acceptance stops it,
     * the end is journaled, and the analysis takes no more answers. Ending an ended one changes
     * nothing. One asked while an acceptance writes is kept, and ends the analysis after it.
     *
     * @param id the analysis
     */
    public synchronized void end(final String id) {
        final State state = state(id);
        if (state.ended) {
            return;
        }
        if (state.accepting) {
            state.ending = true;
            return;
        }
        final List<Task> unstopped = state.running() ? stopEach(state.tasks.values()) : List.of();
        record(state, new Event.Ended(now(), unstopped));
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
     * Forms the revision a stop left unformed: a result taken whose extension members were applied,
     * or not yet, before its revision was journaled. Each such member is applied again, which the
     * extension takes as the one application it may already have written, and the revision is
     * formed. Called once the analyses are read, outside the extension's own hold.
     */
    public void resume() {
        final Failures failures = new Failures();
        for (final String id : ids()) {
            failures.run(
                    () -> {
                        final List<Runnable> tells = new ArrayList<>();
                        synchronized (this) {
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
        // One left while an acceptance writes is formed after it, where it failed.
        if (agent == null
                || extension == null
                || result == null
                || state.closed()
                || state.accepting) {
            return;
        }
        final List<String> lines = new ArrayList<>();
        result.extension()
                .forEach(
                        (member, value) ->
                                lines.addAll(
                                        extension.apply(
                                                state.id, state.revision, agent, member, value)));
        // Cleared once applied, so an application that threw is tried again.
        state.pendingAgent = null;
        if (!lines.isEmpty()) {
            revise(state, lines, false, tells);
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
     * The whole state of an analysis. Its usage is the one read at the last poll, or when a bound
     * stopped it.
     *
     * @param id the analysis
     * @return its view
     */
    public synchronized AnalysisView view(final String id) {
        final State state = state(id);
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
                            point.key(),
                            point.agent(),
                            state.tasks.get(point.agent()),
                            point.point(),
                            standing(answer),
                            answer == null ? null : answer.reason(),
                            answer == null ? null : answer.revision(),
                            answer == null ? null : answer.filed()));
        }
        final List<AnalysisView.QuestionView> questions = new ArrayList<>();
        for (final QuestionRef question : state.questions()) {
            final QuestionAnswer answer = state.questionAnswers.get(question.key());
            final Event.Answered discussed = state.answers.get(question.key());
            questions.add(
                    new AnalysisView.QuestionView(
                            question.key(),
                            question.agent(),
                            state.tasks.get(question.agent()),
                            question.question(),
                            answer != null
                                    ? Standing.ANSWERED
                                    : discussed != null && discussed.kind() == Kind.DISCUSSED
                                            ? Standing.IN_DISCUSSION
                                            : Standing.OPEN,
                            answer));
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
                state.closed() ? List.of() : state.waiting());
    }

    // -- What the calls share --

    private Map<String, Task> startAll(
            final State state,
            final Event.Why why,
            final int hours,
            final long tokensPerIssue,
            final long base) {
        final long bound;
        try {
            bound = Math.multiplyExact(tokensPerIssue, Math.max(1, state.issueCount()));
        } catch (final ArithmeticException tooLarge) {
            throw new AnalysisRefusal(
                    Code.BOUNDS, "The usage bound is too large for the analysis's issues.");
        }
        final List<Story> stories = board.stories(state.storyIds());
        final Map<String, String> given = new LinkedHashMap<>();
        given.put("stories.md", Prompts.stories(stories, state.revision));
        given.put("answers.md", Prompts.answers(state));
        given.put("format.md", Prompts.FORMAT_GUIDE);
        if (state.extension != null) {
            given.putAll(state.extension.given());
        }
        final Map<String, Task> started = new LinkedHashMap<>();
        try {
            for (final Agent agent : state.agents) {
                started.put(
                        agent.name(),
                        agents.start(
                                new AgentTasks.Start(
                                        state.id,
                                        state.storyIds(),
                                        agent,
                                        state.chat,
                                        Prompts.prompt(state.id, agent, state.revision),
                                        given,
                                        RESULT_FILE)));
            }
        } catch (final RuntimeException failed) {
            stopAll(started.values()).suppressInto(failed);
            throw failed;
        }
        final Instant now = now();
        try {
            record(
                    state,
                    new Event.Started(
                            now, why, started, now.plus(Duration.ofHours(hours)), bound, base));
        } catch (final RuntimeException failed) {
            // A start nothing journals is one no poll, bound or acceptance ever stops.
            stopAll(started.values()).suppressInto(failed);
            throw failed;
        }
        return Map.copyOf(started);
    }

    /** Stops each task, each tried even where an earlier one failed. */
    /** Stops each task; answers those whose Stop failed. */
    private List<Task> stopEach(final Collection<Task> tasks) {
        final List<Task> failed = new ArrayList<>();
        for (final Task task : List.copyOf(tasks)) {
            try {
                agents.stop(task);
            } catch (final RuntimeException notStopped) {
                failed.add(task);
            }
        }
        return failed;
    }

    /**
     * Stops each task an accepted analysis's earlier Stop left running, outside the hold, and
     * journals those stopped.
     */
    private void stopLeft(final String id) {
        final List<Task> left;
        synchronized (this) {
            left = List.copyOf(state(id).unstopped);
        }
        final Failures failures = new Failures();
        final List<Task> stopped = new ArrayList<>();
        for (final Task task : left) {
            failures.run(
                    () -> {
                        agents.stop(task);
                        stopped.add(task);
                    });
        }
        if (!stopped.isEmpty()) {
            failures.run(
                    () -> {
                        synchronized (this) {
                            record(state(id), new Event.Stopped(now(), stopped));
                        }
                    });
        }
        failures.throwFirst();
    }

    private Failures stopAll(final Collection<Task> tasks) {
        final Failures failures = new Failures();
        for (final Task task : List.copyOf(tasks)) {
            failures.run(() -> agents.stop(task));
        }
        return failures;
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
        if (content.equals(state.lastContent.get(agent))) {
            return;
        }
        final ResultReader.Reading reading = state.read(agent, content);
        final List<String> faults = new ArrayList<>(reading.faults());
        final Result result = reading.result();
        final Extension extension = state.extension;
        if (result != null && extension != null) {
            result.extension()
                    .forEach(
                            (member, value) ->
                                    faults.addAll(extension.check(agent, member, value)));
        }
        record(state, new Event.ResultTaken(now(), agent, content, faults));
        if (!faults.isEmpty()) {
            if (state.running()) {
                final Task task = Objects.requireNonNull(state.tasks.get(agent));
                final String words =
                        "Your newest result was refused; the planner keeps your earlier one:\n- "
                                + String.join("\n- ", faults);
                tells.add(() -> agents.tell(task, words));
            }
            return;
        }
        // An extension's proposals are applied only from a result to the current revision, the
        // one they were worked out on.
        if (result != null && extension != null && result.revision() == state.revision) {
            final List<String> lines = new ArrayList<>();
            result.extension()
                    .forEach(
                            (member, value) ->
                                    lines.addAll(
                                            extension.apply(
                                                    state.id,
                                                    state.revision,
                                                    agent,
                                                    member,
                                                    value)));
            if (!lines.isEmpty()) {
                revise(state, lines, false, tells);
            }
        }
    }

    /**
     * Accepts one point: a proposal is applied through the issue writes and journaled at once, so a
     * failure further on never applies it twice.
     */
    private void acceptOne(final State state, final PointRef point, final List<String> lines) {
        final int before = lines.size();
        final String filed = apply(state, point, lines);
        record(
                state,
                new Event.Answered(
                        now(),
                        point.key(),
                        Kind.ACCEPTED,
                        null,
                        lines.size() > before ? state.revision + 1 : null,
                        filed,
                        point.point()));
    }

    private @Nullable String apply(
            final State state, final PointRef point, final List<String> lines) {
        if (!(point.point() instanceof Result.Proposal proposal)) {
            return null;
        }
        final String issue = proposal.issue();
        return switch (proposal.kind()) {
            case NEW_ISSUE -> {
                final String filed =
                        writes.file(
                                Objects.requireNonNull(proposal.story()),
                                Objects.requireNonNull(proposal.repository()),
                                Objects.requireNonNull(proposal.title()),
                                proposal.text(),
                                Objects.requireNonNull(proposal.size()),
                                Objects.requireNonNull(proposal.estimate()));
                lines.add(
                        "New issue "
                                + filed
                                + " \""
                                + proposal.title()
                                + "\" in "
                                + proposal.story()
                                + ", "
                                + proposal.size()
                                + ", "
                                + proposal.estimate()
                                + " min");
                yield filed;
            }
            case SIZE -> {
                final String size = Objects.requireNonNull(proposal.size());
                writes.size(Objects.requireNonNull(issue), size);
                lines.add(issue + ": size " + state.sizeOf(issue) + " -> " + size);
                yield null;
            }
            case ESTIMATE -> {
                final int estimate = Objects.requireNonNull(proposal.estimate());
                writes.estimate(Objects.requireNonNull(issue), estimate);
                lines.add(
                        issue
                                + ": estimate "
                                + state.estimateOf(issue)
                                + " -> "
                                + estimate
                                + " min");
                yield null;
            }
            case BLOCKER_ADDED, BLOCKER_REMOVED -> {
                final boolean added = proposal.kind() == Result.ProposalKind.BLOCKER_ADDED;
                writes.blocker(
                        Objects.requireNonNull(issue),
                        Objects.requireNonNull(proposal.blocker()),
                        added);
                lines.add(
                        issue
                                + (added ? " waits on " : " no longer waits on ")
                                + proposal.blocker());
                yield null;
            }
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

    private void revise(final State state, final List<String> lines, final boolean byPerson) {
        final List<Runnable> tells = new ArrayList<>();
        revise(state, lines, byPerson, tells);
        final Failures failures = new Failures();
        tells.forEach(failures::run);
        failures.throwFirst();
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
                        + String.join("\n- ", lines);
        for (final Task task : List.copyOf(state.tasks.values())) {
            tells.add(() -> agents.tell(task, notice));
        }
    }

    /** The usage so far, from which new bounds count; refused where it cannot be read now. */
    private long usageNow(final State state) {
        final Long usage = agents.usage(state.allTasks, state.firstStart);
        if (usage == null) {
            throw new AnalysisRefusal(
                    Code.BOUNDS, "The usage so far cannot be read now, so no new bound counts.");
        }
        return usage;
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

    private static String words(final Result.Point point) {
        return switch (point) {
            case Result.IssueAnalysis analysis ->
                    "Your analysis of "
                            + analysis.issue()
                            + " ("
                            + analysis.size()
                            + ", "
                            + analysis.estimate()
                            + " min), point "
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
        @Nullable String extensionKey;
        @Nullable Extension extension;
        int revision = 1;
        boolean started;
        int starts;
        Instant firstStart = Instant.EPOCH;
        boolean accepted;
        boolean ended;

        /** A result taken whose extension members were not yet formed into a revision. */
        @Nullable String pendingAgent;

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
        final Set<String> filed = new LinkedHashSet<>();
        final Map<String, @Nullable String> sizes = new HashMap<>();
        final Map<String, @Nullable Integer> estimates = new HashMap<>();

        /**
         * Whether an acceptance of it writes now. No event holds it, so it is false after a restart
         * of the planner, as what was kept meanwhile is gone then.
         */
        boolean accepting;

        /** Each agent's newest result given while an acceptance writes. */
        final Map<String, String> meanwhile = new LinkedHashMap<>();

        /** Whether its end was asked while an acceptance writes. */
        boolean ending;

        /** The tasks an acceptance's Stop left running. */
        final Set<Task> unstopped = new LinkedHashSet<>();

        State(final String id) {
            this.id = id;
        }

        void apply(final Event event) {
            switch (event) {
                case Event.Made made -> {
                    stories = made.stories();
                    agents = made.agents();
                    chat = made.chat();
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
                            sizes.put(issue.id(), issue.size());
                            estimates.put(issue.id(), issue.estimate());
                        }
                    }
                }
                case Event.Started started -> {
                    if (started.why() == Event.Why.AGAIN) {
                        results.clear();
                        refused.clear();
                        lastContent.clear();
                    }
                    found.clear();
                    tasks.clear();
                    tasks.putAll(started.tasks());
                    allTasks.addAll(started.tasks().values());
                    if (!this.started) {
                        firstStart = started.at();
                    }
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
                    counts.merge(taken.agent(), 1, Integer::sum);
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
                    } else {
                        refused.remove(taken.agent());
                        results.put(taken.agent(), result);
                    }
                }
                case Event.Answered answered -> {
                    if (answered.kind() == Kind.ACCEPTED
                            && answered.point() instanceof Result.Proposal proposal) {
                        final String filedId = answered.filed();
                        if (filedId != null) {
                            filed.add(filedId);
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
                }
                case Event.QuestionsAnswered answered ->
                        answered.answers()
                                .forEach(answer -> questionAnswers.put(answer.question(), answer));
                case Event.Revised revised -> {
                    pendingAgent = null;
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
                    usage = reached.usage();
                }
                case Event.Accepted done -> {
                    accepted = true;
                    unstopped.addAll(done.unstopped());
                }
                case Event.Stopped stopped -> stopped.tasks().forEach(unstopped::remove);
                case Event.Ended done -> {
                    ended = true;
                    pendingAgent = null;
                    unstopped.addAll(done.unstopped());
                }
            }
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
                            extension == null ? Set.of() : extension.members()));
        }

        /**
         * The person's answer that holds for a point: one given to the point as the agent's newest
         * result still gives it. A point the agent changed since is open again.
         */
        Event.@Nullable Answered answerOf(final PointRef point) {
            final Event.Answered answer = answers.get(point.key());
            return answer != null && point.point().equals(answer.point()) ? answer : null;
        }

        /** Refuses a call of the person on an analysis that takes none, now or for good. */
        void open() {
            if (ended) {
                throw new AnalysisRefusal(Code.ENDED, "The analysis was ended.");
            }
            if (accepted) {
                throw new AnalysisRefusal(Code.ACCEPTED, "The analysis was accepted.");
            }
            if (accepting) {
                throw new AnalysisRefusal(
                        Code.NOT_ACCEPTABLE,
                        "The analysis is being accepted; try again in a moment.");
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

        @Nullable PointRef shown(final String key) {
            return shown().stream()
                    .filter(point -> point.key().equals(key))
                    .findFirst()
                    .orElse(null);
        }

        /** Whether the person answered the question that carries the agent's finding. */
        private boolean settled(final String agent, final Result.Finding finding) {
            return questions().stream()
                    .anyMatch(
                            question ->
                                    question.agent().equals(agent)
                                            && finding.id().equals(question.question().finding())
                                            && questionAnswers.containsKey(question.key()));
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

        @Nullable QuestionRef question(final String key) {
            return questions().stream()
                    .filter(question -> question.key().equals(key))
                    .findFirst()
                    .orElse(null);
        }

        Live live(final String agent) {
            if (!started) {
                return Live.WAITING;
            }
            if (!running()) {
                return Live.ENDED;
            }
            final Result result = results.get(agent);
            if (result == null) {
                return Live.RUNNING;
            }
            if (result.revision() < revision) {
                return Live.REVISING;
            }
            return switch (result.state()) {
                case ASKING -> Live.ASKING;
                case ANSWERING -> Live.RUNNING;
                case RUNNING -> Live.RESULT_GIVEN;
            };
        }

        List<String> waiting() {
            final List<String> waiting = new ArrayList<>();
            if (!started) {
                waiting.add("The agents are not started yet.");
                return waiting;
            }
            for (final Agent agent : agents) {
                final Result result = results.get(agent.name());
                if (result == null || result.revision() != revision) {
                    waiting.add(agent.name() + " has no result to revision " + revision + ".");
                }
            }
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
                if (!questionAnswers.containsKey(question.key())) {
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
