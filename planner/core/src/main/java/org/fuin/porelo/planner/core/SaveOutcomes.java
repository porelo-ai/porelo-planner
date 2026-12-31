package org.fuin.porelo.planner.core;

import java.util.List;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.ScrubbedText;
import org.fuin.porelo.planner.store.StoreException;

/** What a queue's answer is thrown on as to whoever waits for the save. */
final class SaveOutcomes {

    private SaveOutcomes() {}

    /**
     * A group the queue held after part of it was written, or may have been, as the save that
     * pushed only part.
     *
     * @param held what the queue answered
     * @return the failure, naming why the rest is held
     */
    static StoreException.PartlySaved heldInPart(final CommandOutcome.Held held) {
        return new StoreException.PartlySaved(
                "",
                List.of(),
                held.done().size()
                        + " of the save's commands were written, and the rest may stand or is held"
                        + " for the owner account: "
                        + held.why());
    }

    /**
     * Why a group was not written, in the store's own words.
     *
     * @param outcome what the queue answered
     * @return the refusal's cause or why the group is held
     */
    static String why(final CommandOutcome outcome) {
        return switch (outcome) {
            case CommandOutcome.Refused refused -> ScrubbedText.of(refused.cause().toString());
            case CommandOutcome.Held held -> held.why();
            case CommandOutcome.Done done -> "written";
        };
    }

    /**
     * A queue's refusal as it is thrown on: a runtime exception as it is and an {@code Error}
     * thrown as it is, anything else wrapped, so no cause is lost.
     *
     * @param cause what the store's call threw
     * @return the exception to throw
     */
    static RuntimeException passedOn(final Throwable cause) {
        if (cause instanceof RuntimeException runtime) {
            return runtime;
        }
        if (cause instanceof Error error) {
            throw error;
        }
        return new IllegalStateException(cause.getMessage(), cause);
    }
}
