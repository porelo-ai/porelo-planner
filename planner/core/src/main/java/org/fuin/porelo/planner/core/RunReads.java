package org.fuin.porelo.planner.core;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Version;
import org.jspecify.annotations.Nullable;

/**
 * The items a step of a run is judged on, its story, the issues it is about, their sub-issues and
 * the parent of each, with what those sub-issues wait for, and the recheck its save carries over
 * them: such a save is refused only when one of these items changed since the judgment, never when
 * another issue of the story did.
 */
final class RunReads {

    private RunReads() {}

    /**
     * Answers the items a step is judged on.
     *
     * @param board the board
     * @param story the run's story
     * @param about the issues the step is about
     * @return the story's id, the issues, the parent of each and the sub-issues of them all, with
     *     every issue a sub-issue waits for, sorted
     */
    static Set<String> of(final Board board, final String story, final Set<String> about) {
        final Set<String> ids = new TreeSet<>(whole(board, story, about));
        ids.addAll(waitedFor(board, ids));
        return ids;
    }

    /**
     * The issues the sub-issues among those given wait for, directly or through others: a parent
     * goes on before a sub-issue that waits for it, so that order is read with it.
     */
    private static Set<String> waitedFor(final Board board, final Set<String> ids) {
        final Set<String> found = new TreeSet<>();
        final ArrayDeque<Issue> open = new ArrayDeque<>();
        ids.stream()
                .flatMap(id -> board.issue(id).stream())
                .filter(issue -> issue.parent() != null)
                .forEach(open::add);
        while (!open.isEmpty()) {
            for (final String id : open.remove().blockedBy()) {
                if (found.add(id)) {
                    board.issue(id).ifPresent(open::add);
                }
            }
        }
        return found;
    }

    /** The items read whole, of which every change counts. */
    private static Set<String> whole(
            final Board board, final String story, final Set<String> about) {
        final Set<String> family = new TreeSet<>(about);
        for (final String id : about) {
            board.issue(id).map(Issue::parent).ifPresent(family::add);
        }
        final Set<String> ids = new TreeSet<>(family);
        ids.add(story);
        for (final Issue issue : board.issues()) {
            final String parent = issue.parent();
            if (parent != null && family.contains(parent)) {
                ids.add(issue.id());
            }
        }
        return ids;
    }

    /**
     * Answers the recheck of a step's save: the store reads every item the judgment read afresh, in
     * the same read as the save's targets, and the save is refused naming each item changed.
     *
     * @param judged the board the step was judged on
     * @param story the run's story
     * @param about the issues the step is about
     * @return the recheck
     */
    static Recheck recheck(final Board judged, final String story, final Set<String> about) {
        return new Recheck(
                Set.of(Recheck.Need.STORY_ISSUES, Recheck.Need.PARENT),
                of(judged, story, about),
                dependencies -> unchanged(judged, dependencies.board(), story, about));
    }

    /**
     * Refuses when an item the judgment read differs on the board read afresh, or when the items it
     * would read there differ: a sub-issue attached since is named with them, so it is read again
     * before the step is judged once more.
     *
     * @param judged the board the step was judged on
     * @param now the board read afresh
     * @param story the run's story
     * @param about the issues the step is about
     * @throws StoreException.Changed naming every such item
     */
    static void unchanged(
            final Board judged, final Board now, final String story, final Set<String> about) {
        final Set<String> whole = new TreeSet<>(whole(judged, story, about));
        whole.addAll(whole(now, story, about));
        final Set<String> ids = new TreeSet<>(of(judged, story, about));
        ids.addAll(of(now, story, about));
        // Of an issue read only for the order, what it waits for counts and nothing else.
        final List<String> changed =
                ids.stream()
                        .filter(
                                id ->
                                        whole.contains(id)
                                                ? !Objects.equals(
                                                        version(judged, id), version(now, id))
                                                : !blockers(judged, id).equals(blockers(now, id)))
                        .toList();
        if (!changed.isEmpty()) {
            throw new StoreException.Changed(changed);
        }
    }

    private static Set<String> blockers(final Board board, final String id) {
        return board.issue(id).map(issue -> Set.copyOf(issue.blockedBy())).orElse(Set.of());
    }

    private static @Nullable Version version(final Board board, final String id) {
        return board.issue(id)
                .map(Issue::version)
                .or(() -> board.story(id).map(Story::version))
                .orElse(null);
    }
}
