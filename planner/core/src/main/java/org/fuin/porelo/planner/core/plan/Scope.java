package org.fuin.porelo.planner.core.plan;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The stories of a plan and their issues, in the order they joined.
 *
 * @param stories each story's issues, by the story's id
 */
public record Scope(Map<String, List<String>> stories) {

    /** No story. */
    public static final Scope EMPTY = new Scope(Map.of());

    /** Keeps the stories in their order. */
    public Scope {
        final Map<String, List<String>> kept = new LinkedHashMap<>();
        stories.forEach((story, issues) -> kept.put(story, List.copyOf(issues)));
        stories = Collections.unmodifiableMap(kept);
    }

    /**
     * Whether a story belongs to the scope.
     *
     * @param story the story's id
     * @return true when it does
     */
    public boolean holds(final String story) {
        return stories.containsKey(story);
    }

    /**
     * This scope with a story and its issues, the story's place kept when it is there already.
     *
     * @param story the story's id
     * @param issues its issues
     * @return the scope
     */
    public Scope with(final String story, final List<String> issues) {
        final Map<String, List<String>> more = new LinkedHashMap<>(stories);
        more.put(story, issues);
        return new Scope(more);
    }

    /**
     * This scope without a story.
     *
     * @param story the story's id
     * @return the scope
     */
    public Scope without(final String story) {
        final Map<String, List<String>> fewer = new LinkedHashMap<>(stories);
        fewer.remove(story);
        return new Scope(fewer);
    }
}
