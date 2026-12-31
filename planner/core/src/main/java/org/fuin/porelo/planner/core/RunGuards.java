package org.fuin.porelo.planner.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.stream.Stream;
import org.fuin.porelo.planner.core.work.Claim;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.PendingSave;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.RunKeys;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.BoardIndex;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;

/**
 * What a run owns and what is in flight, judged on a record and a board alone, so that a write is
 * refused while it would stand beside a run's save.
 */
final class RunGuards {

    /** The writes of a step that writes nothing. */
    static final Writes NOTHING = new Writes(Map.of(), Map.of());

    private RunGuards() {}

    /** The issue and every issue below it, since a sub-issue takes its parent's worker. */
    static Set<String> withSubIssues(final Board board, final String issue) {
        return BoardIndex.of(board).withSubIssues(issue);
    }

    /** A run with tasks at work over items a batch touches, and its offers not yet started. */
    private record Owned(String story, String run, List<String> tasks, List<String> offers) {}

    /** The runs whose started tasks own what a batch touches, each once. */
    private static List<Owned> owners(
            final Snapshot snapshot, final Set<String> issues, final Set<String> stories) {
        final List<Owned> owned = new ArrayList<>();
        for (final Run run : snapshot.runs().values()) {
            final List<String> active =
                    run.offers().stream()
                            .filter(o -> o.status().equals("STARTED"))
                            .map(o -> String.valueOf(o.task()))
                            .toList();
            if (!active.isEmpty() && owns(run, issues, stories)) {
                owned.add(
                        new Owned(
                                run.story(),
                                run.id(),
                                active,
                                run.offers().stream()
                                        .filter(o -> o.status().equals("OFFERED"))
                                        .map(Offer::id)
                                        .toList()));
            }
        }
        return owned;
    }

    /**
     * Each run with tasks at work over what a batch of moves touches, as the person is shown it.
     *
     * @param snapshot the work record
     * @param board the board the moves are judged on
     * @param moves the moves, in the order sent
     * @return the runs, each once
     * @throws Moves.Refused when a save would refuse the batch itself
     */
    static List<RunOverMoves> over(
            final Snapshot snapshot, final Board board, final List<Moves.Move> moves) {
        Moves.check(board, moves);
        return owners(snapshot, Moves.touched(board, moves), Moves.stories(board, moves)).stream()
                .map(
                        owned ->
                                new RunOverMoves(
                                        owned.story(),
                                        MovePreview.storyState(board, owned.story()),
                                        MovePreview.to(moves, owned.story()),
                                        owned.run(),
                                        owned.tasks(),
                                        owned.offers()))
                .toList();
    }

    /**
     * The runs of the record that work an issue now: a run of a story holding it, or one whose
     * offer names it, with a task offered or started, or one whose analysis moved it. A run whose
     * tasks all ended or stopped holds nothing.
     *
     * @param snapshot the work record
     * @return whether a run holds an issue, given its id and the stories that hold it
     */
    static BiPredicate<String, Set<String>> held(final Snapshot snapshot) {
        return (issue, stories) ->
                snapshot.runs().values().stream()
                        .anyMatch(
                                run ->
                                        moved(run, issue)
                                                || run.offers().stream()
                                                        .filter(RunGuards::working)
                                                        .anyMatch(
                                                                o ->
                                                                        stories.contains(
                                                                                        run.story())
                                                                                || o.binding()
                                                                                        .issues()
                                                                                        .contains(
                                                                                                issue)));
    }

    /** Whether the run moved the issue for its analysis, which is neither accepted nor ended. */
    private static boolean moved(final Run run, final String issue) {
        final @Nullable Claim taken = run.taken();
        return taken != null && taken.holds(issue);
    }

    /** Whether an offer's task is offered or at work, so a hand move would stand beside it. */
    private static boolean working(final Offer offer) {
        return offer.status().equals("OFFERED") || offer.status().equals("STARTED");
    }

    /**
     * Why a run starts nothing on an issue: the run of another story goes on with it, as a task was
     * started on it there and the next one is offered or at work. An issue keeps the run that began
     * it when it joins another story, so the runs of both would start work on it otherwise.
     *
     * <p>A story's run of no plan and its run of a plan are two runs here, so neither starts work
     * the other goes on with.
     *
     * @param key the run's own key, as {@link RunKeys#of} gives it
     * @param issue the issue
     * @return the words naming the other run's story, or empty when no other run goes on with it
     */
    static Optional<String> elsewhere(
            final Snapshot snapshot, final String key, final String issue) {
        return others(snapshot, key)
                .filter(
                        run ->
                                run.offers().stream()
                                        .anyMatch(
                                                o ->
                                                        working(o)
                                                                && o.binding()
                                                                        .issues()
                                                                        .contains(issue)))
                .filter(run -> began(run, issue))
                .map(run -> "The run of " + run.story() + " goes on with " + issue + ".")
                .findFirst();
    }

    /**
     * Whether another run than the one under the key began work on the issue, at work now or not.
     */
    static boolean beganElsewhere(final Snapshot snapshot, final String key, final String issue) {
        return others(snapshot, key).anyMatch(run -> began(run, issue));
    }

    private static Stream<Run> others(final Snapshot snapshot, final String key) {
        return snapshot.runs().values().stream().filter(run -> !RunKeys.of(run).equals(key));
    }

    private static boolean began(final Run run, final String issue) {
        return run.offers().stream().anyMatch(o -> NextStep.tookUp(o, issue));
    }

    static boolean owns(final Run run, final Set<String> issues, final Set<String> stories) {
        return stories.contains(run.story())
                || run.offers().stream()
                        .flatMap(o -> o.binding().issues().stream())
                        .anyMatch(issues::contains);
    }

    /**
     * Refuses a write of an issue or story that a save in flight writes or whose run it holds: a
     * run's save, or a stage result's, which settles that run or result alone once its commands are
     * written. The refusal is the one a started task's work gives, and lasts only as long as the
     * save.
     */
    static void refuseInFlight(
            final Snapshot snapshot, final Set<String> issues, final Set<String> stories) {
        final InFlight flying = inFlight(snapshot, issues, stories);
        if (flying != null) {
            throw WorkRefusal.workRunning(flying.run().story());
        }
    }

    /**
     * A save in flight and the run it belongs to.
     *
     * @param run the run whose save, or whose stage result's save, flies
     * @param save the save's id; empty for a mark written before saves were named
     */
    record InFlight(Run run, String save) {}

    /**
     * The save in flight that writes one of the issues or stories or whose run owns one, or the
     * save of a stage result that moves one of the issues; null when none does.
     */
    static @Nullable InFlight inFlight(
            final Snapshot snapshot, final Set<String> issues, final Set<String> stories) {
        for (final Run run : snapshot.runs().values()) {
            final PendingSave pending = run.pending();
            if (pending != null
                    && (owns(run, issues, stories)
                            || pending.items().stream()
                                    .anyMatch(i -> issues.contains(i) || stories.contains(i)))) {
                return new InFlight(run, pending.id());
            }
        }
        for (final Map.Entry<String, HandedResults.Handed> result : snapshot.results().entrySet()) {
            if (HandedResults.PENDING.equals(result.getValue().status())
                    && result.getValue().issues().stream().anyMatch(issues::contains)) {
                for (final Run run : snapshot.runs().values()) {
                    if (run.offers().stream().anyMatch(o -> o.id().equals(result.getKey()))) {
                        return new InFlight(run, result.getValue().save());
                    }
                }
            }
        }
        return null;
    }

    /** Whether a person works the issue; an issue the board lacks is not theirs. */
    static boolean manual(final Board board, final String issue) {
        return board.issue(issue).map(i -> i.worker() == Worker.MANUAL).orElse(false);
    }
}
