package org.fuin.porelo.planner.app;

import java.util.function.Function;
import org.fuin.porelo.planner.core.DeputyAnswers;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.porelo.PlacedOffers;
import org.fuin.porelo.planner.store.PlanningStore;
import org.jspecify.annotations.Nullable;

/**
 * Takes the answers a plan's deputy, or the person, gives to what an issue of the plan asks. Who
 * calls, whether the plan is held and the first board are read before the work record is held,
 * since they may wait for Porelo or the tracker; the call is judged in the hold that writes.
 */
final class NeedsYouAnswers {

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
    NeedsYouAnswers(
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
     * Answers an issue of a plan.
     *
     * @param project the project's checked name
     * @param plan the plan's id
     * @param issue the issue
     * @param asked the answer and what the caller saw
     * @param caller the caller the access filter verified
     * @return the answer as kept
     * @throws WorkRefusal when the call or the answer is refused
     * @throws org.fuin.porelo.planner.store.StoreException when the project's board cannot be read
     */
    DeputyAnswers.Given answer(
            final String project,
            final String plan,
            final String issue,
            final DeputyAnswers.Asked asked,
            final Caller caller) {
        projects.installationForPlans().requirePlans(project);
        final PlanCallers.Read read = callers.read(project, caller);
        // Judged before the board is read too, so who may not answer is not told to wait for it.
        read.judge(projects.work(project).snapshot(), plan, Role.Right.DECIDE);
        final PlacedOffers.@Nullable Decision now = placed.apply(project);
        // Waits as a read does, so a board that still loads is told as that.
        ScopedValue.where(PlanningStore.BOARD_WAIT, PlanningStore.BoardWait.READ)
                .call(() -> projects.store(project).board());
        final DeputyAnswers.Given given =
                projects.work(project)
                        .deputy()
                        .answer(
                                project,
                                plan,
                                issue,
                                asked,
                                work -> read.judge(work, plan, Role.Right.DECIDE),
                                hold(now, plan));
        // The plan's next pass places the work that is done again.
        changes.saved(project);
        return given;
    }

    /**
     * Whether the plan starts nothing now, for all plans of the project or for a usage bound of its
     * own; unknown before their first pass.
     */
    static DeputyAnswers.Hold hold(
            final PlacedOffers.@Nullable Decision placed, final String plan) {
        if (placed == null) {
            return DeputyAnswers.Hold.UNKNOWN;
        }
        if (placed.plan().startsNothing()) {
            return DeputyAnswers.Hold.HELD;
        }
        return placed.overBound().containsKey(plan)
                ? DeputyAnswers.Hold.OVER_BOUND
                : DeputyAnswers.Hold.GOES_ON;
    }
}
