package org.fuin.porelo.planner.store;

import java.util.HashSet;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * What became of the commands of one write, each answered on its own, in the order they were given.
 *
 * @param commands what became of each command, one for each, in order
 * @param board the board after the write, built from what the write's own answer read back, or null
 *     when the caller reads the items written itself
 * @param storyLeft whether the tracker did not write the state of a story whose issue the write
 *     moved, made or added, though that stands
 */
public record GroupWritten(
        List<CommandWritten> commands, @Nullable Board board, boolean storyLeft) {

    /**
     * What a write of a store that writes no story after its issues came to.
     *
     * @param commands the outcomes
     * @param board the board after the write, or null
     */
    public GroupWritten(final List<CommandWritten> commands, final @Nullable Board board) {
        this(commands, board, false);
    }

    /** Copies the outcomes; refuses a command answered twice. */
    public GroupWritten {
        commands = List.copyOf(commands);
        final var ids = new HashSet<String>();
        for (final CommandWritten each : commands) {
            if (!ids.add(each.command())) {
                throw new IllegalArgumentException("A command is answered once in a write.");
            }
        }
    }
}
