package org.fuin.porelo.planner.app;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.git.LogText;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The held window saves the board already shows written, which leave the outbox without the person:
 * every change their commands not yet written make is a value the board holds, or an issue's state
 * the issue has passed. Only a board read after a group's newest try judges it, so a move back the
 * person made after an older read is never taken as passed; a folded line leaves only whole. It
 * writes nothing to the store.
 */
final class HeldSettling {

    private static final Logger LOG = LoggerFactory.getLogger(HeldSettling.class);

    private HeldSettling() {}

    /**
     * The lines of held saves the board settles, each by its groups' ids, oldest first.
     *
     * @param project the project's name, for the log
     * @param saves the project's held saves
     * @param board the board held now
     * @param readAt when that board was read, or empty when its store tells no time
     * @return the lines every group of which the board settles; none on a board of no known time
     */
    static List<List<String>> settled(
            final String project,
            final HeldSaves saves,
            final Board board,
            final Optional<Instant> readAt) {
        if (readAt.isEmpty()) {
            return List.of();
        }
        final List<List<String>> settled = new ArrayList<>();
        for (final List<CommandOutbox.Group> line : HeldSaveLines.groupLines(project, saves)) {
            if (line.stream().allMatch(group -> settles(group, board, readAt.get()))) {
                settled.add(line.stream().map(CommandOutbox.Group::id).toList());
            }
        }
        return List.copyOf(settled);
    }

    /**
     * Drops the held saves the board settles. A drop the outbox or the runner refuses, as while a
     * resend runs the group or the saves stop, leaves that save and the rest of its line held, to
     * be judged again at the next board; only a done drop is logged.
     *
     * @param project the project's name
     * @param saves the project's held saves
     * @param board the board held now
     * @param readAt when that board was read, or empty when its store tells no time
     * @return how many groups were dropped
     */
    static int settle(
            final String project,
            final HeldSaves saves,
            final Board board,
            final Optional<Instant> readAt) {
        int dropped = 0;
        for (final List<String> line : settled(project, saves, board, readAt)) {
            for (final String group : line) {
                // Judged again right before its drop: a resend since the first judgment, ended with
                // a newer try or under way, leaves the group to the person.
                if (!stillSettled(saves, group, board, readAt.orElseThrow())) {
                    break;
                }
                try {
                    saves.drop(group);
                } catch (final RuntimeException refused) {
                    // Taken by a resend, or the saves stop: the line stays shown as it is.
                    break;
                }
                dropped++;
                LOG.info(
                        "The held save {} of project {} left on its own: the board read at {}"
                                + " holds what it would write",
                        LogText.of(group),
                        LogText.of(project),
                        readAt.map(Instant::toString).orElse(""));
            }
        }
        return dropped;
    }

    /** Whether the outbox still holds the group as the board settles it, read anew. */
    private static boolean stillSettled(
            final HeldSaves saves, final String id, final Board board, final Instant readAt) {
        return saves.groups().stream()
                .filter(group -> group.id().equals(id))
                .findFirst()
                .filter(group -> settles(group, board, readAt))
                .isPresent();
    }

    /** Whether the board, read after the group's newest try, settles a window's held group. */
    private static boolean settles(
            final CommandOutbox.Group group, final Board board, final Instant readAt) {
        if (!group.story().isEmpty() || group.earlier() || !HeldSaveLines.stopped(group)) {
            return false;
        }
        final Optional<Instant> tried =
                group.tries().stream().map(CommandOutbox.Try::at).max(Instant::compareTo);
        if (tried.isEmpty() || !readAt.isAfter(tried.get())) {
            return false;
        }
        final List<CommandOutbox.Told> open =
                group.commands().stream()
                        .filter(told -> told.state() != CommandOutbox.State.DONE)
                        .toList();
        return !open.isEmpty()
                && open.stream()
                        .allMatch(told -> HeldChanges.settled(told, board, Optional.of(readAt)));
    }
}
