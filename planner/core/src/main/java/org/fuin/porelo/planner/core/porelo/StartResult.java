package org.fuin.porelo.planner.core.porelo;

import org.fuin.porelo.planner.core.work.StartRefusal;

/** What became of the start of one offer, as the planner's answer to its order tells it. */
public sealed interface StartResult {

    /** What a start waits on while the planner asks again by itself. */
    enum WaitsOn {
        /** The person's Porelo-Vault is locked. */
        VAULT_LOCKED,
        /** The account's unattended starts are held. */
        STARTS_HELD,
        /** The stock of certified keys for the start is used up. */
        NO_CERTIFIED_KEY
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
     */
    record Waiting(WaitsOn on) implements StartResult {}

    /**
     * The start was refused and is not asked again.
     *
     * @param refusal Porelo's name, parameters and words, or the planner's own where it starts
     *     nothing
     */
    record Refused(StartRefusal refusal) implements StartResult {}
}
