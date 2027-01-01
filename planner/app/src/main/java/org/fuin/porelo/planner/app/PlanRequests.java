package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.fuin.porelo.contracts.base.Fault;
import org.fuin.porelo.contracts.planner.AssistantRequest;
import org.fuin.porelo.contracts.planner.ChosenAnalysis;
import org.fuin.porelo.contracts.planner.ChosenAnalysisAgent;
import org.fuin.porelo.contracts.planner.IssueReadingRounds;
import org.fuin.porelo.contracts.planner.Landing;
import org.fuin.porelo.contracts.planner.Moves;
import org.fuin.porelo.contracts.planner.NeedAnswerRequest;
import org.fuin.porelo.contracts.planner.NeedVersions;
import org.fuin.porelo.contracts.planner.PlanRepositoryWork;
import org.fuin.porelo.contracts.planner.PlanWorker;
import org.fuin.porelo.contracts.planner.ResaveRequest;
import org.fuin.porelo.contracts.planner.StopRequest;
import org.fuin.porelo.contracts.planner.StoryWorkProposalRequest;
import org.fuin.porelo.contracts.planner.StoryWorkRequest;
import org.fuin.porelo.contracts.planner.TaskEnded;
import org.fuin.porelo.contracts.planner.TaskEventRequest;
import org.fuin.porelo.contracts.planner.TaskOutcome;
import org.fuin.porelo.contracts.planner.TaskRefusal;
import org.fuin.porelo.planner.core.AnalysisChoices;
import org.fuin.porelo.planner.core.DeputyAnswer;
import org.fuin.porelo.planner.core.DeputyAnswers;
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.ShownRun;
import org.fuin.porelo.planner.core.WorkEnds;
import org.fuin.porelo.planner.core.WorkOrder;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.WorkRule;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.PassOver;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Start;
import org.fuin.porelo.planner.core.work.StartRefusal;
import org.fuin.porelo.planner.core.work.WorkInputs;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Ids;
import org.jspecify.annotations.Nullable;

/**
 * Strict, bounded bodies of the plans' and runs' operations; the window's facts are choices to
 * validate, never prompt input.
 */
public final class PlanRequests {

    private PlanRequests() {}

    /**
     * A checked start, its versions seen and its limits as the core takes them; what was left out
     * is null.
     *
     * @param project the project's name, which the caller compares with the path's
     * @param story the story's id, which the caller compares with the path's
     * @param to the working state
     * @param mode the mode
     * @param seen the versions the person saw
     * @param comment the person's comment
     * @param readingRounds the most reading rounds
     * @param issueReadingRounds the most reading rounds of single issues
     * @param issues the issues chosen
     * @param replaces the run it replaces
     * @param passOver the reason it passes over
     * @param findings what the person found
     * @param analysis the choices for the story's analysis
     */
    public record Request(
            String project,
            String story,
            String to,
            String mode,
            Basis seen,
            @Nullable String comment,
            @Nullable Number readingRounds,
            @Nullable List<WorkOrder.Limit> issueReadingRounds,
            @Nullable List<String> issues,
            @Nullable String replaces,
            @Nullable PassOver passOver,
            @Nullable String findings,
            @Nullable AnalysisChoices analysis) {

        /** A Start with no choices for a story's analysis. */
        Request(
                final String project,
                final String story,
                final String to,
                final String mode,
                final Basis seen,
                final @Nullable String comment,
                final @Nullable Number readingRounds,
                final @Nullable List<WorkOrder.Limit> issueReadingRounds,
                final @Nullable List<String> issues,
                final @Nullable String replaces,
                final @Nullable PassOver passOver,
                final @Nullable String findings) {
            this(
                    project,
                    story,
                    to,
                    mode,
                    seen,
                    comment,
                    readingRounds,
                    issueReadingRounds,
                    issues,
                    replaces,
                    passOver,
                    findings,
                    null);
        }
    }

    /** The pattern of a run's id, as the planner draws it. */
    private static final Pattern RUN =
            Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    /**
     * One choice against a completed, stopped reading.
     *
     * @param story the story
     * @param round the round the person saw
     * @param choice the choice
     * @param comment the person's words
     * @param seen the versions the person saw
     * @param mode a rework's mode, given with agent and model or not at all
     * @param agent a rework's agent
     * @param model a rework's model
     */
    public record ReadingRequest(
            String story,
            int round,
            String choice,
            String comment,
            Basis seen,
            @Nullable String mode,
            @Nullable String agent,
            @Nullable String model) {

        /**
         * The rework's settings.
         *
         * @return the settings, or null for the Reworking rule's first mode and model
         */
        NextStep.@Nullable Settings settings() {
            return mode == null || agent == null || model == null
                    ? null
                    : new NextStep.Settings(mode, agent, model);
        }
    }

    /** Refuses a body that is not the request as described. */
    private static <D> D whole(final SentBody.Draft<D> body) {
        if (!body.whole()) {
            throw WorkRefusal.invalidSettings();
        }
        return body.read();
    }

    /** A member a sound body holds: one that is not there refuses the body. */
    private static <T> T given(final @Nullable T member) {
        if (member == null) {
            throw WorkRefusal.invalidSettings();
        }
        return member;
    }

    /** A list of a sound body, whose elements were all read. */
    private static <T> List<T> all(final @Nullable List<@Nullable T> list) {
        final List<T> all = new ArrayList<>();
        given(list).forEach(each -> all.add(given(each)));
        return all;
    }

    /** Reads the versions a work body names, refused as an invalid setting when they are none. */
    private static Basis seen(final @Nullable Map<String, @Nullable String> sent) {
        return given(TrackerRequests.seen(sent));
    }

    static Report event(final SentBody body) {
        final TaskEventRequest.Draft read = whole(body.as(TaskEventRequest::readDraft));
        final String machine = given(read.machine());
        WorkInputs.checkedMachine(machine);
        final Event event = Event.valueOf(given(read.event()).text());
        final boolean refused = event == Event.REFUSED;
        final TaskRefusal.Draft refusal = read.refusal();
        if (refused == (read.container() != null) || refused != (refusal != null)) {
            // A refused Start started no container, and every other event names its own.
            throw WorkRefusal.invalidSettings();
        }
        final TaskEnded.Draft end = read.ended();
        Ended ended = null;
        if (end != null) {
            if (end.neverLands() != null) {
                // The planner alone settles that work never lands.
                throw WorkRefusal.invalidSettings();
            }
            final TaskOutcome outcome = end.outcome();
            ended =
                    new Ended(
                            given(end.at()),
                            given(end.finished()),
                            given(end.why()),
                            given(end.answer()),
                            count(end.unpushed()),
                            landings(end.landed()),
                            outcome == null ? null : WorkEnds.Declared.valueOf(outcome.text()));
        }
        if (read.landed() != null && event != Event.LANDED) {
            throw WorkRefusal.invalidSettings();
        }
        return new Report(
                given(read.offer()),
                event,
                refused ? "" : given(read.container()),
                machine,
                ended,
                landings(read.landed()),
                refusal == null ? null : startRefusal(refusal));
    }

    /** Reads what Porelo refused a Start with. */
    private static StartRefusal startRefusal(final TaskRefusal.Draft refusal) {
        final Map<String, String> parameters = new LinkedHashMap<>();
        given(refusal.parameters()).forEach((name, value) -> parameters.put(name, given(value)));
        return new StartRefusal(given(refusal.name()), parameters, given(refusal.detail()));
    }

    /** Reads where a task's work landed; none when absent. */
    private static List<NextStep.Landing> landings(
            final @Nullable List<Landing.@Nullable Draft> sent) {
        if (sent == null) {
            return List.of();
        }
        final List<NextStep.Landing> landed = new ArrayList<>();
        for (final Landing.Draft entry : all(sent)) {
            landed.add(
                    new NextStep.Landing(
                            given(entry.branch()),
                            given(entry.ref()),
                            given(entry.remote()),
                            given(entry.commit())));
        }
        return landed;
    }

    static ReadingRequest reading(final SentBody body) {
        final org.fuin.porelo.contracts.planner.ReadingRequest.Draft read =
                whole(body.as(org.fuin.porelo.contracts.planner.ReadingRequest::readDraft));
        // Any one of the settings requires all three, so a part never leaves the rest guessed.
        final boolean settings =
                read.mode() != null || read.agent() != null || read.model() != null;
        return new ReadingRequest(
                given(read.story()),
                count(read.round()),
                given(read.choice()).text(),
                given(read.comment()),
                seen(read.seen()),
                settings ? given(read.mode()) : null,
                settings ? given(read.agent()) : null,
                settings ? given(read.model()) : null);
    }

    /** Reads an answer to what an issue of a plan asks, with the versions the caller saw. */
    static DeputyAnswers.Asked needAnswer(final SentBody body) {
        final NeedAnswerRequest.Draft read = whole(body.as(NeedAnswerRequest::readDraft));
        final NeedVersions.Draft seen = given(read.seen());
        return new DeputyAnswers.Asked(
                DeputyAnswer.valueOf(given(read.answer()).name()),
                given(read.reason()),
                given(seen.issue()),
                given(seen.item()));
    }

    /** A whole number from 0 on that fits an int. */
    private static int count(final @Nullable Long number) {
        final long count = given(number);
        if (count < 0 || count > Integer.MAX_VALUE) {
            throw WorkRefusal.invalidSettings();
        }
        return (int) count;
    }

    static StoryWorkProposalRequest proposal(final SentBody body) {
        final StoryWorkProposalRequest.Draft read =
                whole(body.as(StoryWorkProposalRequest::readDraft));
        return new StoryWorkProposalRequest(given(read.to()), chosen(read.issues()));
    }

    /**
     * An assistant asked for, read and checked.
     *
     * @param words the person's first words
     * @param confirm whether the caller confirmed the lines that name who asked for them
     * @param agent the agent chosen, or null
     * @param model the model chosen, or null
     * @param story the story whose pre-analysis it is for, or null for none
     * @param seen the versions the person saw of that story; null exactly without a story
     */
    record AssistantAsked(
            String words,
            boolean confirm,
            @Nullable String agent,
            @Nullable String model,
            @Nullable String story,
            @Nullable Basis seen) {}

    /**
     * Reads the first words the person's assistant starts from, whether the caller confirmed its
     * lines that name who asked for them, and the agent and model chosen, if any.
     *
     * @param body the request's body
     * @return the request, its words checked further by the offer
     * @throws WorkRefusal {@code InvalidSettings} for a member unknown or of another kind
     */
    static AssistantAsked assistant(final SentBody body) {
        final AssistantRequest.Draft read = whole(body.as(AssistantRequest::readDraft));
        sound(read.agent());
        sound(read.model());
        final Map<String, @Nullable String> seen = read.seen();
        // Either without the other says neither which story is meant nor what the person saw of it.
        if ((read.story() == null) != (seen == null)) {
            throw WorkRefusal.invalidSettings();
        }
        return new AssistantAsked(
                given(read.words()),
                Boolean.TRUE.equals(read.confirm()),
                read.agent(),
                read.model(),
                read.story(),
                seen == null ? null : seen(seen));
    }

    /** Refuses a name a person chose that is not absent or a sound name. */
    private static void sound(final @Nullable String name) {
        if (name != null && !WorkRule.sound(name)) {
            throw WorkRefusal.invalidSettings();
        }
    }

    /** Reads the person's findings, refused over the most a rework takes. */
    private static @Nullable String findings(final @Nullable String findings) {
        if (findings != null
                && findings.codePointCount(0, findings.length()) > WorkOrder.MOST_FINDINGS) {
            throw WorkRefusal.invalidSettings();
        }
        return findings;
    }

    /** Reads a run's id, refused unless it is absent or has the form the planner draws. */
    private static @Nullable String run(final @Nullable String run) {
        if (run != null && !RUN.matcher(run).matches()) {
            throw WorkRefusal.invalidSettings();
        }
        return run;
    }

    /** Reads the reason a Start passes over. */
    private static @Nullable PassOver passOver(
            final org.fuin.porelo.contracts.planner.PassOver.@Nullable Draft sent) {
        if (sent == null) {
            return null;
        }
        final String issue = given(sent.issue());
        try {
            Ids.issue(issue);
        } catch (final IllegalArgumentException malformed) {
            throw WorkRefusal.invalidSettings();
        }
        final String reason = given(sent.reason()).text();
        if (!WorkRun.PASSABLE.contains(reason)) {
            throw WorkRefusal.invalidSettings();
        }
        return new PassOver(issue, reason, given(run(sent.run())));
    }

    /**
     * What a Start names of the run standing.
     *
     * @param request the checked request
     * @return the run it replaces and the reason it passes over
     */
    static Start start(final Request request) {
        return new Start(request.replaces(), request.passOver());
    }

    /**
     * A stop's body.
     *
     * @param shown what the person saw of the run
     * @param move the moves the run is stopped for, or null for none
     */
    record Stop(ShownRun shown, Moves.@Nullable Draft move) {}

    /**
     * Reads a stop's body: empty, or an object naming the run the person saw, and beside it what
     * they saw of it and the moves it is stopped for. The moves are judged as their save's are, so
     * what is missing or null in them is left to that.
     *
     * @param request the request
     * @return the stop asked for
     */
    static Stop stop(final HttpServletRequest request) {
        final byte[] bytes = SentBody.bytes(request, AccessFilter.MOST_BODY);
        if (bytes.length == 0) {
            return new Stop(new ShownRun(null, null, null), null);
        }
        final SentBody.Draft<StopRequest.Draft> body =
                SentBody.of(bytes).as(StopRequest::readDraft);
        final StopRequest.Draft read = body.read();
        final String move = "move.";
        if (body.unknown("")
                || body.unknown("move")
                || body.nulls().stream().anyMatch(place -> !place.startsWith(move))
                || body.faults().stream()
                        .anyMatch(
                                fault ->
                                        fault.place().startsWith(move)
                                                // A key of the moves' own save is passed over.
                                                ? !fault.place().equals("move.requestKey")
                                                        && body.misread(fault, "move.seen")
                                                : true)) {
            throw WorkRefusal.invalidSettings();
        }
        if (read.run() == null
                && (read.tasks() != null || read.offers() != null || read.move() != null)) {
            throw WorkRefusal.invalidSettings();
        }
        return new Stop(
                new ShownRun(run(read.run()), shown(read.tasks()), shown(read.offers())),
                read.move());
    }

    /** Reads the held save a run is asked to save again. */
    static String save(final String project, final SentBody body) {
        return HeldSavesController.saveId(
                project, given(whole(body.as(ResaveRequest::readDraft)).save()));
    }

    /** Reads what a person was shown of a run, or null when the body does not name it. */
    private static @Nullable List<String> shown(final @Nullable List<@Nullable String> sent) {
        if (sent == null) {
            return null;
        }
        if (sent.size() > MOST_CHOSEN) {
            throw WorkRefusal.invalidSettings();
        }
        return all(sent);
    }

    /**
     * Reads the issues a person chose for the work: when present, one to {@value #MOST_CHOSEN}
     * issue identifiers, each once; null when absent.
     */
    private static @Nullable List<String> chosen(final @Nullable List<@Nullable String> sent) {
        if (sent == null) {
            return null;
        }
        if (sent.isEmpty() || sent.size() > MOST_CHOSEN) {
            throw WorkRefusal.invalidSettings();
        }
        final List<String> issues = all(sent);
        try {
            issues.forEach(Ids::issue);
        } catch (final IllegalArgumentException malformed) {
            throw WorkRefusal.invalidSettings();
        }
        if (new HashSet<>(issues).size() < issues.size()) {
            throw WorkRefusal.invalidSettings();
        }
        return issues;
    }

    /** The most issues one request may choose. */
    private static final int MOST_CHOSEN = 1000;

    /** What of a proposal's main sent back is the planner's own and never taken, by its place. */
    private static final Pattern OWN =
            Pattern.compile("repositories\\[\\d+]\\.main\\.(role\\.(?!name$).+|offered\\[.+)");

    /** The parts of a main whose unknown members are passed over with what is never taken. */
    private static final Pattern OWN_OBJECT =
            Pattern.compile("repositories\\[\\d+]\\.main\\.(role(\\..+)?|offered\\[.+)");

    /** A main's members that null leaves out. */
    private static final Pattern LEFT_OUT =
            Pattern.compile("repositories\\[\\d+]\\.main\\.(effort|chosenBy|offered)");

    /** The limits the core judges after the versions seen, so a changed item is told first. */
    private static final Pattern LIMIT =
            Pattern.compile("readingRounds|issueReadingRounds\\[\\d+]\\.rounds");

    /**
     * Refuses a start of another shape than described, but for what is passed over or judged later.
     */
    private static void started(final SentBody.Draft<StoryWorkRequest.Draft> body) {
        final boolean sound =
                body.unknown().stream().allMatch(place -> OWN_OBJECT.matcher(place).matches())
                        && body.nulls().stream()
                                .allMatch(
                                        place ->
                                                OWN.matcher(place).matches()
                                                        || LEFT_OUT.matcher(place).matches())
                        && body.faults().stream()
                                .map(Fault::place)
                                .allMatch(
                                        place ->
                                                OWN.matcher(place).matches()
                                                        || LIMIT.matcher(place).matches()
                                                                && body.sent(place)
                                                                        instanceof Number);
        if (!sound) {
            throw WorkRefusal.invalidSettings();
        }
    }

    /** Validates a start's transport shape, retaining role names for service resolution. */
    static WorkService.StartBody startBody(final SentBody sent) {
        final SentBody.Draft<StoryWorkRequest.Draft> body = sent.as(StoryWorkRequest::readDraft);
        started(body);
        final StoryWorkRequest.Draft read = body.read();
        List<WorkService.RepositoryChoice> repositories = null;
        if (read.repositories() != null) {
            repositories = new ArrayList<>();
            for (final PlanRepositoryWork.Draft repository : all(read.repositories())) {
                repositories.add(repositoryChoice(repository));
            }
        }
        List<WorkOrder.Limit> limits = null;
        if (read.issueReadingRounds() != null) {
            limits = new ArrayList<>();
            for (final IssueReadingRounds.Draft limit : all(read.issueReadingRounds())) {
                limits.add(
                        new WorkOrder.Limit(
                                given(limit.issue()),
                                given(
                                        rounds(
                                                body,
                                                "issueReadingRounds[" + limits.size() + "].rounds",
                                                limit.rounds()))));
            }
        }
        return new WorkService.StartBody(
                new Request(
                        given(read.project()),
                        given(read.story()),
                        given(read.to()),
                        given(read.mode()),
                        seen(read.seen()),
                        read.comment(),
                        rounds(body, "readingRounds", read.readingRounds()),
                        limits,
                        chosen(read.issues()),
                        run(read.replaces()),
                        passOver(read.passOver()),
                        findings(read.findings()),
                        analysis(read.analysis())),
                repositories);
    }

    /** The longest an analysis runs, in hours. */
    private static final int MOST_HOURS = 168;

    /** Reads the choices for a story's analysis, given whole or not at all. */
    private static @Nullable AnalysisChoices analysis(final ChosenAnalysis.@Nullable Draft sent) {
        if (sent == null) {
            return null;
        }
        final List<AnalysisChoices.Agent> agents = new ArrayList<>();
        final java.util.Set<String> names = new HashSet<>();
        for (final ChosenAnalysisAgent.Draft agent : all(sent.agents())) {
            sound(agent.effort());
            // Empty is judged with the project's programs, since some take no model.
            if (!given(agent.model()).isEmpty()) {
                sound(agent.model());
            }
            final AnalysisChoices.Agent choice =
                    new AnalysisChoices.Agent(
                            given(agent.name()),
                            given(agent.agent()),
                            given(agent.model()),
                            agent.effort());
            if (!names.add(choice.name())) {
                throw WorkRefusal.invalidSettings("An agent of the analysis is chosen twice.");
            }
            agents.add(choice);
        }
        final long hours = given(sent.hours());
        final long tokens = given(sent.tokensPerIssue());
        if (hours < 1 || hours > MOST_HOURS || tokens < 1) {
            throw WorkRefusal.invalidSettings("The analysis's bounds are outside what it takes.");
        }
        return new AnalysisChoices(agents, hours, tokens);
    }

    /**
     * A reading limit as the core judges it after the versions seen, a fraction among them; null
     * when none was sent.
     */
    private static @Nullable Number rounds(
            final SentBody.Draft<?> body, final String place, final @Nullable Long read) {
        return read != null ? read : body.sent(place) instanceof final Number sent ? sent : null;
    }

    static WorkOrder.Decision decision(final Request request) {
        return new WorkOrder.Decision(
                request.mode(),
                request.seen(),
                null,
                request.comment(),
                request.readingRounds(),
                request.issueReadingRounds(),
                request.issues(),
                request.findings(),
                request.analysis());
    }

    private static WorkService.RepositoryChoice repositoryChoice(
            final PlanRepositoryWork.Draft sent) {
        final PlanWorker.Draft main = given(sent.main());
        sound(main.effort());
        return new WorkService.RepositoryChoice(
                given(sent.repository()),
                all(sent.issues()),
                given(main.name()),
                given(given(main.role()).name()),
                given(main.agent()),
                given(main.model()),
                given(main.brief()),
                main.effort());
    }
}
