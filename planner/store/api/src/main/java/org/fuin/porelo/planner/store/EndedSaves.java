package org.fuin.porelo.planner.store;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A project's ended saves, in the order they ended, each under a number of its own: whoever wants
 * to know of them reads those after the number it read last, at any time later, so a save never has
 * to ask who listens.
 */
public interface EndedSaves {

    /** The saves of a queue that keeps none. */
    EndedSaves NONE =
            new EndedSaves() {
                @Override
                public Since since(final long after) {
                    return new Since(List.of(), 0, false, Set.of(), Map.of());
                }

                @Override
                public void past(final long number) {}
            };

    /**
     * The saves that ended after a number, with what stands open at the same moment.
     *
     * @param saves the saves, in the order they ended
     * @param newest the number of the newest save that ended, 0 for none
     * @param lost whether a save after the number is kept no more, so the saves do not tell all
     * @param open the items a save waiting or being written moves: a board may show such a move
     *     before its save ended
     * @param standing the state each item stands in, or may stand in, by a save held for the
     *     person: its move is told when that save ends, while any other state of the item is not
     *     its
     */
    record Since(
            List<EndedSave> saves,
            long newest,
            boolean lost,
            Set<String> open,
            Map<String, String> standing) {

        /** Copies the saves and the items. */
        public Since {
            saves = List.copyOf(saves);
            open = Set.copyOf(open);
            standing = Map.copyOf(standing);
        }
    }

    /**
     * The saves that ended after a number, read at one moment with what is open then.
     *
     * @param after the number of the last save read, 0 for none
     * @return them
     */
    Since since(long after);

    /**
     * The number of the newest save that ended, 0 for none: asked at every look, so a queue that
     * keeps many answers it without going through them.
     *
     * @return the number
     */
    default long newest() {
        return since(Long.MAX_VALUE).newest();
    }

    /**
     * Numbers the saves to come above a number a reader has read, as after the kept saves were lost
     * with their count: a new save would else carry a number the reader takes for one read already.
     *
     * @param number the number
     */
    void past(long number);
}
