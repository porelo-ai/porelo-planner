package org.fuin.porelo.planner.app;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.fuin.porelo.planner.core.Edits;
import org.fuin.porelo.planner.core.Moves;
import org.fuin.porelo.planner.core.Rules;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.SaveOrder;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Version;
import org.jspecify.annotations.Nullable;

/**
 * What a board change writes once its new issues stand: the blockers of all of them in one save.
 */
final class BoardChangeCreates {

    /**
     * A new issue with the blockers it gets.
     *
     * @param index its place among the new issues
     * @param issue its id
     * @param blockers the blockers' ids
     */
    record Blocked(int index, String issue, List<String> blockers) {}

    /** Takes what became of the writes. */
    interface Progress {

        /**
         * Notes a save.
         *
         * @param before the board it was judged on
         * @param board the board after it
         * @param targets the items written
         */
        void saved(Board before, Board board, Set<String> targets);

        /**
         * Notes a save that failed and may have written.
         *
         * @param targets the items it was to write
         */
        void lost(Set<String> targets);

        /**
         * Notes a step of an issue that stands.
         *
         * @param index the issue's place
         * @param step the step's name
         */
        void stands(int index, String step);

        /**
         * Refuses an issue, unless it is refused already.
         *
         * @param index the issue's place
         * @param why the refusal
         */
        void refused(int index, RuntimeException why);
    }

    private final BoardProjects.Given given;
    private final PlanningStore store;
    private final CommandQueue queue;
    private final Progress progress;

    BoardChangeCreates(
            final BoardProjects.Given given, final CommandQueue queue, final Progress progress) {
        this.given = given;
        this.store = given.store();
        this.queue = queue;
        this.progress = progress;
    }

    /** The issues to be sent again alone, and the failure that keeps the rest from being sent. */
    private record Sent(List<Blocked> again, @Nullable RuntimeException stop) {

        static final Sent TOLD = new Sent(List.of(), null);
    }

    /**
     * Writes the blockers of all issues as one group. When one is refused before it wrote, those
     * not written are sent again, each alone, so each is refused by its own refusal only.
     */
    void block(final List<Blocked> blocked) {
        if (blocked.isEmpty()) {
            return;
        }
        // Judged on what the earlier saves left once its turn came, and sent again on those same
        // versions, so what a person changed since is refused still.
        final java.util.concurrent.atomic.AtomicReference<@Nullable Basis> seen =
                new java.util.concurrent.atomic.AtomicReference<>();
        final List<Blocked> again = sent(blocked, seen).again();
        for (int at = 0; at < again.size(); at++) {
            final RuntimeException stop = sent(again.subList(at, at + 1), seen).stop();
            if (stop != null) {
                again.subList(at + 1, again.size())
                        .forEach(
                                each ->
                                        progress.refused(
                                                each.index(),
                                                stop instanceof StoreException.PartlySaved partly
                                                                && partly.whole()
                                                        ? withoutBlockers(each, partly)
                                                        : stop));
                return;
            }
        }
    }

    private Sent sent(
            final List<Blocked> trying,
            final java.util.concurrent.atomic.AtomicReference<@Nullable Basis> seen) {
        try {
            return given.saves()
                    .inTurn(
                            board -> names(board, trying),
                            turn ->
                                    turn.free(
                                            () -> {
                                                seen.compareAndSet(null, Basis.of(store.board()));
                                                return blockedOnce(
                                                        trying,
                                                        java.util.Objects.requireNonNull(
                                                                seen.get()));
                                            }));
        } catch (final RuntimeException failure) {
            trying.forEach(
                    each -> {
                        progress.lost(Set.of(each.issue()));
                        progress.refused(each.index(), failure);
                    });
            return new Sent(List.of(), failure);
        }
    }

    private static SaveOrder.Names names(final Board board, final List<Blocked> trying) {
        final List<SaveOrder.Names> parts = new ArrayList<>();
        for (final Blocked each : trying) {
            parts.add(SaveNames.items(board, Set.of(each.issue())));
            parts.add(SaveNames.blockers(board, each.issue(), each.blockers()));
        }
        return SaveNames.all(parts);
    }

    /** Sends one group and tells what became of each issue but those to be sent again. */
    private Sent blockedOnce(final List<Blocked> trying, final Basis seen) {
        final Board before = store.board();
        final String group = UUID.randomUUID().toString();
        final List<Blocked> sent = new ArrayList<>();
        final List<Command> commands = new ArrayList<>();
        // A store answers a rule's refusal as a failure of its own; the rule's words are kept here.
        final List<Moves.Refused> ruled = new java.util.concurrent.CopyOnWriteArrayList<>();
        for (final Blocked each : trying) {
            try {
                if (Edits.blockedBy(before, each.issue(), each.blockers())) {
                    commands.add(command(group + "/" + commands.size(), each, seen, ruled));
                    sent.add(each);
                }
            } catch (final RuntimeException refused) {
                progress.refused(each.index(), refused);
            }
        }
        if (commands.isEmpty()) {
            return Sent.TOLD;
        }
        final CommandOutcome outcome = queue.submit(new CommandGroup(group, commands));
        final List<Command> wrote =
                switch (outcome) {
                    case CommandOutcome.Done _ -> commands;
                    case CommandOutcome.Refused refused -> refused.done();
                    case CommandOutcome.Held held -> held.done();
                };
        // The store writes each issue's blockers in a batch of its own, so a refused one leaves
        // those after it written: what stands is told by the commands written, not by their count.
        final Set<String> doneIds = new LinkedHashSet<>();
        wrote.forEach(command -> doneIds.add(command.id()));
        final Set<String> written = new LinkedHashSet<>();
        final List<Blocked> left = new ArrayList<>();
        for (int at = 0; at < sent.size(); at++) {
            final Blocked each = sent.get(at);
            if (doneIds.contains(commands.get(at).id())) {
                written.add(each.issue());
                progress.stands(each.index(), "blockers");
            } else {
                left.add(each);
            }
        }
        if (outcome instanceof CommandOutcome.Done done) {
            final Board board = done.board();
            progress.saved(before, board != null ? board : store.board(), written);
            return Sent.TOLD;
        }
        if (!written.isEmpty()) {
            // The queue read what stands before it answered.
            progress.saved(before, store.board(), written);
        }
        final RuntimeException why =
                outcome instanceof CommandOutcome.Refused refused
                        ? !refused.mayHaveWritten() && !ruled.isEmpty()
                                ? ruled.getFirst()
                                : CommandGroups.rethrown(refused.cause())
                        : new StoreException.Busy(
                                store.board().repositories().isEmpty()
                                        ? ""
                                        : store.board().repositories().getFirst().name(),
                                outcome instanceof CommandOutcome.Held held ? held.until() : null);
        final StoreException.@Nullable PartlySaved whole = CommandGroups.whole(outcome);
        final boolean unwritten =
                outcome instanceof CommandOutcome.Refused refused && !refused.mayHaveWritten();
        if (!unwritten) {
            // One request writes the blockers of several issues, and one the tracker refuses stops
            // none
            // after it: what stands is told as it stands, after the read the queue made.
            final Board now = store.board();
            final Set<String> standing = new LinkedHashSet<>();
            left.removeIf(
                    each -> {
                        if (!stands(now, each)) {
                            return false;
                        }
                        standing.add(each.issue());
                        progress.stands(each.index(), "blockers");
                        if (whole != null) {
                            progress.refused(each.index(), whole);
                        }
                        return true;
                    });
            if (!standing.isEmpty()) {
                progress.saved(before, now, standing);
            }
            final Set<String> lost = new LinkedHashSet<>();
            left.forEach(each -> lost.add(each.issue()));
            progress.lost(lost);
        } else if (ofOneIssue(why)) {
            // Told here or sent again: kept, it would be sent a second time.
            queue.forget(group);
            if (left.size() > 1) {
                return new Sent(left, null);
            }
            progress.refused(left.getFirst().index(), why);
            return Sent.TOLD;
        }
        left.forEach(
                each ->
                        progress.refused(
                                each.index(), whole == null ? why : withoutBlockers(each, whole)));
        return new Sent(List.of(), why);
    }

    /** The refusal of a new issue whose blockers were never sent, since a save before stopped. */
    private RuntimeException withoutBlockers(
            final Blocked each, final StoreException.PartlySaved stopped) {
        final String repository =
                store.board().issue(each.issue()).map(Issue::repository).orElse("");
        return StoreException.PartlySaved.stopped(
                repository,
                List.of(repository),
                List.of(each.issue()),
                each.issue()
                        + " is saved, and the save stopped since the disk did not confirm an"
                        + " earlier write. Do not make it again.",
                List.of("the blockers"),
                stopped);
    }

    private static boolean stands(final Board board, final Blocked each) {
        return board.issue(each.issue())
                .map(issue -> Set.copyOf(issue.blockedBy()).equals(Set.copyOf(each.blockers())))
                .orElse(false);
    }

    /** Whether a refusal is of one issue alone, so the others may be written. */
    private static boolean ofOneIssue(final RuntimeException why) {
        return why instanceof StoreException.NotSavable
                || why instanceof StoreException.Changed
                || why instanceof StoreException.NoSuchIssue
                || why instanceof Moves.Refused;
    }

    private static Command command(
            final String id,
            final Blocked each,
            final Basis seen,
            final List<Moves.Refused> ruled) {
        final String issue = each.issue();
        final Version version = seen.of(issue);
        return new Command.SetBlockers(
                id,
                issue,
                each.blockers(),
                version == null ? Basis.none() : new Basis(Map.of(issue, version)),
                new Recheck(
                        Set.of(Recheck.Need.BLOCKERS),
                        Set.of(issue),
                        found -> {
                            try {
                                Rules.blockedBy(found, issue, each.blockers());
                            } catch (final Moves.Refused refused) {
                                ruled.add(refused);
                                throw refused;
                            }
                        }));
    }
}
