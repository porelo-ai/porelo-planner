package org.fuin.porelo.planner.core.porelo;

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
        CONVERSATION_UNREACHABLE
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
     */
    record Waiting(WaitsOn on, @Nullable String words) implements StartResult {
        /** A wait that what it waits on says in full. */
        public Waiting(final WaitsOn on) {
            this(on, null);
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
