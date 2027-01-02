package org.fuin.porelo.planner.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.deputy.DeputyKeys;
import org.fuin.porelo.planner.core.features.FeatureHolder;
import org.fuin.porelo.planner.core.plan.DraftCheck;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanDrafts;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.core.plan.StoryHolds;
import org.fuin.porelo.planner.core.porelo.NeededFunctions;
import org.fuin.porelo.planner.core.porelo.OfferedFunctions;
import org.fuin.porelo.planner.core.porelo.ReleaseRepositories;
import org.fuin.porelo.planner.core.porelo.StartRule;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Order;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Start;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanStore;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Worker;
import org.jspecify.annotations.Nullable;

/**
 * A project's drafts of plans, each a plan of its own id the person drafts from chosen issues, and
 * their release: a draft whose checks are all settled starts as a running plan of its own beside
 * the project's other plans, then each of its stories and each of its issues of no story is ordered
 * by itself into it, so a story refused at its order leaves the others running.
 */
public final class PlanReleases {

    /** Orders one story's work into a released plan, as {@link WorkRun#order} does. */
    @FunctionalInterface
    interface Orders {
        Order order(String story, String to, WorkOrder.Decision decision, Start start);
    }

    /** Refusals of an order that say nothing of the story, so it is ordered again at a start. */
    private static final Set<String> UNSURE =
            Set.of("WorkRecordUnavailable", "InstallationUnreadable", "PlansNeedHomeserver");

    private final PlanningStore store;
    private final ProjectRules rules;
    private final @Nullable PlanRecording recording;
    private final @Nullable PlanMarks marks;
    private final Orders orders;
    private final Consumer<String> told;
    private final FeatureHolder.Place features;
    private final Supplier<DraftAnalyses> analyses;
    private final DraftMakes makes;
    private final Supplier<OfferedFunctions> functions;

    /**
     * The released plans whose orders a stop cut off and that are not made yet, for a missing
     * function or a failure.
     *
     * @param plans their ids
     * @param missing the missing functions, none where a failure alone keeps the orders
     */
    private record Left(Set<String> plans, List<String> missing) {}

    private static final Left NONE_LEFT = new Left(Set.of(), List.of());

    private volatile Left left = NONE_LEFT;

    /** What the looks at the orders left told already; used only by those synchronized looks. */
    private final Set<String> said = new java.util.HashSet<>();

    PlanReleases(
            final PlanningStore store,
            final ProjectRules rules,
            final @Nullable PlanRecording recording,
            final @Nullable PlanMarks marks,
            final Orders orders,
            final Consumer<String> told,
            final FeatureHolder.Place features,
            final Supplier<DraftAnalyses> analyses,
            final Supplier<OfferedFunctions> functions) {
        this.functions = functions;
        this.store = store;
        this.rules = rules;
        this.recording = recording;
        this.marks = marks;
        this.orders = orders;
        this.told = told;
        this.features = features;
        this.analyses = analyses;
        this.makes = new DraftMakes(analyses, rules, told);
    }

    /**
     * What a release of a draft has to name, as its orders would make it now on the board read:
     * counted by the rules its orders follow, and written nowhere.
     *
     * @param firstTasks the first tasks of its stories and issues of no story the planner starts
     *     from the plan's stock with no press
     * @param heldBack the first tasks of issues a blocker or a wait holds back
     * @param laterTasks the readings and reworks the reading rounds allow each open issue an agent
     *     works, held back ones included: one reading, and a rework and a reading for each further
     *     round
     * @param deputyStarts the starts of the plan's deputy, 0 where the work rules name none
     * @param assistantStarts the starts of the plan's assistant, 0 where the work rules name none
     * @param repositories the repositories its tasks may start in
     * @param byPerson the draft's issues a person works, which no order names and nothing counts
     * @param modes the work modes of each story and issue of no story whose order would be made, in
     *     the draft's order
     */
    public record DraftRelease(
            int firstTasks,
            int heldBack,
            int laterTasks,
            int deputyStarts,
            int assistantStarts,
            ReleaseRepositories repositories,
            List<String> byPerson,
            List<RunModes> modes) {

        /** Keeps the issues and modes as they are. */
        public DraftRelease {
            byPerson = List.copyOf(byPerson);
            modes = List.copyOf(modes);
        }
    }

    /**
     * The work modes of one story, or one issue of no story, of a draft.
     *
     * @param run the story's id, or the issue's id for an issue of no story
     * @param offered the modes its work rule names, in the rule's order
     * @param chosen the mode its release orders it in: the person's choice, else the mode a plan
     *     takes by default
     * @param picked whether the person chose it; else it is the plan's default, which follows the
     *     work rules
     */
    public record RunModes(String run, List<String> offered, String chosen, boolean picked) {

        /** Keeps the modes as they are. */
        public RunModes {
            offered = List.copyOf(offered);
        }
    }

    /**
     * A draft with the checks that stand against it on the board read now.
     *
     * @param plan the draft as a release now would start it, placed on that board
     * @param checks its open checks, empty when it may be released
     * @param board that board, for what an answer names of its issues
     * @param release what its release has to name
     */
    public record Draft(
            Plan plan, List<DraftCheck.Check> checks, Board board, DraftRelease release) {

        /** Keeps the checks as they are. */
        public Draft {
            checks = List.copyOf(checks);
        }
    }

    /**
     * What became of the order of one story, or one issue of no story, of a released plan.
     *
     * @param run the story, or the issue of no story
     * @param story the story, or null for an issue of no story
     * @param issues the plan's issues the order named, those its run holds back among them
     * @param order the order made, or null where it was refused
     * @param refused the refusal, or null where the order was made
     */
    public record Ordered(
            String run,
            @Nullable String story,
            List<String> issues,
            @Nullable Order order,
            @Nullable WorkRefusal refused) {

        /** Keeps the issues as they are. */
        public Ordered {
            issues = List.copyOf(issues);
        }
    }

    /**
     * A released plan with the orders of its stories and issues of no story.
     *
     * @param plan the plan as it started
     * @param orders what became of each order, in the plan's order
     */
    public record Released(Plan plan, List<Ordered> orders) {

        /** Keeps the orders as they are. */
        public Released {
            orders = List.copyOf(orders);
        }
    }

    /**
     * Makes a new draft of chosen issues under an id made for it.
     *
     * @param scope the issues chosen, each with its story or none
     * @param project the project's name, for a refusal
     * @return the draft with its checks
     * @throws WorkRefusal {@code NoPlan} for runs that write no plan
     */
    public Draft create(final Scope scope, final String project) {
        final PlanRecording plans = plans(project);
        final Plans made = plans.plans(plans.newId());
        analyzable(made.id(), scope, project);
        made.setDraft(null, scope, project);
        return analyzed(made, project);
    }

    /**
     * Reads a draft with its checks on the board read now. The person's read first makes the
     * draft's analysis where the work rules ask for one and none of its stories stands; an agent's
     * makes none.
     *
     * @param draft the plan's operations
     * @param person whether the person reads it
     * @param project the project's name, for a refusal
     * @return the draft with its checks
     * @throws WorkRefusal {@code NoPlan} when the plan is no draft
     */
    public Draft read(final Plans draft, final boolean person, final String project) {
        final Plan read = draft.draft(project);
        return person ? analyzed(draft, project) : checked(draft, read, project);
    }

    /**
     * Sets a draft's scope the person saw.
     *
     * @param draft the plan's operations
     * @param seen the draft's revision the person saw
     * @param scope the issues chosen
     * @param project the project's name, for a refusal
     * @return the draft with its checks
     * @throws WorkRefusal {@code NoPlan} when the plan is no draft, {@code PlanChanged} when its
     *     revision is not the one seen
     */
    public Draft set(final Plans draft, final long seen, final Scope scope, final String project) {
        return set(draft, seen, scope, Map.of(), project);
    }

    /**
     * Sets a draft's scope and the work modes the person saw and chose. Each mode is judged here,
     * on the board read now, before anything is written: a mode for a story or issue of no story
     * the scope does not name, or whose order would not be made, or one its work rule does not
     * offer, is refused.
     *
     * @param draft the plan's operations
     * @param seen the draft's revision the person saw
     * @param scope the issues chosen
     * @param modes the mode chosen for each story and issue of no story, by its id
     * @param project the project's name, for a refusal
     * @return the draft with its checks
     * @throws WorkRefusal {@code NoPlan} when the plan is no draft, {@code PlanChanged} when its
     *     revision is not the one seen, judged before the modes, {@code InvalidSettings} for a mode
     *     it cannot take
     */
    public Draft set(
            final Plans draft,
            final long seen,
            final Scope scope,
            final Map<String, String> modes,
            final String project) {
        // The revision first, so a put made on an older read is told so before its modes are
        // judged against rules that may have changed since.
        if (draft.draft(project).revision() != seen) {
            throw WorkRefusal.planChanged(project);
        }
        if (!modes.isEmpty()) {
            final Map<String, List<String>> offered = new java.util.HashMap<>();
            releaseOf(scope, Map.of(), store.board(), rules.current())
                    .modes()
                    .forEach(each -> offered.put(each.run(), each.offered()));
            modes.forEach(
                    (run, mode) -> {
                        final @Nullable List<String> its = offered.get(run);
                        if (its == null || !its.contains(mode)) {
                            throw WorkRefusal.invalidSettings(
                                    "A draft's mode names a story or issue of no story it orders,"
                                            + " with a mode its work rule offers.");
                        }
                    });
        }
        analyzable(draft.id(), scope, project);
        draft.setDraft(seen, scope, modes, project);
        return analyzed(draft, project);
    }

    /**
     * Deletes a draft the person saw, and ends its analysis.
     *
     * @param draft the plan's operations
     * @param seen the draft's revision the person saw
     * @param project the project's name, for a refusal
     * @throws WorkRefusal {@code NoPlan} when the plan is no draft, {@code PlanChanged} when its
     *     revision is not the one seen
     */
    public void delete(final Plans draft, final long seen, final String project) {
        draft.deleteDraft(seen, project);
        makes.ended(draft.id());
    }

    // The draft's analysis: its chat, its check and its gate at the release.

    /**
     * Refuses, before anything is written, a draft to be analyzed whose id gives no chat name
     * Porelo takes, as the analysis's chat is the plan's.
     */
    private void analyzable(final String id, final Scope scope, final String project) {
        final DraftAnalyses module = analyses.get();
        if (module.runs()
                && DraftAnalyses.asked(rules.current())
                && !DraftAnalyses.stories(scope).isEmpty()
                && org.fuin.porelo.planner.core.porelo.PlanChat.name(id) == null) {
            throw WorkRefusal.invalidSettings(
                    "The draft's id "
                            + id
                            + " gives no chat name Porelo takes, so its stories cannot be"
                            + " analyzed.");
        }
    }

    /**
     * The draft with its checks, once its analysis was made where it lacked one; read again after,
     * as an order its agents gave before a stop may have been applied to it meanwhile.
     */
    private Draft analyzed(final Plans draft, final String project) {
        makes.make(draft);
        return checked(draft, draft.draft(project), project);
    }

    /**
     * A draft's checks with its analysis's last.
     *
     * @param checks the draft's other checks
     * @param draft the draft
     * @return the checks
     */
    List<DraftCheck.Check> analysisChecked(final List<DraftCheck.Check> checks, final Plan draft) {
        return makes.checked(checks, draft);
    }

    /** The draft's open checks on a board, its analysis's last. */
    private List<DraftCheck.Check> open(
            final Plan draft,
            final Board board,
            final String host,
            final Map<String, String> held) {
        return makes.checked(
                DraftCheck.check(draft, board, host, store.keepsPlanMarks(), held), draft);
    }

    /**
     * The refusal of a release while checks are open: DraftAnalysisNotAccepted where the draft's
     * analysis is the only one, else DraftNotReady naming each.
     */
    private static WorkRefusal notReady(final String project, final List<DraftCheck.Check> open) {
        if (open.size() == 1
                && (open.getFirst().kind() == DraftCheck.Kind.ANALYSIS_NOT_ACCEPTED
                        || open.getFirst().kind() == DraftCheck.Kind.ANALYSIS_NOT_MADE)) {
            return DraftRefusals.draftAnalysisNotAccepted(project, open.getFirst());
        }
        return DraftRefusals.draftNotReady(project, open);
    }

    /** The draft placed and checked, both on the one board the store holds now. */
    private Draft checked(final Plans plans, final Plan draft, final String project) {
        final Board board = store.board();
        final PlanRecording recording = plans(project);
        final Work work = rules.current();
        return new Draft(
                plans.placedDraft(draft, board, work),
                open(draft, board, recording.host(), held(recording, draft.id())),
                board,
                releaseOf(draft, board, work));
    }

    /**
     * What a release of the draft has to name, counted as its orders would order each story and
     * issue of no story now: a story whose order would be refused counts nothing.
     */
    static DraftRelease releaseOf(final Plan draft, final Board board, final Work work) {
        return DeputyKeys.added(
                releaseOf(
                        draft.scope(),
                        draft.modes(),
                        blocked(board, draft.inputs().blockers()),
                        work),
                work,
                ReleaseRepositories.ownRepository(board));
    }

    /** The board with a draft's own blockers, as its release writes them before it orders. */
    private static Board blocked(final Board board, final Map<String, List<String>> added) {
        return added.isEmpty()
                ? board
                : new Board(
                        board.revision(),
                        board.workflow(),
                        board.stories(),
                        board.issues().stream()
                                .map(
                                        each ->
                                                blocked(
                                                        each,
                                                        added.getOrDefault(each.id(), List.of())))
                                .toList(),
                        board.repositories(),
                        board.faults(),
                        board.tracked(),
                        board.unlisted(),
                        board.repositoryWarnings(),
                        board.takes());
    }

    private static Issue blocked(final Issue issue, final List<String> added) {
        final Set<String> all = new java.util.LinkedHashSet<>(issue.blockedBy());
        return all.addAll(added) ? issue.withBlockedBy(List.copyOf(all)) : issue;
    }

    /**
     * What a release of a scope with the modes chosen has to name, as {@link #releaseOf(Plan,
     * Board, Work)}.
     */
    private static DraftRelease releaseOf(
            final Scope scope,
            final Map<String, String> chosen,
            final Board board,
            final Work work) {
        int first = 0;
        int held = 0;
        int later = 0;
        ReleaseRepositories repositories = ReleaseRepositories.NONE;
        final List<String> byPerson = new ArrayList<>();
        final List<RunModes> modes = new ArrayList<>();
        for (final Map.Entry<String, List<String>> run : scope.byRun().entrySet()) {
            final String key = run.getKey();
            if (scope.noStory(key) && !NoStoryRuns.workable(board)) {
                continue;
            }
            final Board on = NoStoryRuns.with(board, key);
            final List<String> persons =
                    run.getValue().stream().filter(id -> !worked(on, id)).toList();
            byPerson.addAll(persons);
            if (persons.size() == run.getValue().size()) {
                continue;
            }
            final List<String> agents = agents(on, run.getValue());
            try {
                final String to =
                        StoryState.of(on.workflow(), List.of())
                                .map(StoryState::building)
                                .orElseThrow(() -> WorkRefusal.invalidSettings(StoryState.NO_RULE));
                final WorkRule rule =
                        WorkProposal.rule(on, work, WorkProposal.story(on, key), to, agents);
                final String mode = mode(rule, chosen.get(key));
                final StartAcceptance.Planned planned =
                        StartAcceptance.planned(on, work, key, to, mode, agents);
                final WorkProposal proposal = planned.proposal();
                final boolean drawn = StartRule.drawn(rule.role(), mode);
                if (drawn) {
                    first += proposal.repositories().size();
                    held += planned.waiting().size();
                }
                // A reading counts where the planner starts it; a rework where it starts it and
                // the run's own mode draws keys, as a rework of a run the person started is
                // pressed again.
                final @Nullable String then = rule.then();
                final @Nullable WorkRule reading = then == null ? null : work.rules().get(then);
                final boolean readings = drawnInPlan(reading);
                final @Nullable String blocked = reading == null ? null : reading.blocked();
                final boolean reworks =
                        drawn
                                && readings
                                && blocked != null
                                && drawnInPlan(work.rules().get(blocked));
                final Map<String, Integer> rounds = new java.util.HashMap<>();
                proposal.issueReadingRounds()
                        .forEach(each -> rounds.put(each.issue(), each.rounds()));
                final List<String> open = new ArrayList<>();
                proposal.repositories().forEach(each -> open.addAll(each.issues()));
                open.addAll(planned.waiting());
                for (final String issue : open) {
                    final int round = rounds.getOrDefault(issue, proposal.readingRounds());
                    later += readings ? draws(round, reworks, true) : 0;
                }
                repositories =
                        repositories.plus(
                                ReleaseRepositories.of(on, key, proposal, rule.role(), mode));
                modes.add(new RunModes(key, rule.modes(), mode, chosen.containsKey(key)));
            } catch (final WorkRefusal refused) {
                // A story its order would refuse starts nothing, so its release names nothing.
            }
        }
        return new DraftRelease(first, held, later, 0, 0, repositories, byPerson, modes);
    }

    /**
     * The mode a story or issue of no story of a plan is ordered in: the one chosen, else the mode
     * a plan takes by default. A choice its rule no longer offers stays named, so the draft shows
     * it and its release is refused, never made in another mode.
     */
    private static String mode(final WorkRule rule, final @Nullable String chosen) {
        return chosen != null ? chosen : NextStep.Settings.mode(rule, true);
    }

    /**
     * The keys an issue's readings and reworks draw after the task of it that waits or runs: one
     * for each reading and one for the rework before each, so a stock released by this number holds
     * what the running plan is judged by later.
     *
     * @param readings the readings left
     * @param reworks whether a rework draws a key
     * @param worked whether the next reading reads work already started, with no rework before it
     */
    private static int draws(final int readings, final boolean reworks, final boolean worked) {
        return readings + (reworks ? readings - (worked ? 1 : 0) : 0);
    }

    /**
     * The readings and reworks the reading rounds still allow the open issues of a plan's run, each
     * of which draws a key once it starts. None of them is offered yet.
     *
     * @param run the run
     * @param shown the board as it stands
     * @param work the work rules
     * @return the keys, by the issues' repositories
     */
    public static ReleaseRepositories later(final Run run, final Board shown, final Work work) {
        final Board board = NoStoryRuns.with(shown, run);
        final Map<String, WorkRule> rules = WorkRules.check(board.workflow(), work).rules();
        final @Nullable WorkRule rule = rules.get(run.to());
        final @Nullable String then = rule == null ? null : rule.then();
        final @Nullable WorkRule reading = then == null ? null : rules.get(then);
        if (run.stopped() || rule == null || reading == null || !drawnInPlan(reading)) {
            return ReleaseRepositories.NONE;
        }
        final @Nullable String blocked = reading.blocked();
        final boolean reworks =
                StartRule.drawn(rule.role(), run.mode())
                        && blocked != null
                        && drawnInPlan(rules.get(blocked));
        final Set<String> read = new java.util.HashSet<>();
        final Set<String> working = new java.util.HashSet<>();
        for (final Offer offer : run.offers()) {
            // One that waits is counted by itself, one that runs drew its key.
            if (offer.status().equals("STARTED") && offer.ended() == null
                    || StartRule.drawsFromRun(run, offer, board, work)) {
                (offer.binding().reading() ? read : working).addAll(offer.binding().issues());
            }
        }
        final Map<String, Integer> left = new java.util.HashMap<>();
        run.issues()
                .forEach(
                        (issue, progress) -> {
                            final ReadingCycle.Rounds rounds = progress.rounds();
                            final boolean reads = read.contains(issue);
                            final int more =
                                    rounds.roundsMost() - rounds.rounds() - (reads ? 1 : 0);
                            if (more > 0) {
                                left.put(
                                        issue,
                                        draws(
                                                more,
                                                reworks,
                                                !reads
                                                        && (rounds.rounds() == 0
                                                                || working.contains(issue))));
                            }
                        });
        for (final String issue : run.heldBack()) {
            final int rounds =
                    run.issueReadingRounds().stream()
                            .filter(each -> each.issue().equals(issue))
                            .mapToInt(WorkProposal.IssueRounds::rounds)
                            .findFirst()
                            .orElse(run.readingRounds());
            left.put(issue, draws(rounds, reworks, true));
        }
        final Set<String> done = Blockers.doneStates(board);
        final Map<String, Integer> wanted = new java.util.HashMap<>();
        left.forEach(
                (id, keys) ->
                        board.issue(id)
                                .filter(issue -> !done.contains(issue.state()))
                                .filter(issue -> worked(board, id))
                                .ifPresent(
                                        issue ->
                                                wanted.merge(
                                                        issue.repository(), keys, Integer::sum)));
        return new ReleaseRepositories(wanted, false, true);
    }

    /** Whether the planner starts a plan's task of the rule with no press; false for no rule. */
    private static boolean drawnInPlan(final @Nullable WorkRule rule) {
        return rule != null && StartRule.drawn(rule.role(), NextStep.Settings.mode(rule, true));
    }

    /** Whether an agent works the issue, as the board holds it. */
    private static boolean worked(final Board board, final String id) {
        return board.issue(id).map(issue -> issue.worker() != Worker.MANUAL).orElse(true);
    }

    /**
     * Releases a draft the person saw, then orders each of its stories and issues of no story into
     * it, one by one. Before it runs, its mark is written in the {@code Plan} field of each of its
     * issues, checked against the board it was judged on; a mark that cannot be written leaves it a
     * draft.
     *
     * @param draft the plan's operations
     * @param seen the draft's revision the person saw
     * @param given the end and tokens the person released it with
     * @param project the project's name, for a refusal
     * @return the plan as it started, with what became of each order
     * @throws WorkRefusal {@code NoPlan} when the plan is no draft, {@code PlanChanged} when its
     *     revision is not the one seen, {@code FunctionsNotOffered} when this machine's Porelo
     *     lacks a function the plan's tasks need, {@code DraftNotReady} with the open checks,
     *     {@code DraftEmpty} when it holds no issue, {@code InvalidSettings} when the end or the
     *     tokens cannot be taken or a mode chosen is no longer offered, {@code
     *     HomeserverBeingRemoved} while the homeserver is being taken out, {@code
     *     InstallationUnreadable} when that cannot be told
     * @throws StoreException when a mark was refused: the draft is not released; a mark refused as
     *     changed is told as {@code DraftNotReady} with the checks the whole board read after it
     *     opens, such as another plan holding the issue, caused by that refusal
     */
    public Released release(
            final Plans draft,
            final long seen,
            final PlanDrafts.Given given,
            final String project) {
        // Judged before anything else, so a refused value marks no issue.
        final @Nullable String problem = given.problem(draft.now());
        if (problem != null) {
            throw WorkRefusal.invalidSettings(problem);
        }
        if (given.deputy()) {
            DeputySwitches.requireRole(rules.current());
        }
        final @Nullable PlanMarks own = marks;
        if (own == null) {
            throw WorkRefusal.noPlan(project, "The project keeps no plan.");
        }
        final PlanRecording plans = plans(project);
        plans.requireRelease(project);
        // Before the feature is held too. A draft changed since is refused as that below.
        if (draft.draft(project).revision() == seen) {
            makes.make(draft);
        }
        // Asked before the feature is held and the board is read, as the answer may take its time.
        final @Nullable Set<String> offered = functions.get().read();
        // Held from here on, so the homeserver cannot go between this check and the plan's start.
        return switch (features.release()) {
            case FeatureHolder.Removed removed -> throw WorkRefusal.homeserverBeingRemoved(project);
            case FeatureHolder.Unknown unknown ->
                    throw WorkRefusal.installationUnreadable(unknown.reason());
            case FeatureHolder.Releasing held -> {
                try (held) {
                    if (!held.locked()) {
                        plans.requireRelease(project);
                    }
                    yield released(own, plans.host(), draft, seen, given, project, offered);
                }
            }
        };
    }

    private Released released(
            final PlanMarks own,
            final String host,
            final Plans draft,
            final long seen,
            final PlanDrafts.Given given,
            final String project,
            final @Nullable Set<String> offered) {
        final Board board = store.board();
        // Judged before any mark is written, so a draft that is not released marks nothing.
        final Plan judged = draft.draft(project);
        if (judged.revision() != seen) {
            throw WorkRefusal.planChanged(project);
        }
        if (judged.scope().issues().isEmpty()) {
            throw WorkRefusal.draftEmpty(project);
        }
        // Before the open checks: settling them helps nothing on a machine that lacks a function.
        final List<String> missing = missing(offered, board);
        if (!missing.isEmpty()) {
            throw WorkRefusal.functionsNotOffered(project, missing, NeededFunctions.words(missing));
        }
        final PlanRecording recording = plans(project);
        final List<DraftCheck.Check> open = open(judged, board, host, held(recording, judged.id()));
        if (!open.isEmpty()) {
            throw notReady(project, open);
        }
        // A mode the person chose that the rules no longer offer is refused before any mark, so
        // the story is never ordered in another mode nor refused at its order.
        for (final RunModes each : releaseOf(judged, board, rules.current()).modes()) {
            if (each.picked() && !each.offered().contains(each.chosen())) {
                throw WorkRefusal.invalidSettings(
                        "The mode "
                                + each.chosen()
                                + " chosen for "
                                + each.run()
                                + " is no longer offered by its work rule; choose another in the"
                                + " draft.");
            }
        }
        // Before any mark too, so a draft too large for one event leaves nothing on the board.
        draft.requireStartFits(judged, given);
        // Judged again where the start is recorded, as a plan that started meanwhile holds its
        // stories before its runs are ordered.
        final Plan plan;
        try {
            plan =
                    own.released(
                            judged,
                            board,
                            judged.inputs().blockers(),
                            () ->
                                    draft.release(
                                            seen,
                                            given,
                                            board,
                                            project,
                                            () -> {
                                                // Again, as the work rules may have changed.
                                                if (given.deputy()) {
                                                    DeputySwitches.requireRole(rules.current());
                                                }
                                                return held(recording, judged.id());
                                            }));
        } catch (final StoreException.Changed changed) {
            throw recheckedAfter(changed, judged, host, project);
        }
        makes.forget(plan.id());
        return new Released(plan, order(draft, plan, plan.scope().runs(), project));
    }

    /**
     * What a release refused as changed answers, its marks already cleared: an issue changed since
     * the board was read, as when another planner marked it for its plan first, so the draft is
     * judged again on the whole board read now. Checks that are open then answer DraftNotReady,
     * caused by the refusal; with none, or when the board or the check fails, the refusal stands,
     * that failure added to it.
     */
    private RuntimeException recheckedAfter(
            final StoreException.Changed changed,
            final Plan judged,
            final String host,
            final String project) {
        final List<DraftCheck.Check> after;
        try {
            // A whole read: the board held may be the one from before the refusal, as a store
            // that refuses on a read of the items named throws before it lays them on its board.
            after = open(judged, store.refresh(), host, Map.of());
        } catch (final RuntimeException unread) {
            changed.addSuppressed(unread);
            return changed;
        }
        if (after.isEmpty()) {
            return changed;
        }
        final WorkRefusal notReady = notReady(project, after);
        notReady.initCause(changed);
        return notReady;
    }

    /**
     * The running plan that holds each story or issue of no story, by the plans other than the
     * draft and the record.
     */
    private static Map<String, String> held(final PlanRecording recording, final String draft) {
        final List<Plan> plans = new ArrayList<>();
        for (final Plans each : recording.allPlans()) {
            if (each.id().equals(draft)) {
                continue;
            }
            final @Nullable Plan plan = each.plan();
            if (plan != null) {
                plans.add(plan);
            }
        }
        return StoryHolds.of(plans, recording.latest());
    }

    /**
     * Orders, once, each story and issue of no story of a released plan whose order a stop of the
     * planner cut off, in every running plan of the project; a plan whose log cannot be read is
     * told and passed over. Where this machine's Porelo lacks a function they need, or an order
     * fails for a store or a record out of reach, they are left for {@link #resumeLeft}.
     *
     * @param project the project's name, for a refusal
     * @return what became of each order made now
     */
    public synchronized List<Ordered> resume(final String project) {
        if (recording == null) {
            return List.of();
        }
        final List<Plans> due = new ArrayList<>();
        for (final Plans plans : recording.allPlans()) {
            try {
                if (owed(plans)) {
                    due.add(plans);
                }
            } catch (final RuntimeException unread) {
                // It may be a draft, whose release makes its orders itself.
                unread(plans, unread);
            }
        }
        return orderDue(due, functions.get()::read, project);
    }

    /**
     * Makes the orders {@link #resume} left, once Porelo offers all they need, and those that
     * failed for a store or a record out of reach; asks Porelo only while such orders wait. Only
     * the plans left then are looked at, so an order a release is making now is never made twice.
     *
     * @param project the project's name, for a refusal
     * @return what became of each order made now, a failure that repeats only once; none while a
     *     function is missing or Porelo does not say whether it still is
     */
    public synchronized List<Ordered> resumeLeft(final String project) {
        final Left waiting = left;
        if (waiting.plans().isEmpty()) {
            return List.of();
        }
        final @Nullable Set<String> offered = functions.get().read();
        if (offered == null && !waiting.missing().isEmpty()) {
            return List.of();
        }
        final List<Plans> due =
                plans(project).allPlans().stream()
                        .filter(plans -> waiting.plans().contains(plans.id()))
                        .filter(this::waits)
                        .toList();
        return orderDue(due, () -> offered, project);
    }

    /**
     * Makes the orders the plans still wait for and keeps in {@link #left} each plan that waits
     * after it. An order refused for good is written to its plan's log, so it waits no more.
     */
    private List<Ordered> orderDue(
            final List<Plans> due,
            final Supplier<@Nullable Set<String>> functions,
            final String project) {
        if (due.isEmpty()) {
            left = NONE_LEFT;
            said.clear();
            return List.of();
        }
        final @Nullable Set<String> offered = functions.get();
        List<String> missing;
        try {
            missing = missing(offered, store.board());
        } catch (final RuntimeException unread) {
            // Whether their tasks are given files is not known, so only what every plan needs, or
            // what they waited for already, is named.
            missing =
                    NeededFunctions.missing(
                            offered, true, left.missing().contains(NeededFunctions.FILES));
            left = new Left(ids(due), missing);
            due.forEach(plans -> unread(plans, unread));
            return List.of();
        }
        if (!missing.isEmpty()) {
            left = new Left(ids(due), missing);
            for (final Plans plans : due) {
                tell(
                        "The orders of the released plan "
                                + plans.id()
                                + " wait: "
                                + NeededFunctions.words(missing));
            }
            return List.of();
        }
        final List<Ordered> made = new ArrayList<>();
        for (final Plans plans : due) {
            try {
                final @Nullable Plan plan = plans.plan();
                final List<String> unordered = plans.unordered();
                if (plan != null && !unordered.isEmpty()) {
                    for (final Ordered ordered : order(plans, plan, unordered, project)) {
                        final @Nullable WorkRefusal refused = ordered.refused();
                        if (refused == null
                                || said.add(
                                        plans.id() + " " + ordered.run() + " " + refused.name())) {
                            made.add(ordered);
                        }
                    }
                }
            } catch (final RuntimeException unread) {
                unread(plans, unread);
            }
        }
        final Set<String> kept = ids(due.stream().filter(this::waits).toList());
        left = kept.isEmpty() ? NONE_LEFT : new Left(kept, List.of());
        if (kept.isEmpty()) {
            said.clear();
        }
        return made;
    }

    private static Set<String> ids(final List<Plans> plans) {
        return plans.stream()
                .map(Plans::id)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /**
     * Whether a plan names a story not ordered yet. While the installation cannot be read or has no
     * homeserver no plan is answered, so a plan its record shows running may still name one.
     */
    private static boolean owed(final Plans plans) {
        if (plans.plan() == null) {
            final @Nullable Plan recorded = plans.recorded();
            return recorded != null && recorded.running();
        }
        return !plans.unordered().isEmpty();
    }

    /** Whether a plan still waits for an order; one that cannot be read may. */
    private boolean waits(final Plans plans) {
        try {
            return owed(plans);
        } catch (final RuntimeException unread) {
            unread(plans, unread);
            return true;
        }
    }

    /**
     * The functions for which orders a stop cut off are not made yet.
     *
     * @return the missing functions, none where no such order waits for one
     */
    public List<String> ordersLack() {
        return left.missing();
    }

    /**
     * Whether orders a stop cut off are not made yet, for a missing function or a failure.
     *
     * @return whether {@link #resumeLeft} has something to look at
     */
    public boolean ordersWait() {
        return !left.plans().isEmpty();
    }

    /** What the orders of a plan need that Porelo does not offer: each names the plan's chat. */
    private List<String> missing(final @Nullable Set<String> offered, final Board board) {
        final @Nullable WorkRule building =
                StoryState.of(board.workflow(), List.of())
                        .map(state -> rules.current().rules().get(state.building()))
                        .orElse(null);
        return NeededFunctions.missing(offered, true, StageOrder.givesFiles(building));
    }

    /** Tells what stands at every look once, until no order waits any more. */
    private void tell(final String sentence) {
        if (said.add(sentence)) {
            told.accept(sentence);
        }
    }

    private void unread(final Plans plans, final RuntimeException unread) {
        if (PlanStore.Unavailable.toldAtOpening(unread)) {
            return;
        }
        tell(
                "The orders of the released plan "
                        + plans.id()
                        + " were not looked at: "
                        + unread.getMessage());
    }

    /**
     * Orders each run named, writing each refusal to the plan's log; an order that failed for a
     * store or a record that could not be reached is not written, so the next look orders it.
     */
    private List<Ordered> order(
            final Plans plans, final Plan plan, final List<String> runs, final String project) {
        final Map<String, List<String>> byRun = plan.scope().byRun();
        final List<Ordered> made = new ArrayList<>();
        final Board board = store.board();
        for (final String run : runs) {
            final List<String> issues = agents(board, byRun.getOrDefault(run, List.of()));
            final @Nullable String story = plan.scope().noStory(run) ? null : run;
            Ordered ordered;
            try {
                ordered =
                        new Ordered(
                                run,
                                story,
                                issues,
                                orderOne(plan.id(), story, run, issues, plan.modes().get(run)),
                                null);
            } catch (final WorkRefusal refused) {
                ordered = new Ordered(run, story, issues, null, refused);
            } catch (final RuntimeException failed) {
                // A store or a record that fails leaves this order undone; the others go on.
                ordered =
                        new Ordered(
                                run,
                                story,
                                issues,
                                null,
                                WorkRefusal.recordUnavailable(
                                        project,
                                        "The order failed: " + failed.getClass().getSimpleName()));
            }
            final @Nullable WorkRefusal refused = ordered.refused();
            if (refused != null && !UNSURE.contains(refused.name())) {
                try {
                    plans.orderRefused(run, refused.name());
                } catch (final RuntimeException unwritten) {
                    told.accept(
                            "The refused order of "
                                    + run
                                    + " in plan "
                                    + plan.id()
                                    + " was not written: "
                                    + unwritten.getMessage());
                }
            }
            made.add(ordered);
        }
        return made;
    }

    /**
     * Orders one story's chosen issues into the released plan, toward the state its backlog leads
     * to, in the mode the person chose, else in the unattended mode where its work rule offers it,
     * else in the rule's first mode; a mode chosen its rule no longer offers refuses the order; an
     * issue whose blockers all go into one task goes there with them, and any other only a blocker
     * or a wait holds back waits in the run made, which makes no offer where all of them wait. An
     * issue of no story is ordered as a story of that one issue, under the issue's id, unless no
     * tracker keeps the board.
     */
    private Order orderOne(
            final String plan,
            final @Nullable String story,
            final String run,
            final List<String> issues,
            final @Nullable String chosen) {
        if (story == null && !NoStoryRuns.workable(store.board())) {
            throw WorkRefusal.issueOfNoStory(run);
        }
        final String key = story == null ? run : story;
        final Board board = NoStoryRuns.with(store.board(), key);
        final String to =
                StoryState.of(board.workflow(), List.of())
                        .map(StoryState::building)
                        .orElseThrow(() -> WorkRefusal.invalidSettings(StoryState.NO_RULE));
        // The rule's modes alone: the order itself judges which issues start and which wait.
        final WorkRule rule =
                WorkProposal.rule(
                        board, rules.current(), WorkProposal.story(board, key), to, issues);
        if (rule.modes().isEmpty()) {
            throw WorkRefusal.invalidSettings("The story's work rule offers no mode.");
        }
        return orders.order(
                key,
                to,
                new WorkOrder.Decision(
                        mode(rule, chosen), Basis.of(board), null, "", null, null, issues, null),
                Start.into(plan));
    }

    /**
     * The issues of a story's order: those an agent works, the others staying in the plan with
     * their marks; where a person works every one, all of them, so the order refuses the story.
     */
    private static List<String> agents(final Board board, final List<String> issues) {
        final List<String> agents = issues.stream().filter(id -> worked(board, id)).toList();
        return agents.isEmpty() ? issues : agents;
    }

    private PlanRecording plans(final String project) {
        final @Nullable PlanRecording plans = recording;
        if (plans == null) {
            throw WorkRefusal.noPlan(project, "The project keeps no plan.");
        }
        return plans;
    }
}
