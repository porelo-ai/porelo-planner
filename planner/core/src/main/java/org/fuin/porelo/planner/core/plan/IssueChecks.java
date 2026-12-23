package org.fuin.porelo.planner.core.plan;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import org.fuin.porelo.planner.core.Blockers;
import org.fuin.porelo.planner.core.StoryState;
import org.fuin.porelo.planner.core.plan.DraftCheck.Check;
import org.fuin.porelo.planner.core.plan.DraftCheck.Kind;
import org.fuin.porelo.planner.core.plan.DraftCheck.Settle;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.BoardIndex;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Story;
import org.jspecify.annotations.Nullable;

/**
 * The rules that say what stands against one issue in a draft, in the one place both a draft's
 * checks and the issues a draft could take are judged by, so neither can offer what the other
 * refuses.
 */
final class IssueChecks {

    private final Board board;
    private final String host;
    private final @Nullable String own;
    private final Map<String, String> held;
    private final @Nullable String backlog;
    private final Set<String> built;

    /**
     * The rules over one board.
     *
     * @param board the board read now
     * @param host this planner's host id
     * @param own the id of the draft, whose own mark and stories hold nothing, or null for none
     * @param held the running plan that holds each story, or issue of no story, by its id
     */
    IssueChecks(
            final Board board,
            final String host,
            final @Nullable String own,
            final Map<String, String> held) {
        this.board = board;
        this.host = host;
        this.own = own;
        this.held = held;
        this.backlog =
                StoryState.of(board.workflow(), List.of()).map(StoryState::backlog).orElse(null);
        this.built = Blockers.builtStates(board);
    }

    /**
     * What stands against an issue, in the order of {@link Kind}.
     *
     * @param id the issue
     * @param story the story it is chosen with, or null for none
     * @param draft whether the draft holds an issue by its own id
     * @return the open checks, empty when nothing stands against it
     */
    List<Check> of(final String id, final @Nullable String story, final Predicate<String> draft) {
        final @Nullable Issue issue = board.issue(id).orElse(null);
        if (issue == null) {
            return List.of(new Check(Kind.NOT_ON_BOARD, id, null, List.of(Settle.LEAVE_OUT)));
        }
        final List<Check> open = new ArrayList<>();
        if (story != null && !storyHolds(story, issue)) {
            open.add(new Check(Kind.NOT_IN_STORY, id, story, List.of(Settle.LEAVE_OUT)));
        }
        // A workflow that names no backlog state leaves every issue outside it.
        if (!issue.state().equals(backlog)) {
            open.add(new Check(Kind.NOT_IN_BACKLOG, id, issue.state(), List.of(Settle.LEAVE_OUT)));
        }
        if (issue.estimate() == null) {
            open.add(new Check(Kind.NO_ESTIMATE, id, null, List.of(Settle.LEAVE_OUT)));
        }
        for (final String by : issue.blockedBy()) {
            if (!built(by) && !working(by) && !inside(draft, by) && heldBy(by).isEmpty()) {
                open.add(
                        new Check(
                                Kind.DEPENDENCY_OUTSIDE,
                                id,
                                by,
                                List.of(Settle.TAKE_IN, Settle.LEAVE_OUT)));
            }
        }
        heldBy(id)
                .or(() -> subHeldBy(id))
                .ifPresent(
                        plan ->
                                open.add(
                                        new Check(
                                                Kind.HELD_BY_PLAN,
                                                id,
                                                plan,
                                                List.of(Settle.LEAVE_OUT))));
        final @Nullable String holder = held.get(story == null ? id : story);
        if (holder != null && !holder.equals(own)) {
            open.add(new Check(Kind.STORY_HELD, id, holder, List.of(Settle.LEAVE_OUT)));
        }
        return List.copyOf(open);
    }

    /** Whether a story holds an issue or the parent of a sub-issue. */
    private boolean storyHolds(final String id, final Issue issue) {
        final @Nullable Story story = board.story(id).orElse(null);
        if (story == null) {
            return false;
        }
        final @Nullable String parent = issue.parent();
        return story.issues().contains(issue.id())
                || parent != null && story.issues().contains(parent);
    }

    /** Whether the board holds an issue that is built; an issue it lacks is not. */
    private boolean built(final String id) {
        return board.issue(id).map(i -> built.contains(i.state())).orElse(false);
    }

    private boolean closed(final Issue issue) {
        return board.workflow().closed().contains(issue.state());
    }

    /** Whether the board holds an issue in a working state of the workflow. */
    private boolean working(final String id) {
        return board.issue(id)
                .map(i -> board.workflow().working().contains(i.state()))
                .orElse(false);
    }

    /** Whether the draft holds an issue or its parent. */
    private boolean inside(final Predicate<String> draft, final String id) {
        return draft.test(id) || parent(id).filter(draft).isPresent();
    }

    /** The plan, other than the draft, whose mark an issue or its parent carries. */
    private Optional<String> heldBy(final String id) {
        final Optional<String> held = markedBy(id);
        return held.isPresent() ? held : parent(id).flatMap(parent -> markedBy(parent));
    }

    /**
     * The plan, other than the draft, whose mark an open sub-issue of an issue carries: the draft's
     * plan would place that sub-issue as a step of the issue, so two plans would work it.
     */
    private Optional<String> subHeldBy(final String id) {
        for (final Issue sub : BoardIndex.of(board).children(id)) {
            if (!closed(sub)) {
                final Optional<String> held = markedBy(sub.id());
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
    private Optional<String> markedBy(final String id) {
        final @Nullable Issue issue = board.issue(id).orElse(null);
        final @Nullable String text = issue == null ? null : issue.plan();
        if (text == null || text.isBlank()) {
            return Optional.empty();
        }
        final @Nullable PlanMark mark = PlanMark.of(text);
        if (mark == null) {
            return Optional.of(text.strip());
        }
        return own != null && mark.names(host, own) ? Optional.empty() : Optional.of(mark.plan());
    }

    private Optional<String> parent(final String id) {
        final @Nullable Issue issue = board.issue(id).orElse(null);
        return issue == null ? Optional.empty() : Optional.ofNullable(issue.parent());
    }
}
