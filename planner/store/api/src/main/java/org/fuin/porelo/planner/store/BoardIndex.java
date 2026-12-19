package org.fuin.porelo.planner.store;

import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * A board's issues by id, by parent and by blocker, its stories by id and by the issues they hold,
 * and each item's place on the board, so an answer finds a story's issues, an issue's stories, an
 * issue's sub-issues and the issues waiting on it without walking the whole board per item.
 *
 * <p>Each half belongs to the list it is built from: the issues' half is built once per issue list
 * and held by that list, the stories' half likewise, so a board asked again, or two boards asked in
 * turn, build nothing again, and a board laid with only its stories changed keeps its issues' half.
 * A list a store laid from an indexed one by setting, putting in or taking out a few items lays its
 * half on the half before from those edits, so the index of a board laid with a change costs the
 * change, not the board. No index outlives its board's lists and the few laid on.
 */
public final class BoardIndex {

    private final IssueSide issueSide;
    private final StorySide storySide;

    private BoardIndex(final IssueSide issueSide, final StorySide storySide) {
        this.issueSide = issueSide;
        this.storySide = storySide;
    }

    /** The issues' kinds of key: by id, by parent, by the blockers they wait on. */
    private static final List<ItemIndex.Keys<Issue>> ISSUE_KEYS =
            List.of(
                    issue -> List.of(issue.id()),
                    issue -> issue.parent() == null ? List.of() : List.of(issue.parent()),
                    Issue::blockedBy);

    private static final int BY_ID = 0;

    private static final int BY_PARENT = 1;

    private static final int BY_BLOCKER = 2;

    /** The stories' kinds of key: by the issues they hold, each once, and by id. */
    private static final List<ItemIndex.Keys<Story>> STORY_KEYS =
            List.of(
                    story -> List.copyOf(new LinkedHashSet<>(story.issues())),
                    story -> List.of(story.id()));

    private static final int BY_ISSUE = 0;

    private static final int BY_STORY_ID = 1;

    /**
     * The issues by id, by parent and by the blockers they wait on, and each issue's place, of one
     * issue list; laid on the side of the list before from the list's edits when it can be.
     */
    private static final class IssueSide implements ItemList.Layable<Issue> {
        private final ItemIndex<Issue> index;

        private IssueSide(final ItemIndex<Issue> index) {
            this.index = index;
        }

        private static IssueSide whole(final List<Issue> all) {
            return new IssueSide(ItemIndex.whole(ISSUE_KEYS, all));
        }

        @Override
        public @Nullable Object laid(
                final ItemList<Issue> now, final List<ItemList.Edit<Issue>> edits) {
            final ItemIndex<Issue> laid = index.laid(edits);
            return laid == null ? null : new IssueSide(laid);
        }
    }

    /**
     * The stories by the issues they hold and by id, and each story's place, of one story list;
     * laid on the side of the list before from the list's edits when it can be.
     */
    private static final class StorySide implements ItemList.Layable<Story> {
        private final ItemIndex<Story> index;

        private StorySide(final ItemIndex<Story> index) {
            this.index = index;
        }

        private static StorySide whole(final List<Story> all) {
            return new StorySide(ItemIndex.whole(STORY_KEYS, all));
        }

        @Override
        public @Nullable Object laid(
                final ItemList<Story> now, final List<ItemList.Edit<Story>> edits) {
            final ItemIndex<Story> laid = index.laid(edits);
            return laid == null ? null : new StorySide(laid);
        }
    }

    /**
     * Answers the board's index, its halves built once per list of the board and held by it; a list
     * edited from an indexed one lays its half from the edits.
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
                        ? held.derived(IssueSide.class, IssueSide::whole)
                        : IssueSide.whole(issues);
        final StorySide storySide =
                stories instanceof ItemList<Story> held
                        ? held.derived(StorySide.class, StorySide::whole)
                        : StorySide.whole(stories);
        return new BoardIndex(issueSide, storySide);
    }

    /**
     * How many stories of a list carry an id, from the list's half of the index, laid from the half
     * before when it can be.
     *
     * @param stories the story list
     * @param id the story's id
     * @return how many stories carry it
     */
    static int storiesWithId(final ItemList<Story> stories, final String id) {
        return stories.derived(StorySide.class, StorySide::whole)
                .index
                .values(BY_STORY_ID, id)
                .size();
    }

    /**
     * Answers the issues of the given id, in the board's order; two when an id stands on two.
     *
     * @param id the issue's id
     * @return its issues, none when the board holds none
     */
    public List<Issue> issues(final String id) {
        return issueSide.index.values(BY_ID, id);
    }

    /**
     * Answers the stories that list the given issue id, in the board's order.
     *
     * @param id the issue's id
     * @return the stories holding it
     */
    public List<Story> stories(final String id) {
        return storySide.index.values(BY_ISSUE, id);
    }

    /**
     * Answers the stories of the given id, in the board's order; two when an id stands on two.
     *
     * @param id the story's id
     * @return its stories, none when the board holds none
     */
    public List<Story> storiesById(final String id) {
        return storySide.index.values(BY_STORY_ID, id);
    }

    /**
     * Answers the issues whose parent is the given id, in the board's order.
     *
     * @param parent the parent's id
     * @return its sub-issues, one level down, none when the board holds none
     */
    public List<Issue> children(final String parent) {
        return issueSide.index.values(BY_PARENT, parent);
    }

    /**
     * An issue with every issue below it, since a sub-issue takes its parent's worker.
     *
     * @param issue the issue's id
     * @return the ids, the issue's own among them also when the board lacks it
     */
    public Set<String> withSubIssues(final String issue) {
        final Set<String> found = new HashSet<>(Set.of(issue));
        final ArrayDeque<String> pending = new ArrayDeque<>(found);
        while (!pending.isEmpty()) {
            for (final Issue each : children(pending.remove())) {
                if (found.add(each.id())) {
                    pending.add(each.id());
                }
            }
        }
        return found;
    }

    /**
     * Answers the issues that wait on the given id as a blocker, in the board's order.
     *
     * @param blocker the blocker's id
     * @return the issues naming it among their blockers, none when the board holds none
     */
    public List<Issue> blocking(final String blocker) {
        return issueSide.index.values(BY_BLOCKER, blocker);
    }

    /**
     * Answers a story's place among the board's stories.
     *
     * @param story one of the board's own stories
     * @return its index in the board's stories
     * @throws IllegalArgumentException for a story of another board
     */
    public int place(final Story story) {
        return place(storySide.index, story);
    }

    /**
     * Answers an issue's place among the board's issues.
     *
     * @param issue one of the board's own issues
     * @return its index in the board's issues
     * @throws IllegalArgumentException for an issue of another board
     */
    public int place(final Issue issue) {
        return place(issueSide.index, issue);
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
        return Comparator.comparingInt(story -> place(storySide.index, story));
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
        return Comparator.comparingInt(issue -> place(issueSide.index, issue));
    }

    private static <T> int place(final ItemIndex<T> index, final T item) {
        final Integer place = index.place(item);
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
