package org.fuin.porelo.planner.core;

/** Whoever the saves a stop of the planner left waiting belong to, told once they ended. */
public interface SaveOwners {

    /**
     * Settles what the save belongs to, now that the queue ended it, written or not.
     *
     * @param save the save's id
     */
    void saveEnded(String save);

    /** Settles what else waited for the saves left, once every one of them ended; never throws. */
    void settleMarks();
}
