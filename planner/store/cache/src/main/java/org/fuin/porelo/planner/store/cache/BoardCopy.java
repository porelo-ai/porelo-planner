package org.fuin.porelo.planner.store.cache;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * A tracked project's board as the planner last held it.
 *
 * @param project the project it is the board of
 * @param shape the shape of the project's files the board was held under, or empty when a copy
 *     written before it was kept names none
 * @param takenAt when the planner held this board
 * @param board what the board is written with
 * @param items the board's items, in the tracker's order
 * @param cursor where the tracker's look for changes stood when the board was held; {@link
 *     ChangeCursor#NONE} when no look was made
 * @param held the items held over the tracker's last whole list until it shows them
 * @param waits the issues the board's issues wait on that are no items of it, with their state
 * @param unlisted the open issues of the project's repositories that were no items of it, as each
 *     repository's list last gave them, so a repository the next read cannot list keeps them
 * @param boardToken the tracker's change token of the whole read the items come from, or null for
 *     none, so the first look after a start asks only whether the board changed since
 * @param lists each repository's change token of its list in {@code unlisted}, for those the
 *     tracker gave one
 */
public record BoardCopy(
        Project project,
        String shape,
        List<String> repositories,
        Instant takenAt,
        TrackerBoard board,
        List<TrackedItem> items,
        ChangeCursor cursor,
        List<OverlaidItem> held,
        List<TrackedWait> waits,
        List<TrackedUnlisted> unlisted,
        @Nullable String boardToken,
        List<TrackedList> lists) {

    /** The longest change token a copy keeps; a longer one is the tracker's fault, never kept. */
    public static final int MOST_TOKEN = 256;

    /**
     * Requires every part, copies the lists, and takes a part a copy written before it was kept
     * lacks as none: no shape, no token.
     */
    public BoardCopy {
        Objects.requireNonNull(project, "project");
        shape = shape == null ? "" : shape;
        repositories = List.copyOf(repositories);
        Objects.requireNonNull(takenAt, "takenAt");
        Objects.requireNonNull(board, "board");
        items = List.copyOf(items);
        Objects.requireNonNull(cursor, "cursor");
        held = List.copyOf(held);
        waits = List.copyOf(waits);
        unlisted = List.copyOf(unlisted);
        if (boardToken != null && boardToken.length() > MOST_TOKEN) {
            throw new IllegalArgumentException("The board's token is longer than a copy keeps");
        }
        lists = lists == null ? List.of() : List.copyOf(lists);
    }

    /**
     * A copy without change tokens.
     *
     * @param project the project it is the board of
     * @param shape the shape of the project's files the board was held under
     * @param repositories the project's repositories, in their order
     * @param takenAt when the planner held this board
     * @param board what the board is written with
     * @param items the board's items, in the tracker's order
     * @param cursor where the tracker's look for changes stood when the board was held
     * @param held the items held over the tracker's last whole list until it shows them
     * @param waits the issues the board's issues wait on that are no items of it, with their state
     * @param unlisted the open issues of the project's repositories that were no items of it
     */
    public BoardCopy(
            final Project project,
            final String shape,
            final List<String> repositories,
            final Instant takenAt,
            final TrackerBoard board,
            final List<TrackedItem> items,
            final ChangeCursor cursor,
            final List<OverlaidItem> held,
            final List<TrackedWait> waits,
            final List<TrackedUnlisted> unlisted) {
        this(
                project,
                shape,
                repositories,
                takenAt,
                board,
                items,
                cursor,
                held,
                waits,
                unlisted,
                null,
                List.of());
    }

    /**
     * A copy of a board that knows no open issue outside it.
     *
     * @param project the project it is the board of
     * @param shape the shape of the project's files the board was held under
     * @param repositories the project's repositories, in their order
     * @param takenAt when the planner held this board
     * @param board what the board is written with
     * @param items the board's items, in the tracker's order
     * @param cursor where the tracker's look for changes stood when the board was held
     * @param held the items held over the tracker's last whole list until it shows them
     * @param waits the issues the board's issues wait on that are no items of it, with their state
     */
    public BoardCopy(
            final Project project,
            final String shape,
            final List<String> repositories,
            final Instant takenAt,
            final TrackerBoard board,
            final List<TrackedItem> items,
            final ChangeCursor cursor,
            final List<OverlaidItem> held,
            final List<TrackedWait> waits) {
        this(project, shape, repositories, takenAt, board, items, cursor, held, waits, List.of());
    }

    /**
     * A copy of a board whose issues wait on nothing outside it.
     *
     * @param project the project it is the board of
     * @param shape the shape of the project's files the board was held under
     * @param repositories the project's repositories, in their order
     * @param takenAt when the planner held this board
     * @param board what the board is written with
     * @param items the board's items, in the tracker's order
     * @param cursor where the tracker's look for changes stood when the board was held
     * @param held the items held over the tracker's last whole list until it shows them
     */
    public BoardCopy(
            final Project project,
            final String shape,
            final List<String> repositories,
            final Instant takenAt,
            final TrackerBoard board,
            final List<TrackedItem> items,
            final ChangeCursor cursor,
            final List<OverlaidItem> held) {
        this(project, shape, repositories, takenAt, board, items, cursor, held, List.of());
    }

    /**
     * A tracked project, by its tracker and its place there; two projects never share one.
     *
     * @param tracker the tracker's host, such as {@code github.com}
     * @param owner the account or organization that holds the project there
     * @param number the project's number there
     */
    public record Project(String tracker, String owner, int number) {

        /** Requires names a file may be named after. */
        public Project {
            name("tracker", tracker);
            name("owner", owner);
            if (number < 1) {
                throw new IllegalArgumentException("A project's number is at least 1");
            }
        }

        /** The name of the project's file. */
        String file() {
            return tracker + "-" + owner + "-" + number + ".board";
        }

        private static void name(final String what, final String name) {
            Objects.requireNonNull(name, what);
            if (!name.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,99}") || name.contains("..")) {
                throw new IllegalArgumentException("A project's " + what + " is no plain name");
            }
        }
    }
}
