package org.fuin.porelo.planner.app;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.fuin.porelo.planner.app.answers.HeldGroup;
import org.fuin.porelo.planner.app.answers.PlanHeldReason;
import org.fuin.porelo.planner.app.answers.PlanningStartTask;
import org.fuin.porelo.planner.app.answers.ProjectWorkNeed;
import org.fuin.porelo.planner.app.answers.ProjectWorkReply;
import org.fuin.porelo.planner.app.answers.ProjectWorkRun;
import org.fuin.porelo.planner.app.answers.ProjectWorkTask;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.porelo.KeyStocks;
import org.fuin.porelo.planner.core.porelo.PlacedOffers;
import org.fuin.porelo.planner.core.porelo.StartRule;
import org.fuin.porelo.planner.core.porelo.StockPurposes;
import org.fuin.porelo.planner.core.work.Ended;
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
     * The purpose of the stock a plan's keys are certified for, the planner's own program prefix
     * first.
     */
    static String purpose(final Run run) {
        return StockPurposes.plan(run.id());
    }

    /**
     * Answers the project's running work.
     *
     * @param board the board as it stands, or null for an answer from the work record alone, which
     *     counts an issue a person took over by hand since its run asked, and starts no task
     * @param work the project's work rules, which say what waits for a start
     * @param snapshot the project's runs
     * @param held the held items Porelo's records gave, by task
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
            final KeyStocks stocks,
            final String project,
            final PlacedOffers.@Nullable Decision placed,
            final @Nullable WorkFacts facts,
            final @Nullable String plan,
            final org.fuin.porelo.planner.app.answers.@Nullable Installation installation) {
        final List<ProjectWorkRun> runs = new ArrayList<>();
        final List<ProjectWorkNeed> needs = new ArrayList<>();
        snapshot.runs().entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(Map.Entry::getValue)
                .forEach(
                        run -> {
                            final List<ProjectWorkNeed> asking = needs(board, run);
                            needs.addAll(asking);
                            final List<ProjectWorkTask> tasks = tasks(board, run, asking, held);
                            final int wanted = wanting(run, board, work);
                            final List<HeldGroup> waiting = heldGroups(run, placed);
                            // A run that waits for keys or for its placement is listed though none
                            // of its tasks started.
                            if (!tasks.isEmpty()
                                    || !asking.isEmpty()
                                    || wanted > 0
                                    || !waiting.isEmpty()) {
                                runs.add(
                                        new ProjectWorkRun(
                                                run.story(),
                                                run.id(),
                                                run.since(),
                                                tasks,
                                                wanted,
                                                left(stocks, project, run),
                                                waiting.isEmpty() ? null : waiting));
                            }
                        });
        final List<PlanHeldReason> reasons =
                placed == null ? List.of() : WorkAnswers.planHeld(placed.plan());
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
                installation);
    }

    /** The groups of a run the plan holds back, each with its offer as Start would take it. */
    private static List<HeldGroup> heldGroups(
            final Run run, final PlacedOffers.@Nullable Decision placed) {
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
        final List<PlanningStartTask> tasks = WorkAnswers.starts(offers, run.places());
        final List<HeldGroup> answer = new ArrayList<>();
        for (int at = 0; at < groups.size(); at++) {
            answer.add(WorkAnswers.heldGroup(groups.get(at), tasks.get(at)));
        }
        return answer;
    }

    /**
     * The keys left in the run's stock; absent where Porelo did not say, never read as none, and
     * not asked for a run that is over, whose stock is ended.
     */
    private static @Nullable Integer left(
            final KeyStocks stocks, final String project, final Run run) {
        if (run.stopped() || run.halted()) {
            return null;
        }
        return stocks.left(project, purpose(run)) instanceof KeyStocks.StockLeft.Count count
                ? count.keys()
                : null;
    }

    /** The issues of a run that ask the person, one a person works only while a task does too. */
    private static List<ProjectWorkNeed> needs(final @Nullable Board board, final Run run) {
        return run.issues().entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .filter(
                        entry ->
                                entry.getValue().needsYou()
                                        && !entry.getValue().reason().equals("NONE")
                                        && (!manual(board, entry.getKey())
                                                || WorkAnswers.started(run, entry.getKey())))
                .map(
                        entry ->
                                new ProjectWorkNeed(
                                        entry.getKey(),
                                        run.story(),
                                        ProjectWorkNeed.ReasonEnum.fromValue(
                                                entry.getValue().reason()),
                                        askedSince(run, entry.getKey())))
                .toList();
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
            tasks.add(
                    new ProjectWorkTask(
                            offer.id(),
                            offer.task(),
                            offer.binding().issues(),
                            offer.binding().role().name(),
                            offer.binding().state(),
                            String.valueOf(offer.since()),
                            atWork,
                            ended == null ? null : ended.at(),
                            offer.arguments().place() == null
                                    ? null
                                    : WorkAnswers.place(offer.arguments().place()),
                            held.of(offer.task())));
        }
        return tasks;
    }

    /**
     * The tasks the planner starts from the run's stock without a press, and has not started yet:
     * the keys the stock is to hold, by the rule the starter itself follows.
     */
    private static int wanting(final Run run, final @Nullable Board board, final Work work) {
        if (board == null) {
            return 0;
        }
        return (int)
                run.offers().stream()
                        .filter(offer -> StartRule.drawsFromRun(run, offer, board, work))
                        .count();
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
