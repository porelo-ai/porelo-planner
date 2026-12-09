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
 */
public record GroupWritten(List<CommandWritten> commands, @Nullable Board board) {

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
