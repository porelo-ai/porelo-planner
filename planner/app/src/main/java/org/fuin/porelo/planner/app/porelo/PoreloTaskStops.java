package org.fuin.porelo.planner.app.porelo;

import java.time.Duration;
import java.util.Map;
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
        final Map<String, Object> answer;
        try {
            answer = calls.call("Stop", Map.of("task", container), LIMIT);
        } catch (final TaskRecords.Unanswered unknown) {
            // A refusal is not an answer to the question either: whether it stopped is unknown.
            return new Outcome.NoAnswer();
        }
        if (!(answer.get("outcome") instanceof String outcome)) {
            return new Outcome.NoAnswer();
        }
        return switch (outcome) {
            case "STOPPED" -> new Outcome.Stopped();
            case "HOLDS_WORK" ->
                    new Outcome.HoldsWork(
                            answer.get("detail") instanceof String detail ? detail : "");
            case "NOT_A_TASK" -> new Outcome.NotATask();
            case "NOTHING_TO_STOP" -> new Outcome.NothingToStop();
            default -> new Outcome.NoAnswer();
        };
    }
}
