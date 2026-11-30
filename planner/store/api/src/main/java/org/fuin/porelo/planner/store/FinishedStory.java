package org.fuin.porelo.planner.store;

import java.net.URI;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * A current completion used to assemble release notes without depending on a store's format.
 *
 * @param id the story's id
 * @param title its title
 * @param link where a person reads it, or null when unknown
 * @param closedAt when it was closed as completed
 */
public record FinishedStory(String id, String title, @Nullable URI link, Instant closedAt) {

    /** Refuses a completion whose identity or time cannot be used in a release. */
    public FinishedStory {
        Ids.story(id);
        Objects.requireNonNull(closedAt);
    }

    /**
     * Selects completions after the whole UTC day and makes equal times deterministic.
     *
     * @param stories current completions, including any hidden from the ordinary board
     * @param after the excluded UTC day
     * @return the matching stories, oldest completion first and then by id
     */
    public static List<FinishedStory> after(
            final List<FinishedStory> stories, final LocalDate after) {
        return stories.stream()
                .filter(
                        story ->
                                story.closedAt()
                                        .atOffset(ZoneOffset.UTC)
                                        .toLocalDate()
                                        .isAfter(after))
                .sorted(
                        Comparator.comparing(FinishedStory::closedAt)
                                .thenComparing(FinishedStory::id))
                .toList();
    }
}
