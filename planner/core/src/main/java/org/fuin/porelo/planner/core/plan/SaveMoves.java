package org.fuin.porelo.planner.core.plan;

import java.util.List;

/**
 * The moves one save makes of the items of the plan that runs when the save begins, as the plan's
 * events of them name them: read before the save is written, so a stop after the write still knows
 * where each item came from, who moved it and why.
 *
 * @param plan the id of the plan that ran when the save began
 * @param since the plan's revision when the save began; the save's events lie above it
 * @param moves the moves, in the order the save writes them
 */
public record SaveMoves(String plan, long since, List<Move> moves) {

    /** Copies the moves and refuses a save that names no plan or moves nothing. */
    public SaveMoves {
        if (plan.isBlank() || since < 0 || moves.isEmpty()) {
            throw new IllegalArgumentException("A save's moves name their plan and move an item");
        }
        moves = List.copyOf(moves);
    }

    /**
     * One item a save moves.
     *
     * @param item the story's or issue's id
     * @param story the story of the plan's scope the item belongs to, the item itself for a story
     * @param from the state the item stood in before the save
     * @param to the state the save gives it
     * @param maker who moves it
     * @param reason why
     */
    public record Move(
            String item, String story, String from, String to, Maker maker, Reason reason) {

        /** Refuses a move that names no item, no story or no change of state. */
        public Move {
            if (item.isBlank()
                    || story.isBlank()
                    || from.isBlank()
                    || to.isBlank()
                    || from.equals(to)) {
                throw new IllegalArgumentException("A move names its item and changes its state");
            }
        }
    }
}
