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
import org.fuin.porelo.planner.store.WorkRule;
import org.fuin.porelo.planner.store.Writes;

/**
 * The blocked-by links a group of moves removes: a blocker frees the issues it blocks once its
 * building ends, so work on them can start without waiting for the blocker's reading, its rework or
 * the person's review. A blocker sent back to building gets no link back.
 */
public final class FreedBlockers {

    private FreedBlockers() {}

    /**
     * One command per board issue that names, among its blockers, an issue the writes move out of
     * the building rule's working state into that rule's {@code then} or {@code done}: the same
     * blockers without the moved ones, judged on the blocked issue's version. No other move changes
     * a link.
     *
     * @param board the board the moves were judged on
     * @param writes what the group writes
     * @param group the group's id, which the commands' ids continue
     * @param next the index of the first command's id in the group
     * @return the commands, in the board's order of the blocked issues; empty when none
     */
    public static List<Command> of(
            final Board board, final Writes writes, final String group, final int next) {
        final Map<String, WorkRule> rules = WorkRules.check(board.workflow(), board.work()).rules();
        final Set<String> ended = new LinkedHashSet<>();
        for (final Map.Entry<String, String> move : writes.issues().entrySet()) {
            final Issue issue = board.issue(move.getKey()).orElse(null);
            if (issue == null) {
                continue;
            }
            final WorkRule rule = rules.get(issue.state());
            if (rule != null
                    && building(board, issue.state(), rule)
                    && (move.getValue().equals(rule.then())
                            || move.getValue().equals(rule.done()))) {
                ended.add(issue.id());
            }
        }
        if (ended.isEmpty()) {
            return List.of();
        }
        final List<Command> commands = new ArrayList<>();
        for (final Issue blocked : board.issues()) {
            if (blocked.blockedBy().stream().noneMatch(ended::contains)) {
                continue;
            }
            commands.add(
                    new Command.SetBlockers(
                            group + "/" + (next + commands.size()),
                            blocked.id(),
                            blocked.blockedBy().stream().filter(id -> !ended.contains(id)).toList(),
                            new Basis(Map.of(blocked.id(), blocked.version())),
                            Recheck.none()));
        }
        return commands;
    }

    /** Whether the rule of the working state is the building rule, whose blockers hold. */
    private static boolean building(final Board board, final String state, final WorkRule rule) {
        return rule.result() == null
                && rule.role().pushesWork()
                && WorkProposal.blockersHold(board, state);
    }
}
