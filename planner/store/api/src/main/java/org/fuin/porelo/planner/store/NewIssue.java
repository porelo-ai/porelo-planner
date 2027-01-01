package org.fuin.porelo.planner.store;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * An issue a person adds through the planner in one repository, its number given by the store.
 *
 * @param repository the name of the project's repository it belongs to
 * @param title its title, one line
 * @param mustBeTrue what must be true, the paragraph its file opens with
 * @param size its size, or null when it is not known yet
 * @param worker who works it
 * @param proposedBy the name of the caller that proposed it, or null when none did
 * @param priority its priority, or null for the store's own
 * @param story the story it is hung into last, or null for none
 * @param state its initial state for a store that creates in a state, or null for the first state
 * @param labels its topic labels, in the order of {@link TopicLabels#NAMES}; none when empty
 * @param estimateMinutes its estimate in minutes, 1 to {@link Fields#MOST_ESTIMATE}, or null for
 *     none; a store that keeps estimates writes it with the issue's other values
 * @param parts its other parts, each with its text, made with it: none is What must be true
 * @param storyPriority the priority its story is raised to with it, or null to leave the story's
 */
public record NewIssue(
        String repository,
        String title,
        String mustBeTrue,
        @Nullable String size,
        Worker worker,
        @Nullable String proposedBy,
        @Nullable String priority,
        @Nullable String story,
        @Nullable String state,
        List<String> labels,
        @Nullable Integer estimateMinutes,
        Map<TextEdit.Part, String> parts,
        @Nullable String storyPriority) {

    /**
     * Checks the repository's name, so no store resolves a path from an unchecked one, and the
     * proposer's, so none writes a line from a malformed one, and the topic labels.
     *
     * @throws IllegalArgumentException for a label outside the topic labels or named twice, an
     *     estimate out of bounds, or a part that is no other part of an issue
     */
    public NewIssue {
        Ids.name(repository);
        parts = parts.isEmpty() ? Map.of() : Map.copyOf(new EnumMap<>(parts));
        for (final TextEdit.Part part : parts.keySet()) {
            if (part == TextEdit.Part.WHAT_MUST_BE_TRUE || !part.isOf(TextEdit.Kind.ISSUE)) {
                throw new IllegalArgumentException(
                        "The part " + part + " is no other part of a new issue.");
            }
        }
        if (estimateMinutes != null
                && (estimateMinutes < 1 || estimateMinutes > Fields.MOST_ESTIMATE)) {
            throw new IllegalArgumentException(
                    "The estimate must be 1 to " + Fields.MOST_ESTIMATE + " minutes.");
        }
        labels = TopicLabels.topic(labels);
        if (proposedBy != null) {
            Ids.task(proposedBy);
        }
        if (story != null) {
            Ids.story(story);
        }
    }

    /**
     * Whether its story is still to be raised with it: one raised since is never lowered.
     *
     * @param standing the priority the story has now, or null for none
     * @return true when the story stands below the priority it is raised to
     */
    public boolean raises(final @Nullable String standing) {
        return storyPriority != null
                && standing != null
                && Story.PRIORITIES.indexOf(standing) > Story.PRIORITIES.indexOf(storyPriority);
    }

    /**
     * The change that writes the other parts into a body holding What must be true.
     *
     * @return the change, naming nothing when the issue has no other part
     */
    public TextEdit rest() {
        return new TextEdit(TextEdit.Kind.ISSUE, null, parts, EnumSet.noneOf(TextEdit.Part.class));
    }

    /**
     * A new issue that leaves its story's priority.
     *
     * @param repository the repository it belongs to
     * @param title its title
     * @param mustBeTrue what must be true
     * @param size its size, or null when unknown
     * @param worker who works it
     * @param proposedBy the name of the caller that proposed it, or null
     * @param priority its priority, or null for the store's own
     * @param story its story, or null for none
     * @param state its initial state, or null for the first state
     * @param labels its topic labels
     * @param estimateMinutes its estimate in minutes, or null for none
     * @param parts its other parts
     */
    public NewIssue(
            final String repository,
            final String title,
            final String mustBeTrue,
            final @Nullable String size,
            final Worker worker,
            final @Nullable String proposedBy,
            final @Nullable String priority,
            final @Nullable String story,
            final @Nullable String state,
            final List<String> labels,
            final @Nullable Integer estimateMinutes,
            final Map<TextEdit.Part, String> parts) {
        this(
                repository,
                title,
                mustBeTrue,
                size,
                worker,
                proposedBy,
                priority,
                story,
                state,
                labels,
                estimateMinutes,
                parts,
                null);
    }

    /**
     * A new issue with no other parts.
     *
     * @param repository the repository it belongs to
     * @param title its title
     * @param mustBeTrue what must be true
     * @param size its size, or null when unknown
     * @param worker who works it
     * @param proposedBy the name of the caller that proposed it, or null
     * @param priority its priority, or null for the store's own
     * @param story its story, or null for none
     * @param state its initial state, or null for the first state
     * @param labels its topic labels
     * @param estimateMinutes its estimate in minutes, or null for none
     */
    public NewIssue(
            final String repository,
            final String title,
            final String mustBeTrue,
            final @Nullable String size,
            final Worker worker,
            final @Nullable String proposedBy,
            final @Nullable String priority,
            final @Nullable String story,
            final @Nullable String state,
            final List<String> labels,
            final @Nullable Integer estimateMinutes) {
        this(
                repository,
                title,
                mustBeTrue,
                size,
                worker,
                proposedBy,
                priority,
                story,
                state,
                labels,
                estimateMinutes,
                Map.of());
    }

    /**
     * A new issue without an estimate.
     *
     * @param repository the repository it belongs to
     * @param title its title
     * @param mustBeTrue what must be true
     * @param size its size, or null when unknown
     * @param worker who works it
     * @param proposedBy the name of the caller that proposed it, or null
     * @param priority its priority, or null for the store's own
     * @param story its story, or null for none
     * @param state its initial state, or null for the first state
     * @param labels its topic labels
     */
    public NewIssue(
            final String repository,
            final String title,
            final String mustBeTrue,
            final @Nullable String size,
            final Worker worker,
            final @Nullable String proposedBy,
            final @Nullable String priority,
            final @Nullable String story,
            final @Nullable String state,
            final List<String> labels) {
        this(
                repository,
                title,
                mustBeTrue,
                size,
                worker,
                proposedBy,
                priority,
                story,
                state,
                labels,
                null);
    }

    /**
     * A new issue without labels.
     *
     * @param repository the repository it belongs to
     * @param title its title
     * @param mustBeTrue what must be true
     * @param size its size, or null when unknown
     * @param worker who works it
     * @param proposedBy the name of the caller that proposed it, or null
     * @param priority its priority, or null for the store's own
     * @param story its story, or null for none
     * @param state its initial state, or null for the first state
     */
    public NewIssue(
            final String repository,
            final String title,
            final String mustBeTrue,
            final @Nullable String size,
            final Worker worker,
            final @Nullable String proposedBy,
            final @Nullable String priority,
            final @Nullable String story,
            final @Nullable String state) {
        this(
                repository,
                title,
                mustBeTrue,
                size,
                worker,
                proposedBy,
                priority,
                story,
                state,
                List.of());
    }

    /**
     * A new issue in the workflow's first state.
     *
     * @param repository the repository it belongs to
     * @param title its title
     * @param mustBeTrue what must be true
     * @param size its size, or null when unknown
     * @param worker who works it
     * @param proposedBy the name of the caller that proposed it, or null
     * @param priority its priority, or null for the store's own
     * @param story its story, or null for none
     */
    public NewIssue(
            final String repository,
            final String title,
            final String mustBeTrue,
            final @Nullable String size,
            final Worker worker,
            final @Nullable String proposedBy,
            final @Nullable String priority,
            final @Nullable String story) {
        this(repository, title, mustBeTrue, size, worker, proposedBy, priority, story, null);
    }

    /**
     * A new issue without a priority or story of its own.
     *
     * @param repository the name of the project's repository it belongs to
     * @param title its title, one line
     * @param mustBeTrue what must be true
     * @param size its size, or null when it is not known yet
     * @param worker who works it
     * @param proposedBy the name of the caller that proposed it, or null when none did
     */
    public NewIssue(
            final String repository,
            final String title,
            final String mustBeTrue,
            final @Nullable String size,
            final Worker worker,
            final @Nullable String proposedBy) {
        this(repository, title, mustBeTrue, size, worker, proposedBy, null, null);
    }

    /**
     * A new issue no caller proposed.
     *
     * @param repository the name of the project's repository it belongs to
     * @param title its title, one line
     * @param mustBeTrue what must be true
     * @param size its size, or null when it is not known yet
     * @param worker who works it
     */
    public NewIssue(
            final String repository,
            final String title,
            final String mustBeTrue,
            final @Nullable String size,
            final Worker worker) {
        this(repository, title, mustBeTrue, size, worker, null);
    }

    /**
     * A new issue an agent works.
     *
     * @param repository the name of the project's repository it belongs to
     * @param title its title, one line
     * @param mustBeTrue what must be true
     * @param size its size, or null when it is not known yet
     */
    public NewIssue(
            final String repository,
            final String title,
            final String mustBeTrue,
            final @Nullable String size) {
        this(repository, title, mustBeTrue, size, Worker.AGENT);
    }

    /**
     * What a store answers for an added issue.
     *
     * @param id the id the store gave it
     * @param board the board after the save, holding it
     */
    public record Added(String id, Board board) {

        /** Checks the id. */
        public Added {
            Ids.issue(id);
        }
    }
}
