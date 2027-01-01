package org.fuin.porelo.planner.app;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.fuin.porelo.contracts.planner.AnalysisNeed;
import org.fuin.porelo.contracts.planner.HeldGroup;
import org.fuin.porelo.contracts.planner.PlanBoundReached;
import org.fuin.porelo.contracts.planner.PlanHeldReason;
import org.fuin.porelo.contracts.planner.PlanOverBound;
import org.fuin.porelo.contracts.planner.PlanStock;
import org.fuin.porelo.contracts.planner.PlanningStartTask;
import org.fuin.porelo.contracts.planner.ProjectWorkNeed;
import org.fuin.porelo.contracts.planner.ProjectWorkReply;
import org.fuin.porelo.contracts.planner.ProjectWorkRun;
import org.fuin.porelo.contracts.planner.ProjectWorkTask;
import org.fuin.porelo.contracts.planner.ReleaseRepository;
import org.fuin.porelo.planner.analysis.AnalysisStanding;
import org.fuin.porelo.planner.analysis.Open;
import org.fuin.porelo.planner.core.TaskProtection;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.plan.PlanHeld;
import org.fuin.porelo.planner.core.plan.PlanUsage;
import org.fuin.porelo.planner.core.porelo.KeyStocks;
import org.fuin.porelo.planner.core.porelo.PlacedOffers;
import org.fuin.porelo.planner.core.porelo.ReleaseNeed;
import org.fuin.porelo.planner.core.porelo.ReleaseRepositories;
import org.fuin.porelo.planner.core.porelo.RepositoryKeys;
import org.fuin.porelo.planner.core.porelo.StartRule;
import org.fuin.porelo.planner.core.porelo.StockPurposes;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.IssueBuild;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.jspecify.annotations.Nullable;

/**
 * Builds the answer of a project's running work from the runs the record holds, so the window and
 * an agent read every run, its tasks, what asks the person and the keys still wanted in one read.
 */
final class ProjectWorks {

    private ProjectWorks() {}

    /**
     * Answers the project's running work.
     *
     * @param board the board as it stands, or null for an answer from the work record alone, which
     *     counts an issue a person took over by hand since its run asked, and starts no task
     * @param work the project's work rules, which say what waits for a start
     * @param snapshot the project's runs
     * @param held the held items Porelo's records gave, by task
     * @param endedPlans the ids of the plans known to have ended, of which nothing starts any more
     * @param stocks the key stocks the person certified ahead
     * @param project the project's name
     * @param placed what the running plan decided at its last pass, or null for none
     * @param facts the work of every story and issue, or null when it was read against no board
     * @param plan the running plan's id, or null for none
     * @param installation this computer's installation, or null where the caller answers none
     * @return the answer: each run with its tasks, keys and groups held back, the items that ask
     *     the person, and why the plan starts nothing
     */
    static ProjectWorkReply of(
            final @Nullable Board board,
            final Work work,
            final Snapshot snapshot,
            final TaskHelds.Counts held,
            final Set<String> endedPlans,
            final KeyStocks stocks,
            final String project,
            final PlacedOffers.@Nullable Decision placed,
            final @Nullable WorkFacts facts,
            final @Nullable String plan,
            final org.fuin.porelo.contracts.planner.@Nullable Installation installation) {
        return of(
                board,
                work,
                snapshot,
                held,
                endedPlans,
                stocks,
                project,
                placed,
                facts,
                plan,
                installation,
                Map.of());
    }

    /**
     * Answers the project's running work.
     *
     * @param board the board as it stands, or null for an answer from the work record alone, which
     *     counts an issue a person took over by hand since its run asked, and starts no task
     * @param work the project's work rules, which say what waits for a start
     * @param snapshot the project's runs
     * @param held the held items Porelo's records gave, by task
     * @param endedPlans the ids of the plans known to have ended, of which nothing starts any more
     * @param stocks the key stocks the person certified ahead
     * @param project the project's name
     * @param placed what the running plan decided at its last pass, or null for none
     * @param facts the work of every story and issue, or null when it was read against no board
     * @param plan the running plan's id, or null for none
     * @param installation this computer's installation, or null where the caller answers none
     * @param deputies the keys the deputy of each running plan still draws, by the plan's id
     * @return the answer: each run with its tasks, keys and groups held back, the items that ask
     *     the person, and why the plan starts nothing
     */
    static ProjectWorkReply of(
            final @Nullable Board board,
            final Work work,
            final Snapshot snapshot,
            final TaskHelds.Counts held,
            final Set<String> endedPlans,
            final KeyStocks stocks,
            final String project,
            final PlacedOffers.@Nullable Decision placed,
            final @Nullable WorkFacts facts,
            final @Nullable String plan,
            final org.fuin.porelo.contracts.planner.@Nullable Installation installation,
            final Map<String, ReleaseRepositories> deputies) {
        final @Nullable RepositoryKeys named = board == null ? null : RepositoryKeys.of(board);
        final List<ProjectWorkRun> runs = new ArrayList<>();
        final List<ProjectWorkNeed> needs = new ArrayList<>();
        // The keys each running plan still wants, summed over its runs, and what its release names.
        final Map<String, Integer> planned = new TreeMap<>();
        final Map<String, ReleaseRepositories> released = new TreeMap<>();
        // The running plans of which an issue waits for a key: one item each, for the whole plan.
        final Set<String> plansAsking = new java.util.HashSet<>();
        snapshot.runs().entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(Map.Entry::getValue)
                .forEach(
                        run -> {
                            final boolean over = over(run, endedPlans);
                            final List<ProjectWorkNeed> asking = needs(board, run, over);
                            final @Nullable String ofPlan = over ? null : run.plan();
                            if (ofPlan != null && asking.stream().anyMatch(ProjectWorks::forKey)) {
                                plansAsking.add(ofPlan);
                            }
                            needs.addAll(
                                    ofPlan == null
                                            ? asking
                                            : asking.stream()
                                                    .filter(need -> !forKey(need))
                                                    .toList());
                            final List<ProjectWorkTask> tasks = tasks(board, run, asking, held);
                            final int wanted = over ? 0 : wanting(run, board, work);
                            final @Nullable String shared = over ? null : run.plan();
                            // Without a board what the release names is not known yet.
                            final ReleaseRepositories release =
                                    board == null || over
                                            ? ReleaseRepositories.UNKNOWN
                                            : ReleaseRepositories.of(run, board, work);
                            if (shared != null) {
                                planned.merge(shared, wanted, Integer::sum);
                                released.merge(shared, release, ReleaseRepositories::plus);
                            }
                            final List<HeldGroup> waiting =
                                    heldGroups(
                                            run,
                                            placed,
                                            snapshot.builds(),
                                            named == null ? RepositoryKeys.NONE : named);
                            // A run that waits for keys or for its placement is listed though none
                            // of its tasks started, and so is one whose analysis is open.
                            if (!tasks.isEmpty()
                                    || !asking.isEmpty()
                                    || wanted > 0
                                    || run.taken() != null
                                    || !waiting.isEmpty()) {
                                // The run's own stock, read once for its count and its releases.
                                final KeyStocks.@Nullable StockLeft stock =
                                        run.plan() == null && !run.stopped() && !run.halted()
                                                ? stocks.left(project, StockPurposes.of(run))
                                                : null;
                                final @Nullable List<ReleaseRepository> names =
                                        run.plan() == null
                                                ? repositories(release, stock, named)
                                                : null;
                                runs.add(
                                        new ProjectWorkRun(
                                                run.story(),
                                                run.id(),
                                                shared,
                                                run.since(),
                                                tasks,
                                                wanted,
                                                count(stock),
                                                names,
                                                names == null ? null : release.wholeProject(),
                                                run.issueAlone(),
                                                run.lastReleaseEnd(),
                                                waiting.isEmpty() ? null : waiting));
                            }
                        });
        deputies.forEach(
                (of, keys) -> {
                    planned.merge(
                            of,
                            keys.wanted().values().stream().mapToInt(Integer::intValue).sum(),
                            Integer::sum);
                    released.merge(of, keys, ReleaseRepositories::plus);
                });
        final List<PlanHeldReason> reasons =
                placed == null ? List.of() : WorkAnswers.planHeld(placed.plan().shown());
        final List<PlanOverBound> over = overBound(placed, endedPlans);
        final java.time.@Nullable Instant at = placed == null ? null : placed.placedAt();
        return new ProjectWorkReply(
                runs,
                needs,
                reasons.isEmpty() ? null : reasons,
                at == null ? null : at.toString(),
                // Left out rather than empty without a board: an empty list says there are none.
                facts == null ? null : List.copyOf(facts.stories().values()),
                facts == null ? null : List.copyOf(facts.issues().values()),
                plan,
                planned.isEmpty()
                        ? null
                        : planStocks(planned, released, plansAsking, stocks, project, named),
                over.isEmpty() ? null : over,
                installation);
    }

    /**
     * The answer with each agent whose sign-in a start waits for, as a reason of its own beside the
     * plan's, also where no plan runs.
     *
     * @param reply the answer
     * @param agents the agents
     * @return the answer naming them
     */
    static ProjectWorkReply withSignIns(final ProjectWorkReply reply, final List<String> agents) {
        if (agents.isEmpty()) {
            return reply;
        }
        final List<PlanHeldReason> reasons = new ArrayList<>();
        if (reply.planHeld() != null) {
            reasons.addAll(reply.planHeld());
        }
        reasons.addAll(WorkAnswers.planHeld(agents.stream().map(PlanHeld::signInNeeded).toList()));
        return reply.toBuilder().planHeld(reasons).build();
    }

    /**
     * The answer with one item for each open analysis that asks the person, whoever made it.
     *
     * @param reply the answer
     * @param open the project's open analyses
     * @return the answer naming them after the issues
     */
    static ProjectWorkReply withAnalyses(final ProjectWorkReply reply, final List<Open> open) {
        final List<ProjectWorkNeed> needs = new ArrayList<>(reply.needsYou());
        for (final Open analysis : open) {
            if (analysis.standing() != AnalysisStanding.RUNNING) {
                needs.add(
                        new ProjectWorkNeed(
                                null,
                                null,
                                null,
                                new AnalysisNeed(
                                        analysis.id(),
                                        analysis.stories(),
                                        analysis.standing().name()),
                                analysis.since().toString()));
            }
        }
        return needs.size() == reply.needsYou().size()
                ? reply
                : reply.toBuilder().needsYou(needs).build();
    }

    /**
     * Each running plan that reached a usage bound of its own at the last pass, as the one item by
     * which the plan asks the person.
     *
     * @param placed what the running plans decided at the last pass, or null for none
     * @param endedPlans the ids of the plans known to have ended, which ask nothing any more
     * @return the items, by the plan's id
     */
    static List<PlanOverBound> overBound(
            final PlacedOffers.@Nullable Decision placed, final Set<String> endedPlans) {
        if (placed == null) {
            return List.of();
        }
        return placed.overBound().values().stream()
                .filter(usage -> !endedPlans.contains(usage.plan()))
                .sorted(java.util.Comparator.comparing(PlanUsage::plan))
                .map(
                        usage ->
                                new PlanOverBound(
                                        usage.plan(),
                                        usage.reached().stream()
                                                .map(
                                                        used ->
                                                                new PlanBoundReached(
                                                                        used.model(),
                                                                        used.bound(),
                                                                        used.tokens()))
                                                .toList()))
                .toList();
    }

    /** The groups of a run the plan holds back, each with its offer as Start would take it. */
    private static List<HeldGroup> heldGroups(
            final Run run,
            final PlacedOffers.@Nullable Decision placed,
            final Map<String, IssueBuild> builds,
            final RepositoryKeys keys) {
        if (placed == null || run.stopped() || run.halted()) {
            return List.of();
        }
        final List<Offered> offers = new ArrayList<>();
        final List<PlacedOffers.HeldGroup> groups = new ArrayList<>();
        for (final PlacedOffers.HeldGroup group : placed.held()) {
            for (final Offer offer : run.offers()) {
                if (offer.id().equals(group.offer()) && offer.status().equals("OFFERED")) {
                    offers.add(new Offered(offer.id(), offer.arguments()));
                    groups.add(group);
                }
            }
        }
        final List<PlanningStartTask> tasks =
                WorkAnswers.starts(offers, run.places(), builds, keys);
        final List<HeldGroup> answer = new ArrayList<>();
        for (int at = 0; at < groups.size(); at++) {
            answer.add(WorkAnswers.heldGroup(groups.get(at), tasks.get(at)));
        }
        return answer;
    }

    /**
     * The keys left in a stock; absent where Porelo did not say, never read as none, and where the
     * stock was not asked, as for a run that is over, whose stock is ended.
     */
    private static @Nullable Long count(final KeyStocks.@Nullable StockLeft stock) {
        return stock instanceof KeyStocks.StockLeft.Count count ? Long.valueOf(count.keys()) : null;
    }

    /**
     * What a stock's release has to name, each repository as Porelo calls it, since the window
     * hands the names on, with the keys left that fit it, absent where Porelo did not say; null
     * where what it names is not known, as with a repository the project does not name.
     */
    static @Nullable List<ReleaseRepository> repositories(
            final ReleaseRepositories release,
            final KeyStocks.@Nullable StockLeft stock,
            final @Nullable RepositoryKeys keys) {
        if (!release.known() || keys == null) {
            return null;
        }
        final List<ReleaseRepository> answer = new ArrayList<>();
        for (final Map.Entry<String, Integer> each : release.wanted().entrySet()) {
            final @Nullable String key = keys.key(each.getKey());
            if (key == null) {
                return null;
            }
            answer.add(
                    new ReleaseRepository(
                            key,
                            each.getValue(),
                            stock instanceof KeyStocks.StockLeft.Count count
                                    ? Long.valueOf(
                                            count.fitting(new ReleaseNeed(each.getKey(), false)))
                                    : null));
        }
        return answer;
    }

    /**
     * The one stock of each running plan, with the keys its runs still want together, what its
     * release has to name over them all, and whether an issue of its runs waits for a key.
     */
    private static List<PlanStock> planStocks(
            final Map<String, Integer> planned,
            final Map<String, ReleaseRepositories> released,
            final Set<String> asking,
            final KeyStocks stocks,
            final String project,
            final @Nullable RepositoryKeys keys) {
        final List<PlanStock> answer = new ArrayList<>();
        planned.forEach(
                (plan, wanted) -> {
                    final KeyStocks.StockLeft stock =
                            stocks.left(project, StockPurposes.plan(plan));
                    final ReleaseRepositories release =
                            released.getOrDefault(plan, ReleaseRepositories.UNKNOWN);
                    final @Nullable List<ReleaseRepository> names =
                            repositories(release, stock, keys);
                    answer.add(
                            new PlanStock(
                                    plan,
                                    asking.contains(plan),
                                    wanted,
                                    count(stock),
                                    names,
                                    names == null ? null : release.wholeProject()));
                });
        return answer;
    }

    /** Whether the run belongs to a plan that ended, of which nothing starts any more. */
    private static boolean over(final Run run, final Set<String> endedPlans) {
        final @Nullable String plan = run.plan();
        return plan != null && endedPlans.contains(plan);
    }

    /**
     * The issues of a run that ask the person, one a person works only while a task does too, and
     * none for a key or a release once its plan ended, since nothing of it starts.
     */
    static List<ProjectWorkNeed> needs(
            final @Nullable Board board, final Run run, final boolean over) {
        return run.issues().entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .filter(
                        entry ->
                                entry.getValue().needsYou()
                                        && !entry.getValue().reason().equals("NONE")
                                        && !(over && WorkRun.forKey(entry.getValue().reason()))
                                        && (!manual(board, entry.getKey())
                                                || WorkAnswers.started(run, entry.getKey())))
                .map(
                        entry ->
                                new ProjectWorkNeed(
                                        entry.getKey(),
                                        run.story(),
                                        entry.getValue().reason(),
                                        null,
                                        askedSince(run, entry.getKey())))
                .toList();
    }

    private static boolean forKey(final ProjectWorkNeed need) {
        return need.reason() != null && WorkRun.forKey(need.reason());
    }

    /** When the latest task that worked the issue ended, else when its run started. */
    private static String askedSince(final Run run, final String issue) {
        String since = run.since();
        java.time.Instant latest = null;
        for (final Offer offer : run.offers()) {
            final Ended ended = offer.ended();
            if (ended != null && offer.binding().issues().contains(issue)) {
                final java.time.Instant at = java.time.Instant.parse(ended.at());
                if (latest == null || at.isAfter(latest)) {
                    latest = at;
                    since = ended.at();
                }
            }
        }
        return since;
    }

    /** The tasks at work, and those ended that an item asking the person names. */
    private static List<ProjectWorkTask> tasks(
            final @Nullable Board board,
            final Run run,
            final List<ProjectWorkNeed> asking,
            final TaskHelds.Counts held) {
        final Set<String> named =
                asking.stream().map(ProjectWorkNeed::issue).collect(Collectors.toSet());
        final List<ProjectWorkTask> tasks = new ArrayList<>();
        for (final Offer offer : run.offers()) {
            if (offer.task() == null) {
                continue;
            }
            final boolean atWork = WorkRun.atWork(run, offer, board);
            final boolean asked =
                    offer.ended() != null
                            && offer.binding().issues().stream().anyMatch(named::contains);
            if (!atWork && !asked) {
                continue;
            }
            final Ended ended = offer.ended();
            final TaskProtection protection = held.protection(offer.id());
            tasks.add(
                    ProjectWorkTask.builder()
                            .key(offer.id())
                            .task(offer.task())
                            .issues(offer.binding().issues())
                            .role(offer.binding().role().name())
                            .state(offer.binding().state())
                            .since(String.valueOf(offer.since()))
                            .atWork(atWork)
                            .lastReport(ended == null ? null : ended.at())
                            .place(
                                    offer.arguments().place() == null
                                            ? null
                                            : WorkAnswers.place(offer.arguments().place()))
                            .threads(AnswerValues.whole(held.of(offer.task())))
                            .weaker(protection.weaker())
                            .runtime(protection.runtime())
                            .lacks(protection.lacks())
                            .build());
        }
        return tasks;
    }

    /**
     * The tasks the planner starts from the run's stock without a press, and has not started yet:
     * the keys the stock is to hold, by the rule the starter itself follows. The issues a plan's
     * run holds back count from the release on, since the person certifies the plan's keys once.
     */
    private static int wanting(final Run run, final @Nullable Board board, final Work work) {
        if (board == null) {
            return 0;
        }
        return (int)
                        run.offers().stream()
                                .filter(offer -> StartRule.drawsFromRun(run, offer, board, work))
                                .count()
                + StartRule.heldFromPlan(run, board, work);
    }

    private static boolean manual(final @Nullable Board board, final String issue) {
        if (board == null) {
            return false;
        }
        return board.issue(issue)
                .map(i -> i.worker() == org.fuin.porelo.planner.store.Worker.MANUAL)
                .orElse(false);
    }
}
