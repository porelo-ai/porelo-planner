package org.fuin.porelo.planner.core.plan;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A plan's bounds: its end, its usage in tokens in total and per model, and per story how many
 * issues and minutes the assistant may add.
 *
 * @param end when the plan ends at the latest
 * @param tokens the usage bound in tokens, cache reads included
 * @param perModel the usage bound per model, by the model's name
 * @param storyBounds per story, by its id, what the assistant may add
 */
public record Bounds(
        Instant end, long tokens, Map<String, Long> perModel, Map<String, StoryBound> storyBounds) {

    /**
     * What the assistant may add to a story.
     *
     * @param issues how many issues
     * @param minutes how many minutes
     */
    public record StoryBound(int issues, int minutes) {

        /** Refuses a negative bound. */
        public StoryBound {
            if (issues < 0 || minutes < 0) {
                throw new IllegalArgumentException("A story's bound is not negative");
            }
        }
    }

    /** Refuses a usage bound below 1 and keeps the maps in their order. */
    public Bounds {
        if (tokens < 1) {
            throw new IllegalArgumentException("A plan's usage bound is above 0");
        }
        perModel = Collections.unmodifiableMap(new LinkedHashMap<>(perModel));
        storyBounds = Collections.unmodifiableMap(new LinkedHashMap<>(storyBounds));
    }

    /**
     * Bounds of an end and a total alone.
     *
     * @param end when the plan ends
     * @param tokens the usage bound
     * @return the bounds
     */
    public static Bounds of(final Instant end, final long tokens) {
        return new Bounds(end, tokens, Map.of(), Map.of());
    }
}
