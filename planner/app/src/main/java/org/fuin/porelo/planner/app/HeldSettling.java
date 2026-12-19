package org.fuin.porelo.planner.app;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.git.LogText;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The held window saves the board already shows written, which leave the outbox without the person:
 * every change their commands not yet written make is a value the board holds, or an issue's state
 * the issue has passed. Only a board read after a group's newest try judges it, so a move back the
 * person made after an older read is never taken as passed; a folded line leaves only whole. A save
 * whose write the tracker did not tell is judged on a board read the saves' own wait after its try,
 * and on the store's look for it: kept written when they show it so, sent again once through the
 * outbox's runner, without what stands of it, when they do not, and left to the person otherwise.
 * Only that resend writes to the store.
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
     * Sends a held group again on the planner's own judgment.
     *
     * <p>It answers what became of the group, and throws when the group no longer stands as judged
     * or the runner refuses it.
     */
    @FunctionalInterface
    interface Resend {

        /**
         * Sends the group again.
         *
         * @param group the group as judged
         * @param tried when its untold try ended, as judged
         * @param judged the judgment, which names what of it stands
         * @return what became of it
         */
        CommandOutcome resend(
                CommandOutbox.Group group, Instant tried, UnknownOutcomes.Judgment judged);
    }

    /**
     * Has the store look for each held save of an untold write a board read late enough may judge,
     * before anything is locked for the judgments; they then find the looks made.
     *
     * @param saves the project's held saves
     * @param readAt when the board they are judged on was read, or empty when its store tells no
     *     time
     * @param clock the clock the wait is measured by
     */
    static void look(final HeldSaves saves, final Optional<Instant> readAt, final Clock clock) {
        if (readAt.isEmpty()) {
            return;
        }
        for (final CommandOutbox.Group group : saves.groups()) {
            UnknownOutcomes.judgeable(group)
                    .filter(
                            tried ->
                                    UnknownOutcomes.trusted(
                                            tried.at(), readAt.get(), clock, saves.untoldWait()))
                    .ifPresent(tried -> saves.looks(group, tried));
        }
    }

    /**
     * The judgment of a held save of an untold write, or empty for one no judgment may be made of
     * now: it is none, the wait after its try has not passed, or the store's look for it failed.
     */
    private static Optional<UnknownOutcomes.Judgment> judged(
            final HeldSaves saves,
            final CommandOutbox.Group group,
            final Board board,
            final Instant readAt,
            final Clock clock) {
        return UnknownOutcomes.judgeable(group)
                .filter(
                        tried ->
                                UnknownOutcomes.trusted(
                                        tried.at(), readAt, clock, saves.untoldWait()))
                .flatMap(
                        tried ->
                                saves.looks(group, tried)
                                        .map(
                                                looks ->
                                                        UnknownOutcomes.judge(
                                                                group, board, readAt, tried,
                                                                looks)));
    }

    /**
     * Drops the held saves the board settles, by the clock the saves' tries are timed by.
     *
     * @param project the project's name
     * @param saves the project's held saves
     * @param board the board held now
     * @param readAt when that board was read, or empty when its store tells no time
     * @return how many groups left
     */
    static int settle(
            final String project,
            final HeldSaves saves,
            final Board board,
            final Optional<Instant> readAt) {
        return settle(project, saves, board, readAt, saves.clock());
    }

    /**
     * Drops the held saves the board settles, and keeps written each held save whose untold write
     * the board, read late enough, shows written. A drop the outbox or the runner refuses, as while
     * a resend runs the group or the saves stop, leaves that save and the rest of its line held, to
     * be judged again at the next board; only a done drop is logged.
     *
     * @param project the project's name
     * @param saves the project's held saves
     * @param board the board held now
     * @param readAt when that board was read, or empty when its store tells no time
     * @param clock the clock the lag is measured by
     * @return how many groups left
     */
    static int settle(
            final String project,
            final HeldSaves saves,
            final Board board,
            final Optional<Instant> readAt,
            final Clock clock) {
        int dropped = 0;
        for (final List<String> line : settled(project, saves, board, readAt)) {
            for (final String group : line) {
                // Judged again right before its drop: a resend since the first judgment, ended with
                // a newer try or under way, leaves the group to the person.
                final Optional<CommandOutbox.Group> now =
                        stillSettled(saves, group, board, readAt.orElseThrow());
                if (now.isEmpty()) {
                    break;
                }
                final List<String> items =
                        now.get().commands().stream()
                                .map(CommandOutbox.Told::target)
                                .distinct()
                                .toList();
                try {
                    if (UnknownOutcomes.judgeable(now.get()).isPresent()) {
                        // One whose write the tracker did not tell is kept written, so the person
                        // reads that the planner found it written.
                        saves.landed(group, board.revision().value(), items, now.get().tries());
                    } else {
                        saves.needless(group, board.revision().value(), items, now.get().tries());
                    }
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
        return dropped + landed(project, saves, board, readAt, clock);
    }

    /**
     * Keeps written each held save of an untold write the board, read late enough, shows written.
     */
    private static int landed(
            final String project,
            final HeldSaves saves,
            final Board board,
            final Optional<Instant> readAt,
            final Clock clock) {
        if (readAt.isEmpty()) {
            return 0;
        }
        int landed = 0;
        for (final CommandOutbox.Group group : saves.groups()) {
            final Optional<UnknownOutcomes.Judgment> judged =
                    judged(saves, group, board, readAt.get(), clock);
            if (judged.isEmpty() || judged.get().verdict() != UnknownOutcomes.Verdict.WRITTEN) {
                continue;
            }
            try {
                // Kept written only while the group stands with the tries it was judged by.
                saves.landed(
                        group.id(), board.revision().value(), judged.get().items(), group.tries());
            } catch (final RuntimeException refused) {
                // Taken by a resend, or the saves stop: judged again at the next board.
                continue;
            }
            landed++;
            LOG.info(
                    "The held save {} of project {} left on its own: the board read at {} holds"
                            + " what its untold write made",
                    LogText.of(group.id()),
                    LogText.of(project),
                    readAt.get());
        }
        return landed;
    }

    /**
     * Sends again, once, each held save of an untold write the board, read late enough, shows
     * nothing of; outside every lock a resend's write waits for. The runner sends it only while it
     * still stands as judged, so a save is sent again on its own at most once, and each command
     * carries the versions it was judged on, so a change made meanwhile refuses it and it stays
     * held. A refused resend is logged and judged again at no later board, its newest try no longer
     * the untold one.
     *
     * @param project the project's name
     * @param saves the project's held saves
     * @param board the board held now
     * @param readAt when that board was read, or empty when its store tells no time
     * @param clock the clock the lag is measured by
     * @param resend sends a group again
     * @return how many groups were sent again
     */
    static int resend(
            final String project,
            final HeldSaves saves,
            final Board board,
            final Optional<Instant> readAt,
            final Clock clock,
            final Resend resend) {
        if (readAt.isEmpty()) {
            return 0;
        }
        int sent = 0;
        for (final CommandOutbox.Group group : saves.groups()) {
            final Optional<CommandOutbox.Try> tried = UnknownOutcomes.resendable(group);
            if (tried.isEmpty()) {
                continue;
            }
            final Optional<UnknownOutcomes.Judgment> judged =
                    judged(saves, group, board, readAt.get(), clock);
            if (judged.isEmpty() || judged.get().verdict() != UnknownOutcomes.Verdict.NOT_WRITTEN) {
                continue;
            }
            final CommandOutcome outcome;
            try {
                outcome = resend.resend(group, tried.get().at(), judged.get());
            } catch (final RuntimeException refused) {
                LOG.warn(
                        "The held save {} of project {} was not sent again on its own: {}",
                        LogText.of(group.id()),
                        LogText.of(project),
                        LogText.of(String.valueOf(refused.getMessage())));
                continue;
            }
            sent++;
            LOG.info(
                    "The held save {} of project {} was sent again on its own: the board read at {}"
                            + " does not hold all of its untold write; it ended {}",
                    LogText.of(group.id()),
                    LogText.of(project),
                    readAt.get(),
                    outcome.getClass().getSimpleName());
        }
        return sent;
    }

    /** The group as the outbox still holds it, read anew, while the board settles it. */
    private static Optional<CommandOutbox.Group> stillSettled(
            final HeldSaves saves, final String id, final Board board, final Instant readAt) {
        return saves.groups().stream()
                .filter(group -> group.id().equals(id))
                .findFirst()
                .filter(group -> settles(group, board, readAt));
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
        if (UnknownOutcomes.judgeable(group).isPresent()
                && (closes(group, board)
                        || open.stream()
                                .anyMatch(
                                        told ->
                                                HeldChanges.passed(
                                                        told, board, Optional.of(readAt))))) {
            // The board shows the state and not whether the tracker closed the issue with its
            // reason, nor whether an issue someone moved on ever stood in the state saved, so the
            // look after the wait tells whether the move stands whole.
            return false;
        }
        final java.util.Set<String> freed =
                group.commands().stream()
                        .flatMap(told -> told.changes().issueStates().keySet().stream())
                        .collect(java.util.stream.Collectors.toSet());
        return !open.isEmpty()
                && open.stream()
                        .allMatch(
                                told ->
                                        HeldChanges.settled(
                                                told, board, Optional.of(readAt), freed));
    }

    /** Whether a command not yet written moves an issue into a closed state. */
    private static boolean closes(final CommandOutbox.Group group, final Board board) {
        return group.commands().stream()
                .filter(told -> told.state() != CommandOutbox.State.DONE)
                .flatMap(told -> told.changes().issueStates().values().stream())
                .anyMatch(board.workflow().closed()::contains);
    }
}
