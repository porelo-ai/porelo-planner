package org.fuin.porelo.planner.core.plan;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.Board;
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
         * It waits on an issue not built that neither the draft nor a running plan holds and that
         * stands in no working state, so nobody works it; {@code names} is that issue. One in
         * review or later is built and holds nothing. One in a working state, worked by a run here
         * or by the planner of another computer, is waited for in the plan.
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
         * names} is the analysis. It stands on the draft's first issue alone, after every other
         * check, and is settled in the analysis, by its acceptance, not in the draft.
         */
        ANALYSIS_NOT_ACCEPTED,
        /**
         * The work rules ask for an analysis and no analysis of the draft's stories could be made;
         * {@code names} says why in one sentence, absent while no reason is kept, as after a
         * restart. It stands where {@link #ANALYSIS_NOT_ACCEPTED} does, and nothing in the draft
         * settles it: the person's next read of the draft, or its release, tries again.
         */
        ANALYSIS_NOT_MADE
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
     * @param names the issue, plan, state or reason it names besides, or null when it names none
     * @param settles what the person may do in the draft, in this order; empty only for {@link
     *     Kind#NO_PLAN_FIELD}, which is settled outside the planner, {@link
     *     Kind#ANALYSIS_NOT_ACCEPTED}, which is settled in the analysis, and {@link
     *     Kind#ANALYSIS_NOT_MADE}, which the planner tries again itself
     */
    public record Check(Kind kind, String issue, @Nullable String names, List<Settle> settles) {

        /** Copies the ways to settle it and refuses a check of the draft that offers none. */
        public Check {
            settles = List.copyOf(settles);
            if (settles.isEmpty()
                    && kind != Kind.NO_PLAN_FIELD
                    && kind != Kind.ANALYSIS_NOT_ACCEPTED
                    && kind != Kind.ANALYSIS_NOT_MADE) {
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
        final List<Check> open = new ArrayList<>();
        if (!marks && !draft.scope().issues().isEmpty()) {
            open.add(
                    new Check(
                            Kind.NO_PLAN_FIELD,
                            draft.scope().issues().getFirst().issue(),
                            PLAN_FIELD,
                            List.of()));
        }
        final IssueChecks rules = new IssueChecks(board, host, draft.id(), held);
        for (final Scope.Entry entry : draft.scope().issues()) {
            open.addAll(rules.of(entry.issue(), entry.story(), draft.scope()::holds));
        }
        return List.copyOf(open);
    }
}
