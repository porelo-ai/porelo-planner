package org.fuin.porelo.planner.core.porelo;

import java.time.Instant;
import java.util.List;
import org.fuin.porelo.planner.core.WorkOrder;
import org.fuin.porelo.planner.core.work.Offered;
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
     * Says what a key stands for that Porelo refused as used, and removes the stopped container a
     * failed Start left, where Porelo shows for certain that it never ran.
     *
     * @param project the project's name
     * @param key the offer's key
     * @param used the refusal
     * @return what the key stands for; never throws for an answer Porelo did not give
     */
    default UsedKey usedKey(
            final String project, final String key, final Refusal.CallerKeyUsed used) {
        return new UsedKey.Unsettled();
    }

    /** What a used key stands for. */
    sealed interface UsedKey {
        /**
         * A run of the offer stands or is over.
         *
         * @param container its container
         */
        record Ran(String container) implements UsedKey {}

        /** No run is known, and nothing of the failed Start stands any more. */
        record Free() implements UsedKey {}

        /**
         * No run is known, and what the failed Start left still stands.
         *
         * @param why why it was not removed
         */
        record Kept(String why) implements UsedKey {}

        /** The Start may still be under way, or Porelo did not answer readably. */
        record Unsettled() implements UsedKey {}
    }

    /**
     * One start's arguments.
     *
     * @param project the project the task starts in
     * @param offered the offer: its id is the caller key naming it, its task the order's members
     *     (repository, issues, role, mode, prompt, parameters, agent and model as the rule chose
     *     them)
     * @param rerun the task an author's rework runs again, or null for a new task
     * @param runMinutes how long the run may take, in minutes
     * @param more whether the start is called as a stream, so its steps can be read
     * @param certifiedAhead the purpose of the stock whose oldest key names the task, or null to
     *     start with no stock's key
     * @param conversation the chat of its project the new task is put into, or null for none
     * @param goesOnIn the https address of the open pull request a new task goes on in, on its
     *     branch as it stands at the forge, or null for a task on a branch of its own
     * @param display the name a person is shown for a new task, or null for none
     */
    record Offer(
            String project,
            Offered offered,
            @Nullable String rerun,
            int runMinutes,
            boolean more,
            @Nullable String certifiedAhead,
            @Nullable String conversation,
            @Nullable String goesOnIn,
            @Nullable String display) {
        /** Refuses a blank project and a run of no minutes. */
        public Offer {
            if (project.isBlank() || runMinutes < 1) {
                throw new IllegalArgumentException("A start names a project and a run");
            }
            if (goesOnIn != null && (rerun != null || offered.task().place() != null)) {
                throw new IllegalArgumentException(
                        "A start goes on in a pull request as a new task without a place");
            }
        }

        /**
         * A start of a task on a branch of its own.
         *
         * @param project the project the task starts in
         * @param offered the offer
         * @param rerun the task an author's rework runs again, or null for a new task
         * @param runMinutes how long the run may take, in minutes
         * @param more whether the start is called as a stream
         * @param certifiedAhead the purpose of the stock whose oldest key names the task, or null
         * @param conversation the chat of its project the new task is put into, or null for none
         */
        public Offer(
                final String project,
                final Offered offered,
                final @Nullable String rerun,
                final int runMinutes,
                final boolean more,
                final @Nullable String certifiedAhead,
                final @Nullable String conversation) {
            this(
                    project,
                    offered,
                    rerun,
                    runMinutes,
                    more,
                    certifiedAhead,
                    conversation,
                    null,
                    null);
        }

        /**
         * The same start with the name a person is shown for its task.
         *
         * @param name the name
         * @return the start
         */
        public Offer named(final String name) {
            return new Offer(
                    project,
                    offered,
                    rerun,
                    runMinutes,
                    more,
                    certifiedAhead,
                    conversation,
                    goesOnIn,
                    name);
        }

        /**
         * @return the key naming the offer, which the task is started and found again by
         */
        public String callerKey() {
            return offered.offer();
        }

        /**
         * @return the order's members
         */
        public WorkOrder.Task order() {
            return offered.task();
        }

        /**
         * @return the agent the order names
         */
        public String agent() {
            return order().agent();
        }

        /**
         * @return the model the order names
         */
        public String model() {
            return order().model();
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
         * Keys are left in the stock, but none whose release covers the start.
         *
         * @param project the project
         * @param purpose the stock's purpose
         * @param repository the repository not released, or null where reading the whole project is
         *     not
         */
        record NotReleased(String project, String purpose, @Nullable String repository)
                implements Refusal {
            @Override
            public String name() {
                return "NotReleased";
            }
        }

        /**
         * The chat the start names cannot be reached now, which passes by itself.
         *
         * @param detail Porelo's words
         */
        record ConversationUnreachable(String detail) implements Refusal {
            @Override
            public String name() {
                return "ConversationUnreachable";
            }
        }

        /**
         * Too little of the person's memory on the host is free now, which passes by itself.
         *
         * @param detail Porelo's words
         */
        record MemoryShort(String detail) implements Refusal {
            @Override
            public String name() {
                return "MemoryShort";
            }
        }

        /** The person's Porelo-Vault is locked, so no start is made until it is unlocked. */
        record VaultLocked() implements Refusal {
            @Override
            public String name() {
                return "VaultLocked";
            }
        }

        /**
         * The agent is not signed in on this machine, so no start of it is made until it is.
         *
         * @param agent the agent as Porelo names it
         */
        record SignInNeeded(String agent) implements Refusal {
            /** Refuses a blank agent, whose sign-in nobody could wait for. */
            public SignInNeeded {
                if (agent.isBlank()) {
                    throw new IllegalArgumentException("A sign-in is needed for an agent");
                }
            }

            @Override
            public String name() {
                return "SignInNeeded";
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
