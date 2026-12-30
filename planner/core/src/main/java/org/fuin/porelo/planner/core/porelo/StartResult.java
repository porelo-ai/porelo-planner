package org.fuin.porelo.planner.core.porelo;

import java.util.List;
import org.fuin.porelo.planner.core.work.StartRefusal;
import org.jspecify.annotations.Nullable;

/** What became of the start of one offer, as the planner's answer to its order tells it. */
public sealed interface StartResult {

    /** What a start waits on while the planner asks again by itself. */
    enum WaitsOn {
        /** The person's Porelo-Vault is locked. */
        VAULT_LOCKED,
        /** The account's unattended starts are held. */
        STARTS_HELD,
        /** The stock of certified keys for the start is used up. */
        NO_CERTIFIED_KEY,
        /** Keys are left in the stock, but none whose release names the start's repository. */
        NOT_RELEASED,
        /** The plan's chat cannot be reached now. */
        CONVERSATION_UNREACHABLE,
        /** This machine's Porelo does not offer a function the start needs. */
        FUNCTION_NOT_OFFERED,
        /** Too little of the person's memory on the host is free. */
        MEMORY_SHORT,
        /** The start's agent is not signed in on this machine. */
        SIGN_IN_NEEDED
    }

    /** Start was called and has not answered, or was not called yet. */
    record Starting() implements StartResult {}

    /**
     * Porelo started the task.
     *
     * @param container the task's container
     * @param machine the machine it runs on
     */
    record Started(String container, String machine) implements StartResult {}

    /**
     * Porelo cannot start now; nothing was made, and the planner asks again.
     *
     * @param on what it waits on
     * @param words Porelo's words where they say more than what it waits on, else null
     * @param functions the missing functions, by the contract's names, for {@link
     *     WaitsOn#FUNCTION_NOT_OFFERED}, and none for any other wait
     * @param agent the agent to sign in for {@link WaitsOn#SIGN_IN_NEEDED}, and null for any other
     *     wait
     */
    record Waiting(
            WaitsOn on, @Nullable String words, List<String> functions, @Nullable String agent)
            implements StartResult {
        /**
         * Refuses a wait for a function or a sign-in that does not name it, and such a name for any
         * other wait.
         */
        public Waiting {
            functions = List.copyOf(functions);
            if (functions.isEmpty() == (on == WaitsOn.FUNCTION_NOT_OFFERED)) {
                throw new IllegalArgumentException("Only a missing function is named, and always");
            }
            if ((agent == null) == (on == WaitsOn.SIGN_IN_NEEDED)) {
                throw new IllegalArgumentException(
                        "Only the agent of a missing sign-in is named, and always");
            }
        }

        /** A wait that what it waits on says in full. */
        public Waiting(final WaitsOn on) {
            this(on, null, List.of(), null);
        }

        /** A wait with Porelo's words. */
        public Waiting(final WaitsOn on, final @Nullable String words) {
            this(on, words, List.of(), null);
        }

        /** A wait for functions this machine's Porelo does not offer. */
        public Waiting(final List<String> functions) {
            this(WaitsOn.FUNCTION_NOT_OFFERED, null, functions, null);
        }

        /**
         * A wait for an agent's sign-in.
         *
         * @param agent the agent that is not signed in
         * @return the wait
         */
        public static Waiting forSignIn(final String agent) {
            return new Waiting(WaitsOn.SIGN_IN_NEEDED, null, List.of(), agent);
        }
    }

    /**
     * The start was refused and is not asked again.
     *
     * @param refusal Porelo's name, parameters and words, or the planner's own where it starts
     *     nothing
     */
    record Refused(StartRefusal refusal) implements StartResult {}
}
