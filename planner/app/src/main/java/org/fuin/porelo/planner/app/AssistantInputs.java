package org.fuin.porelo.planner.app;

import java.util.function.Function;
import org.fuin.porelo.contracts.base.Json;
import org.fuin.porelo.contracts.planner.PlanPlacements;
import org.fuin.porelo.contracts.planner.PlanSplit;
import org.fuin.porelo.contracts.planner.PlanSplitResult;
import org.fuin.porelo.contracts.planner.TrackerProblem;
import org.fuin.porelo.planner.core.DeputyAnswers;
import org.fuin.porelo.planner.core.DeputyReports;
import org.fuin.porelo.planner.core.PlanSplits;
import org.fuin.porelo.planner.core.Plans;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.SplitCall;
import org.fuin.porelo.planner.core.TaskRole;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.porelo.PlacedOffers;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.StorySplit;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.PlanStore;
import org.fuin.porelo.planner.store.PlanningStore;
import org.jspecify.annotations.Nullable;

/**
 * Takes the changes a plan's assistant makes to its plan's inputs, and its splits of the plan's
 * stories. Who calls, whether the plan is held and the first board are read before the work record
 * is held, since they may wait for Porelo or the tracker; the call is judged in the hold that
 * writes.
 */
final class AssistantInputs {

    private final WorkProjects projects;
    private final ChangesRegistry changes;
    private final PlanCallers callers;
    private final Function<String, PlacedOffers.@Nullable Decision> placed;

    /**
     * Makes the use case.
     *
     * @param projects the projects
     * @param changes told of a project whose work changed
     * @param callers reads who calls
     * @param placed what a project's plans decided at the last pass, null before the first
     */
    AssistantInputs(
            final WorkProjects projects,
            final ChangesRegistry changes,
            final PlanCallers callers,
            final Function<String, PlacedOffers.@Nullable Decision> placed) {
        this.projects = projects;
        this.changes = changes;
        this.callers = callers;
        this.placed = placed;
    }

    /**
     * Changes one input of a plan.
     *
     * @param project the project's checked name
     * @param plan the plan's checked id
     * @param asked the change
     * @param caller the task the access filter verified
     * @return the placements the change gives, at the revision of the change
     * @throws WorkRefusal when the change is refused, nothing then being written
     * @throws org.fuin.porelo.planner.store.StoreException when the project's board cannot be read
     */
    PlanPlacements change(
            final String project,
            final String plan,
            final Plans.InputCall asked,
            final Caller caller) {
        final Plans.InputChanged changed =
                called(
                        project,
                        plan,
                        caller,
                        (work, judge, hold, board) -> {
                            final @Nullable Plans plans = work.plans(plan);
                            if (plans == null) {
                                throw noPlan(project);
                            }
                            return plans.changeInputs(asked, judge, hold, board, project);
                        });
        return PlanService.placements(changed.revision(), changed.plan());
    }

    /**
     * Splits a story of a plan into new issues.
     *
     * @param project the project's checked name
     * @param plan the plan's checked id
     * @param asked the split
     * @param caller the task the access filter verified
     * @return what is known of each issue by now
     * @throws WorkRefusal when the split is refused, nothing then being made
     * @throws org.fuin.porelo.planner.store.StoreException when the project's board cannot be read,
     *     or while another split of the plan is under way
     */
    PlanSplit split(
            final String project, final String plan, final SplitCall asked, final Caller caller) {
        final StorySplit split =
                called(
                        project,
                        plan,
                        caller,
                        (work, judge, hold, _) -> {
                            final @Nullable PlanSplits splits = work.splits();
                            if (splits == null) {
                                throw noPlan(project);
                            }
                            return splits.split(plan, asked, judge, hold, project);
                        });
        return new PlanSplit(
                split.revision(), split.parts().stream().map(AssistantInputs::result).toList());
    }

    private static PlanSplitResult result(final StorySplit.Part part) {
        final @Nullable String refusal = part.refusal();
        return new PlanSplitResult(
                part.issue(),
                refusal == null ? null : TrackerProblem.read(Json.parse(refusal)).orThrow());
    }

    private static WorkRefusal noPlan(final String project) {
        return WorkRefusal.noPlan(project, "The project holds no such plan.");
    }

    /** What a call changes, judged in the hold that writes. */
    @FunctionalInterface
    private interface Change<T> {
        T by(WorkRun work, DeputyReports.Caller judge, DeputyAnswers.Hold hold, Board board);
    }

    private <T> T called(
            final String project, final String plan, final Caller caller, final Change<T> change) {
        final PlanCallers.Read read = callers.read(project, caller);
        final WorkRun work = projects.work(project);
        // Judged before the board is read too, so who may not change it is not told to wait.
        judge(read, work.snapshot(), plan);
        // Waits as a read does, so a board that still loads is told as that.
        final Board board =
                ScopedValue.where(PlanningStore.BOARD_WAIT, PlanningStore.BoardWait.READ)
                        .call(() -> projects.store(project).board());
        final T changed;
        try {
            changed =
                    change.by(
                            work,
                            snapshot -> judge(read, snapshot, plan),
                            // After the board, whose read may take long.
                            NeedsYouAnswers.hold(placed.apply(project), plan),
                            board);
        } catch (final PlanStore.Unavailable unwritten) {
            throw WorkRefusal.recordUnavailable(project, String.valueOf(unwritten.getMessage()));
        }
        // The plan's new state starts or takes back offers, so the starter and the windows look
        // again.
        changes.saved(project);
        return changed;
    }

    private static TaskRole judge(
            final PlanCallers.Read read, final Snapshot work, final String plan) {
        final @Nullable TaskRole role = read.judge(work, plan, Role.Right.PLAN);
        if (role == null) {
            // Only a task calls it: the person sets the inputs themselves.
            throw WorkRefusal.notThisPlan(plan);
        }
        return role;
    }
}
