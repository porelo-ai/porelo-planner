package org.fuin.porelo.planner.core;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.BoardIndex;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Story;
import org.jspecify.annotations.Nullable;

/**
 * The board a run of an issue of no story is worked on: beside the board's own stories, a story of
 * that one issue under the issue's own id, so the run is ordered, offered and followed as a story's
 * run is. The story stands for reading alone: nothing is ever written to it, the board the window
 * lists is the store's own, and a version check reads the id as the issue's. Only a tracker
 * reference can stand as such a story's id; a local directory's issue id cannot.
 */
final class NoStoryRuns {

    private NoStoryRuns() {}

    /**
     * Whether an issue of no story can be worked as a story of its own: its id is a tracker
     * reference, which a story id may be; a local directory's issue id is none, and an id of a
     * story's own shape ({@code ST} and a number) names a story, never an issue.
     *
     * @param issue the issue's id
     * @return whether it can
     */
    static boolean workable(final String issue) {
        return Ids.isReference(issue);
    }

    /**
     * The board with a story of the one issue the key names, when it is an issue no story holds
     * that can be worked as one; otherwise the board as it is: the board a new run is ordered on.
     *
     * @param board the board as the store holds it
     * @param key the story or the issue of no story a run is keyed by
     * @return the board to work the run on
     */
    static Board with(final Board board, final String key) {
        if (!BoardIndex.of(board).stories(key).isEmpty()) {
            return board;
        }
        final @Nullable Story alone = alone(board, key);
        return alone == null ? board : board.withStories(List.of(alone));
    }

    /**
     * The board with a story of its one issue for each run of an issue of no story. A run keeps its
     * story when a person has since hung the issue into a story of the board: the run stays a run
     * of no story until it ends, and the issue then stands under both.
     *
     * @param board the board as the store holds it
     * @param runs the runs of the record
     * @return the board to work the runs on
     */
    static Board with(final Board board, final Collection<Run> runs) {
        return board.withStories(List.copyOf(alone(board, runs).values()));
    }

    /**
     * The board a run is ordered on beside the runs of the record: a story of the one issue the key
     * names, as {@link #with(Board, String)} adds it, and one for each run of an issue of no story,
     * as {@link #with(Board, Collection)} adds them, the board laid once.
     *
     * @param board the board as the store holds it
     * @param key the story or the issue of no story the run is keyed by
     * @param runs the runs of the record
     * @return the board to order the run on
     */
    static Board with(final Board board, final String key, final Collection<Run> runs) {
        final Map<String, Story> added = alone(board, runs);
        if (!added.containsKey(key) && BoardIndex.of(board).stories(key).isEmpty()) {
            final @Nullable Story story = alone(board, key);
            if (story != null) {
                added.put(story.id(), story);
            }
        }
        return board.withStories(List.copyOf(added.values()));
    }

    /** The story of its one issue for each run of an issue of no story, by the story's id. */
    private static Map<String, Story> alone(final Board board, final Collection<Run> runs) {
        final Map<String, Story> added = new LinkedHashMap<>();
        for (final Run run : runs) {
            if (!run.ofNoStory() || added.containsKey(run.story())) {
                continue;
            }
            final @Nullable Story alone = alone(board, run.story());
            if (alone != null) {
                added.put(alone.id(), alone);
            }
        }
        return added;
    }

    /**
     * The board with a story of its one issue for the run, when it is a run of an issue of no
     * story, as {@link #with(Board, Collection)} makes it.
     *
     * @param board the board as the store holds it
     * @param run the run
     * @return the board to work the run on
     */
    static Board with(final Board board, final Run run) {
        return with(board, List.of(run));
    }

    /** The story of the one issue the key names, or null when it names no such issue. */
    private static @Nullable Story alone(final Board board, final String key) {
        if (!workable(key) || !board.story(key).isEmpty() || board.twice(key).isPresent()) {
            return null;
        }
        final @Nullable Issue issue = board.issue(key).orElse(null);
        if (issue == null) {
            return null;
        }
        final String priority = issue.priority();
        return new Story(
                issue.id(),
                issue.title(),
                issue.state(),
                priority == null ? "" : priority,
                issue.size(),
                List.of(issue.id()),
                "",
                issue.link(),
                true,
                null,
                List.of(),
                issue.version(),
                List.of(),
                issue.created());
    }
}
