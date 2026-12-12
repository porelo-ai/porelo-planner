package org.fuin.porelo.planner.app;

import java.util.List;

/**
 * What a board answer's rows changed against the rows of the answer they were laid on, so a change
 * is taken from the rows a frame changed and not from comparing every row. It travels beside the
 * answer, since the answer's record copies its lists into plain ones.
 *
 * @param before the rows they were laid on, the list itself, compared by identity
 * @param changed the rows that differ from those before or are new, in their order
 * @param removed the ids of the rows before that are gone, in the order before
 * @param reordered whether the rows' ids stand in another order than before
 * @param <T> the rows' type
 */
record LaidRows<T>(List<T> before, List<T> changed, List<String> removed, boolean reordered) {

    /** Copies the changed rows and the removed ids, and keeps the rows before as they are. */
    LaidRows {
        changed = List.copyOf(changed);
        removed = List.copyOf(removed);
    }

    /** Whether the rows change none of those before. */
    boolean none() {
        return changed.isEmpty() && removed.isEmpty() && !reordered;
    }
}
