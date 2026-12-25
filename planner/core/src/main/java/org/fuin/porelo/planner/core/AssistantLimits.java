package org.fuin.porelo.planner.core;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.fuin.porelo.planner.core.plan.AssistantChange;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.RunKeys;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.BoardIndex;
import org.fuin.porelo.planner.store.Issue;
import org.jspecify.annotations.Nullable;

/**
 * Judges a change of a plan's inputs by its assistant against what the plan holds and the person
 * set.
 *
 * @param plan the plan
 * @param work the work record
 * @param board the board
 * @param lanes the lanes the plan knows
 * @param project the project's name, for a refusal
 */
record AssistantLimits(Plan plan, Snapshot work, Board board, Set<String> lanes, String project) {

    /**
     * Refuses a change the plan cannot take.
     *
     * @param change the change
     * @return whether it changes anything: not for a blocker the issue has already
     * @throws WorkRefusal {@code NotInPlan}, {@code InvalidInput} or {@code BoundReached}
     */
    boolean changes(final AssistantChange change) {
        return switch (change) {
            case AssistantChange.RemainingEstimate left -> {
                held(left.issue());
                yield true;
            }
            case AssistantChange.PlanBlocker blocker -> further(blocker);
            case AssistantChange.SubAgents subAgents -> {
                within(subAgents);
                yield true;
            }
            case AssistantChange.WipLimit wip -> {
                within(wip);
                yield true;
            }
        };
    }

    private void held(final String issue) {
        if (!plan.scope().holds(issue)) {
            throw WorkRefusal.notInPlan(plan.id(), issue);
        }
    }

    private boolean further(final AssistantChange.PlanBlocker blocker) {
        final String issue = blocker.issue();
        final String by = blocker.blockedBy();
        held(issue);
        held(by);
        if (issue.equals(by)) {
            throw WorkRefusal.invalidInput(
                    project, "An issue cannot wait for itself.", "issue", issue);
        }
        if (plan.inputs().blockersOf(issue).contains(by)
                || board.issue(issue).filter(on -> on.blockedBy().contains(by)).isPresent()) {
            return false;
        }
        final Set<String> together = together(issue);
        final Set<String> waiting = together.contains(by) ? Set.of(issue) : together;
        if (waiting.stream().anyMatch(each -> PlanBlockers.waitsFor(by, each, this::blockers))) {
            throw WorkRefusal.invalidInput(
                    project,
                    "The blocker waits for the issue, so both would wait forever.",
                    "issue",
                    issue);
        }
        return true;
    }

    /**
     * What keeps an issue: its own blockers, its open sub-issues, without which it goes no further,
     * and the blockers of the issues one task not begun works with it, which starts with none of
     * them held back.
     */
    private Set<String> blockers(final String issue) {
        final Set<String> together = together(issue);
        final Set<String> all = new LinkedHashSet<>();
        for (final String each : together) {
            all.addAll(own(each));
        }
        all.removeAll(together);
        all.addAll(own(issue));
        board.issue(issue).ifPresent(on -> all.addAll(children(on)));
        return all;
    }

    /** The open sub-issues of an issue, but for those that wait for it and so come after it. */
    private List<String> children(final Issue issue) {
        return BoardIndex.of(board).children(issue.id()).stream()
                .filter(child -> child.repository().equals(issue.repository()))
                .filter(child -> !board.workflow().closed().contains(child.state()))
                .map(Issue::id)
                .filter(child -> !PlanBlockers.waitsFor(child, issue.id(), this::onBoard))
                .toList();
    }

    private List<String> onBoard(final String issue) {
        return board.issue(issue).map(Issue::blockedBy).orElse(List.of());
    }

    /** The issues of the task not begun that works an issue, the issue alone where none does. */
    private Set<String> together(final String issue) {
        final @Nullable Run run = run(issue);
        final Set<String> together = new LinkedHashSet<>(List.of(issue));
        if (run != null) {
            run.offers().stream()
                    .filter(offer -> offer.status().equals("OFFERED"))
                    .map(offer -> offer.binding().issues())
                    .filter(issues -> issues.contains(issue))
                    .forEach(together::addAll);
        }
        return together;
    }

    private @Nullable Run run(final String issue) {
        final @Nullable String story = plan.scope().storyOf(issue);
        return RunKeys.ofPlan(work, story == null ? issue : story, plan.id());
    }

    private Set<String> own(final String issue) {
        return PlanBlockers.inPlan(
                issue, board.issue(issue).orElse(null), plan.inputs(), run(issue));
    }

    private void within(final AssistantChange.SubAgents subAgents) {
        final String lane = subAgents.lane();
        if (!lanes.contains(lane)) {
            throw WorkRefusal.invalidInput(project, "The plan has no such lane.", "lane", lane);
        }
        final int most = plan.inputs().person().subAgents().getOrDefault(lane, 0);
        if (subAgents.count() > most) {
            throw WorkRefusal.boundReached(lane, most);
        }
    }

    private void within(final AssistantChange.WipLimit wip) {
        final @Nullable Long count = wip.count();
        final @Nullable Integer most = plan.inputs().person().wip();
        if (count != null && most != null && count > most) {
            throw WorkRefusal.boundReached(most);
        }
    }
}
