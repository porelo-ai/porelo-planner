package org.fuin.porelo.planner.app;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.fuin.porelo.planner.app.answers.ProjectWorkKey;
import org.fuin.porelo.planner.app.answers.ProjectWorkNeed;
import org.fuin.porelo.planner.app.answers.ProjectWorkReply;
import org.fuin.porelo.planner.app.answers.ProjectWorkRun;
import org.fuin.porelo.planner.app.answers.ProjectWorkTask;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;

/**
 * Builds the answer of a project's running work from the runs the record holds, so the window and
 * an agent read every run, its tasks, what asks the person and the keys still wanted in one read.
 */
final class ProjectWorks {

    private ProjectWorks() {}

    /**
     * Answers the project's running work.
     *
     * @param board the board as it stands
     * @param snapshot the project's runs
     * @param held the held items Porelo's records gave, by task
     * @return the answer, its runs, items and keys in a fixed order
     */
    static ProjectWorkReply of(
            final Board board, final Snapshot snapshot, final TaskHelds.Counts held) {
        final List<ProjectWorkRun> runs = new ArrayList<>();
        final List<ProjectWorkNeed> needs = new ArrayList<>();
        final Map<ProjectWorkKey.PurposeEnum, Integer> wanted =
                new EnumMap<>(ProjectWorkKey.PurposeEnum.class);
        for (final ProjectWorkKey.PurposeEnum purpose : ProjectWorkKey.PurposeEnum.values()) {
            wanted.put(purpose, 0);
        }
        snapshot.runs().entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(Map.Entry::getValue)
                .forEach(
                        run -> {
                            final List<ProjectWorkNeed> asking = needs(board, run);
                            needs.addAll(asking);
                            final List<ProjectWorkTask> tasks = tasks(board, run, asking, held);
                            if (!tasks.isEmpty() || !asking.isEmpty()) {
                                runs.add(new ProjectWorkRun(run.story(), null, run.since(), tasks));
                            }
                            wanting(run, board).forEach((p, n) -> wanted.merge(p, n, Integer::sum));
                        });
        return new ProjectWorkReply(
                runs,
                needs,
                wanted.entrySet().stream()
                        .map(e -> new ProjectWorkKey(e.getKey(), e.getValue(), null))
                        .toList());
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
     * The tasks a run has offered and not started, by what each is for: a rework is an author sent
     * back to a place, a reading a task that does not push work, and every other the building of a
     * group. A stopped or halted run offers none.
     */
    private static Map<ProjectWorkKey.PurposeEnum, Integer> wanting(
            final Run run, final Board board) {
        final Map<ProjectWorkKey.PurposeEnum, Integer> wanted =
                new EnumMap<>(ProjectWorkKey.PurposeEnum.class);
        if (run.stopped() || run.halted()) {
            return wanted;
        }
        // An offer the window would start by itself that waits, since its issue is no longer free
        // on the board as it stands, wants no key until it is free again, as the story's read says.
        final Set<String> waiting =
                WorkRun.placeStarts(run).stream()
                        .map(Offered::offer)
                        .collect(Collectors.toCollection(java.util.HashSet::new));
        WorkRun.placeStarts(run, board).forEach(free -> waiting.remove(free.offer()));
        for (final Offer offer : run.offers()) {
            if (!offer.status().equals("OFFERED")
                    || offer.arguments().role() == null
                    || waiting.contains(offer.id())) {
                continue;
            }
            wanted.merge(purpose(offer), 1, Integer::sum);
        }
        return wanted;
    }

    private static ProjectWorkKey.PurposeEnum purpose(final Offer offer) {
        if (offer.arguments().again() && offer.arguments().place() != null) {
            return ProjectWorkKey.PurposeEnum.REWORK;
        }
        return offer.binding().role().pushesWork()
                ? ProjectWorkKey.PurposeEnum.BUILDING
                : ProjectWorkKey.PurposeEnum.READING;
    }

    private static boolean manual(final Board board, final String issue) {
        return board.issue(issue)
                .map(i -> i.worker() == org.fuin.porelo.planner.store.Worker.MANUAL)
                .orElse(false);
    }
}
