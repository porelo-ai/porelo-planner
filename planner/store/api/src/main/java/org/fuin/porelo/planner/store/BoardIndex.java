package org.fuin.porelo.planner.store;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * A board's issues by id and by parent, its stories by id and by the issues they hold, and each
 * item's place on the board, so an answer finds a story's issues, an issue's stories and an issue's
 * sub-issues without walking the whole board per item.
 *
 * <p>Each half belongs to the list it is built from: the issues' half is built once per issue list
 * and held by that list, the stories' half likewise, so a board asked again, or two boards asked in
 * turn, build nothing again, and a board laid with only its stories changed keeps its issues' half.
 * No index outlives its board's lists.
 */
public final class BoardIndex {

    private final IssueSide issueSide;
    private final StorySide storySide;

    private BoardIndex(final IssueSide issueSide, final StorySide storySide) {
        this.issueSide = issueSide;
        this.storySide = storySide;
    }

    /** The issues by id and by parent, and each issue's place, built from one issue list. */
    private static final class IssueSide {
        private final Map<String, List<Issue>> issues = new HashMap<>();
        private final Map<String, List<Issue>> children = new HashMap<>();
        private final Map<Issue, Integer> places = new IdentityHashMap<>();

        private IssueSide(final List<Issue> all) {
            int place = 0;
            for (final Issue issue : all) {
                issues.computeIfAbsent(issue.id(), id -> new ArrayList<>(1)).add(issue);
                final String parent = issue.parent();
                if (parent != null) {
                    children.computeIfAbsent(parent, id -> new ArrayList<>(1)).add(issue);
                }
                places.putIfAbsent(issue, place++);
            }
        }
    }

    /** The stories by the issues they hold and by id, and each story's place, from one list. */
    private static final class StorySide {
        private final Map<String, List<Story>> stories = new HashMap<>();
        private final Map<String, List<Story>> storiesById = new HashMap<>();
        private final Map<Story, Integer> places = new IdentityHashMap<>();

        private StorySide(final List<Story> all) {
            int place = 0;
            for (final Story story : all) {
                for (final String id : new LinkedHashSet<>(story.issues())) {
                    stories.computeIfAbsent(id, key -> new ArrayList<>(1)).add(story);
                }
                storiesById.computeIfAbsent(story.id(), id -> new ArrayList<>(1)).add(story);
                places.putIfAbsent(story, place++);
            }
        }
    }

    /**
     * Answers the board's index, its halves built once per list of the board and held by it.
     *
     * @param board the board
     * @return its index
     */
    public static BoardIndex of(final Board board) {
        final List<Issue> issues = board.issues();
        final List<Story> stories = board.stories();
        // A board holds its lists as item lists; a list of another kind is indexed for this ask.
        final IssueSide issueSide =
                issues instanceof ItemList<Issue> held
                        ? held.derived(IssueSide.class, IssueSide::new)
                        : new IssueSide(issues);
        final StorySide storySide =
                stories instanceof ItemList<Story> held
                        ? held.derived(StorySide.class, StorySide::new)
                        : new StorySide(stories);
        return new BoardIndex(issueSide, storySide);
    }

    /**
     * Answers the issues of the given id, in the board's order; two when an id stands on two.
     *
     * @param id the issue's id
     * @return its issues, none when the board holds none
     */
    public List<Issue> issues(final String id) {
        return issueSide.issues.getOrDefault(id, List.of());
    }

    /**
     * Answers the stories that list the given issue id, in the board's order.
     *
     * @param id the issue's id
     * @return the stories holding it
     */
    public List<Story> stories(final String id) {
        return storySide.stories.getOrDefault(id, List.of());
    }

    /**
     * Answers the stories of the given id, in the board's order; two when an id stands on two.
     *
     * @param id the story's id
     * @return its stories, none when the board holds none
     */
    public List<Story> storiesById(final String id) {
        return storySide.storiesById.getOrDefault(id, List.of());
    }

    /**
     * Answers the issues whose parent is the given id, in the board's order.
     *
     * @param parent the parent's id
     * @return its sub-issues, one level down, none when the board holds none
     */
    public List<Issue> children(final String parent) {
        return issueSide.children.getOrDefault(parent, List.of());
    }

    /**
     * Orders the board's own stories as the board holds them, so stories found through the index
     * keep the order a walk of the board finds them in. Every caller sorts stories it found through
     * this same index; a story of another board is refused with an {@link IllegalArgumentException}
     * when compared.
     *
     * @return the order of the board's stories
     */
    public Comparator<Story> storyOrder() {
        return Comparator.comparingInt(story -> place(storySide.places, story));
    }

    /**
     * Orders the board's own issues as the board holds them, so issues found through the index keep
     * the order a walk of the board finds them in. Every caller sorts issues it found through this
     * same index; an issue of another board is refused with an {@link IllegalArgumentException}
     * when compared.
     *
     * @return the order of the board's issues
     */
    public Comparator<Issue> issueOrder() {
        return Comparator.comparingInt(issue -> place(issueSide.places, issue));
    }

    private static <T> int place(final Map<T, Integer> places, final T item) {
        final Integer place = places.get(item);
        if (place == null) {
            throw new IllegalArgumentException("Not an item of the indexed board");
        }
        return place;
    }

    /**
     * Answers the ids of the stories that list any of the given issue ids.
     *
     * @param ids issue ids, a null one skipped
     * @return the story ids, in the board's order of first sight
     */
    public Set<String> storyIds(final @Nullable String... ids) {
        final Set<String> found = new LinkedHashSet<>();
        for (final String id : ids) {
            if (id != null) {
                stories(id).forEach(story -> found.add(story.id()));
            }
        }
        return found;
    }
}
