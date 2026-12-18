package org.fuin.porelo.planner.store;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * What a tracker shows now of a command whose answer was lost, for the caller that decides whether
 * it was written.
 *
 * @param stands whether the tracker holds all the command writes; for a create, whether the item it
 *     makes lacks nothing
 * @param unfinished whether it holds part of it that only this command's own write leaves: a move
 *     whose issue is in its new state and lacks its closing or its reason, or an item made without
 *     its place, its state or its links
 * @param comments when each comment of exactly a comment command's text was written; null when the
 *     tracker does not tell who wrote one of them, and empty for any other command
 * @param alike the ids of the items with exactly the title and text a create gives the one it
 *     makes; empty for any other command
 */
public record Sought(
        boolean stands, boolean unfinished, @Nullable List<Instant> comments, Set<String> alike) {

    /** Copies the collections. */
    public Sought {
        comments = comments == null ? null : List.copyOf(comments);
        alike = Set.copyOf(alike);
    }
}
