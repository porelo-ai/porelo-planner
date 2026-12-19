package org.fuin.porelo.planner.core;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.PendingSave;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.BoardIndex;
import org.fuin.porelo.planner.store.Issue;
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
        final Set<String> found = new HashSet<>(Set.of(issue));
        final BoardIndex index = BoardIndex.of(board);
        final java.util.ArrayDeque<String> pending = new java.util.ArrayDeque<>(found);
        while (!pending.isEmpty()) {
            for (final Issue each : index.children(pending.remove())) {
                if (found.add(each.id())) {
                    pending.add(each.id());
                }
            }
        }
        return found;
    }

    /**
     * The runs whose started tasks own what a batch touches, as {@link #refuseOwned} reads them.
     */
    static MovePreview.Running owners(final Snapshot snapshot) {
        return (issues, stories) -> {
            final List<MovePreview.Owned> owned = new ArrayList<>();
            for (final Run run : snapshot.runs().values()) {
                final List<String> active =
                        run.offers().stream()
                                .filter(o -> o.status().equals("STARTED"))
                                .map(o -> String.valueOf(o.task()))
                                .toList();
                if (!active.isEmpty() && owns(run, issues, stories)) {
                    owned.add(
                            new MovePreview.Owned(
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
        };
    }

    /**
     * As {@link #owners}, with the run beside them whose save in flight writes one of the issues or
     * stories or whose run owns one: its task may be about to start. Such a save shows only in the
     * record as it stands, never in the last settled one a reader is given.
     *
     * @param snapshot the record with the marks of the saves in flight
     */
    static MovePreview.Running atWork(final Snapshot snapshot) {
        final MovePreview.Running started = owners(snapshot);
        return (issues, stories) -> {
            final List<MovePreview.Owned> owned = started.over(issues, stories);
            final InFlight flying = inFlight(snapshot, issues, stories);
            return !owned.isEmpty() || flying == null
                    ? owned
                    : List.of(
                            new MovePreview.Owned(
                                    flying.run().story(), flying.run().id(), List.of(), List.of()));
        };
    }

    /**
     * The runs of the record that work an issue now: a run of a story holding it, or one whose
     * offer names it, with a task offered or started. A run whose tasks all ended or stopped holds
     * nothing, so its story's issues can be moved by hand again.
     *
     * @param snapshot the work record
     * @return the runs that hold an issue now
     */
    static Moves.Runs held(final Snapshot snapshot) {
        return (issue, stories) ->
                snapshot.runs().values().stream()
                        .anyMatch(
                                run ->
                                        run.offers().stream()
                                                .filter(RunGuards::working)
                                                .anyMatch(
                                                        o ->
                                                                stories.contains(run.story())
                                                                        || o.binding()
                                                                                .issues()
                                                                                .contains(issue)));
    }

    /** Whether an offer's task is offered or at work, so a hand move would stand beside it. */
    private static boolean working(final Offer offer) {
        return offer.status().equals("OFFERED") || offer.status().equals("STARTED");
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
            final Snapshot snapshot,
            final Set<String> issues,
            final Set<String> stories,
            final @Nullable String named) {
        final InFlight flying = inFlight(snapshot, issues, stories);
        if (flying == null) {
            return;
        }
        final Run run = flying.run();
        final List<String> active =
                run.offers().stream()
                        .filter(o -> o.status().equals("STARTED"))
                        .map(o -> String.valueOf(o.task()))
                        .toList();
        throw named == null
                ? WorkRefusal.workRunning(run.story(), active)
                : WorkRefusal.workRunning(run.story(), active, named);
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
        return inFlight(snapshot, issues, stories, Set.of());
    }

    /** As above, passing over the saves whose ids are given. */
    static @Nullable InFlight inFlight(
            final Snapshot snapshot,
            final Set<String> issues,
            final Set<String> stories,
            final Set<String> beside) {
        for (final Run run : snapshot.runs().values()) {
            final PendingSave pending = run.pending();
            if (pending != null
                    && !beside.contains(pending.id())
                    && (owns(run, issues, stories)
                            || pending.items().stream()
                                    .anyMatch(i -> issues.contains(i) || stories.contains(i)))) {
                return new InFlight(run, pending.id());
            }
        }
        for (final Map.Entry<String, HandedResults.Handed> result : snapshot.results().entrySet()) {
            if (HandedResults.PENDING.equals(result.getValue().status())
                    && !beside.contains(result.getValue().save())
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

    /** Whether a save changed an issue's state; a move to where it stood answers nothing. */
    static boolean stateChanged(final Board before, final Board after, final String id) {
        final String was = before.issue(id).map(Issue::state).orElse(null);
        final String is = after.issue(id).map(Issue::state).orElse(null);
        return !java.util.Objects.equals(was, is);
    }

    /** Refuses a change of a story or an issue that a run with a started task owns. */
    static void refuseOwned(
            final Snapshot snapshot, final Set<String> issues, final Set<String> stories) {
        refuseOwned(snapshot, issues, stories, null);
    }

    /** Refuses as above, naming the issue a new story would take when one is given. */
    static void refuseOwned(
            final Snapshot snapshot,
            final Set<String> issues,
            final Set<String> stories,
            final @Nullable String named) {
        refuseInFlight(snapshot, issues, stories, named);
        for (final Run run : snapshot.runs().values()) {
            final List<String> active =
                    run.offers().stream()
                            .filter(o -> o.status().equals("STARTED"))
                            .map(o -> String.valueOf(o.task()))
                            .toList();
            if (active.isEmpty()) {
                continue;
            }
            if (owns(run, issues, stories)) {
                throw named == null
                        ? WorkRefusal.workRunning(run.story(), active)
                        : WorkRefusal.workRunning(run.story(), active, named);
            }
        }
    }

    /** Whether a person works the issue; an issue the board lacks is not theirs. */
    static boolean manual(final Board board, final String issue) {
        return board.issue(issue).map(i -> i.worker() == Worker.MANUAL).orElse(false);
    }
}
