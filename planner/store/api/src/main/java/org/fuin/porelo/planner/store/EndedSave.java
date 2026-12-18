package org.fuin.porelo.planner.store;

import java.time.Instant;
import java.util.Map;

/**
 * A save that ended, with what it moved: whoever reads the saves learns from it alone where each
 * item came from and who moved it.
 *
 * @param number its place among the project's ended saves, counted up from 1
 * @param id the save's id
 * @param caller the task whose call made it, {@code task:<project>:<task>}, empty for the person's;
 *     a label the saves themselves give no meaning
 * @param at when it ended, in UTC
 * @param before the state each item it moved stood in before it, by the item's id
 * @param after the state it left each of those items in, by the item's id
 */
public record EndedSave(
        long number,
        String id,
        String caller,
        Instant at,
        Map<String, String> before,
        Map<String, String> after) {

    /** Copies the states. */
    public EndedSave {
        before = Map.copyOf(before);
        after = Map.copyOf(after);
    }
}
