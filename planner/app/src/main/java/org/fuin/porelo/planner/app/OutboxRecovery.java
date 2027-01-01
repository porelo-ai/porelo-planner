package org.fuin.porelo.planner.app;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.fuin.porelo.planner.app.CommandOutbox.Earlier;
import org.fuin.porelo.planner.app.CommandOutbox.Entry;
import org.fuin.porelo.planner.app.CommandOutbox.RecordDue;
import org.fuin.porelo.planner.app.CommandOutbox.Source;
import org.fuin.porelo.planner.app.CommandOutbox.State;
import org.fuin.porelo.planner.app.CommandOutbox.Why;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandShown;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.Worker;
import org.jspecify.annotations.Nullable;

/**
 * What the outbox does with the commands a stop left: each one begun is settled against the board,
 * the commands of another source are kept aside, and the groups written whole are dropped. It holds
 * no file and no queue.
 */
final class OutboxRecovery {

    private OutboxRecovery() {}

    /**
     * Settles each begun command against one fresh read of the items the begun commands name, holds
     * each command of a held one's group that cannot stand without it, and keeps one begun behind a
     * command it needs that waits again waiting behind it, as one that may stand. A board copy
     * taken before the stop never settles a command: a group's commands are begun together, so one
     * written before the stop stands only on the tracker.
     */
    static List<Entry> settledAtOpen(
            final List<Entry> list,
            final Function<Set<String>, Board> boards,
            final Map<String, State> settled,
            final Clock clock,
            final Duration untoldWait) {
        final List<Entry> next = new ArrayList<>();
        final Map<String, Why> held = new HashMap<>();
        final Set<String> waits = new HashSet<>();
        Board board = null;
        // One time for all, so the commands of a group may be sent together.
        @Nullable Instant shown = null;
        for (final Entry entry : list) {
            if (entry.state() == State.IN_FLIGHT
                    && entry.needs().stream().anyMatch(waits::contains)) {
                // Begun together with one it cannot stand without that waits again: it waits
                // behind it, as one that may stand, so its run finds it standing or refuses it.
                final Entry again =
                        entry.to(State.QUEUED, Why.NONE).resumed(true).begun(entry.begun());
                next.add(again);
                waits.add(entry.id());
                settled.put(entry.id(), State.QUEUED);
                continue;
            }
            final @Nullable Why heldBy =
                    entry.needs().stream()
                            .map(held::get)
                            .filter(java.util.Objects::nonNull)
                            .findFirst()
                            .orElse(null);
            if (heldBy != null && entry.goes()) {
                // One begun with the command that holds it may stand, and is never sent unseen.
                next.add(
                        entry.to(State.HELD, heldBy)
                                .resumed(entry.resumed() || entry.state() == State.IN_FLIGHT));
                held.put(entry.id(), heldBy);
                settled.put(entry.id(), State.HELD);
                continue;
            }
            if (entry.state() != State.IN_FLIGHT) {
                next.add(entry);
                continue;
            }
            if (board == null) {
                // Read once, and only when a command was begun: a plain open reads nothing.
                board = boards.apply(named(list));
            }
            final Instant now = clock.instant();
            if (shown == null) {
                shown = begunLast(list, now).plus(untoldWait);
            }
            final Entry settledNow = settled(entry, board, shown);
            // A try begun before the stop ends here when the repair holds it; one the board cannot
            // show is untold.
            final Entry after =
                    settledNow.state() == State.HELD
                            ? entry.ended(
                                    new CommandOutbox.Try(
                                            now,
                                            State.HELD,
                                            settledNow.why(),
                                            CommandOutbox.Answer.NONE,
                                            entry.begun().isAfter(now)
                                                    ? CommandOutbox.NOW
                                                    : entry.begun(),
                                            !showable(OutboxStates.command(entry))))
                            : settledNow;
            next.add(after);
            settled.put(entry.id(), after.state());
            if (after.state() == State.HELD) {
                held.put(after.id(), after.why());
            } else if (after.state() == State.QUEUED) {
                waits.add(after.id());
            }
        }
        return next;
    }

    /**
     * When the last of the begun commands began, and no sooner than now: the clock may have been
     * set back since. A time further ahead than any wait is the clock's fault, and is cut to that.
     */
    private static Instant begunLast(final List<Entry> list, final Instant now) {
        final Instant most = now.plus(CommandOutbox.MOST_WAIT);
        return list.stream()
                .filter(entry -> entry.state() == State.IN_FLIGHT)
                .map(Entry::begun)
                .map(begun -> begun.isAfter(most) ? most : begun)
                .filter(begun -> begun.isAfter(now))
                .max(Instant::compareTo)
                .orElse(now);
    }

    /**
     * A begun command: done when the board shows all it writes, waiting again when its target
     * stands at the version judged and the board could show it, held otherwise. A stage's result,
     * of which a board shows a part only, waits again on the version read now while its issue can
     * take it, until the tracker must show what its try wrote: sent then, it writes what of it does
     * not stand yet, and sent before, it would write twice what is not shown yet. So does a run's
     * figures, which no version is judged for.
     *
     * @param shown from when a read is trusted to show what was begun before the stop
     */
    static Entry settled(final Entry entry, final Board board, final Instant shown) {
        final Command command = OutboxStates.command(entry);
        if (command instanceof Command.SaveResult save && takes(save, board)) {
            final Version read =
                    java.util.Objects.requireNonNull(Basis.of(board).of(entry.target()));
            return entry.judged(Map.of(entry.target(), read.value()))
                    .to(State.QUEUED, Why.NONE)
                    .until(shown)
                    .resumed(true);
        }
        if (command instanceof Command.AddFigures) {
            // The issue keeps what was added, so a try sent again once that shows adds the rest.
            return entry.to(State.QUEUED, Why.NONE).until(shown).resumed(true);
        }
        if (shows(command, board)) {
            return entry.to(State.DONE, Why.NONE);
        }
        if (!showable(command)) {
            return entry.to(State.HELD, Why.kept("PartlySaved", entry.target(), "", List.of(), ""));
        }
        final String judged = entry.judged().get(entry.target());
        final Version now = Basis.of(board).of(entry.target());
        if (judged != null && now != null && now.value().equals(judged)) {
            return entry.to(State.QUEUED, Why.NONE).resumed(true);
        }
        return entry.to(State.HELD, Why.kept("Changed", entry.target(), "", List.of(), ""));
    }

    /**
     * Whether a result's issue stands where the stage worked on it, or where the result moves it,
     * and no person took it over.
     */
    static boolean takes(final Command.SaveResult save, final Board board) {
        final @Nullable Issue issue = board.issue(save.issue()).orElse(null);
        return issue != null
                && issue.worker() != Worker.MANUAL
                && (save.result().issues().stream()
                                .anyMatch(
                                        given ->
                                                issue.state().equals(given.from())
                                                        || issue.state().equals(given.to()))
                        || save.result().verdicts().stream()
                                .anyMatch(
                                        verdict ->
                                                issue.state().equals(verdict.from())
                                                        || issue.state().equals(verdict.to())));
    }

    /**
     * The items the begun commands name: each one's target, every item it was judged on, and every
     * item it writes.
     */
    static Set<String> named(final List<Entry> list) {
        final Set<String> ids = new LinkedHashSet<>();
        for (final Entry entry : list) {
            if (entry.state() != State.IN_FLIGHT) {
                continue;
            }
            ids.add(entry.target());
            ids.addAll(entry.judged().keySet());
            switch (OutboxStates.command(entry)) {
                case Command.Write write -> {
                    ids.addAll(write.writes().issues().keySet());
                    ids.addAll(write.writes().stories().keySet());
                    ids.addAll(write.writes().workers().keySet());
                    ids.addAll(write.writes().priorities().keySet());
                    ids.addAll(write.writes().plans().keySet());
                }
                case Command.SetFields set -> ids.add(set.issue());
                case Command.SetText set -> ids.add(set.item());
                case Command.SetBlockers set -> ids.add(set.issue());
                case Command.SetStoryIssues set -> {
                    ids.add(set.story());
                    ids.addAll(set.issues());
                }
                default -> {
                    // A create names no item yet; its target and judged items are named above.
                }
            }
        }
        return ids;
    }

    /** Keeps a source's open groups aside, every command of them held, never run again. */
    static List<Earlier> keptAside(
            final List<Earlier> kept, final Source old, final List<Entry> list, final Clock clock) {
        final List<Entry> held = new ArrayList<>();
        for (final Entry entry : list) {
            final Why changed = Why.kept("Changed", entry.target(), "", List.of(), "");
            held.add(
                    entry.state() == State.IN_FLIGHT
                            // A try begun on the other source ends here.
                            ? entry.ended(State.HELD, changed, clock.instant())
                            : entry.state() == State.QUEUED
                                    ? entry.to(State.HELD, changed)
                                    : entry);
        }
        final List<Earlier> next = new ArrayList<>();
        boolean merged = false;
        for (final Earlier each : kept) {
            if (each.source().equals(old)) {
                final List<Entry> both = new ArrayList<>(each.entries());
                both.addAll(held);
                next.add(new Earlier(old, both));
                merged = true;
            } else {
                next.add(each);
            }
        }
        if (!merged) {
            next.add(new Earlier(old, held));
        }
        return next;
    }

    /** Drops every group written whole, so the file holds only what is not settled. */
    static List<Entry> pruned(final List<Entry> list) {
        return pruned(list, List.of());
    }

    /**
     * Drops every group written whole that has no record due, so the file holds only what is not
     * settled and the commands whose record is still to be written.
     */
    static List<Entry> pruned(final List<Entry> list, final List<RecordDue> due) {
        final Set<String> marked = new HashSet<>();
        due.forEach(mark -> marked.add(mark.id()));
        final Set<String> open = new HashSet<>();
        list.stream()
                .filter(e -> e.state() != State.DONE || marked.contains(e.id()))
                .forEach(e -> open.add(e.group()));
        return list.stream().filter(e -> open.contains(e.group())).toList();
    }

    static List<Earlier> prunedKept(final List<Earlier> kept) {
        final List<Earlier> next = new ArrayList<>();
        for (final Earlier each : kept) {
            final List<Entry> left = pruned(each.entries());
            if (!left.isEmpty()) {
                next.add(new Earlier(each.source(), left));
            }
        }
        return next;
    }

    private static boolean showable(final Command command) {
        return CommandShown.showable(command);
    }

    static boolean shows(final Command command, final Board board) {
        return CommandShown.shows(command, board);
    }
}
