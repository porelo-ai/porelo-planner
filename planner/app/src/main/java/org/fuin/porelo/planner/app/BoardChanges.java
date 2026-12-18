package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.fuin.porelo.planner.app.answers.Board;
import org.fuin.porelo.planner.app.answers.BoardDelta;
import org.fuin.porelo.planner.app.answers.Issue;
import org.fuin.porelo.planner.app.answers.Story;
import org.jspecify.annotations.Nullable;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** One connection's last sent answer and the differences taken against it. */
final class BoardChanges {

    private @Nullable Board last;

    /** The time of confirmation last sent, which an answer not sent leaves as it is. */
    private @Nullable String confirmedSent;

    private long frame;

    /** Starts a connection without a sent baseline. */
    BoardChanges() {}

    /**
     * Sends the whole first answer or the difference from the last answer sent successfully; an
     * answer that lost its freshness member goes whole again, at frame 0.
     *
     * @param emitter the connection
     * @param board the current complete answer
     * @return whether an event was sent; identical answers leave the frame unchanged
     * @throws IOException if the connection cannot receive the event
     */
    boolean send(final SseEmitter emitter, final Board board) throws IOException {
        return send(emitter, new FrameAnswers.Answer(board));
    }

    /**
     * Sends the whole first answer or the difference from the last answer sent successfully, taking
     * the rows' changes from what the answer tells of rows laid on those sent.
     *
     * @param emitter the connection
     * @param answer the current complete answer, with what its rows changed
     * @return whether an event was sent; identical answers leave the frame unchanged
     * @throws IOException if the connection cannot receive the event
     */
    boolean send(final SseEmitter emitter, final FrameAnswers.Answer answer) throws IOException {
        final Board board = answer.board();
        final @Nullable Board before = last;
        if (before != null && same(before, answer)) {
            // The same answer is the baseline from now on, so the next one laid on it is told.
            last = board;
            return false;
        }
        final boolean whole;
        final Object data;
        final String event;
        if (before == null || freshnessLost(before, board)) {
            whole = true;
            data = board;
            event = "board";
        } else {
            whole = false;
            data = difference(before, answer, frame, confirmedSent);
            event = "change";
        }
        emitter.send(
                SseEmitter.event()
                        .name(event)
                        .id(board.revision())
                        .data(data, MediaType.APPLICATION_JSON));
        frame = whole ? 0 : frame + 1;
        last = board;
        confirmedSent = board.confirmedAt();
        return true;
    }

    /**
     * Whether an answer tells nothing new against the one sent. One whose rows were laid on the
     * rows sent tells which of them changed, so its rows are not compared. A later time of
     * confirmation alone is nothing new: it moves with each look at the tracker, so a frame made
     * for a changed run would carry the board along for it.
     */
    private static boolean same(final Board before, final FrameAnswers.Answer answer) {
        final Board board = answer.board();
        if (answer.filesChanged()) {
            return false;
        }
        final boolean rows =
                laidOn(board.stories(), before.stories(), answer.stories())
                                && laidOn(board.noStory(), before.noStory(), answer.noStory())
                        ? unchanged(answer.stories()) && unchanged(answer.noStory())
                        : Objects.equals(before.stories(), board.stories())
                                && Objects.equals(before.noStory(), board.noStory());
        return rows
                && Objects.equals(before.revision(), board.revision())
                && (before.confirmedAt() == null) == (board.confirmedAt() == null)
                && Objects.equals(before.lookFailure(), board.lookFailure())
                && Objects.equals(before.tracker(), board.tracker())
                && Objects.equals(before.vaultLocked(), board.vaultLocked())
                && Objects.equals(before.repositories(), board.repositories())
                && Objects.equals(before.repositoryWarnings(), board.repositoryWarnings())
                && Objects.equals(before.states(), board.states())
                && Objects.equals(before.phases(), board.phases())
                && Objects.equals(before.faults(), board.faults())
                && Objects.equals(before.reasons(), board.reasons())
                && Objects.equals(before.unlisted(), board.unlisted())
                && Objects.equals(before.rules(), board.rules())
                && Objects.equals(before.pendingSaves(), board.pendingSaves());
    }

    /** Whether rows are those sent, or were laid on them and so tell what changed. */
    private static boolean laidOn(
            final List<?> rows, final List<?> sent, final @Nullable LaidRows<?> laid) {
        return rows == sent || (laid != null && laid.before() == sent);
    }

    /** Whether rows laid on those sent change none of them; rows sent themselves change none. */
    private static boolean unchanged(final @Nullable LaidRows<?> laid) {
        return laid == null || laid.none();
    }

    /**
     * Whether a freshness member the window holds went away: a change leaves an absent member as it
     * was, so only a whole board clears a failed look once a look answered.
     */
    private static boolean freshnessLost(final Board before, final Board board) {
        return (before.lookFailure() != null && board.lookFailure() == null)
                || (before.confirmedAt() != null && board.confirmedAt() == null);
    }

    /**
     * The vault's state when it changed between two answers, absent when it did not; an absent
     * state on a board means unlocked.
     */
    private static @Nullable Boolean vaultChange(final Board before, final Board board) {
        final boolean was = Boolean.TRUE.equals(before.vaultLocked());
        final boolean is = Boolean.TRUE.equals(board.vaultLocked());
        return was == is ? null : is;
    }

    private static BoardDelta difference(
            final Board before,
            final FrameAnswers.Answer answer,
            final long after,
            final @Nullable String confirmedSent) {
        final Board board = answer.board();
        final Rows<Story> stories =
                rows(before.stories(), board.stories(), answer.stories(), Story::id);
        final Rows<Issue> issues =
                rows(before.noStory(), board.noStory(), answer.noStory(), Issue::id);
        return new BoardDelta(
                after + 1,
                after,
                before.revision(),
                board.revision(),
                stories.changed(),
                stories.removed(),
                vaultChange(before, board),
                issues.changed(),
                issues.removed(),
                stories.order(),
                issues.order(),
                // Sent again unchanged when a file beside the board changed: the sign to read anew
                // what the board does not carry, such as the work rules.
                answer.filesChanged() ? board.states() : changed(before.states(), board.states()),
                answer.filesChanged() ? board.phases() : changed(before.phases(), board.phases()),
                changed(before.faults(), board.faults()),
                changed(before.reasons(), board.reasons()),
                changed(before.repositories(), board.repositories()),
                changed(before.repositoryWarnings(), board.repositoryWarnings()),
                changed(before.unlisted(), board.unlisted()),
                changed(before.rules(), board.rules()),
                changed(before.pendingSaves(), board.pendingSaves()),
                changed(before.tracker(), board.tracker()),
                changed(confirmedSent, board.confirmedAt()),
                changed(before.lookFailure(), board.lookFailure()));
    }

    /**
     * Equality is over whole groups because warned ids can occur more than once; rows laid on those
     * sent tell their own changes, which are taken as they tell them.
     */
    private static <T> Rows<T> rows(
            final List<T> before,
            final List<T> current,
            final @Nullable LaidRows<T> laid,
            final Function<T, String> id) {
        if (current == before) {
            return new Rows<>(List.of(), List.of(), null);
        }
        if (laid != null && laid.before() == before) {
            return new Rows<>(
                    laid.changed(),
                    laid.removed(),
                    laid.reordered() ? current.stream().map(id).toList() : null);
        }
        final Map<String, List<T>> old = grouped(before, id);
        final Map<String, List<T>> now = grouped(current, id);
        final Set<String> changed =
                now.keySet().stream()
                        .filter(key -> !Objects.equals(now.get(key), old.get(key)))
                        .collect(Collectors.toSet());
        return new Rows<>(
                current.stream().filter(row -> changed.contains(id.apply(row))).toList(),
                old.keySet().stream().filter(key -> !now.containsKey(key)).toList(),
                changed(before.stream().map(id).toList(), current.stream().map(id).toList()));
    }

    private static <T> Map<String, List<T>> grouped(
            final List<T> rows, final Function<T, String> id) {
        final Map<String, List<T>> groups = new LinkedHashMap<>();
        for (final T row : rows) {
            groups.computeIfAbsent(id.apply(row), key -> new ArrayList<>()).add(row);
        }
        return groups;
    }

    private static <T> @Nullable T changed(final @Nullable T before, final @Nullable T current) {
        return Objects.equals(before, current) ? null : current;
    }

    /** A collection's replacements and removals, and its order only when changed. */
    private record Rows<T>(List<T> changed, List<String> removed, @Nullable List<String> order) {}
}
