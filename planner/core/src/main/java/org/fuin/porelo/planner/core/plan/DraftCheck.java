package org.fuin.porelo.planner.core.plan;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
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
        /** The board holds no one issue of the id. */
        NOT_ON_BOARD,
        /** The story it is chosen with does not hold it, nor its parent. */
        NOT_IN_STORY,
        /** It does not stand in the workflow's backlog state; {@code names} is its state. */
        NOT_IN_BACKLOG,
        /** It has no estimate. */
        NO_ESTIMATE,
        /**
         * It waits on an issue not done that neither the draft nor a running plan holds; {@code
         * names} is that issue.
         */
        DEPENDENCY_OUTSIDE,
        /** A running plan of the project holds it; {@code names} is that plan's id. */
        HELD_BY_PLAN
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
     * @param settles what the person may do, in this order
     */
    public record Check(Kind kind, String issue, @Nullable String names, List<Settle> settles) {

        /** Copies the ways to settle it and refuses a check that offers none. */
        public Check {
            settles = List.copyOf(settles);
            if (settles.isEmpty()) {
                throw new IllegalArgumentException("A check names how it is settled");
            }
        }
    }

    private DraftCheck() {}

    /**
     * The open checks of a draft over a board, in the draft's order and per issue in the order of
     * {@link Kind}. An issue of the draft held by its parent counts as held, so a sub-issue of an
     * issue the draft or a running plan holds is held with it.
     *
     * @param draft the draft, a plan in {@link PlanState#DRAFT}
     * @param board the board read now
     * @param running the issues each running plan of the project holds, by the plan's id; the
     *     draft's own id is passed over
     * @return the open checks, empty when the draft may be released
     */
    public static List<Check> check(
            final Plan draft, final Board board, final Map<String, Set<String>> running) {
        final @Nullable String backlog =
                StoryState.of(board.workflow(), List.of(), StoryState.working(board.work()))
                        .map(StoryState::backlog)
                        .orElse(null);
        final List<Check> open = new ArrayList<>();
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
                        && !inDraft(draft, board, by)
                        && heldBy(running, draft.id(), board, by).isEmpty()) {
                    open.add(
                            new Check(
                                    Kind.DEPENDENCY_OUTSIDE,
                                    id,
                                    by,
                                    List.of(Settle.TAKE_IN, Settle.LEAVE_OUT)));
                }
            }
            heldBy(running, draft.id(), board, id)
                    .or(() -> subHeldBy(running, draft.id(), board, id))
                    .ifPresent(
                            plan ->
                                    open.add(
                                            new Check(
                                                    Kind.HELD_BY_PLAN,
                                                    id,
                                                    plan,
                                                    List.of(Settle.LEAVE_OUT))));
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

    /** Whether the draft holds an issue or its parent. */
    private static boolean inDraft(final Plan draft, final Board board, final String id) {
        return draft.scope().holds(id) || parent(board, id).map(draft.scope()::holds).orElse(false);
    }

    /** The first running plan, other than the draft's own, holding an issue or its parent. */
    private static Optional<String> heldBy(
            final Map<String, Set<String>> running,
            final String own,
            final Board board,
            final String id) {
        final @Nullable String parent = parent(board, id).orElse(null);
        for (final Map.Entry<String, Set<String>> plan : running.entrySet()) {
            if (!plan.getKey().equals(own)
                    && (plan.getValue().contains(id)
                            || parent != null && plan.getValue().contains(parent))) {
                return Optional.of(plan.getKey());
            }
        }
        return Optional.empty();
    }

    /**
     * The first running plan, other than the draft's own, holding an open sub-issue of an issue:
     * the draft's plan would place that sub-issue as a step of the issue, so two plans would work
     * it.
     */
    private static Optional<String> subHeldBy(
            final Map<String, Set<String>> running,
            final String own,
            final Board board,
            final String id) {
        for (final Issue sub : org.fuin.porelo.planner.store.BoardIndex.of(board).children(id)) {
            if (done(board, sub.id())) {
                continue;
            }
            for (final Map.Entry<String, Set<String>> plan : running.entrySet()) {
                if (!plan.getKey().equals(own) && plan.getValue().contains(sub.id())) {
                    return Optional.of(plan.getKey());
                }
            }
        }
        return Optional.empty();
    }

    private static Optional<String> parent(final Board board, final String id) {
        final @Nullable Issue issue = board.issue(id).orElse(null);
        return issue == null ? Optional.empty() : Optional.ofNullable(issue.parent());
    }
}
