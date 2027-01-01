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
 * @param text its text, empty where it is kept with an analysis, as agents are given it read anew
 * @param whole whether its issues are known to be all it has
 */
public record Story(
        String id, String title, String version, List<Issue> issues, String text, boolean whole) {

    /** Keeps its list as it is. */
    public Story {
        issues = List.copyOf(issues);
    }

    /**
     * A story without its text, whose issues may not be all.
     *
     * @param id the story's id
     * @param title its title
     * @param version the version the board shows
     * @param issues its issues
     */
    public Story(
            final String id, final String title, final String version, final List<Issue> issues) {
        this(id, title, version, issues, "", false);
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
     * @param exact its estimate as the board holds it where that is no whole number, else null
     */
    public record Issue(
            String id,
            String title,
            String repository,
            String text,
            @Nullable String size,
            @Nullable Integer estimate,
            String version,
            @Nullable Double exact) {

        /**
         * An issue whose estimate is a whole number, or that has none.
         *
         * @param id the issue's id
         * @param title its title
         * @param repository the repository it is built in
         * @param text its text
         * @param size its size, null when it has none
         * @param estimate its estimate in minutes, null when it has none
         * @param version the version the board shows
         */
        public Issue(
                final String id,
                final String title,
                final String repository,
                final String text,
                final @Nullable String size,
                final @Nullable Integer estimate,
                final String version) {
            this(id, title, repository, text, size, estimate, version, null);
        }
    }
}
