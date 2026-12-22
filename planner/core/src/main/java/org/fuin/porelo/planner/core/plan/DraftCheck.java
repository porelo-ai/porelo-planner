package org.fuin.porelo.planner.core.plan;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.fuin.porelo.planner.core.StoryState;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Story;
import org.jspecify.annotations.Nullable;

/**
 * The checks a draft must pass before it is released, read over one board: each names the issue it
 * stands on, what it names besides, and what the person may do to settle it. A draft is released
 * only while none is open; a check is settled by changing the draft, never by the check.
 */
public final class DraftCheck {

    /** What stands against an issue of the draft. */
    public enum Kind {
        /**
         * The project's board keeps no field {@code Plan}, which a released plan marks its issues
         * in, so no plan may run on it; {@code names} is the field's name. It stands on the draft's
         * first issue alone, and no change of the draft settles it: the person adds the text field
         * to the project's board, outside the planner.
         */
        NO_PLAN_FIELD,
        /** The board holds no one issue of the id. */
        NOT_ON_BOARD,
        /** The story it is chosen with does not hold it, nor its parent. */
        NOT_IN_STORY,
        /** It does not stand in the workflow's backlog state; {@code names} is its state. */
        NOT_IN_BACKLOG,
        /** It has no estimate. */
        NO_ESTIMATE,
        /**
         * It waits on an issue not done that neither the draft nor a running plan holds and that
         * stands in no working state, so nobody works it; {@code names} is that issue. One in a
         * working state, worked by a run here or by the planner of another computer, is waited for
         * in the plan.
         */
        DEPENDENCY_OUTSIDE,
        /**
         * Another plan holds it, its parent or an open sub-issue of it, as the issue's Plan field
         * names; {@code names} is that plan's id, or the field's text when it is no mark of a plan,
         * since a planner never writes over a text it did not write.
         */
        HELD_BY_PLAN,
        /**
         * Its story, or the issue of no story itself, is worked in another plan that runs, until
         * that plan ends; {@code names} is that plan's id.
         */
        STORY_HELD,
        /**
         * The work rules ask for an analysis and the draft's analysis is not accepted; {@code
         * names} is the analysis, absent while none is made. It stands on the draft's first issue
         * alone, after every other check, and is settled in the analysis, by its acceptance, not in
         * the draft.
         */
        ANALYSIS_NOT_ACCEPTED
    }

    /** What the person may do to settle a check. */
    public enum Settle {
        /** Take the issue the check names into the draft. */
        TAKE_IN,
        /** Leave the checked issue out of the draft. */
        LEAVE_OUT
    }

    /**
     * One open check.
     *
     * @param kind what stands against the issue
     * @param issue the draft's issue it stands on
     * @param names the issue, plan or state it names besides, or null when it names none
     * @param settles what the person may do in the draft, in this order; empty only for {@link
     *     Kind#NO_PLAN_FIELD}, which is settled outside the planner, and {@link
     *     Kind#ANALYSIS_NOT_ACCEPTED}, which is settled in the analysis
     */
    public record Check(Kind kind, String issue, @Nullable String names, List<Settle> settles) {

        /** Copies the ways to settle it and refuses a check of the draft that offers none. */
        public Check {
            settles = List.copyOf(settles);
            if (settles.isEmpty()
                    && kind != Kind.NO_PLAN_FIELD
                    && kind != Kind.ANALYSIS_NOT_ACCEPTED) {
                throw new IllegalArgumentException("A check names how it is settled");
            }
        }
    }

    /** The name of the tracker field a released plan marks its issues in. */
    private static final String PLAN_FIELD = "Plan";

    private DraftCheck() {}

    /**
     * The open checks of a draft over a board, in the draft's order and per issue in the order of
     * {@link Kind}. Which plan holds an issue is read from its Plan field on the board, of any
     * project and any computer, never from this planner's own plans; a mark naming the draft itself
     * holds nothing, and any other text that is not blank holds the issue. An issue counts as held
     * with its parent, and with an open sub-issue of it, which the draft's plan would place as its
     * step.
     *
     * @param draft the draft, a plan in {@link PlanState#DRAFT}
     * @param board the board read now
     * @param host this planner's host id, which with the draft's id names the draft's own mark
     * @param marks whether the project's store keeps the field {@code Plan}; without it the draft
     *     is not ready, as its release could mark none of its issues
     * @return the open checks, empty when the draft may be released
     */
    public static List<Check> check(
            final Plan draft, final Board board, final String host, final boolean marks) {
        return check(draft, board, host, marks, Map.of());
    }

    /**
     * The open checks as {@link #check(Plan, Board, String, boolean)} gives them, and of each issue
     * whose story another running plan holds.
     *
     * @param draft the draft, a plan in {@link PlanState#DRAFT}
     * @param board the board read now
     * @param host this planner's host id
     * @param marks whether the project's store keeps the field {@code Plan}
     * @param held the running plan that holds each story, or issue of no story, by its id: one
     *     whose run of it stands, or whose scope names it before its runs are ordered
     * @return the open checks, empty when the draft may be released
     */
    public static List<Check> check(
            final Plan draft,
            final Board board,
            final String host,
            final boolean marks,
            final Map<String, String> held) {
        final @Nullable String backlog =
                StoryState.of(board.workflow(), List.of()).map(StoryState::backlog).orElse(null);
        final List<Check> open = new ArrayList<>();
        if (!marks && !draft.scope().issues().isEmpty()) {
            open.add(
                    new Check(
                            Kind.NO_PLAN_FIELD,
                            draft.scope().issues().getFirst().issue(),
                            PLAN_FIELD,
                            List.of()));
        }
        for (final Scope.Entry entry : draft.scope().issues()) {
            final String id = entry.issue();
            final @Nullable Issue issue = board.issue(id).orElse(null);
            if (issue == null) {
                open.add(new Check(Kind.NOT_ON_BOARD, id, null, List.of(Settle.LEAVE_OUT)));
                continue;
            }
            final @Nullable String story = entry.story();
            if (story != null && !storyHolds(board, story, issue)) {
                open.add(new Check(Kind.NOT_IN_STORY, id, story, List.of(Settle.LEAVE_OUT)));
            }
            // A workflow that names no backlog state leaves every issue outside it.
            if (!issue.state().equals(backlog)) {
                open.add(
                        new Check(
                                Kind.NOT_IN_BACKLOG, id, issue.state(), List.of(Settle.LEAVE_OUT)));
            }
            if (issue.estimate() == null) {
                open.add(new Check(Kind.NO_ESTIMATE, id, null, List.of(Settle.LEAVE_OUT)));
            }
            for (final String by : issue.blockedBy()) {
                if (!done(board, by)
                        && !working(board, by)
                        && !inDraft(draft, board, by)
                        && heldBy(board, host, draft.id(), by).isEmpty()) {
                    open.add(
                            new Check(
                                    Kind.DEPENDENCY_OUTSIDE,
                                    id,
                                    by,
                                    List.of(Settle.TAKE_IN, Settle.LEAVE_OUT)));
                }
            }
            heldBy(board, host, draft.id(), id)
                    .or(() -> subHeldBy(board, host, draft.id(), id))
                    .ifPresent(
                            plan ->
                                    open.add(
                                            new Check(
                                                    Kind.HELD_BY_PLAN,
                                                    id,
                                                    plan,
                                                    List.of(Settle.LEAVE_OUT))));
            final @Nullable String holder = held.get(story == null ? id : story);
            if (holder != null && !holder.equals(draft.id())) {
                open.add(new Check(Kind.STORY_HELD, id, holder, List.of(Settle.LEAVE_OUT)));
            }
        }
        return List.copyOf(open);
    }

    /** Whether a story holds an issue or the parent of a sub-issue. */
    private static boolean storyHolds(final Board board, final String id, final Issue issue) {
        final @Nullable Story story = board.story(id).orElse(null);
        if (story == null) {
            return false;
        }
        final @Nullable String parent = issue.parent();
        return story.issues().contains(issue.id())
                || parent != null && story.issues().contains(parent);
    }

    /** Whether the board holds an issue in a closed state; an issue it lacks is not done. */
    private static boolean done(final Board board, final String id) {
        return board.issue(id)
                .map(i -> board.workflow().closed().contains(i.state()))
                .orElse(false);
    }

    /** Whether the board holds an issue in a working state of the workflow. */
    private static boolean working(final Board board, final String id) {
        return board.issue(id)
                .map(i -> board.workflow().working().contains(i.state()))
                .orElse(false);
    }

    /** Whether the draft holds an issue or its parent. */
    private static boolean inDraft(final Plan draft, final Board board, final String id) {
        return draft.scope().holds(id) || parent(board, id).map(draft.scope()::holds).orElse(false);
    }

    /** The plan, other than the draft, whose mark an issue or its parent carries. */
    private static Optional<String> heldBy(
            final Board board, final String host, final String own, final String id) {
        final Optional<String> held = markedBy(board, host, own, id);
        return held.isPresent()
                ? held
                : parent(board, id).flatMap(parent -> markedBy(board, host, own, parent));
    }

    /**
     * The plan, other than the draft, whose mark an open sub-issue of an issue carries: the draft's
     * plan would place that sub-issue as a step of the issue, so two plans would work it.
     */
    private static Optional<String> subHeldBy(
            final Board board, final String host, final String own, final String id) {
        for (final Issue sub : org.fuin.porelo.planner.store.BoardIndex.of(board).children(id)) {
            if (!done(board, sub.id())) {
                final Optional<String> held = markedBy(board, host, own, sub.id());
                if (held.isPresent()) {
                    return held;
                }
            }
        }
        return Optional.empty();
    }

    /**
     * The plan an issue's own Plan field names, unless it names the draft on this host; a text that
     * is no mark of a plan is named as it stands, as it holds the issue all the same.
     */
    private static Optional<String> markedBy(
            final Board board, final String host, final String own, final String id) {
        final @Nullable Issue issue = board.issue(id).orElse(null);
        final @Nullable String text = issue == null ? null : issue.plan();
        if (text == null || text.isBlank()) {
            return Optional.empty();
        }
        final @Nullable PlanMark mark = PlanMark.of(text);
        if (mark == null) {
            return Optional.of(text.strip());
        }
        return mark.names(host, own) ? Optional.empty() : Optional.of(mark.plan());
    }

    private static Optional<String> parent(final Board board, final String id) {
        final @Nullable Issue issue = board.issue(id).orElse(null);
        return issue == null ? Optional.empty() : Optional.ofNullable(issue.parent());
    }
}
