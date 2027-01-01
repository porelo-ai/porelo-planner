package org.fuin.porelo.planner.store;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The states the items of one task's group stood in right before each of its writes, which the
 * record of a write names as where an item came from: an item an earlier write of the group moved
 * stood in the state that write gave it, even while the board held still shows the older one; any
 * other in the state the board shows.
 */
public final class StatesBefore {

    /** The state each item stands in after the group's writes so far, by its id. */
    private final Map<String, String> written = new HashMap<>();

    /**
     * Answers the states the items the commands move stand in right before them.
     *
     * @param board the board read right before the commands, or null when none was read
     * @param commands the commands about to be written
     * @return each moved item's state, by its id; an item whose state is not known is left out
     */
    public Map<String, String> of(final @Nullable Board board, final List<Command> commands) {
        final Map<String, String> from = new LinkedHashMap<>();
        for (final Command command : commands) {
            if (command instanceof Command.Write write) {
                for (final String id : write.writes().issues().keySet()) {
                    put(
                            from,
                            id,
                            board == null ? null : board.issue(id).map(Issue::state).orElse(null));
                }
                for (final String id : write.writes().stories().keySet()) {
                    put(
                            from,
                            id,
                            board == null ? null : board.story(id).map(Story::state).orElse(null));
                }
            } else if (command instanceof Command.SaveResult save) {
                final String id = save.issue();
                put(
                        from,
                        id,
                        board == null ? null : board.issue(id).map(Issue::state).orElse(null));
            }
        }
        return from;
    }

    /**
     * Keeps the states written commands gave their items, for the group's later writes.
     *
     * @param commands the commands written
     */
    public void wrote(final List<Command> commands) {
        for (final Command command : commands) {
            written.putAll(gives(command));
        }
    }

    /**
     * Answers for each command on its own the states the items it moves stand in right before it, a
     * command behind others of the same batch seeing what those before it gave.
     *
     * @param board the board read right before the commands, or null when none was read
     * @param commands the commands about to be written together
     * @return by a command's id each item's state, by the item's id
     */
    public static Map<String, Map<String, String>> each(
            final @Nullable Board board, final List<Command> commands) {
        final StatesBefore states = new StatesBefore();
        final Map<String, Map<String, String>> each = new LinkedHashMap<>();
        for (final Command command : commands) {
            each.put(command.id(), states.of(board, List.of(command)));
            states.wrote(List.of(command));
        }
        return each;
    }

    /**
     * Answers the state a command gives each item it moves.
     *
     * @param command the command
     * @return the states by the items' ids, none for a command that moves nothing
     */
    public static Map<String, String> gives(final Command command) {
        final Map<String, String> states = new HashMap<>();
        if (command instanceof Command.Write write) {
            states.putAll(write.writes().stories());
            states.putAll(write.writes().issues());
        } else if (command instanceof Command.SaveResult save) {
            save.result().issues().forEach(issue -> states.put(issue.id(), issue.to()));
            save.result().verdicts().forEach(verdict -> states.put(verdict.id(), verdict.to()));
        }
        return states;
    }

    private void put(
            final Map<String, String> from, final String id, final @Nullable String shown) {
        final @Nullable String state = written.containsKey(id) ? written.get(id) : shown;
        if (state != null) {
            from.putIfAbsent(id, state);
        }
    }
}
