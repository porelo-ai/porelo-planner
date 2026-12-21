package org.fuin.porelo.planner.analysis;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * What an analysis analyzes: one story or several, and the extension a plan adds its order through.
 *
 * @param stories the stories, at least one, each once
 * @param extension the extension, null for loose stories, which then have no order
 */
public record Scope(List<String> stories, @Nullable Extension extension) {

    /** Refuses an empty or repeated list of stories. */
    public Scope {
        stories = List.copyOf(stories);
        if (stories.isEmpty()) {
            throw new IllegalArgumentException("An analysis analyzes one story or more.");
        }
        if (stories.stream().distinct().count() != stories.size()) {
            throw new IllegalArgumentException("An analysis names each story once.");
        }
    }

    /**
     * Loose stories, without an extension.
     *
     * @param stories the stories
     */
    public Scope(final List<String> stories) {
        this(stories, null);
    }
}
