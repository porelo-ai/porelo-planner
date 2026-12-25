package org.fuin.porelo.planner.app;

import java.util.function.Function;
import org.fuin.porelo.contracts.planner.PlanPlacements;
import org.fuin.porelo.planner.core.Plans;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.TaskRole;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.porelo.PlacedOffers;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.PlanStore;
import org.fuin.porelo.planner.store.PlanningStore;
import org.jspecify.annotations.Nullable;

/**
 * Takes the changes a plan's assistant makes to its plan's inputs. Who calls, whether the plan is
 * held and the first board are read before the work record is held, since they may wait for Porelo
 * or the tracker; the call is judged in the hold that writes.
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
        final PlanCallers.Read read = callers.read(project, caller);
        final WorkRun work = projects.work(project);
        // Judged before the board is read too, so who may not change it is not told to wait.
        judge(read, work.snapshot(), plan);
        final @Nullable Plans plans = work.plans(plan);
        if (plans == null) {
            throw WorkRefusal.noPlan(project, "The project holds no such plan.");
        }
        // Waits as a read does, so a board that still loads is told as that.
        final Board board =
                ScopedValue.where(PlanningStore.BOARD_WAIT, PlanningStore.BoardWait.READ)
                        .call(() -> projects.store(project).board());
        final Plans.InputChanged changed;
        try {
            changed =
                    plans.changeInputs(
                            asked,
                            snapshot -> judge(read, snapshot, plan),
                            // After the board, whose read may take long.
                            NeedsYouAnswers.hold(placed.apply(project), plan),
                            board,
                            project);
        } catch (final PlanStore.Unavailable unwritten) {
            throw WorkRefusal.recordUnavailable(project, String.valueOf(unwritten.getMessage()));
        }
        // The new placements start or take back offers, so the starter and the windows look again.
        changes.saved(project);
        return PlanService.placements(changed.revision(), changed.plan());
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
