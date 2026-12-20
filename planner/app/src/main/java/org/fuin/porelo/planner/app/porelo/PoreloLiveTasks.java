package org.fuin.porelo.planner.app.porelo;

import java.util.Set;
import org.fuin.porelo.planner.app.PoreloCalls;
import org.fuin.porelo.planner.core.porelo.LiveTasks;

/** The tasks porelod lists now; one it removed is gone, whatever its records still say of it. */
public final class PoreloLiveTasks implements LiveTasks {

    private final PoreloCalls calls;

    /**
     * Asks over porelod's socket.
     *
     * @param calls the calls to porelod
     */
    public PoreloLiveTasks(final PoreloCalls calls) {
        this.calls = calls;
    }

    @Override
    public Set<String> names(final String project) {
        return ListedTasks.read(calls, project).names();
    }
}
