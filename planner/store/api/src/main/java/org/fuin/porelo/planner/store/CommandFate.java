package org.fuin.porelo.planner.store;

/**
 * What a queue knows of one command of a group it took, asked by the command's id.
 *
 * @param state where it stands
 * @param made the item a create made, empty for none or where the queue does not keep it
 * @param words why it does not stand, in one plain sentence; empty where the queue tells no reason
 */
public record CommandFate(State state, String made, String words) {

    /** Where a command stands. */
    public enum State {
        /** Written. */
        STANDS,
        /** Refused, or never sent behind one that was: surely nothing of it is written. */
        REFUSED,
        /** Not written yet, and still to be sent. */
        WAITS,
        /** It may be written, and the tracker may not show it yet. */
        UNSEEN,
        /** It may be written, and what the tracker shows now tells. */
        HELD
    }
}
