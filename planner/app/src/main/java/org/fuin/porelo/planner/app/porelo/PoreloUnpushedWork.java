package org.fuin.porelo.planner.app.porelo;

import java.time.Duration;
import org.fuin.porelo.contracts.daemon.taskcare.Operation;
import org.fuin.porelo.contracts.daemon.taskcare.TaskCareClient;
import org.fuin.porelo.contracts.daemon.taskcare.WorkHeldAnswer;
import org.fuin.porelo.contracts.daemon.taskcare.WorkHeldRequest;
import org.fuin.porelo.planner.app.PoreloCalls;
import org.fuin.porelo.planner.core.UnpushedWork;
import org.fuin.porelo.planner.store.Ids;

/** What a task holds that never reached its gate, as Porelo's WorkHeld answers it. */
public final class PoreloUnpushedWork implements UnpushedWork {

    /** How long one answer may take, before the factor {@code services}. */
    private static final Duration LIMIT = Duration.ofSeconds(60);

    private final PoreloCalls calls;

    /**
     * Asks over porelod's socket.
     *
     * @param calls the calls to porelod
     */
    public PoreloUnpushedWork(final PoreloCalls calls) {
        this.calls = calls;
    }

    @Override
    public boolean none(final String container) {
        Ids.task(container);
        final WorkHeldAnswer held =
                calls.call(
                        Operation.WORK_HELD,
                        LIMIT,
                        (porelod, limits) ->
                                new TaskCareClient(porelod)
                                        .workHeld(new WorkHeldRequest(container), limits));
        // Counts of a workspace nobody could look into say nothing.
        return held.readable() && held.changedFiles() == 0 && held.unpushedCommits() == 0;
    }
}
