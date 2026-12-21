package org.fuin.porelo.planner.analysis;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * A story of an analysis, as the board shows it.
 *
 * @param id the story's id
 * @param title its title
 * @param version the version the board shows
 * @param issues its issues
 */
public record Story(String id, String title, String version, List<Issue> issues) {

    /** Keeps its list as it is. */
    public Story {
        issues = List.copyOf(issues);
    }

    /**
     * An issue of a story.
     *
     * @param id the issue's id
     * @param title its title
     * @param repository the repository it is built in
     * @param text its text
     * @param size its size, null when it has none
     * @param estimate its estimate in minutes, null when it has none
     * @param version the version the board shows
     */
    public record Issue(
            String id,
            String title,
            String repository,
            String text,
            @Nullable String size,
            @Nullable Integer estimate,
            String version) {}
}
