package org.fuin.porelo.planner.core;

import org.fuin.porelo.planner.store.Board;

/** Refuses work on an item its board holds back. */
public final class BoardHolds {

    private BoardHolds() {}

    /**
     * Refuses work on an item the board holds back: its id names two items, or a warning about its
     * state, parent, waits or id stands on it.
     *
     * @param board the board
     * @param id the story's or the issue's id
     * @param from the state the work would start from, or empty
     * @param to the working state
     * @throws WorkRefusal when the board holds the item back
     */
    public static void unlessFree(
            final Board board, final String id, final String from, final String to) {
        final java.util.Optional<String> held = board.holdsWork(id);
        if (held.isPresent()) {
            throw WorkRefusal.notAllowed(from, to, held.get());
        }
    }
}
