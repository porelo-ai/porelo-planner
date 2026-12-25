package org.fuin.porelo.planner.app;

import org.fuin.porelo.contracts.daemon.common.ToolAccess;
import org.jspecify.annotations.Nullable;

/**
 * An operation a task may call, as Porelo judges the task's grant for it.
 *
 * @param name The operation's name in the planner's description, or {@code null} for reading the
 *     description itself, which is no operation.
 * @param access Whether it reads or writes, or {@code null} beside no name.
 * @param right The word of the right of the planner's own it needs, or {@code null} for none.
 */
record AgentOperation(@Nullable String name, @Nullable ToolAccess access, @Nullable String right) {

    /** Reading the description, which only proves who signed. */
    static final AgentOperation DESCRIPTION = new AgentOperation(null, null);

    /**
     * An operation that needs no right of the planner's own.
     *
     * @param name Its name.
     * @param access Whether it reads or writes.
     */
    AgentOperation(final @Nullable String name, final @Nullable ToolAccess access) {
        this(name, access, null);
    }

    AgentOperation {
        if ((name == null) != (access == null)) {
            throw new IllegalArgumentException("An operation has a name and an access, or neither");
        }
    }
}
