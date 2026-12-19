package org.fuin.porelo.planner.core;

import org.fuin.porelo.planner.store.Board;

/**
 * Sends a refused save again that belongs to whoever works on a story, not to the person: only its
 * owner can tell whether it may still be sent, and what the board is after it.
 */
public interface OwnerResave {

    /**
     * Tells whether the owner can send the save again.
     *
     * @param group the id of the refused save's command group
     * @return true when it can be sent again
     */
    boolean resavable(String group);

    /**
     * Has the owner send the save again, on the board as it stands now.
     *
     * @param group the id of the refused save's command group
     * @return the board after the save
     * @throws WorkRefusal when the owner keeps no such save any more, or refuses it judged again
     * @throws org.fuin.porelo.planner.store.StoreException the store's refusal as it gave it
     */
    Board resave(String group);
}
