package org.fuin.porelo.planner.app;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.fuin.porelo.planner.core.StoryRules;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.SaveOrder;
import org.fuin.porelo.planner.store.Touched;
import org.jspecify.annotations.Nullable;

/**
 * Names what a request of a save written on the call touches, before the save is judged and its
 * commands are made: by these names it waits for the earlier saves of its items. Also tells the
 * versions such a save is judged on once its turn came.
 */
final class SaveNames {

    private SaveNames() {}

    /** The names of a save that writes these items alone. */
    static SaveOrder.Names items(final Board board, final Collection<String> items) {
        return Touched.asked(items, board);
    }

    /** The names of moves of issues, each of which moves the stories that hold it too. */
    static SaveOrder.Names moves(final Board board, final Collection<String> issues) {
        final Set<String> written = new LinkedHashSet<>(issues);
        written.addAll(StoryRules.holding(board, Set.copyOf(issues)));
        return items(board, written);
    }

    /** The names of an issue's new fields, whose priority may raise the stories that hold it. */
    static SaveOrder.Names fields(final Board board, final String issue, final Fields fields) {
        final Set<String> written = new LinkedHashSet<>(Set.of(issue));
        if (fields.named().contains(Fields.Field.PRIORITY)) {
            written.addAll(StoryRules.holding(board, Set.of(issue)));
        }
        return items(board, written);
    }

    /** The names of a story's new issues, the stories they leave included. */
    static SaveOrder.Names storyIssues(
            final Board board, final String story, final List<String> issues) {
        return items(
                board,
                Touched.by(
                        List.of(
                                new Command.SetStoryIssues(
                                        "asked/0", story, issues, Basis.of(board), Recheck.none())),
                        board));
    }

    /** The names of a new story over issues that stand: those and the stories they leave. */
    static SaveOrder.Names newStory(final Board board, final List<String> issues) {
        final Set<String> written = new LinkedHashSet<>(issues);
        written.addAll(StoryRules.holding(board, Set.copyOf(issues)));
        issues.forEach(id -> board.issue(id).map(Issue::parent).ifPresent(written::add));
        return items(board, written);
    }

    /** The names of several parts written as one save: all they write and all they read. */
    static SaveOrder.Names all(final Collection<SaveOrder.Names> parts) {
        final Set<String> written = new LinkedHashSet<>();
        final Set<String> read = new LinkedHashSet<>();
        for (final SaveOrder.Names part : parts) {
            written.addAll(part.written());
            read.addAll(part.read());
        }
        read.removeAll(written);
        return new SaveOrder.Names(written, read);
    }

    /** The names of an issue's new blockers, both ends of each link. */
    static SaveOrder.Names blockers(
            final Board board, final String issue, final List<String> blockedBy) {
        return Touched.names(
                List.of(
                        new Command.SetBlockers(
                                "asked/0",
                                issue,
                                blockedBy,
                                Basis.of(board),
                                new Recheck(
                                        Set.of(Recheck.Need.BLOCKERS),
                                        Set.of(issue),
                                        dependencies -> {}))),
                board);
    }

    /** The names of new items: the repositories they are made in and what they are hung under. */
    static SaveOrder.Names made(
            final Board board,
            final Collection<? extends @Nullable String> repositories,
            final Collection<String> items) {
        final Set<String> written = new LinkedHashSet<>(items);
        for (final @Nullable String repository : repositories) {
            if (repository != null) {
                written.add(Touched.made(repository));
            }
        }
        return items(board, written);
    }

    /**
     * The versions a save is judged on once its turn came: an item the person's own earlier save
     * wrote meanwhile is no change to refuse this one for; an agent's is judged on what it saw.
     */
    static Basis seen(final CommandQueue queue, final PlanningStore store, final Basis seen) {
        final Basis now = store.followed(seen);
        return Caller.current().task() ? now : queue.seenBy(MoveService.WINDOW, now, store.board());
    }
}
