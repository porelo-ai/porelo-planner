package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import org.fuin.porelo.contracts.planner.PlanWatch;
import org.fuin.porelo.contracts.planner.WatchFinding;
import org.fuin.porelo.contracts.planner.WatchedTask;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** Serves what a plan's deputy reads and does, to the person and to the plan's own tasks. */
@RestController
public class PlanDeputyController {

    private final PlanService plans;

    private final PlanWatchService watch;

    /**
     * Makes the controller.
     *
     * @param plans the projects' plans
     * @param watch the plans' watch
     */
    public PlanDeputyController(final PlanService plans, final PlanWatchService watch) {
        this.plans = plans;
        this.watch = watch;
    }

    /**
     * Answers what the watch of a plan sees now.
     *
     * @param project the project's name
     * @param plan the plan's id
     * @param request the request, which names its caller
     * @return the plan's tasks at work and the findings past their bound
     */
    @GetMapping("/projects/{project}/plans/{plan}/watch")
    public PlanWatch getPlanWatch(
            @PathVariable("project") final String project,
            @PathVariable("plan") final String plan,
            final HttpServletRequest request) {
        final String name = BoardController.name(project);
        plans.requireInstallation(name);
        final org.fuin.porelo.planner.core.watch.PlanWatch seen =
                watch.watch(name, PlanController.id(plan, name), AccessFilter.caller(request));
        return new PlanWatch(
                seen.at().toString(),
                seen.tasks().stream()
                        .map(
                                task ->
                                        new WatchedTask(
                                                task.task(),
                                                task.issues(),
                                                task.lastSign().toString(),
                                                task.noEstimate(),
                                                task.mark()))
                        .toList(),
                seen.findings().stream()
                        .map(
                                finding ->
                                        new WatchFinding(
                                                finding.finding().name(),
                                                finding.issue(),
                                                finding.task(),
                                                finding.measured(),
                                                finding.bound()))
                        .toList());
    }
}
