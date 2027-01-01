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
 * @param made the story of each issue it made in one, by the issue's id
 * @param rules for a save the planner made itself, by the id of each issue it moved on, the working
 *     state whose work rule it followed; empty for any other save
 */
public record EndedSave(
        long number,
        String id,
        String caller,
        Instant at,
        Map<String, String> before,
        Map<String, String> after,
        Map<String, String> made,
        Map<String, String> rules) {

    /** Copies the states, what was made and the rules. */
    public EndedSave {
        before = Map.copyOf(before);
        after = Map.copyOf(after);
        made = Map.copyOf(made);
        rules = Map.copyOf(rules);
    }

    /**
     * A save that made no issue in a story.
     *
     * @param number its place among the project's ended saves, counted up from 1
     * @param id the save's id
     * @param caller the task whose call made it, empty for the person's
     * @param at when it ended, in UTC
     * @param before the state each item it moved stood in before it, by the item's id
     * @param after the state it left each of those items in, by the item's id
     */
    public EndedSave(
            final long number,
            final String id,
            final String caller,
            final Instant at,
            final Map<String, String> before,
            final Map<String, String> after) {
        this(number, id, caller, at, before, after, Map.of(), Map.of());
    }

    /** A save the planner did not make itself. */
    public EndedSave(
            final long number,
            final String id,
            final String caller,
            final Instant at,
            final Map<String, String> before,
            final Map<String, String> after,
            final Map<String, String> made) {
        this(number, id, caller, at, before, after, made, Map.of());
    }
}
