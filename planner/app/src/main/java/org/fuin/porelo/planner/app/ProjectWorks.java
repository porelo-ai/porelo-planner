package org.fuin.porelo.planner.app;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.fuin.porelo.planner.app.answers.ProjectWorkNeed;
import org.fuin.porelo.planner.app.answers.ProjectWorkReply;
import org.fuin.porelo.planner.app.answers.ProjectWorkRun;
import org.fuin.porelo.planner.app.answers.ProjectWorkTask;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.porelo.KeyStocks;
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
     * @param board the board as it stands
     * @param snapshot the project's runs
     * @param held the held items Porelo's records gave, by task
     * @param stocks the key stocks the person certified ahead
     * @param project the project's name
     * @return the answer: each run with its tasks and keys, and the items that ask the person
     */
    static ProjectWorkReply of(
            final Board board,
            final Snapshot snapshot,
            final TaskHelds.Counts held,
            final KeyStocks stocks,
            final String project) {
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
                            final int wanted = wanting(run, board);
                            // A run that waits for keys is listed though none of its tasks started.
                            if (!tasks.isEmpty() || !asking.isEmpty() || wanted > 0) {
                                runs.add(
                                        new ProjectWorkRun(
                                                run.story(),
                                                run.id(),
                                                run.since(),
                                                tasks,
                                                wanted,
                                                left(stocks, project, run)));
                            }
                        });
        return new ProjectWorkReply(runs, needs);
    }

    /** The keys left in the run's stock; absent where Porelo did not say, never read as none. */
    private static @Nullable Integer left(
            final KeyStocks stocks, final String project, final Run run) {
        return stocks.left(project, purpose(run)) instanceof KeyStocks.StockLeft.Count count
                ? count.keys()
                : null;
    }

    /** The issues of a run that ask the person, never one a person works by hand. */
    private static List<ProjectWorkNeed> needs(final Board board, final Run run) {
        return run.issues().entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .filter(
                        entry ->
                                entry.getValue().needsYou()
                                        && !entry.getValue().reason().equals("NONE")
                                        && !manual(board, entry.getKey()))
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
            final Board board,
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
     * The unattended tasks a run has offered and not started: the keys its stock is to hold. A
     * stopped or halted run offers none.
     */
    private static int wanting(final Run run, final Board board) {
        if (run.stopped() || run.halted()) {
            return 0;
        }
        // An offer the window would start by itself that waits, since its issue is no longer free
        // on the board as it stands, wants no key until it is free again, as the story's read says.
        final Set<String> waiting =
                WorkRun.placeStarts(run).stream()
                        .map(Offered::offer)
                        .collect(Collectors.toCollection(java.util.HashSet::new));
        WorkRun.placeStarts(run, board).forEach(free -> waiting.remove(free.offer()));
        int wanted = 0;
        for (final Offer offer : run.offers()) {
            if (offer.status().equals("OFFERED")
                    && offer.arguments().role() != null
                    && !waiting.contains(offer.id())) {
                wanted++;
            }
        }
        return wanted;
    }

    private static boolean manual(final Board board, final String issue) {
        return board.issue(issue)
                .map(i -> i.worker() == org.fuin.porelo.planner.store.Worker.MANUAL)
                .orElse(false);
    }
}
