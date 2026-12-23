package org.fuin.porelo.planner.app.porelo;

import org.fuin.porelo.planner.app.PoreloCalls;
import org.jspecify.annotations.Nullable;

/**
 * Whether this machine's Porelo judges the tools a start names. An older one drops them and answers
 * as if there were none, so what it says of them is never taken for a yes.
 */
public final class ToolSupport {

    private final ServedContracts served;

    /**
     * Asks over porelod's socket.
     *
     * @param calls the calls to porelod
     */
    public ToolSupport(final PoreloCalls calls) {
        this.served = new ServedContracts(calls);
    }

    /**
     * Asks anew, since Porelo may have been replaced.
     *
     * @return why Porelo does not judge tools, in words for the person, or null where it does
     * @throws org.fuin.porelo.planner.core.TaskRecords.Unanswered when it does not say, which is no
     *     word on its age
     */
    @Nullable String lacking() {
        return served.from("TaskControl", 1, 3)
                ? null
                : "This machine's Porelo is too old for it: TaskControl 1.3 or later is needed.";
    }
}
