package org.fuin.porelo.planner.app;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import org.fuin.porelo.contracts.planner.Finding;
import org.fuin.porelo.contracts.planner.GivenFile;
import org.fuin.porelo.contracts.planner.HeldGroup;
import org.fuin.porelo.contracts.planner.IssueReadingRounds;
import org.fuin.porelo.contracts.planner.Landing;
import org.fuin.porelo.contracts.planner.PlanHeldReason;
import org.fuin.porelo.contracts.planner.PlanOffer;
import org.fuin.porelo.contracts.planner.PlanRepositoryWork;
import org.fuin.porelo.contracts.planner.PlanWork;
import org.fuin.porelo.contracts.planner.PlanWorkGroup;
import org.fuin.porelo.contracts.planner.PlanWorkIssue;
import org.fuin.porelo.contracts.planner.PlanWorkTask;
import org.fuin.porelo.contracts.planner.PlanWorker;
import org.fuin.porelo.contracts.planner.PlanningStartParameters;
import org.fuin.porelo.contracts.planner.PlanningStartTask;
import org.fuin.porelo.contracts.planner.ProposedAnalysis;
import org.fuin.porelo.contracts.planner.ProposedAnalysisAgent;
import org.fuin.porelo.contracts.planner.StartedTask;
import org.fuin.porelo.contracts.planner.StartsHold;
import org.fuin.porelo.contracts.planner.StoryWorkOrder;
import org.fuin.porelo.contracts.planner.StoryWorkProposal;
import org.fuin.porelo.contracts.planner.TaskEnded;
import org.fuin.porelo.contracts.planner.TaskRole;
import org.fuin.porelo.planner.core.BoardAssistant;
import org.fuin.porelo.planner.core.IssuePlace;
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.RunPlace;
import org.fuin.porelo.planner.core.StageOrder;
import org.fuin.porelo.planner.core.StartParameters;
import org.fuin.porelo.planner.core.StoryAnalyses;
import org.fuin.porelo.planner.core.TaskProtection;
import org.fuin.porelo.planner.core.WorkEnds;
import org.fuin.porelo.planner.core.WorkOrder;
import org.fuin.porelo.planner.core.WorkProposal;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.plan.PlanHeld;
import org.fuin.porelo.planner.core.porelo.OfferStarts;
import org.fuin.porelo.planner.core.porelo.PlacedOffers;
import org.fuin.porelo.planner.core.porelo.RepositoryKeys;
import org.fuin.porelo.planner.core.porelo.StartResult;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.IssueBuild;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.Order;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.StartRefusal;
import org.fuin.porelo.planner.store.Board;
import org.jspecify.annotations.Nullable;

/**
 * Builds the work answers the contract describes from the core's runs and proposals; the answer
 * records themselves are generated from the description.
 */
public final class WorkAnswers {

    private WorkAnswers() {}

    /**
     * Answers the person's assistant's task: no role and no right, every repository of the project
     * read only, and the project's services; the window opens its terminal.
     */
    static PlanningStartTask assistant(final String offer, final BoardAssistant assistant) {
        return new PlanningStartTask(
                offer,
                null,
                null,
                List.of(),
                PlanningStartTask.KindWords.ASSISTANT,
                null,
                null,
                null,
                true,
                assistant.agent(),
                assistant.model(),
                assistant.effort(),
                said(assistant.basis()),
                BoardAssistant.MODE,
                assistant.prompt(),
                null,
                null,
                StageOrder.SCREEN_GIVEN,
                // Start refuses readOnly beside allRepositories, which is read only by itself.
                null,
                true,
                null,
                List.of(),
                List.of(),
                true,
                null,
                null);
    }

    /**
     * Answers a role as the description names it: its name, how its task ends and its parts, each
     * in Porelo's words. Every answer that carries a role maps it here.
     *
     * @param role the role, as the project's work rules define it
     * @return the role's answer
     */
    static TaskRole role(final Role role) {
        return new TaskRole(
                role.name(),
                java.util.Objects.requireNonNull(
                        org.fuin.porelo.contracts.planner.TaskEndKind.of(role.end().name())),
                java.util.Objects.requireNonNull(
                        org.fuin.porelo.contracts.planner.TaskWorkspace.of(
                                role.workspace().word())),
                role.readLanded(),
                role.projectServices(),
                rights(role.rights()));
    }

    /** Answers a start order's rights as Porelo's words, each once in the order given. */
    private static List<String> words(final List<Role.Right> rights) {
        return rights.stream().map(Role.Right::word).distinct().toList();
    }

    /** Answers a role's rights as the contract names them, each once in the order given. */
    private static List<org.fuin.porelo.contracts.planner.Right> rights(
            final List<Role.Right> rights) {
        return rights.stream()
                .map(right -> org.fuin.porelo.contracts.planner.Right.of(right.word()))
                .distinct()
                .toList();
    }

    static StoryWorkProposal proposal(
            final WorkRun.Proposed proposed,
            final Map<String, List<String>> goesOnIn,
            final Set<String> noModel,
            final RepositoryKeys keys) {
        final WorkProposal proposal = proposed.proposal();
        return new StoryWorkProposal(
                proposal.modes(),
                // An analysis has agents of its own, so its story's repositories get no main.
                proposed.analysis() == null
                        ? proposal.repositories().stream()
                                .map(each -> repository(each, goesOnIn.get(each.repository())))
                                .toList()
                        : List.of(),
                proposal.coordinator(),
                proposal.comment(),
                proposal.readingRounds(),
                proposal.issueReadingRounds().stream()
                        .map(limit -> new IssueReadingRounds(limit.issue(), limit.rounds()))
                        .toList(),
                proposal.revision().value(),
                proposal.manual(),
                proposal.held().stream()
                        .map(
                                held ->
                                        new org.fuin.porelo.contracts.planner.HeldIssue(
                                                held.issue(), held.reason()))
                        .toList(),
                noModel.stream().sorted().toList(),
                // No stock exists yet, so no key is left.
                // A proposal counts each task in the repository its work names, one of the board's,
                // so it is known.
                Objects.requireNonNull(ProjectWorks.repositories(proposed.release(), null, keys)),
                proposed.release().wholeProject(),
                proposed.issue(),
                analysis(proposed.analysis()));
    }

    /** The analysis a Start would make, each agent with the programs it may run with. */
    private static @Nullable ProposedAnalysis analysis(
            final StoryAnalyses.@Nullable Proposal analysis) {
        return analysis == null
                ? null
                : new ProposedAnalysis(
                        analysis.agents().stream()
                                .map(
                                        agent ->
                                                new ProposedAnalysisAgent(
                                                        agent.name(),
                                                        agent.reviewer() ? "REVIEWER" : "LANE",
                                                        agent.repositories(),
                                                        agent.wholeProject(),
                                                        agent.agent(),
                                                        agent.model(),
                                                        agent.effort(),
                                                        agent.offered().stream()
                                                                .map(
                                                                        offer ->
                                                                                new PlanOffer(
                                                                                        offer
                                                                                                .agent(),
                                                                                        offer
                                                                                                .model()))
                                                                .toList()))
                                .toList(),
                        analysis.hours(),
                        analysis.tokensPerIssue());
    }

    /**
     * Answers a person's order; its tasks are new, so none runs a kept task again. A group the
     * running plan holds back by its placement is answered held with its reason and not as a task;
     * where every group waits the order answers no task, which is no refusal.
     *
     * @param story the story ordered
     * @param order the order as recorded
     * @param started what became of each offer's start, by its id
     * @param placed what the running plan decided at the pass over the order, or null for none
     * @param keys what Porelo calls the project's repositories
     * @return the answer
     */
    static StoryWorkOrder order(
            final String story,
            final Order order,
            final Map<String, StartResult> started,
            final PlacedOffers.@Nullable Decision placed,
            final RepositoryKeys keys) {
        final Map<String, PlacedOffers.HeldGroup> waiting = new java.util.LinkedHashMap<>();
        if (placed != null) {
            placed.held().stream()
                    // A group kept by the plan's own reasons alone is a task that waits for them.
                    .filter(group -> group.reasonCode() != null)
                    .forEach(group -> waiting.put(group.offer(), group));
            final Set<String> decided = new java.util.HashSet<>();
            placed.offered().forEach(candidate -> decided.add(candidate.offered().offer()));
            placed.held().forEach(group -> decided.add(group.offer()));
            for (final Offered offer : order.tasks()) {
                // A pass that ran past the answer's bound has not placed the offer yet.
                if (offer.task().mode().equals("UNATTENDED")
                        && !decided.contains(offer.offer())
                        && started.getOrDefault(offer.offer(), new StartResult.Starting())
                                instanceof StartResult.Starting) {
                    waiting.put(
                            offer.offer(),
                            new PlacedOffers.HeldGroup(
                                    offer.offer(),
                                    offer.task().issues().isEmpty()
                                            ? story + ":" + offer.task().repository()
                                            : story + ":" + offer.task().issues().getFirst(),
                                    offer.task().repository(),
                                    PlacedOffers.NOT_PLACED,
                                    "The plan does not place the group yet."));
                }
            }
        }
        final List<Offered> now =
                order.tasks().stream()
                        .filter(offer -> !waiting.containsKey(offer.offer()))
                        .toList();
        final List<Offered> later =
                order.tasks().stream().filter(offer -> waiting.containsKey(offer.offer())).toList();
        final List<PlanningStartTask> laterTasks = starts(later, Map.of(), Map.of(), keys);
        final List<HeldGroup> held = new java.util.ArrayList<>();
        for (int at = 0; at < later.size(); at++) {
            held.add(
                    heldGroup(
                            Objects.requireNonNull(waiting.get(later.get(at).offer())),
                            laterTasks.get(at)));
        }
        return new StoryWorkOrder(
                order.revision(),
                starts(now, Map.of(), Map.of(), keys),
                held.isEmpty() ? null : held,
                now.stream()
                        .map(
                                offer ->
                                        startedTask(
                                                offer.offer(),
                                                started.getOrDefault(
                                                        offer.offer(), new StartResult.Starting())))
                        .toList(),
                order.analysis());
    }

    /**
     * Answers one group the running plan holds back.
     *
     * @param group the group with its reason
     * @param task its offer as Start would take it
     * @return the answer
     */
    static HeldGroup heldGroup(final PlacedOffers.HeldGroup group, final PlanningStartTask task) {
        return new HeldGroup(
                group.group(), group.lane(), task, group.reasonCode(), group.reasonText());
    }

    /**
     * Answers why the running plan starts nothing, or some starts of the project wait.
     *
     * @param reasons the reasons
     * @return each reason, in its order
     */
    static List<PlanHeldReason> planHeld(final List<PlanHeld> reasons) {
        return reasons.stream()
                .map(
                        reason ->
                                new PlanHeldReason(
                                        reason.code().name(),
                                        reason.text(),
                                        reason.holds().stream().map(WorkAnswers::hold).toList(),
                                        reason.agent()))
                .toList();
    }

    private static StartsHold hold(final PlanHeld.Hold hold) {
        return new StartsHold(
                hold.kind(),
                hold.id(),
                hold.since() == null ? null : String.valueOf(hold.since()),
                hold.by(),
                hold.reasons().isEmpty() ? null : hold.reasons(),
                hold.liftable());
    }

    /**
     * Answers what became of the start of one offer.
     *
     * @param offer the offer's id, which is Start's caller key
     * @param result what became of it
     * @return the answer
     */
    static StartedTask startedTask(final String offer, final StartResult result) {
        return switch (result) {
            case StartResult.Starting starting ->
                    new StartedTask(
                            offer,
                            offer,
                            StartedTask.StateWords.STARTING,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null);
            case StartResult.Started started ->
                    new StartedTask(
                            offer,
                            offer,
                            StartedTask.StateWords.STARTED,
                            started.container(),
                            started.machine(),
                            null,
                            null,
                            null,
                            null);
            case StartResult.Waiting waiting ->
                    new StartedTask(
                            offer,
                            offer,
                            StartedTask.StateWords.WAITING,
                            null,
                            null,
                            switch (waiting.on()) {
                                case VAULT_LOCKED -> StartedTask.WaitsOnWords.VAULT_LOCKED;
                                case STARTS_HELD -> StartedTask.WaitsOnWords.STARTS_HELD;
                                case NO_CERTIFIED_KEY -> StartedTask.WaitsOnWords.NO_CERTIFIED_KEY;
                                case NOT_RELEASED -> StartedTask.WaitsOnWords.NOT_RELEASED;
                                case CONVERSATION_UNREACHABLE ->
                                        StartedTask.WaitsOnWords.CONVERSATION_UNREACHABLE;
                                case FUNCTION_NOT_OFFERED ->
                                        StartedTask.WaitsOnWords.FUNCTION_NOT_OFFERED;
                                case MEMORY_SHORT -> StartedTask.WaitsOnWords.MEMORY_SHORT;
                                case SIGN_IN_NEEDED -> StartedTask.WaitsOnWords.SIGN_IN_NEEDED;
                            },
                            waiting.agent(),
                            waiting.functions().isEmpty() ? null : waiting.functions(),
                            null);
            case StartResult.Refused refused ->
                    new StartedTask(
                            offer,
                            offer,
                            StartedTask.StateWords.REFUSED,
                            null,
                            null,
                            null,
                            null,
                            null,
                            new org.fuin.porelo.contracts.planner.TaskRefusal(
                                    refused.refusal().name(),
                                    refused.refusal().parameters(),
                                    refused.refusal().detail()));
        };
    }

    /**
     * Answers offers as Start takes them, each with the members of its role and place and nothing
     * else, the first that qualifies opening the window's terminal.
     *
     * @param tasks the offers
     * @param places the run's kept places, by issue, which name the task a rework runs again
     * @param builds the last build of each issue, by issue, which names it where no place is kept
     * @param keys what Porelo calls the project's repositories
     * @return their start orders
     * @throws IllegalStateException for an offer Start must not be handed: one at another task's
     *     work without a place, a rework whose kept place is not known, or one without a role
     */
    static List<PlanningStartTask> starts(
            final List<Offered> tasks,
            final Map<String, IssuePlace> places,
            final Map<String, IssueBuild> builds,
            final RepositoryKeys keys) {
        final @Nullable String terminal =
                tasks.stream()
                        .filter(offer -> opensTerminal(offer.task()))
                        .map(Offered::offer)
                        .findFirst()
                        .orElse(null);
        return tasks.stream()
                .map(offer -> start(offer, places, builds, keys, offer.offer().equals(terminal)))
                .toList();
    }

    /**
     * Whether the window opens its terminal on a task: an agent's task whose role pushes work, or a
     * assistant's own.
     */
    private static boolean opensTerminal(final WorkOrder.Task task) {
        final Role role = task.role();
        return role == null || task.mode().equals("AGENT") && role.pushesWork();
    }

    private static PlanningStartTask start(
            final Offered offer,
            final Map<String, IssuePlace> places,
            final Map<String, IssueBuild> builds,
            final RepositoryKeys keys,
            final boolean terminal) {
        final WorkOrder.Task task = offer.task();
        final Role role = task.role();
        if (role == null) {
            throw new IllegalStateException("The offer " + offer.offer() + " names no role");
        }
        final RunPlace place = task.place();
        // Start would take a task at another task's work without its place as one at its own.
        if (role.readsAnothersWork() && place == null) {
            throw new IllegalStateException(
                    "The offer " + offer.offer() + " reads another task's work at no place");
        }
        final Map<String, List<String>> parameters = task.parameters();
        final Role.Workspace workspace = role.workspace();
        return new PlanningStartTask(
                offer.offer(),
                task.repository(),
                // None where project.yml names no such repository; the forge's name never stands
                // in for it.
                keys.key(task.repository()),
                task.issues(),
                PlanningStartTask.KindWords.WORK,
                role(role),
                offer.rerun(places, builds),
                ownTask(task),
                terminal ? true : null,
                task.agent(),
                task.model(),
                task.effort(),
                said(task.basis()),
                task.mode(),
                task.prompt(),
                task.result(),
                task.given().isEmpty()
                        ? null
                        : task.given().stream()
                                .map(given -> new GivenFile(given.name(), given.text()))
                                .toList(),
                task.screenGiven(),
                // Never beside allRepositories, as for the assistant.
                workspace == Role.Workspace.READ_ONLY ? true : null,
                workspace == Role.Workspace.ALL_REPOSITORIES ? true : null,
                workspace == Role.Workspace.NONE ? true : null,
                words(role.rights()),
                task.readLanded(),
                role.projectServices(),
                parameters.isEmpty()
                        ? null
                        : new PlanningStartParameters(
                                // In the task's order: the description holds each issue once.
                                Objects.requireNonNull(parameters.get(StartParameters.ISSUE))
                                        .stream()
                                        .distinct()
                                        .toList(),
                                Objects.requireNonNull(parameters.get(StartParameters.PHASE))),
                place == null ? null : place(place));
    }

    /**
     * Whether Start is asked under a task name of the window's own choosing: for a task at another
     * task's work, never under that task's name, and for the building work of an issue the run's
     * start held back, which has no task of its own yet; null, absent, for every other.
     */
    private static @Nullable Boolean ownTask(final WorkOrder.Task task) {
        return task.atAnothersWork() || task.again() && task.place() == null ? true : null;
    }

    /** Answers a run's place as Start is handed it, its one member present and no other. */
    static org.fuin.porelo.contracts.planner.RunPlace place(final RunPlace place) {
        final RunPlace.GatePush gate = place.gatePush();
        return new org.fuin.porelo.contracts.planner.RunPlace(
                gate == null
                        ? null
                        : new org.fuin.porelo.contracts.planner.GatePush(
                                gate.repository(), gate.name()),
                place.pullRequest(),
                place.ownPullRequest());
    }

    static @Nullable PlanWork work(
            final Board board, final @Nullable Run run, final WorkViews.Beside beside) {
        return run == null ? null : knownWork(board, run, beside);
    }

    /**
     * The run's work with each group the running plan places of the run's story: its lane and why
     * it waits where it does.
     *
     * @param work the run's work as answered, or null where the story has no run
     * @param run the run, or null where the story has none
     * @param placements the running plan's placements, empty where no plan runs
     * @return the work with its groups, without them where the plan places none of the story
     */
    static @Nullable PlanWork grouped(
            final @Nullable PlanWork work,
            final @Nullable Run run,
            final List<org.fuin.porelo.planner.core.plan.Placement> placements) {
        if (work == null || run == null) {
            return work;
        }
        final List<PlanWorkGroup> groups = new java.util.ArrayList<>();
        for (final org.fuin.porelo.planner.core.plan.Placement placement : placements) {
            // A step beside an issue's build is no group of the story's work.
            if (!placement.group().startsWith(run.story() + ":")
                    || !org.fuin.porelo.planner.core.plan.Placement.GROUP.equals(
                            placement.kind())) {
                continue;
            }
            groups.add(
                    new PlanWorkGroup(
                            placement.group(),
                            placement.lane(),
                            placement.startsNow() ? null : placement.reason().code(),
                            placement.startsNow() ? null : placement.reason().text()));
        }
        if (groups.isEmpty()) {
            return work;
        }
        return new PlanWork(
                work.run(),
                work.tasks(),
                work.coordinator(),
                work.since(),
                work.atWork(),
                work.repositories(),
                work.comment(),
                work.readingRounds(),
                work.issueReadingRounds(),
                work.issues(),
                work.starts(),
                groups);
    }

    /**
     * Answers the run as the board stands: a freed issue's building work is among its starts only
     * while that issue is still free to be built.
     */
    static PlanWork knownWork(final Board board, final Run run, final WorkViews.Beside beside) {
        return knownWork(
                board,
                run,
                issue -> manual(board, issue),
                beside.held(),
                WorkRun.placeStarts(run, board, beside.rules()));
    }

    /** The run's work for a caller that knows no held items. */
    static PlanWork knownWork(final Run run, final Predicate<String> manual) {
        return knownWork(run, manual, TaskHelds.Counts.NONE);
    }

    /**
     * Answers the run with every start it may serve, unchecked against the board, as a bound of its
     * size.
     */
    static PlanWork knownWork(
            final Run run, final Predicate<String> manual, final TaskHelds.Counts held) {
        return knownWork(null, run, manual, held, WorkRun.placeStarts(run));
    }

    /**
     * Answers the run, a person's issue reported as theirs: no task takes it and it waits on no
     * agent's choice, whatever the run recorded before the switch.
     */
    private static PlanWork knownWork(
            final @Nullable Board board,
            final Run run,
            final Predicate<String> manual,
            final TaskHelds.Counts held,
            final List<Offered> starts) {
        final List<PlanWorkTask> tasks =
                run.offers().stream()
                        .filter(o -> o.task() != null)
                        .map(
                                o -> {
                                    final TaskProtection protection = held.protection(o.id());
                                    return PlanWorkTask.builder()
                                            .task(String.valueOf(o.task()))
                                            .containerId(String.valueOf(o.containerId()))
                                            .machine(o.machine())
                                            .repository(o.arguments().repository())
                                            .issues(o.binding().issues())
                                            .state(o.binding().state())
                                            .done(o.binding().rule().done())
                                            .mode(o.arguments().mode())
                                            .agent(o.arguments().agent())
                                            .model(o.arguments().model())
                                            // The effort its order said it uses, never the
                                            // offer's.
                                            .effort(o.arguments().used())
                                            // The role the task was started with, which
                                            // its offer's rule bound.
                                            .role(
                                                    role(
                                                            Objects.requireNonNull(
                                                                    o.arguments().role(),
                                                                    "a run's task has a role")))
                                            .readLanded(o.arguments().readLanded())
                                            .since(String.valueOf(o.since()))
                                            .atWork(WorkRun.atWork(run, o, board))
                                            .ended(ended(o.ended()))
                                            .place(
                                                    o.arguments().place() == null
                                                            ? null
                                                            : place(o.arguments().place()))
                                            .held(
                                                    AnswerValues.whole(
                                                            held.of(String.valueOf(o.task()))))
                                            .weaker(protection.weaker())
                                            .runtime(protection.runtime())
                                            .lacks(protection.lacks())
                                            .build();
                                })
                        .toList();
        return new PlanWork(
                run.id(),
                tasks,
                // The task that leads its repository's building work and is at work coordinates.
                run.offers().stream()
                        .filter(
                                o ->
                                        o.task() != null
                                                && o.arguments().lead()
                                                && o.binding().role().pushesWork()
                                                && WorkRun.atWork(run, o, board))
                        .map(o -> String.valueOf(o.task()))
                        .findFirst()
                        .orElse(null),
                run.since(),
                tasks.stream().anyMatch(PlanWorkTask::atWork),
                run.repositories().stream().map(each -> repository(each, null)).toList(),
                run.comment(),
                run.readingRounds(),
                run.issueReadingRounds().stream()
                        .map(l -> new IssueReadingRounds(l.issue(), l.rounds()))
                        .toList(),
                run.issues().entrySet().stream()
                        .sorted(java.util.Map.Entry.comparingByKey())
                        .map(
                                entry -> {
                                    final boolean person =
                                            manual.test(entry.getKey())
                                                    && !started(run, entry.getKey());
                                    final NextStep.Progress p =
                                            person ? entry.getValue().manual() : entry.getValue();
                                    return new PlanWorkIssue(
                                            entry.getKey(),
                                            p.reason(),
                                            p.rounds().rounds(),
                                            p.rounds().roundsMost(),
                                            atWork(board, run, entry.getKey()),
                                            p.needsYou(),
                                            !person && p.rounds().stopped(),
                                            findings(p.findings()),
                                            person ? null : startRefusal(run, entry.getKey(), p));
                                })
                        .toList(),
                starts(
                        starts,
                        run.places(),
                        Map.of(),
                        board == null ? RepositoryKeys.SAME : RepositoryKeys.of(board)),
                null);
    }

    /**
     * The refusal of a Start that stands on an issue's offer, served only while the issue asks the
     * person because of it; under any other reason, or once nothing is asked, none.
     */
    static org.fuin.porelo.contracts.planner.@Nullable TaskRefusal startRefusal(
            final Run run, final String issue, final NextStep.Progress progress) {
        if (!progress.needsYou()
                || !(progress.reason().equals(WorkRun.START_REFUSED)
                        || progress.reason().equals(WorkRun.PLACE_CHANGED)
                        || progress.reason().equals(WorkRun.STOP_HELD)
                        || progress.reason().equals("NEXT_STEP_UNAVAILABLE"))) {
            return null;
        }
        if (progress.reason().equals("NEXT_STEP_UNAVAILABLE")) {
            return notStarted(run, issue);
        }
        // A refused start stands on an offer still offered; a stop that holds work, on the offer
        // whose task stays.
        final String stands = progress.reason().equals(WorkRun.STOP_HELD) ? "STARTED" : "OFFERED";
        return run.offers().stream()
                .filter(o -> o.status().equals(stands) && o.startRefusal() != null)
                .filter(o -> o.binding().issues().contains(issue))
                .map(o -> refusal(Objects.requireNonNull(o.startRefusal())))
                .findFirst()
                .orElse(null);
    }

    /**
     * Why the planner did not make the issue's last start, which no longer fitted; none where
     * another end of its last offer is why its next step is not available.
     */
    private static org.fuin.porelo.contracts.planner.@Nullable TaskRefusal notStarted(
            final Run run, final String issue) {
        Offer last = null;
        for (final Offer offer : run.offers()) {
            if (offer.binding().issues().contains(issue)) {
                last = offer;
            }
        }
        final StartRefusal why = last == null ? null : last.startRefusal();
        return last != null
                        && last.status().equals("VOID")
                        && why != null
                        && why.name().equals(OfferStarts.NOT_STARTED)
                ? refusal(why)
                : null;
    }

    /** A refusal of a Start as the contract carries it. */
    static org.fuin.porelo.contracts.planner.TaskRefusal refusal(final StartRefusal refusal) {
        return new org.fuin.porelo.contracts.planner.TaskRefusal(
                refusal.name(), refusal.parameters(), refusal.detail());
    }

    static boolean manual(final Board board, final String issue) {
        return board.issue(issue)
                .map(i -> i.worker() == org.fuin.porelo.planner.store.Worker.MANUAL)
                .orElse(false);
    }

    /**
     * Whether an issue is at work in a run: bound by a started offer, or its own place worked at by
     * a run the person started by hand there, judged on the board given or, without one, unchecked
     * against it.
     */
    static boolean atWork(final @Nullable Board board, final Run run, final String issue) {
        return started(run, issue) || WorkRun.againAt(run, issue, board);
    }

    /** Whether a task of the run is at work on the issue, whoever the board says works it. */
    static boolean started(final Run run, final String issue) {
        return run.offers().stream()
                .anyMatch(
                        o -> o.status().equals("STARTED") && o.binding().issues().contains(issue));
    }

    static List<Finding> findings(final List<WorkEnds.Finding> findings) {
        return findings.stream()
                .map(
                        f ->
                                new Finding(
                                        f.number(),
                                        f.severity().name(),
                                        f.file(),
                                        AnswerValues.whole(f.line()),
                                        f.text()))
                .toList();
    }

    /** What the runs given know of an issue, as {@link #told} picks the run. */
    static NextStep.@Nullable Progress progress(
            final Board board, final java.util.Collection<Run> runs, final String issue) {
        final @Nullable Run told = told(board, runs, issue);
        return told == null ? null : told.issues().get(issue);
    }

    /**
     * The run of those given an issue's work is told from, or null where none knows it: the one at
     * work on it, else the one whose reading waits for a choice, else the one read most.
     */
    static @Nullable Run told(
            final Board board, final java.util.Collection<Run> runs, final String issue) {
        final @Nullable Run waiting = WorkRun.readingWaits(board, runs, issue);
        if (waiting != null && runs.stream().noneMatch(run -> atWork(null, run, issue))) {
            return waiting;
        }
        return runs.stream()
                .filter(r -> r.issues().containsKey(issue))
                .min(
                        Comparator.comparing((Run r) -> !atWork(null, r, issue))
                                .thenComparing(
                                        Comparator.comparingInt(
                                                        (Run r) ->
                                                                Objects.requireNonNull(
                                                                                r.issues()
                                                                                        .get(issue))
                                                                        .rounds()
                                                                        .rounds())
                                                .reversed())
                                .thenComparing(Run::story))
                .orElse(null);
    }

    private static @Nullable TaskEnded ended(final @Nullable Ended ended) {
        if (ended == null) {
            return null;
        }
        final WorkEnds.Declared outcome = ended.outcome();
        return new TaskEnded(
                ended.at(),
                ended.finished(),
                ended.why(),
                ended.answer(),
                ended.unpushed(),
                // Left out while the work still waits at the gate.
                ended.landed().isEmpty()
                        ? null
                        : ended.landed().stream()
                                .map(l -> new Landing(l.branch(), l.ref(), l.remote(), l.commit()))
                                .toList(),
                outcome == null
                        ? null
                        : org.fuin.porelo.contracts.planner.TaskOutcome.of(outcome.name()),
                ended.neverLands());
    }

    private static PlanRepositoryWork repository(
            final WorkProposal.Repository repository, final @Nullable List<String> goesOnIn) {
        final WorkProposal.Main main = repository.main();
        return new PlanRepositoryWork(
                repository.repository(),
                repository.issues(),
                new PlanWorker(
                        main.name(),
                        role(main.role()),
                        main.agent(),
                        main.model(),
                        main.brief(),
                        main.effort(),
                        said(main.basis()),
                        // Left out where the main is no proposal's, as in a run's record.
                        main.offered().isEmpty()
                                ? null
                                : main.offered().stream()
                                        .map(o -> new PlanOffer(o.agent(), o.model()))
                                        .toList()),
                goesOnIn);
    }

    /** Where a choice came from, or null when the rule said nothing. */
    private static @Nullable String said(final String basis) {
        return basis.isEmpty() ? null : basis;
    }
}
