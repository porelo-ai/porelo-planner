package org.fuin.porelo.planner.app.porelo;

import java.time.Duration;
import org.fuin.porelo.contracts.daemon.taskcontrol.Operation;
import org.fuin.porelo.contracts.daemon.taskcontrol.StopAnswer;
import org.fuin.porelo.contracts.daemon.taskcontrol.StopRequest;
import org.fuin.porelo.contracts.daemon.taskcontrol.TaskControlClient;
import org.fuin.porelo.planner.app.PoreloCalls;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.porelo.TaskStops;
import org.fuin.porelo.planner.store.Ids;

/** Porelo's Stop of a task, answered as one of the outcomes the planner's rules know. */
public final class PoreloTaskStops implements TaskStops {

    /** How long a stop may take, before the factor {@code services}. */
    private static final Duration LIMIT = Duration.ofSeconds(60);

    private final PoreloCalls calls;

    /**
     * Stops over porelod's socket.
     *
     * @param calls the calls to porelod
     */
    public PoreloTaskStops(final PoreloCalls calls) {
        this.calls = calls;
    }

    @Override
    public Outcome stop(final String project, final String container) {
        // Checked before porelod is asked: no name Porelo does not take is sent.
        Ids.task(container);
        final StopAnswer answer;
        try {
            answer =
                    calls.call(
                            Operation.STOP,
                            LIMIT,
                            (porelod, limits) ->
                                    new TaskControlClient(porelod)
                                            .stop(new StopRequest(container), limits));
        } catch (final TaskRecords.Unanswered unknown) {
            // A refusal is not an answer to the question either: whether it stopped is unknown.
            return new Outcome.NoAnswer();
        }
        return switch (answer.outcome()) {
            case "STOPPED" -> new Outcome.Stopped();
            case "HOLDS_WORK" ->
                    new Outcome.HoldsWork(answer.detail() == null ? "" : answer.detail());
            case "NOT_A_TASK" -> new Outcome.NotATask();
            case "NOTHING_TO_STOP" -> new Outcome.NothingToStop();
            default -> new Outcome.NoAnswer();
        };
    }
}
