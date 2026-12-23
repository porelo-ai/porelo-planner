package org.fuin.porelo.planner.core;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.Writes;

/**
 * The blocked-by links a group of moves removes: a blocker frees the issues it blocks once its
 * building ends, so work on them can start without waiting for the blocker's reading, its rework or
 * the person's review. An issue a running plan holds, as its {@code Plan} field on the board says,
 * keeps the link until the blocker is done, as {@link Blockers#doneStates} says, since nobody is
 * there to take its work back when the reading sends the blocker back. A blocker sent back to
 * building gets no link back.
 */
public final class FreedBlockers {

    private FreedBlockers() {}

    /**
     * One command per board issue that names, among its blockers, an issue whose building the
     * writes end, by the workflow alone, or, for an issue a running plan holds, one the writes move
     * into a state {@link Blockers#doneStates} names: the same blockers without those, judged on
     * the blocked issue's version. No other move changes a link, and a workflow without a building
     * or a review state removes none.
     *
     * @param board the board the moves were judged on
     * @param writes what the group writes
     * @param group the group's id, which the commands' ids continue
     * @param next the index of the first command's id in the group
     * @return the commands, in the board's order of the blocked issues; empty when none
     */
    public static List<Command> of(
            final Board board, final Writes writes, final String group, final int next) {
        // A rejecting state is closed, so no move into one ends a building.
        final StoryState states = StoryState.of(board.workflow(), List.of()).orElse(null);
        if (states == null) {
            return List.of();
        }
        final Set<String> doneStates = Blockers.doneStates(board);
        final Set<String> ended = new LinkedHashSet<>();
        final Set<String> done = new LinkedHashSet<>();
        for (final Map.Entry<String, String> move : writes.issues().entrySet()) {
            final Issue issue = board.issue(move.getKey()).orElse(null);
            if (issue == null) {
                continue;
            }
            if (states.endsBuilding(issue.state(), move.getValue())) {
                ended.add(issue.id());
            }
            if (!doneStates.contains(issue.state()) && doneStates.contains(move.getValue())) {
                done.add(issue.id());
            }
        }
        if (ended.isEmpty() && done.isEmpty()) {
            return List.of();
        }
        final List<Command> commands = new ArrayList<>();
        for (final Issue blocked : board.issues()) {
            final Set<String> freeing = ofPlan(board, blocked) ? done : ended;
            if (blocked.blockedBy().stream().noneMatch(freeing::contains)) {
                continue;
            }
            commands.add(
                    new Command.SetBlockers(
                            group + "/" + (next + commands.size()),
                            blocked.id(),
                            blocked.blockedBy().stream()
                                    .filter(id -> !freeing.contains(id))
                                    .toList(),
                            new Basis(Map.of(blocked.id(), blocked.version())),
                            Recheck.none()));
        }
        return commands;
    }

    /**
     * Whether a plan of any planner holds an issue, as its {@code Plan} field says: a plan marks
     * its issues as it is released and its end clears them. What the field names is the planner's
     * to read; any text there holds the issue. A sub-issue's empty field counts as its parent's, as
     * it is a part of that issue.
     */
    private static boolean ofPlan(final Board board, final Issue issue) {
        return issue.plan() != null
                || issue.parent() != null
                        && board.issue(issue.parent()).filter(of -> of.plan() != null).isPresent();
    }
}
