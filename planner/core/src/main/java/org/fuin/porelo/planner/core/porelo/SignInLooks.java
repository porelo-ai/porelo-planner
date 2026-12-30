package org.fuin.porelo.planner.core.porelo;

import java.util.Map;

/**
 * How the agents of this machine are signed in, asked without starting anything, so a start that
 * waits for its agent's sign-in takes nothing on the board and is not sent.
 */
@FunctionalInterface
public interface SignInLooks {

    /** Knows of no agent, so each start that waits is tried again. */
    SignInLooks NONE = () -> new Look.Answered(Map.of());

    /**
     * Asks once for every agent.
     *
     * @return what Porelo says; never throws for an answer Porelo did not give
     */
    Look look();

    /** What Porelo says of one agent. */
    enum State {
        /** It is signed in with none of its providers, so each of its starts would be refused. */
        SIGNED_OUT,
        /** It is signed in with one of its providers, which need not be the one a start uses. */
        SIGNED_IN,
        /** The Porelo-Vault is locked, so nobody knows. */
        VAULT_LOCKED,
        /** Porelo cannot judge any of its providers. */
        CANNOT_SAY,
        /** Porelo does not list the agent. */
        NOT_LISTED
    }

    /** What Porelo says of the agents' sign-ins. */
    sealed interface Look {

        /**
         * Porelo answered.
         *
         * @param agents what it says of each agent it lists, by the agent's name
         */
        record Answered(Map<String, State> agents) implements Look {
            /** Keeps the answers. */
            public Answered {
                agents = Map.copyOf(agents);
            }

            /**
             * What it says of one agent.
             *
             * @param agent the agent
             * @return its state
             */
            public State of(final String agent) {
                return agents.getOrDefault(agent, State.NOT_LISTED);
            }
        }

        /** Porelo did not answer, so every start that waits goes on waiting. */
        record Unanswered() implements Look {}
    }
}
