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
 * @param owners the agent whose lane works each repository, by the repository's name, frozen at the
 *     plan's start; a repository it does not name is a lane of its own
 * @param used per story, by its id, what splits of the plan's assistant added
 */
public record Bounds(
        Instant end,
        long tokens,
        Map<String, Long> perModel,
        Map<String, StoryBound> storyBounds,
        Map<String, String> owners,
        Map<String, StoryUsed> used) {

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

    /**
     * What splits added to a story, as the tracker took it.
     *
     * @param issues how many issues
     * @param minutes the minutes they were estimated at
     */
    public record StoryUsed(long issues, long minutes) {

        /** Nothing added yet. */
        public static final StoryUsed NONE = new StoryUsed(0, 0);

        /** Refuses less than nothing. */
        public StoryUsed {
            if (issues < 0 || minutes < 0) {
                throw new IllegalArgumentException("What a story used is not negative");
            }
        }

        /**
         * What is used with more on top.
         *
         * @param moreIssues how many issues more
         * @param moreMinutes how many minutes more
         * @return the sum
         */
        public StoryUsed plus(final long moreIssues, final long moreMinutes) {
            return new StoryUsed(
                    Math.addExact(issues, moreIssues), Math.addExact(minutes, moreMinutes));
        }
    }

    /** Refuses a usage bound below 1 and keeps the maps in their order. */
    public Bounds {
        if (tokens < 1) {
            throw new IllegalArgumentException("A plan's usage bound is above 0");
        }
        perModel = Collections.unmodifiableMap(new LinkedHashMap<>(perModel));
        storyBounds = Collections.unmodifiableMap(new LinkedHashMap<>(storyBounds));
        owners = Collections.unmodifiableMap(new LinkedHashMap<>(owners));
        used = Collections.unmodifiableMap(new LinkedHashMap<>(used));
    }

    /**
     * Bounds of which nothing is used yet.
     *
     * @param end when the plan ends
     * @param tokens the usage bound
     * @param perModel the usage bound per model
     * @param storyBounds per story what the assistant may add
     * @param owners the agent whose lane works each repository
     */
    public Bounds(
            final Instant end,
            final long tokens,
            final Map<String, Long> perModel,
            final Map<String, StoryBound> storyBounds,
            final Map<String, String> owners) {
        this(end, tokens, perModel, storyBounds, owners, Map.of());
    }

    /**
     * What a story used of its bound.
     *
     * @param story the story's id
     * @return what splits added to it
     */
    public StoryUsed usedOf(final String story) {
        return used.getOrDefault(story, StoryUsed.NONE);
    }

    /**
     * The bounds after a split added an issue to a story.
     *
     * @param story the story's id
     * @param minutes the issue's estimate
     * @return the bounds
     */
    Bounds withAdded(final String story, final long minutes) {
        final Map<String, StoryUsed> after = new LinkedHashMap<>(used);
        after.put(story, usedOf(story).plus(1, minutes));
        return new Bounds(end, tokens, perModel, storyBounds, owners, after);
    }

    /**
     * Bounds without owners: each repository is a lane of its own.
     *
     * @param end when the plan ends
     * @param tokens the usage bound
     * @param perModel the usage bound per model
     * @param storyBounds per story what the assistant may add
     */
    public Bounds(
            final Instant end,
            final long tokens,
            final Map<String, Long> perModel,
            final Map<String, StoryBound> storyBounds) {
        this(end, tokens, perModel, storyBounds, Map.of());
    }

    /**
     * The lane of a repository: the agent responsible for it, else the repository itself.
     *
     * @param repository the repository's name
     * @return the lane's name
     */
    public String laneOf(final String repository) {
        return owners.getOrDefault(repository, repository);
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
