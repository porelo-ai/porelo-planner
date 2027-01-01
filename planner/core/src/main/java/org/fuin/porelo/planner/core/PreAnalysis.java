package org.fuin.porelo.planner.core;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.MissingOption;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;

/**
 * The pre-analysis of a story without issues, or with rejected ones alone: the planner moves the
 * story into the workflow's state marked so and starts an assistant that finds its first issues
 * with the person. No work rule starts it, and no person moves a story there by hand.
 */
public final class PreAnalysis {

    private PreAnalysis() {}

    /**
     * Judges the move of a story into the pre-analysis on the versions the person saw.
     *
     * @param board the board
     * @param story the story's id
     * @param seen the versions the person saw
     * @return what saving the move writes
     * @throws Moves.Refused {@code NoSuchStory}, or {@code MoveNotAllowed} when the story has
     *     issues, stands in no state before the pre-analysis, or cannot stand in it in this project
     */
    public static Moves.Planned enter(final Board board, final String story, final Basis seen) {
        found(board, story);
        Edits.unchanged(board, seen, Set.of(story));
        return new Moves.Planned(
                Map.of(), Map.of(story, entered(board, story)), List.of(), Map.of(), Map.of());
    }

    /**
     * The check of that move on what the store reads right before it writes, so an issue the story
     * got meanwhile keeps it where it stands.
     *
     * @param story the story's id
     * @return the recheck
     */
    public static Recheck recheck(final String story) {
        return new Recheck(
                Set.of(Recheck.Need.STORY_ISSUES),
                Set.of(story),
                dependencies -> entered(dependencies.board(), story));
    }

    /**
     * The refusal of a second start while an earlier one's move of the story is not settled.
     *
     * @param board the board
     * @param story the story's id
     * @return the refusal
     */
    public static Moves.Refused claimed(final Board board, final String story) {
        return refused(
                found(board, story),
                String.valueOf(board.workflow().preAnalysis()),
                "An earlier start of its pre-analysis moves it, and whether that move stands is not"
                        + " known yet.");
    }

    /** The pre-analysis's state, once nothing keeps the story out of it. */
    private static String entered(final Board board, final String id) {
        final Story story = found(board, id);
        final Workflow workflow = board.workflow();
        final String state = workflow.preAnalysis();
        if (state == null) {
            throw refused(story, "", "The project's workflow has no state marked pre-analysis.");
        }
        final Optional<String> held = board.holdsMove(id);
        if (held.isPresent()) {
            throw refused(story, state, held.get());
        }
        if (!story.issuesWhole()) {
            throw refused(
                    story,
                    state,
                    "Not every issue of it is on the board, so whether it has any cannot be told.");
        }
        // Issues closed as not planned leave it as empty as none, as every move of a story has it.
        if (!board.noIssueLeft(id)) {
            throw refused(
                    story, state, "It has issues; only a story without issues is pre-analyzed.");
        }
        final int at = workflow.states().indexOf(story.state());
        if (at < 0 || at >= workflow.states().indexOf(state)) {
            throw refused(
                    story, state, "Only a story in a state before " + state + " is pre-analyzed.");
        }
        final String lacking = MissingOption.ofState(state);
        if (board.faults().contains(lacking)) {
            throw refused(story, state, lacking + ".");
        }
        return state;
    }

    /**
     * Refuses the move by hand of an open story with no issue left past its pre-analysis, which
     * alone finds its first issues. Where the workflow has none, such a story is only moved back.
     *
     * @param board the board
     * @param id the story's id
     * @param to the open state it is moved to
     * @throws Moves.Refused {@code MoveNotAllowed} with the reason
     */
    static void passedBy(final Board board, final String id, final String to) {
        final Story story = found(board, id);
        final List<String> states = board.workflow().states();
        final String state = board.workflow().preAnalysis();
        if (!board.noIssueLeft(id)
                || states.indexOf(to) < states.indexOf(state == null ? story.state() : state)) {
            return;
        }
        throw refused(
                story,
                to,
                "It has no issue left to build, so it is not moved to "
                        + to
                        + (state == null
                                ? "; the project's workflow has no state marked pre-analysis that"
                                        + " would find its first issues."
                                : "; accept it on the board from a state before "
                                        + state
                                        + ", and its pre-analysis finds its first issues."));
    }

    /**
     * Whether a story stands in the pre-analysis and has no issue yet, which ends it; one closed as
     * not planned counts as none.
     *
     * @param board the board
     * @param story the story
     * @return true while it is pre-analyzed
     */
    public static boolean under(final Board board, final Story story) {
        return story.state().equals(board.workflow().preAnalysis())
                && board.noIssueLeft(story.id());
    }

    /**
     * The state a new issue is made in: under a story in the pre-analysis the one after it, which
     * the story then follows, whatever open state was asked; anywhere else the state asked.
     *
     * @param board the board
     * @param story the story it is made under, or null for none
     * @param asked the state asked, or null for none
     * @param own whether the task recorded for the story's pre-analysis makes it: its first issue
     *     took the story out of the pre-analysis, so one it names no state for stands beside it
     * @return the state, or null for the workflow's first
     */
    public static @Nullable String stateOfNew(
            final Board board,
            final @Nullable String story,
            final @Nullable String asked,
            final boolean own) {
        final Workflow workflow = board.workflow();
        if (own && asked == null) {
            return workflow.afterPreAnalysis();
        }
        // A state no issue may be made in is still refused, never replaced unsaid.
        if (story == null
                || asked != null
                        && (!workflow.states().contains(asked)
                                || workflow.closed().contains(asked))) {
            return asked;
        }
        return board.story(story).filter(each -> under(board, each)).isPresent()
                ? workflow.afterPreAnalysis()
                : asked;
    }

    private static Story found(final Board board, final String id) {
        return board.story(id)
                .orElseThrow(
                        () ->
                                new Moves.Refused(
                                        "NoSuchStory",
                                        "There is no story " + id + ".",
                                        Map.of("story", id)));
    }

    private static Moves.Refused refused(final Story story, final String to, final String reason) {
        return new Moves.Refused(
                "MoveNotAllowed", reason, Moves.item(story.id(), story.state(), to, reason));
    }
}
