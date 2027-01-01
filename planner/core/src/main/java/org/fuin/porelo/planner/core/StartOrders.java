package org.fuin.porelo.planner.core;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.WorkRun.Record;
import org.fuin.porelo.planner.core.porelo.PlanChat;
import org.fuin.porelo.planner.core.porelo.ReleaseRepositories;
import org.fuin.porelo.planner.core.work.Claim;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Order;
import org.fuin.porelo.planner.core.work.PassOver;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.RunKeys;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.Start;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Worker;
import org.jspecify.annotations.Nullable;

/**
 * Offers a story's tasks to the window: the work proposal and the start orders, each saved as the
 * run it opens.
 */
final class StartOrders {

    /**
     * How often a Start is judged again where what it offers changed since the tracker's answer.
     */
    private static final int RETRIES = 2;

    private final PlanningStore store;
    private final ProjectRules rules;
    private final Record record;
    private final Clock clock;
    private final java.util.function.Consumer<String> told;
    private final java.util.function.UnaryOperator<Set<String>> endedPlans;
    private final Function<Snapshot, Map<String, String>> holds;

    private final StartAcceptance acceptance;
    private final RunParts parts;
    private final Supplier<StoryAnalyses> analyses;
    private final AnalysisMoves moves;

    StartOrders(
            final RunParts parts,
            final PlanningStore store,
            final ProjectRules rules,
            final Record record,
            final Clock clock,
            final java.util.function.Consumer<String> told,
            final java.util.function.UnaryOperator<Set<String>> endedPlans,
            final Function<Snapshot, Map<String, String>> holds,
            final Supplier<StoryAnalyses> analyses) {
        this.analyses = analyses;
        this.moves = new AnalysisMoves(parts, store, record, told, analyses);
        this.parts = parts;
        this.holds = holds;
        this.store = store;
        this.rules = rules;
        this.record = record;
        this.clock = clock;
        this.told = told;
        this.endedPlans = endedPlans;
        this.acceptance = new StartAcceptance(store);
    }

    /**
     * Moves the issues of the story's runs whose analysis the person accepted on to their rule's
     * done, each that still stands where the Start moved it; a run whose analysis is not accepted
     * stays as it is.
     *
     * @param story the story
     */
    void analysisAccepted(final String story) {
        Ids.story(story);
        movedOnAccepted(run -> run.story().equals(story));
    }

    /**
     * Moves on the issues of every run whose analysis the person accepted and whose moves did not
     * stand yet, as after moves refused or cut off by a stop, and moves back the issues of every
     * run whose analysis ended without an acceptance or was never made. A stopped run's analysis is
     * ended, and so is one whose run is gone.
     */
    void analysesAccepted() {
        movedOnAccepted(run -> true);
        moves.settle(run -> true);
        moves.endLeft();
    }

    /**
     * Moves on the runs given whose analysis is accepted, each on its own: a run whose moves fail
     * is told and left for the next try. The moves are written holding no lock of the record, then
     * recorded under it, on a run that still stands as it was read.
     */
    private void movedOnAccepted(final java.util.function.Predicate<Run> of) {
        final List<Run> waiting =
                record.locked(
                        session ->
                                parts.saves.read(session).runs().values().stream()
                                        .filter(of)
                                        .filter(run -> run.pending() == null)
                                        .filter(run -> !analysisWaits(run).isEmpty())
                                        .toList());
        for (final Run run : waiting) {
            try {
                if (analyses.get().accepted(java.util.Objects.requireNonNull(run.analysis()))) {
                    moves.onAccepted(
                            run,
                            now -> {
                                if (movedOn(now)) {
                                    moves.over(now);
                                }
                            });
                }
            } catch (final RuntimeException failed) {
                told.accept(
                        "The moves of story "
                                + run.story()
                                + "'s accepted analysis were not written: "
                                + failed);
            }
        }
    }

    /** The issues of a run whose story's analysis is neither moved on nor given back. */
    private static List<String> analysisWaits(final Run run) {
        final @Nullable Claim taken = run.taken();
        return taken == null || taken.owedBack() ? List.of() : List.copyOf(taken.from().keySet());
    }

    /**
     * Writes the moves of a run's analyzed issues to its rule's done state, as one group checked
     * against the board as read, leaving out each issue that somebody moved since the Start did;
     * answers whether nothing is left to move, and tells why not where the tracker did not take
     * them.
     */
    private boolean movedOn(final Run run) {
        final WorkRule rule = rules.current().rules().get(run.to());
        if (rule == null || !StoryAnalyses.asks(rule)) {
            throw WorkRefusal.invalidSettings(
                    "The work rule of " + run.to() + " no longer asks for an analysis.");
        }
        final Board board = store.board();
        final @Nullable Claim taken = run.taken();
        if (taken != null && AnalysisMoves.unread(taken, board)) {
            // An issue not read may still stand where the Start put it.
            return false;
        }
        final Map<String, String> moves = targets(run, rule, board);
        moves.keySet().removeAll(analyses.get().kept(Objects.requireNonNull(run.analysis())));
        if (moves.isEmpty()) {
            return true;
        }
        final Map<String, String> under = new LinkedHashMap<>();
        moves.keySet().forEach(issue -> under.put(issue, run.to()));
        final org.fuin.porelo.planner.store.CommandOutcome outcome =
                parts.saves
                        .queue()
                        .submit(
                                RunCommands.group(
                                        "analysis-" + run.analysis() + "-" + UUID.randomUUID(),
                                        true,
                                        new org.fuin.porelo.planner.store.Writes(
                                                        moves, Map.of(), Map.of(), Map.of(),
                                                        Map.of(), Map.of())
                                                .landed(board),
                                        org.fuin.porelo.planner.store.Basis.of(board),
                                        org.fuin.porelo.planner.store.Recheck.none(),
                                        board,
                                        under));
        if (outcome instanceof org.fuin.porelo.planner.store.CommandOutcome.Done) {
            return true;
        }
        told.accept(
                "The moves of story "
                        + run.story()
                        + "'s accepted analysis were not written: "
                        + SaveOutcomes.why(outcome));
        return false;
    }

    /**
     * Moves the issues of an accepted draft's analysis that stand where a rule asking for an
     * analysis or an estimate takes from, each to the first such rule's done state.
     */
    boolean analyzed(final String analysis, final List<String> issues) {
        boolean moved = false;
        try {
            moved = moved(analysis, issues);
            return moved;
        } finally {
            // Moves not written are tried again on the analyses' poll, until they stand.
            if (moved) {
                unmovedDrafts.remove(analysis);
            } else {
                unmovedDrafts.put(analysis, List.copyOf(issues));
            }
        }
    }

    /**
     * Tries again the moves of accepted drafts' analyses that were not written, and those given,
     * each on its own; one that fails is told and stays for the next try.
     *
     * @param more the analyses whose moves to try, by id, with the issues of their stories
     */
    void draftAnalysesAccepted(final Map<String, List<String>> more) {
        final Map<String, List<String>> all = new LinkedHashMap<>(more);
        all.putAll(unmovedDrafts);
        all.forEach(
                (analysis, issues) -> {
                    try {
                        analyzed(analysis, issues);
                    } catch (final RuntimeException failed) {
                        told.accept(
                                "The moves of the accepted analysis "
                                        + analysis
                                        + " were not written: "
                                        + failed);
                    }
                });
    }

    /** The accepted drafts' analyses whose moves were not written yet, with their issues. */
    private final Map<String, List<String>> unmovedDrafts =
            new java.util.concurrent.ConcurrentHashMap<>();

    private boolean moved(final String analysis, final List<String> issues) {
        final Board board = store.board();
        final Map<String, String> under = new LinkedHashMap<>();
        final Map<String, String> moves = targets(issues, board, under);
        if (moves.isEmpty()) {
            return true;
        }
        final org.fuin.porelo.planner.store.CommandOutcome outcome =
                parts.saves
                        .queue()
                        .submit(
                                RunCommands.group(
                                        "analysis-" + analysis + "-" + UUID.randomUUID(),
                                        true,
                                        new org.fuin.porelo.planner.store.Writes(
                                                        moves, Map.of(), Map.of(), Map.of(),
                                                        Map.of(), Map.of())
                                                .landed(board),
                                        org.fuin.porelo.planner.store.Basis.of(board),
                                        org.fuin.porelo.planner.store.Recheck.none(),
                                        board,
                                        under));
        if (outcome instanceof org.fuin.porelo.planner.store.CommandOutcome.Done) {
            return true;
        }
        told.accept(
                "The moves of the accepted analysis "
                        + analysis
                        + " were not written: "
                        + SaveOutcomes.why(outcome));
        return false;
    }

    /** Where the acceptance of a run's analysis moves each issue that still stands. */
    private static Map<String, String> targets(
            final Run run, final WorkRule rule, final Board board) {
        final Map<String, String> moves = new LinkedHashMap<>();
        // One standing in the rule's done already, as after moves whose record a stop cut off,
        // is not written again either.
        AnalysisMoves.stood(run, board).forEach(issue -> moves.put(issue, rule.done()));
        return moves;
    }

    /**
     * Where the acceptance of a draft's analysis moves each of its issues it moves at all.
     *
     * @param under takes by each of those issues the working state whose rule moves it
     */
    private Map<String, String> targets(
            final List<String> issues, final Board board, final Map<String, String> under) {
        final Map<String, String> moves = new LinkedHashMap<>();
        for (final String id : issues) {
            board.issue(id)
                    .ifPresent(
                            issue -> {
                                for (final Map.Entry<String, WorkRule> each :
                                        rules.current().rules().entrySet()) {
                                    final WorkRule rule = each.getValue();
                                    if (StoryAnalyses.asks(rule)
                                            && rule.from().contains(issue.state())) {
                                        moves.put(id, rule.done());
                                        under.put(id, each.getKey());
                                        return;
                                    }
                                }
                            });
        }
        return moves;
    }

    /**
     * What the acceptance of an analysis moves by the board as it stands, writing nothing and
     * holding no lock: by the rules the moves themselves take, so what is told is what is done.
     *
     * @param analysis the analysis
     * @param ofDraft the issues of a plan draft's analysis, none for any other
     * @param kept the issues that stay in their states
     * @return the state each issue goes to, by issue
     */
    Map<String, String> acceptedMoves(
            final String analysis, final List<String> ofDraft, final Set<String> kept) {
        final Board board = store.board();
        final Map<String, String> moves = new LinkedHashMap<>();
        for (final Run run : record.latest().runs().values()) {
            final WorkRule rule = rules.current().rules().get(run.to());
            if (analysis.equals(run.analysis())
                    && !analysisWaits(run).isEmpty()
                    && rule != null
                    && StoryAnalyses.asks(rule)) {
                moves.putAll(targets(run, rule, board));
            }
        }
        targets(ofDraft, board, new LinkedHashMap<>()).forEach(moves::putIfAbsent);
        moves.keySet().removeAll(kept);
        return moves;
    }

    /** Returns a proposal using recorded activity and refusing lost runs. */
    WorkProposal propose(final String story, final String to) {
        return propose(story, to, null);
    }

    /**
     * Returns a proposal for the story's issues {@code issues}, or its own when null, using
     * recorded activity and refusing lost runs; a halted run is proposed for, since only its own
     * pass-over may start it again, which the order checks.
     */
    WorkProposal propose(final String story, final String to, final @Nullable List<String> issues) {
        return proposed(story, to, issues).proposal();
    }

    /**
     * Returns a proposal as {@link #propose(String, String, List)} does, with what the stock of its
     * Start has to name and the one issue the work is for.
     */
    WorkRun.Proposed proposed(
            final String story, final String to, final @Nullable List<String> issues) {
        Ids.story(story);
        // Under the lock though it writes nothing: the last settled generation hides a run whose
        // save is in flight, and a proposal judged on such a run must be refused, not offered.
        return record.locked(
                session -> {
                    final Snapshot snapshot = parts.saves.read(session);
                    final String key = key(snapshot, story, Start.NONE);
                    // The proposal answers no Start the order would refuse.
                    held(snapshot, story, Start.NONE);
                    // A proposal judged on a run whose save is in flight would be tentative.
                    RunGuards.refuseInFlight(snapshot, Set.of(), Set.of(story));
                    // An issue of no story is proposed for as a story of that one issue.
                    final Board board =
                            NoStoryRuns.with(store.board(), story, snapshot.runs().values());
                    final Work work = rules.current();
                    allowed(board, snapshot, story, key, to, true, null);
                    analyzing(board, snapshot, story, to);
                    final WorkProposal proposal =
                            WorkProposal.propose(
                                    board,
                                    work,
                                    story,
                                    to,
                                    StartAcceptance.running(
                                            snapshot,
                                            key,
                                            StartAcceptance.raised(snapshot, key, null)),
                                    issues);
                    final @Nullable WorkRule rule =
                            WorkRules.check(board.workflow(), work).rules().get(to);
                    // As the order keeps it: one issue named, while the run holds back no other.
                    final @Nullable String issue =
                            issues != null
                                            && issues.size() == 1
                                            && stillHeld(snapshot.runs().get(key), to, issues)
                                                    .isEmpty()
                                    ? issues.getFirst()
                                    : null;
                    if (rule != null && StoryAnalyses.asks(rule)) {
                        final StoryAnalyses.Proposal analysis =
                                analyses.get().proposed(story, issues(proposal));
                        return new WorkRun.Proposed(proposal, needs(analysis), issue, analysis);
                    }
                    return new WorkRun.Proposed(
                            proposal,
                            rule == null
                                    ? ReleaseRepositories.NONE
                                    : ReleaseRepositories.of(
                                            board,
                                            story,
                                            proposal,
                                            rule.role(),
                                            NextStep.Settings.UNATTENDED),
                            issue);
                });
    }

    /** The issues a proposal's work is for, in its order. */
    private static List<String> issues(final WorkProposal proposal) {
        return proposal.repositories().stream()
                .flatMap(repository -> repository.issues().stream())
                .distinct()
                .toList();
    }

    /** What the stock of an analysis has to name: one task for each agent. */
    private static ReleaseRepositories needs(final StoryAnalyses.Proposal analysis) {
        final Map<String, Integer> wanted = new LinkedHashMap<>();
        boolean whole = false;
        for (final StoryAnalyses.Agent agent : analysis.agents()) {
            // As its agent is started: in its one repository, else over the whole project.
            if (agent.wholeProject() || agent.repositories().size() != 1) {
                whole = true;
            } else {
                wanted.merge(agent.repositories().getFirst(), 1, Integer::sum);
            }
        }
        return new ReleaseRepositories(wanted, whole, true);
    }

    /**
     * Refuses a Start and its proposal while the analysis of a run of the story is open, or its
     * issues are still on their way: the person accepts it or stops the work first.
     */
    private void analyzing(
            final Board board, final Snapshot snapshot, final String story, final String to) {
        for (final Run run : snapshot.runs().values()) {
            final @Nullable String analysis = run.analysis();
            if (!run.story().equals(story)
                    || analysis == null
                    || run.taken() == null
                            && (run.stopped()
                                    || analyses.get().state(analysis)
                                            != StoryAnalyses.State.OPEN)) {
                continue;
            }
            throw WorkRefusal.notAllowed(
                    WorkProposal.story(board, story).state(),
                    to,
                    run.stopped()
                            ? "The issues of the story's ended analysis still go back."
                            : "The story's analysis is open; accept it or stop the work first.");
        }
    }

    /**
     * The issues a start with these choices reworks from outside their reading, judged as its order
     * judges it but writing nothing, so the person's findings are written for those issues alone
     * and only for a start its order would take as it stands.
     *
     * @param storyId the story
     * @param to the working state
     * @param decision the person's choices, the findings among them
     * @param start the run it replaces and the reason it passes over, as the person saw them
     * @return the issues of the order's tasks that the start reworks from outside a reading
     * @throws WorkRefusal as {@link #order(String, String, WorkOrder.Decision, Start)} refuses on
     *     the board as it stands, and as {@link WorkOrder#findings} refuses the findings
     */
    List<String> reworkedFromOutside(
            final String storyId,
            final String to,
            final WorkOrder.Decision decision,
            final Start start) {
        Ids.story(storyId);
        return asked(
                storyId,
                () -> waits(storyId, to, decision, start, false),
                waits ->
                        record.locked(
                                session -> {
                                    final Snapshot read = parts.saves.read(session);
                                    final String key = key(read, storyId, start);
                                    final Snapshot snapshot = settled(read, key);
                                    held(snapshot, storyId, start);
                                    RunGuards.refuseInFlight(snapshot, Set.of(), Set.of(storyId));
                                    final Board board =
                                            beforeOwed(
                                                    ordered(snapshot, storyId),
                                                    snapshot.runs().get(key));
                                    final Work work = rules.current();
                                    final StartAcceptance.Accepted accepted =
                                            acceptance.accepted(
                                                    board,
                                                    work,
                                                    storyId,
                                                    to,
                                                    decision,
                                                    start,
                                                    again(snapshot, key, start),
                                                    waits);
                                    if (accepted == null) {
                                        return Optional.empty();
                                    }
                                    final List<String> issues = ordered(accepted.order());
                                    WorkOrder.findings(
                                            board, work, to, issues, decision.findings());
                                    return Optional.of(
                                            WorkOrder.reworkedFromOutside(board, work, to, issues));
                                }));
    }

    /**
     * Judges a Start under the record's lock by what the tracker answered of its waits before the
     * lock was taken, so no save waits for the tracker; where the judgment offers an issue the
     * answer does not cover, the tracker is asked again and the Start judged anew.
     *
     * @param ask asks the tracker, the record free
     * @param judge judges under the record's lock; empty where the answer does not cover it
     */
    private static <T> T asked(
            final String story,
            final Supplier<StartAcceptance.Waits> ask,
            final Function<StartAcceptance.Waits, Optional<T>> judge) {
        for (int round = 0; round <= RETRIES; round++) {
            final Optional<T> judged = judge.apply(ask.get());
            if (judged.isPresent()) {
                return judged.get();
            }
        }
        throw WorkRefusal.runChanged(story, "The issues to start changed at every look at them.");
    }

    /**
     * Asks the tracker of the waits of the issues a Start would offer on the record and the board
     * as they stand, the record free.
     *
     * @param whole whether the Start is judged whole first, so one to be refused asks nothing
     */
    private StartAcceptance.Waits waits(
            final String story,
            final String to,
            final WorkOrder.Decision decision,
            final Start start,
            final boolean whole) {
        final Snapshot latest = record.latest();
        final String key = key(latest, story, start);
        final Snapshot snapshot = settled(latest, key);
        final Board read = ordered(snapshot, story);
        final Work work = rules.current();
        final Board board;
        try {
            board =
                    whole
                            ? startable(snapshot, read, story, key, to, decision, start)
                            : beforeOwed(read, snapshot.runs().get(key));
            return acceptance.ask(
                    board, work, story, to, decision, start, again(snapshot, key, start));
        } catch (final WorkRefusal | StoreException.Changed | StoreException.BasisIncomplete no) {
            // Refused under the lock, on the record as it then stands; only that refusal counts.
            return StartAcceptance.Waits.NONE;
        }
    }

    /**
     * The record as an order of the story takes it: where the plan of its run ended, what nothing
     * starts any more stands in no order's way. An offer whose Start was sent stays, since its task
     * may still run.
     */
    private Snapshot settled(final Snapshot snapshot, final String key) {
        final Run run = snapshot.runs().get(key);
        final @Nullable String plan = run == null ? null : run.plan();
        if (run == null
                || plan == null
                || run.pending() != null
                || !endedPlans.apply(Set.of(plan)).contains(plan)) {
            return snapshot;
        }
        final Draft draft = new Draft(run);
        for (final Offer offer : run.offers()) {
            final @Nullable Claim taken = offer.claim();
            if (offer.status().equals("OFFERED") && (taken == null || !taken.startSent())) {
                draft.set(RunSaves.withStatus(offer, "VOID"));
            }
        }
        draft.progress.replaceAll(
                (issue, progress) ->
                        progress.needsYou() && WorkRun.forKey(progress.reason())
                                ? progress.settled()
                                : progress);
        final Map<String, Run> runs = new LinkedHashMap<>(snapshot.runs());
        runs.put(key, draft.freeze());
        return snapshot.withRuns(snapshot.generation(), runs);
    }

    /** The board a run is ordered on: an issue of no story is ordered as a story of that issue. */
    private Board ordered(final Snapshot snapshot, final String story) {
        return NoStoryRuns.with(store.board(), story, snapshot.runs().values());
    }

    /** The recorded activity a Start is judged by, the issues it passes over worked again. */
    private static WorkProposal.RunningWork again(
            final Snapshot snapshot, final String key, final Start start) {
        final PassOver passOver = start.passOver();
        return StartAcceptance.running(
                snapshot,
                key,
                passOver == null ? Set.of() : StartAcceptance.raised(snapshot, key, passOver));
    }

    /**
     * Refuses a Start the record or the person's versions do not allow, before its work is judged.
     *
     * @param read the board as read
     * @return the board to judge it on: what the old run's offers took and this order gives back is
     *     judged as it stood before their takes
     */
    private static Board startable(
            final Snapshot snapshot,
            final Board read,
            final String storyId,
            final String key,
            final String to,
            final WorkOrder.Decision decision,
            final Start start) {
        final PassOver passOver = start.passOver();
        Edits.unchanged(
                read,
                decision.seen(),
                passOver == null ? Set.of(storyId) : Set.of(storyId, passOver.issue()));
        final Run earlier = snapshot.runs().get(key);
        final Board board = beforeOwed(read, earlier);
        StartAcceptance.standing(storyId, earlier, start);
        passedOver(storyId, earlier, passOver);
        unpushedLeft(board, storyId, to, earlier, passOver);
        allowed(
                board,
                snapshot,
                storyId,
                key,
                to,
                passOver != null && passOver.reason().equals("SAVE_REFUSED"),
                start.into() == null ? null : decision.issues());
        if (earlier != null && !earlier.stopped() && !earlier.halted() && followUpWaits(earlier)) {
            throw WorkRefusal.notAllowed(
                    WorkProposal.story(board, storyId).state(),
                    to,
                    "Work an earlier end offered waits to start.");
        }
        replaced(storyId, earlier, start.replaces());
        return board;
    }

    /**
     * The versions a Start's offer is judged on: of its story, its issues and the blockers of those
     * the board holds.
     */
    private static Map<String, String> versions(
            final Board board, final String story, final List<String> issues) {
        final Map<String, String> versions = new LinkedHashMap<>();
        board.story(story).ifPresent(s -> versions.put(story, s.version().value()));
        for (final String id : issues) {
            final Issue issue = board.issue(id).orElseThrow();
            versions.put(id, issue.version().value());
            for (final String blocker : issue.blockedBy()) {
                board.issue(blocker).ifPresent(i -> versions.put(blocker, i.version().value()));
            }
        }
        return versions;
    }

    /** The issues of an order's tasks, each once, in their order. */
    private static List<String> ordered(final WorkOrder order) {
        return order.tasks().stream().flatMap(task -> task.issues().stream()).distinct().toList();
    }

    /** Orders work naming no run, retaining completed readings and their allowances. */
    Order order(final String storyId, final String to, final WorkOrder.Decision decision) {
        return order(storyId, to, decision, Start.NONE);
    }

    /**
     * Replaces the story's run with a new one, retaining completed readings and their allowances.
     *
     * @param storyId the story
     * @param to the working state
     * @param decision the person's choices
     * @param start the run it replaces and the reason it passes over, as the person saw them
     * @return the offers the planner starts
     * @throws WorkRefusal {@code RunChanged} when the run or reason named is not the one standing,
     *     or when unstarted offers stand and the Start does not name their run
     */
    Order order(
            final String storyId,
            final String to,
            final WorkOrder.Decision decision,
            final Start start) {
        Ids.story(storyId);
        final PassOver passOver = start.passOver();
        if (passOver != null) {
            Ids.issue(passOver.issue());
            if (!WorkRun.PASSABLE.contains(passOver.reason())) {
                throw WorkRefusal.invalidSettings("A Start passes over no such reason.");
            }
        }
        if (record.latest().runs().values().stream()
                .anyMatch(run -> run.story().equals(storyId) && run.taken() != null)) {
            // What an earlier analysis still owes is settled before a new Start is judged.
            movedOnAccepted(run -> run.story().equals(storyId));
            moves.settle(run -> run.story().equals(storyId));
        }
        return asked(
                storyId,
                () -> waits(storyId, to, decision, start, true),
                waits -> ordered(storyId, to, decision, start, waits));
    }

    /**
     * Orders under the lock, because it replaces the run and writes its offers; a save in flight
     * and the person's versions are judged anew here, on the record as it stands.
     *
     * @return the offers, or empty where an issue to offer is not covered by the waits
     */
    private Optional<Order> ordered(
            final String storyId,
            final String to,
            final WorkOrder.Decision decision,
            final Start start,
            final StartAcceptance.Waits waits) {
        final List<AnalysisMoves.Begun> begun = new ArrayList<>();
        final Optional<Order> order;
        try {
            order = ordered(storyId, to, decision, start, waits, begun);
        } catch (final RuntimeException | Error failed) {
            begun.forEach(each -> moves.started(String.valueOf(each.run().analysis())));
            throw failed;
        }
        // The run stands; its issues are moved and its analysis is made holding no lock.
        begun.forEach(moves::begin);
        return order;
    }

    /**
     * Ends the analysis of a run that was stopped: its agents stop, it takes no more answers, and
     * its issues go back to where they came from. What is not done now is done by a later pass.
     *
     * @param stopped the run, or null for none
     * @return the run as it stands now
     */
    @Nullable Run ended(final @Nullable Run stopped) {
        if (stopped == null || stopped.analysis() == null) {
            return stopped;
        }
        moves.settle(run -> run.id().equals(stopped.id()));
        return Objects.requireNonNullElse(record.latest().runs().get(RunKeys.of(stopped)), stopped);
    }

    private Optional<Order> ordered(
            final String storyId,
            final String to,
            final WorkOrder.Decision decision,
            final Start start,
            final StartAcceptance.Waits waits,
            final List<AnalysisMoves.Begun> begun) {
        return record.locked(
                session -> {
                    final Snapshot stood = parts.saves.read(session);
                    final String key = key(stood, storyId, start);
                    final Snapshot snapshot = settled(stood, key);
                    held(snapshot, storyId, start);
                    RunGuards.refuseInFlight(snapshot, Set.of(), Set.of(storyId));
                    final Board read = ordered(snapshot, storyId);
                    final Work work = rules.current();
                    final Run earlier = snapshot.runs().get(key);
                    analyzing(read, snapshot, storyId, to);
                    final Board board =
                            startable(snapshot, read, storyId, key, to, decision, start);
                    final StartAcceptance.Accepted accepted =
                            acceptance.accepted(
                                    board,
                                    work,
                                    storyId,
                                    to,
                                    decision,
                                    start,
                                    again(snapshot, key, start),
                                    waits);
                    if (accepted == null) {
                        return Optional.empty();
                    }
                    final WorkOrder order = accepted.order();
                    final WorkProposal proposal = accepted.proposal();
                    final WorkRule rule =
                            WorkProposal.rule(
                                    board,
                                    work,
                                    WorkProposal.story(board, storyId),
                                    to,
                                    decision.issues());
                    // A rework from outside its reading works from the person's findings alone;
                    // findings judged on a board that has moved since are refused as that move.
                    final String findings =
                            WorkOrder.findingsStill(
                                    board, work, to, ordered(order), decision.findings());
                    final Run old = snapshot.runs().get(key);
                    final @Nullable String plan = record.planFor(old, start.into());
                    final @Nullable String conversation = PlanChat.of(plan, null);
                    final int rounds =
                            decision.readingRounds() == null
                                    ? 2
                                    : decision.readingRounds().intValue();
                    // The person's limits, those of the issues held back by a wait among them.
                    final List<WorkOrder.Limit> limits = decision.issueReadingRounds();
                    final List<WorkProposal.IssueRounds> overrides =
                            limits == null
                                    ? List.of()
                                    : limits.stream()
                                            .map(
                                                    l ->
                                                            new WorkProposal.IssueRounds(
                                                                    l.issue(),
                                                                    l.rounds().intValue()))
                                            .toList();
                    final Map<String, NextStep.Progress> progress =
                            new LinkedHashMap<>(old == null ? Map.of() : old.issues());
                    if (!StoryAnalyses.asks(rule) && decision.analysis() != null) {
                        throw WorkRefusal.invalidSettings(
                                "The work rule of " + to + " asks for no analysis to choose for.");
                    }
                    if (StoryAnalyses.asks(rule)) {
                        // The story's analysis or estimate runs in the analysis module, which
                        // has its own keys; the run makes no offer and waits for its acceptance.
                        final List<String> issues = ordered(order);
                        if (issues.isEmpty()) {
                            throw WorkRefusal.notAllowed(
                                    WorkProposal.story(board, storyId).state(),
                                    to,
                                    "No issue of the story can be analyzed now.");
                        }
                        final List<Offer> owed = owing(old, read, List.of(), Set.of());
                        for (final String id : issues) {
                            progress.put(
                                    id,
                                    new NextStep.Progress(
                                            ReadingCycle.Rounds.start(rounds),
                                            List.of(),
                                            false,
                                            "NONE",
                                            ""));
                        }
                        final String analysis;
                        try {
                            analysis = analyses.get().checked(storyId, issues, decision.analysis());
                        } catch (final StoryAnalyses.NotOffered chosen) {
                            throw WorkRefusal.notAllowed(
                                    WorkProposal.story(board, storyId).state(),
                                    to,
                                    String.valueOf(chosen.getMessage()));
                        }
                        final Run run =
                                new Run(
                                        UUID.randomUUID().toString(),
                                        plan,
                                        storyId,
                                        to,
                                        decision.mode(),
                                        decision.comment() == null ? "" : decision.comment(),
                                        proposal.coordinator(),
                                        rounds,
                                        overrides,
                                        order.repositories(),
                                        clock.instant().toString(),
                                        owed,
                                        progress,
                                        false,
                                        false,
                                        null,
                                        carriedPlaces(old, owed, Set.of()),
                                        List.of(),
                                        accepted.heldBack(),
                                        Map.of(),
                                        List.of(),
                                        decision.issues() != null && decision.issues().size() == 1
                                                ? decision.issues().getFirst()
                                                : null,
                                        null,
                                        analysis,
                                        AnalysisMoves.before(read, issues),
                                        null);
                        final Snapshot next =
                                withoutEnded(
                                        RunSaves.replace(snapshot, old, run),
                                        storyId,
                                        RunKeys.of(run),
                                        endedPlans.apply(plansOf(snapshot, storyId)));
                        session.preflight(next);
                        begun.add(
                                new AnalysisMoves.Begun(
                                        run,
                                        old,
                                        read,
                                        issues,
                                        decision.analysis(),
                                        rule.result() == WorkRule.Result.ESTIMATE));
                        moves.starts(analysis);
                        session.write(next);
                        return Optional.of(
                                new Order(board.revision().value(), List.of(), analysis));
                    }
                    final List<Offer> offers = new ArrayList<>();
                    if (rule.blocked() != null) {
                        for (final WorkOrder.Task task : order.tasks()) {
                            for (final String id : task.issues()) {
                                final int allowance =
                                        overrides.stream()
                                                .filter(l -> l.issue().equals(id))
                                                .mapToInt(WorkProposal.IssueRounds::rounds)
                                                .findFirst()
                                                .orElse(rounds);
                                final NextStep.Progress previous = progress.get(id);
                                progress.put(
                                        id,
                                        previous == null
                                                ? NextStep.Progress.start(allowance)
                                                : new NextStep.Progress(
                                                        new ReadingCycle.Rounds(
                                                                previous.rounds().rounds(),
                                                                previous.rounds().roundsMost(),
                                                                false),
                                                        previous.findings(),
                                                        false,
                                                        "NONE",
                                                        previous.answer()));
                                carriedBuild(old, id)
                                        .filter(carried -> !offers.contains(carried))
                                        .ifPresent(offers::add);
                                offers.add(
                                        this.parts.saves.offer(
                                                handReader(
                                                        board,
                                                        storyId,
                                                        to,
                                                        rule,
                                                        old,
                                                        id,
                                                        new NextStep.Settings(
                                                                task.mode(),
                                                                task.agent(),
                                                                task.model()),
                                                        task.effort(),
                                                        decision.comment() == null
                                                                ? ""
                                                                : decision.comment(),
                                                        conversation),
                                                storyId,
                                                plan));
                            }
                        }
                    }
                    for (final WorkOrder.Task task :
                            rule.blocked() == null ? order.tasks() : List.<WorkOrder.Task>of()) {
                        final List<String> all = WorkOrder.owned(board, task);
                        if (all.isEmpty() && !task.issues().isEmpty()) {
                            continue;
                        }
                        final List<List<String>> parts =
                                rule.role().pushesWork()
                                        ? BuildStarts.apart(snapshot, task.repository(), all)
                                        : List.of(all);
                        for (final List<String> owned : parts) {
                            for (final String id : owned) {
                                final int allowance =
                                        overrides.stream()
                                                .filter(l -> l.issue().equals(id))
                                                .mapToInt(WorkProposal.IssueRounds::rounds)
                                                .findFirst()
                                                .orElse(rounds);
                                final NextStep.Progress previous = progress.get(id);
                                progress.put(
                                        id,
                                        previous == null
                                                ? NextStep.Progress.start(allowance)
                                                : new NextStep.Progress(
                                                        new ReadingCycle.Rounds(
                                                                previous.rounds().rounds(),
                                                                previous.rounds().roundsMost(),
                                                                false),
                                                        previous.findings(),
                                                        false,
                                                        "NONE",
                                                        previous.answer()));
                            }
                            final String prompt =
                                    WorkOrder.prompt(
                                                    rule,
                                                    board.story(storyId).orElseThrow(),
                                                    owned,
                                                    WorkOrder.issueText(
                                                                    board,
                                                                    board.story(storyId)
                                                                            .orElseThrow(),
                                                                    to,
                                                                    rule,
                                                                    owned)
                                                            + SharedTask.told(
                                                                    owned, accepted.after()),
                                                    "",
                                                    NextStep.fence(
                                                            decision.comment() == null
                                                                    ? ""
                                                                    : decision.comment()),
                                                    PlanChat.of(plan, task.place()))
                                            + (findings == null
                                                    ? ""
                                                    : NextStep.WORDS + NextStep.fence(findings));
                            if (prompt.getBytes(StandardCharsets.UTF_8).length
                                    > WorkEnds.MOST_ANSWER) {
                                throw WorkRefusal.notAllowed(
                                        board.story(storyId).orElseThrow().state(),
                                        to,
                                        "A task prompt exceeds 65536 UTF-8 bytes.");
                            }
                            final WorkOrder.Task scoped =
                                    StageOrder.staged(
                                            board,
                                            rule,
                                            to,
                                            new WorkOrder.Task(
                                                            task.repository(),
                                                            owned,
                                                            task.role(),
                                                            task.agent(),
                                                            task.model(),
                                                            task.effort(),
                                                            task.mode(),
                                                            prompt,
                                                            task.readLanded(),
                                                            task.basis(),
                                                            task.used())
                                                    .standing(
                                                            task.lead()
                                                                    && owned == parts.getFirst(),
                                                            task.again(),
                                                            task.place()));
                            offers.add(
                                    this.parts.saves.offer(
                                            new NextStep.Planned(scoped, to, rule, task.basis()),
                                            storyId,
                                            plan));
                        }
                    }
                    final List<String> covered =
                            offers.stream().flatMap(o -> o.binding().issues().stream()).toList();
                    if (order.tasks().stream()
                            .flatMap(t -> t.issues().stream())
                            .anyMatch(id -> !covered.contains(id))) {
                        throw WorkRefusal.notAllowed(
                                board.story(storyId).orElseThrow().state(),
                                to,
                                "Every issue needs a participant in its own repository.");
                    }
                    // An issue its author builds afresh, at no place, as from Backlog after a hand
                    // move, keeps no place of the old run; a stop that place made cannot stand,
                    // since a Start is refused while one does and none can be passed over.
                    final Set<String> fresh = new HashSet<>();
                    // A build carried void from the old run for its readers is no new build.
                    final Set<String> earlierOffers = new HashSet<>();
                    if (old != null) {
                        old.offers().forEach(o -> earlierOffers.add(o.id()));
                    }
                    offers.stream()
                            .filter(
                                    o ->
                                            ReportIntake.author(o)
                                                    && o.arguments().place() == null
                                                    && !earlierOffers.contains(o.id()))
                            .forEach(o -> fresh.addAll(o.binding().issues()));
                    offers.replaceAll(
                            o ->
                                    earlierOffers.contains(o.id())
                                            ? o
                                            : o.judgedOn(
                                                    versions(read, storyId, o.binding().issues())));
                    offers.addAll(0, owing(old, read, offers, fresh));
                    final Map<String, IssuePlace> places = carriedPlaces(old, offers, fresh);
                    final List<String> heldBack =
                            decision.issues() == null || start.into() != null
                                    ? accepted.heldBack()
                                    : stillHeld(earlier, to, decision.issues());
                    final Map<String, List<String>> waitedFor =
                            waitedFor(board, old, plan, heldBack, accepted.after().keySet());
                    final Run run =
                            new Run(
                                    UUID.randomUUID().toString(),
                                    plan,
                                    storyId,
                                    to,
                                    decision.mode(),
                                    decision.comment() == null ? "" : decision.comment(),
                                    proposal.coordinator(),
                                    rounds,
                                    overrides,
                                    // As accepted: the person's choices, the rule's reasons.
                                    order.repositories(),
                                    clock.instant().toString(),
                                    offers,
                                    progress,
                                    false,
                                    false,
                                    null,
                                    places,
                                    List.of(),
                                    heldBack,
                                    waitedFor,
                                    Blockers.seenDone(
                                            board,
                                            waitedFor,
                                            old == null
                                                            || !java.util.Objects.equals(
                                                                    plan, old.plan())
                                                    ? List.of()
                                                    : old.seenDone()),
                                    decision.issues() != null && decision.issues().size() == 1
                                            ? decision.issues().getFirst()
                                            : null,
                                    // A new run draws from a stock of its own, released anew.
                                    null);
                    final Snapshot next =
                            withoutEnded(
                                    RunSaves.replace(snapshot, old, run)
                                            .withBuilds(
                                                    BuildStarts.leftBehind(
                                                            snapshot, old, List.copyOf(fresh))),
                                    storyId,
                                    RunKeys.of(run),
                                    endedPlans.apply(plansOf(snapshot, storyId)));
                    session.preflight(next);
                    session.write(next);
                    if (accepted.waiting() != null) {
                        told.accept(
                                "Story "
                                        + storyId
                                        + " started without the issues that wait: "
                                        + accepted.waiting());
                    }
                    return Optional.of(
                            new Order(
                                    board.revision().value(),
                                    RunSaves.offered(
                                            run,
                                            offers.stream()
                                                    .filter(o -> o.status().equals("OFFERED"))
                                                    .map(Offer::id)
                                                    .toList())));
                });
    }

    /**
     * Whether an offer an end or a person's choice made, a reader or a rework, still waits for the
     * planner to start: one offered beside work that already ran, or one an end lists. An order no
     * task of which ran yet, beside a build it carries for its readers, may still be replaced.
     */
    private static boolean followUpWaits(final Run run) {
        final Set<String> following =
                run.offers().stream()
                        .flatMap(o -> o.following().stream())
                        .collect(java.util.stream.Collectors.toSet());
        final boolean ran =
                run.offers().stream()
                        .anyMatch(o -> !o.status().equals("OFFERED") && !o.status().equals("VOID"));
        return run.offers().stream()
                .anyMatch(
                        o ->
                                o.status().equals("OFFERED")
                                        && (ran
                                                || following.contains(o.id())
                                                || run.placeOffers().contains(o.id())));
    }

    /**
     * The board as it stood before the takes of the old run's offers that a new run's order makes
     * owe them back: an offer not started whose Start was never sent, or one that owes already.
     */
    private static Board beforeOwed(final Board board, final @Nullable Run old) {
        Board before = board;
        if (old != null) {
            for (final Offer offer : old.offers()) {
                final Claim taken = Draft.unstartedEnd(offer);
                if ((offer.status().equals("OFFERED") || offer.status().equals("VOID"))
                        && taken != null
                        && taken.owedBack()) {
                    before = GiveBacks.beforeTake(before, offer);
                }
            }
        }
        return before;
    }

    /**
     * The offers of the old run that owe back what they took on the board, carried void into the
     * run that replaces it in their old order, so the give-back still finds them: an offer not
     * started ends with the old run and owes its take back as any such end does. The takes that
     * {@link #standing} finds are carried with them.
     */
    private static List<Offer> owing(
            final @Nullable Run old,
            final Board board,
            final List<Offer> offers,
            final Set<String> fresh) {
        final List<Offer> owing = new ArrayList<>();
        if (old == null) {
            return owing;
        }
        final Map<String, Offer> standing = standing(old, board, offers, fresh);
        for (final Offer before : old.offers()) {
            if (offers.stream().anyMatch(o -> o.id().equals(before.id()))) {
                continue;
            }
            final Offer ended =
                    before.status().equals("OFFERED")
                            ? RunSaves.withStatus(before, "VOID")
                            : before;
            final Claim taken = ended.claim();
            if (taken != null && taken.owedBack()) {
                owing.add(ended);
            } else if (standing.get(before.id()) instanceof Offer kept) {
                owing.add(kept);
            }
        }
        return owing;
    }

    /**
     * The old run's takes that still hold an issue the new run works, by offer, void and with those
     * issues alone: such an issue stands in its working state by that take, and without it the new
     * run's start would find it as another planner's. An issue moved since its take is not among
     * them, nor one whose take kept no mark though the store tells when it moved. An author run a
     * kept place names is carried with its place instead.
     */
    private static Map<String, Offer> standing(
            final Run old, final Board board, final List<Offer> offers, final Set<String> fresh) {
        final Set<String> placed = new HashSet<>();
        old.places()
                .forEach(
                        (issue, place) -> {
                            if (!fresh.contains(issue)) {
                                placed.addAll(place.authorRuns());
                            }
                        });
        final Set<String> open = new HashSet<>();
        offers.forEach(o -> open.addAll(o.binding().issues()));
        final Map<String, Offer> standing = new HashMap<>();
        // The latest take of an issue is the one that holds it.
        for (final Offer before : old.offers().reversed()) {
            final Claim taken = before.claim();
            if (taken == null
                    || taken.owedBack()
                    || !taken.startSent()
                    || placed.contains(before.id())) {
                continue;
            }
            final Map<String, String> from = new LinkedHashMap<>(taken.from());
            from.keySet()
                    .removeIf(
                            id ->
                                    !open.contains(id)
                                            || board.issue(id)
                                                    .filter(
                                                            issue ->
                                                                    issue.state()
                                                                                    .equals(
                                                                                            before.binding()
                                                                                                    .state())
                                                                            && Objects.equals(
                                                                                    taken.marks()
                                                                                            .get(
                                                                                                    id),
                                                                                    Takes.mark(
                                                                                            issue)))
                                                    .isEmpty());
            if (!from.isEmpty()) {
                open.removeAll(from.keySet());
                final Map<String, String> marks = new LinkedHashMap<>(taken.marks());
                marks.keySet().retainAll(from.keySet());
                standing.put(
                        before.id(),
                        RunSaves.withStatus(before, "VOID")
                                .withClaim(new Claim(from, true, false, marks)));
            }
        }
        return standing;
    }

    /**
     * An offer of an earlier run carried void for its place or its build: its run moved its issues
     * on itself, so its take holds them by their state alone.
     */
    private static Offer carried(final Offer offer) {
        final Offer ended =
                offer.status().equals("VOID") ? offer : RunSaves.withStatus(offer, "VOID");
        final Claim taken = ended.claim();
        return taken == null || offer.task() == null
                ? ended
                : ended.withClaim(taken.marked(Map.of()));
    }

    /**
     * The places the old run kept, carried into the run that replaces it with the author runs they
     * name, put void before the new run's offers in their old order where it does not hold them
     * yet, so the issue's work is still found where it waits, the new run's own builds stay the
     * last ones found, and no report can bind to those runs again. An issue its author builds
     * afresh keeps no place, since its work no longer waits there.
     */
    private static Map<String, IssuePlace> carriedPlaces(
            final @Nullable Run old, final List<Offer> offers, final Set<String> fresh) {
        if (old == null) {
            return Map.of();
        }
        final Map<String, IssuePlace> kept = new LinkedHashMap<>(old.places());
        kept.keySet().removeAll(fresh);
        final Set<String> named = new HashSet<>();
        kept.values().forEach(place -> named.addAll(place.authorRuns()));
        final List<Offer> carried = new ArrayList<>();
        for (final Offer run : old.offers()) {
            if (named.remove(run.id()) && offers.stream().noneMatch(o -> o.id().equals(run.id()))) {
                carried.add(carried(run));
            }
        }
        // The record's check holds every author run a place names to an offer of its run.
        if (!named.isEmpty()) {
            throw new IllegalStateException("A kept place names an author run its run lacks.");
        }
        offers.addAll(0, carried);
        return kept;
    }

    /**
     * The build a hand reading reads, kept void in the run that replaces the old one, so a later
     * round or rework of that reading still finds it and no report can bind to it again.
     */
    private static java.util.Optional<Offer> carriedBuild(
            final @Nullable Run run, final String issueId) {
        return run == null
                ? java.util.Optional.empty()
                : run.offers().stream()
                        .filter(
                                o ->
                                        !o.binding().reading()
                                                && o.binding().issues().contains(issueId)
                                                && o.task() != null)
                        .reduce((left, right) -> right)
                        .map(StartOrders::carried);
    }

    /**
     * A reader a person starts for an issue standing where the reading rule takes from, reading the
     * issue's last build in the story's run where it landed; refused when none is known, since a
     * reader of nothing passes whatever stands.
     */
    private static NextStep.Planned handReader(
            final Board board,
            final String storyId,
            final String to,
            final WorkRule rule,
            final @Nullable Run run,
            final String issueId,
            final NextStep.Settings settings,
            final @Nullable String effort,
            final String comment,
            final @Nullable String conversation) {
        final NextStep.Build built =
                run == null ? new NextStep.Build("", List.of()) : RunSaves.lastBuild(run, issueId);
        final Issue issue = board.issue(issueId).orElseThrow();
        if (rule.role().readsAnothersWork()) {
            // A reviewer runs only where the work waits, offered by the read of that place.
            throw WorkRefusal.notAllowed(
                    issue.state(), to, "The rule " + to + " reviews where the work waits.");
        }
        if (built.task().isEmpty() || built.landed().isEmpty()) {
            throw WorkRefusal.notAllowed(
                    issue.state(), to, "No landed build of " + issueId + " is known to read.");
        }
        return NextStep.task(
                board,
                storyId,
                issue,
                to,
                rule,
                settings,
                comment,
                "",
                built,
                new NextStep.Chosen(effort),
                conversation,
                // A Start the person presses keeps the rule's first mode, also in a plan.
                false);
    }

    private static void allowed(
            final Board board,
            final Snapshot snapshot,
            final String id,
            final String key,
            final String to,
            final boolean passHalted,
            final @Nullable List<String> named) {
        final Story story = WorkProposal.story(board, id);
        final Run run = snapshot.runs().get(key);
        if (run != null
                && !run.stopped()
                && (run.halted() && !passHalted
                        || run.issues().entrySet().stream()
                                .anyMatch(
                                        p ->
                                                ReportedTasks.readingStopped(p.getValue())
                                                        && !RunGuards.manual(board, p.getKey())))) {
            throw WorkRefusal.notAllowed(
                    story.state(), to, "The run needs attention before more work.");
        }
        // A release names its issues: work outside this planner on the story's other issues,
        // or on what they wait for, holds none of them.
        final Set<String> judged = named == null ? Set.copyOf(story.issues()) : Set.copyOf(named);
        if (run == null
                && (named == null
                                && board.workflow().working().contains(story.state())
                                && !heldByAnother(board, snapshot, story, key)
                        || board.issues().stream()
                                .anyMatch(
                                        i ->
                                                i.worker() != Worker.MANUAL
                                                        && !RunGuards.beganElsewhere(
                                                                snapshot, key, i.id())
                                                        && (judged.contains(i.id())
                                                                || i.parent() != null
                                                                        && judged.contains(
                                                                                i.parent()))
                                                        && board.workflow()
                                                                .working()
                                                                .contains(i.state())))) {
            throw WorkRefusal.notAllowed(
                    story.state(),
                    to,
                    "An issue in a working state is worked outside this planner.");
        }
    }

    /**
     * Whether the story stands in its state because an issue a person works, or one the run of
     * another story began, stands there; a state a person set on the story stands over its issues,
     * so nothing holds it.
     */
    private static boolean heldByAnother(
            final Board board, final Snapshot snapshot, final Story story, final String key) {
        return board.issues().stream()
                .anyMatch(
                        i ->
                                (i.worker() == Worker.MANUAL
                                                || RunGuards.beganElsewhere(snapshot, key, i.id()))
                                        && i.state().equals(story.state())
                                        && (story.issues().contains(i.id())
                                                || i.parent() != null
                                                        && story.issues().contains(i.parent())));
    }

    /**
     * The key of the run an order of the story makes, and replaces where one stands: for a release,
     * the story's run in the plan released; else the run the Start names; else the story's one run;
     * else its run of no plan.
     */
    static String key(final Snapshot snapshot, final String story, final Start start) {
        final @Nullable String into = start.into();
        if (into != null) {
            return RunKeys.key(story, into);
        }
        final PassOver passOver = start.passOver();
        final @Nullable String named = passOver != null ? passOver.run() : start.replaces();
        final List<Run> runs = RunKeys.ofStory(snapshot, story);
        if (named != null) {
            for (final Run run : runs) {
                if (run.id().equals(named)) {
                    return RunKeys.of(run);
                }
            }
        }
        // A Start that names no run takes over the story's one run, which is of no plan or of an
        // ended plan: a running plan's run refuses it before.
        return runs.size() == 1 ? RunKeys.of(runs.getFirst()) : story;
    }

    /**
     * Refuses an order of a story a running plan holds, by its scope or its run, other than the
     * plan a release orders into: that plan holds the story until it ends, and a Start of no plan
     * neither replaces nor joins its run. A Start that names that plan's run itself, to replace it
     * or pass over its reason, is a Start in the plan and goes on in that run.
     */
    private void held(final Snapshot snapshot, final String story, final Start start) {
        final @Nullable String holder = holds.apply(snapshot).get(story);
        if (holder == null || holder.equals(start.into())) {
            return;
        }
        final PassOver passOver = start.passOver();
        final @Nullable String named = passOver != null ? passOver.run() : start.replaces();
        if (start.into() == null && named != null) {
            for (final Run run : RunKeys.ofStory(snapshot, story)) {
                if (run.id().equals(named) && holder.equals(run.plan())) {
                    return;
                }
            }
        }
        throw WorkRefusal.planRunning(story, holder);
    }

    /**
     * The record without the story's runs of ended plans that owe nothing: no save in flight, no
     * offer offered or at work, no take of the board's issues not yet sent or owed back, no place
     * kept and no person asked. A run that still owes stays until a later order of the story finds
     * it without; no history of old runs is kept.
     *
     * @param snapshot the record
     * @param story the story, or the issue of no story
     * @param kept the key of the run just ordered, which stays
     * @param ended the ids of the plans known to have ended
     * @return the record
     */
    static Snapshot withoutEnded(
            final Snapshot snapshot,
            final String story,
            final String kept,
            final Set<String> ended) {
        final Map<String, Run> runs = new LinkedHashMap<>(snapshot.runs());
        for (final Run run : RunKeys.ofStory(snapshot, story)) {
            final @Nullable String plan = run.plan();
            if (plan != null
                    && ended.contains(plan)
                    && !RunKeys.of(run).equals(kept)
                    && owesNothing(run)) {
                runs.remove(RunKeys.of(run));
            }
        }
        return runs.size() == snapshot.runs().size()
                ? snapshot
                : snapshot.withRuns(snapshot.generation(), runs);
    }

    /** Whether a run of an ended plan owes nothing the record must keep it for. */
    private static boolean owesNothing(final Run run) {
        return run.pending() == null
                && RunSaves.atWork(run).isEmpty()
                && run.taken() == null
                && run.places().isEmpty()
                && run.placeOffers().isEmpty()
                && run.issues().values().stream().noneMatch(NextStep.Progress::needsYou)
                && run.offers().stream()
                        .noneMatch(
                                o -> {
                                    final @Nullable Claim claim = o.claim();
                                    return o.status().equals("OFFERED")
                                            || claim != null
                                                    && (claim.owedBack() || !claim.startSent());
                                });
    }

    /** The plans of the story's runs. */
    private static Set<String> plansOf(final Snapshot snapshot, final String story) {
        final Set<String> plans = new HashSet<>();
        for (final Run run : RunKeys.ofStory(snapshot, story)) {
            final @Nullable String plan = run.plan();
            if (plan != null) {
                plans.add(plan);
            }
        }
        return plans;
    }

    /** Refuses a Start replacing the run's unstarted offers without naming that run. */
    private static void replaced(
            final String story, final @Nullable Run run, final @Nullable String replaces) {
        if (replaces == null
                && run != null
                && !run.stopped()
                && !run.halted()
                && run.offers().stream().anyMatch(o -> o.status().equals("OFFERED"))) {
            throw WorkRefusal.runChanged(
                    story, "The run holds offers not started yet, which a Start must name.");
        }
    }

    /**
     * Refuses a Start that does not pass over the reason the run raised, or a pass-over that does
     * not name that issue's reason or would pass over another reason of the run.
     */
    private static void passedOver(
            final String story, final @Nullable Run run, final @Nullable PassOver passOver) {
        if (run == null) {
            return;
        }
        if (passOver == null) {
            // A stopped run's STOPPED reasons count: only a pass-over answers them.
            if (run.issues().values().stream().anyMatch(NextStep.Progress::needsYou)) {
                throw WorkRefusal.runChanged(story, "The run needs attention a Start must name.");
            }
            return;
        }
        final NextStep.Progress progress = run.issues().get(passOver.issue());
        if (progress == null
                || !progress.needsYou()
                || !progress.reason().equals(passOver.reason())) {
            throw WorkRefusal.runChanged(story, "The reason passed over changed.");
        }
        // A stop or a refused save raises every issue of the run with the same reason at once.
        if (run.issues().entrySet().stream()
                .anyMatch(
                        e ->
                                !e.getKey().equals(passOver.issue())
                                        && e.getValue().needsYou()
                                        && !e.getValue().reason().equals(passOver.reason()))) {
            throw WorkRefusal.runChanged(story, "Another issue of the run needs attention.");
        }
    }

    /**
     * Refuses a Start passing over any reason while an ended task of the run reports commits
     * unpushed for an issue the run raised, which only that task can push, so no new builder starts
     * beside work that would be lost; a stop that renamed a failure does not hide them.
     */
    private static void unpushedLeft(
            final Board board,
            final String story,
            final String to,
            final @Nullable Run run,
            final @Nullable PassOver passOver) {
        if (run == null || passOver == null) {
            return;
        }
        for (final Map.Entry<String, NextStep.Progress> raised : run.issues().entrySet()) {
            if (!raised.getValue().needsYou()) {
                continue;
            }
            Offer last = null;
            for (final Offer offer : run.offers()) {
                if (offer.ended() != null && offer.binding().issues().contains(raised.getKey())) {
                    last = offer;
                }
            }
            final Ended ended = last == null ? null : last.ended();
            // A reader delivers only its answer; what it checked out to read is no work to lose.
            if (last != null
                    && ended != null
                    && ended.unpushed() > 0
                    && !last.binding().reading()) {
                throw WorkRefusal.notAllowed(
                        WorkProposal.story(board, story).state(),
                        to,
                        "An ended task left commits unpushed, which only it can push.");
            }
        }
    }

    /**
     * What each issue of a plan's run waited for: what the run it replaces in the same plan knew,
     * and the blockers of the issues it holds back now and of those that come after a blocker in
     * their task. A run of no plan keeps none, as a blocker's link goes with the blocker's building
     * there.
     */
    private static Map<String, List<String>> waitedFor(
            final Board board,
            final @Nullable Run old,
            final @Nullable String plan,
            final List<String> heldBack,
            final Set<String> following) {
        if (plan == null) {
            return Map.of();
        }
        final Map<String, List<String>> waited =
                new LinkedHashMap<>(
                        old == null || !plan.equals(old.plan()) ? Map.of() : old.waitedFor());
        heldBack.forEach(id -> Blockers.remember(board, waited, id));
        following.forEach(id -> Blockers.remember(board, waited, id));
        return waited;
    }

    /**
     * What a Start naming issues keeps held back of the run it replaces: into the same working
     * state, the issues it held back that the Start does not name; it holds back nothing new.
     */
    private static List<String> stillHeld(
            final @Nullable Run earlier, final String to, final List<String> named) {
        if (earlier == null || !earlier.to().equals(to)) {
            return List.of();
        }
        return earlier.heldBack().stream().filter(id -> !named.contains(id)).toList();
    }
}
