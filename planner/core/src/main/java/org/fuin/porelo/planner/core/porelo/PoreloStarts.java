package org.fuin.porelo.planner.core.porelo;

import java.time.Instant;
import java.util.List;
import org.fuin.porelo.planner.core.WorkOrder;
import org.jspecify.annotations.Nullable;

/** Porelo's Start, called once per offer. */
public interface PoreloStarts {

    /**
     * Starts one offer's task.
     *
     * @param offer what to start
     * @return what became of it; never throws for an answer Porelo did not give
     */
    Outcome start(Offer offer);

    /**
     * One start's arguments.
     *
     * @param project the project the task starts in
     * @param order the order's members: repository, issues, role, mode, prompt, parameters, agent
     *     and model as the rule chose them
     * @param callerKey the key naming this offer, 1 to 200 characters
     * @param runMinutes how long the run may take, in minutes
     * @param more whether the start is called as a stream, so a certification may be asked on it
     * @param certifiedAhead the purpose of the stock whose oldest key names the task, or null to
     *     start as before
     */
    record Offer(
            String project,
            WorkOrder.Task order,
            String callerKey,
            int runMinutes,
            boolean more,
            @Nullable String certifiedAhead) {
        /** Refuses a blank project or key and a run of no minutes. */
        public Offer {
            if (project.isBlank() || callerKey.isBlank() || runMinutes < 1) {
                throw new IllegalArgumentException("A start names a project, a key and a run");
            }
        }

        /**
         * @return the agent the order names
         */
        public String agent() {
            return order.agent();
        }

        /**
         * @return the model the order names
         */
        public String model() {
            return order.model();
        }
    }

    /** What became of a start. */
    sealed interface Outcome {
        /**
         * The task started.
         *
         * @param container the container Porelo made
         */
        record Started(String container) implements Outcome {}

        /**
         * Porelo refused; nothing was made, or the key is spent where the refusal says.
         *
         * @param refusal the refusal
         */
        record Refused(Refusal refusal) implements Outcome {}

        /** Porelo did not answer: the start's fate is unknown and is found by its caller key. */
        record NoAnswer() implements Outcome {}
    }

    /** Porelo's refusal of a start, by name with its parameters. */
    sealed interface Refusal {
        /**
         * @return the refusal's name as Porelo gives it
         */
        String name();

        /**
         * A task holds the caller key.
         *
         * @param task that task's container name
         * @param startedAt when it started
         * @param ended whether it has ended or was removed
         */
        record CallerKeyUsed(String task, Instant startedAt, boolean ended) implements Refusal {
            @Override
            public String name() {
                return "CallerKeyUsed";
            }
        }

        /**
         * The account's unattended starts are held.
         *
         * @param holds what holds them
         */
        record StartsHeld(List<StartsHolds.Hold> holds) implements Refusal {
            /** Keeps the holds. */
            public StartsHeld {
                holds = List.copyOf(holds);
            }

            @Override
            public String name() {
                return "StartsHeld";
            }
        }

        /**
         * No certified key of the purpose is left.
         *
         * @param project the project
         * @param purpose the stock's purpose
         */
        record NoCertifiedKey(String project, String purpose) implements Refusal {
            @Override
            public String name() {
                return "NoCertifiedKey";
            }
        }

        /**
         * Any other refusal, kept as given.
         *
         * @param name its name
         * @param parameters its parameters in Porelo's order
         * @param detail Porelo's words
         */
        record Other(String name, List<Parameter> parameters, String detail) implements Refusal {
            /** Keeps the parameters. */
            public Other {
                parameters = List.copyOf(parameters);
            }
        }
    }

    /**
     * One named parameter of a refusal.
     *
     * @param name its name
     * @param value its value as text
     */
    record Parameter(String name, String value) {}
}
