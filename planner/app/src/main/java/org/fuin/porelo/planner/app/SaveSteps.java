package org.fuin.porelo.planner.app;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.Traces;

/**
 * Tells each write of a group as one step: under the call that waits for it, or, for one written
 * later, as a trace of its own linked to the call that queued it.
 */
final class SaveSteps {

    private final Map<String, Object> queuedAt = new ConcurrentHashMap<>();

    /**
     * Notes where a group was queued.
     *
     * @param group the group's id
     */
    void queued(final String group) {
        final Object here = Traces.here();
        if (here != null) {
            queuedAt.put(group, here);
        }
    }

    /**
     * Forgets a group that is written no more.
     *
     * @param group the group's id
     */
    void ended(final String group) {
        queuedAt.remove(group);
    }

    /**
     * Tells a write.
     *
     * @param group the group's id
     * @param write writes it
     * @return how it ended
     */
    CommandOutcome written(final String group, final Supplier<CommandOutcome> write) {
        return Traces.during(
                Traces.Kind.SAVE,
                "planner.save",
                step -> {
                    step.linked(queuedAt.get(group));
                    final CommandOutcome outcome = write.get();
                    switch (outcome) {
                        case CommandOutcome.Done done -> {}
                        case CommandOutcome.Refused refused -> step.failed(name(refused.cause()));
                        case CommandOutcome.Held held -> step.failed("Held");
                    }
                    return outcome;
                });
    }

    private static String name(final Throwable cause) {
        return cause instanceof WorkRefusal refusal
                ? refusal.name()
                : cause.getClass().getSimpleName();
    }
}
