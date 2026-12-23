package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.fuin.porelo.contracts.planner.PlanWatch;
import org.fuin.porelo.contracts.planner.ReportFinding;
import org.fuin.porelo.contracts.planner.TaskReportRequest;
import org.fuin.porelo.contracts.planner.TaskReported;
import org.fuin.porelo.contracts.planner.WatchFinding;
import org.fuin.porelo.contracts.planner.WatchedTask;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.store.Ids;
import org.jspecify.annotations.Nullable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** Serves what a plan's deputy reads and does, to the person and to the plan's own tasks. */
@RestController
public class PlanDeputyController {

    private final PlanService plans;

    private final PlanWatchService watch;

    private final TaskReports reports;

    /**
     * Makes the controller.
     *
     * @param plans the projects' plans
     * @param watch the plans' watch
     * @param reports takes the reports of the plans' deputies
     */
    public PlanDeputyController(
            final PlanService plans, final PlanWatchService watch, final TaskReports reports) {
        this.plans = plans;
        this.watch = watch;
        this.reports = reports;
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

    /**
     * Takes a report of the plan's deputy on a task of the plan.
     *
     * @param project the project's name
     * @param plan the plan's id
     * @param task the task's name
     * @param request the request, which names its caller and holds the report
     * @param response the response, whose status says not found
     * @return what the report led to; not found with an empty body for the person, who stops work
     *     by the operations of a story
     */
    @PostMapping("/projects/{project}/plans/{plan}/tasks/{task}/report")
    public @Nullable TaskReported reportTask(
            @PathVariable("project") final String project,
            @PathVariable("plan") final String plan,
            @PathVariable("task") final String task,
            final HttpServletRequest request,
            final HttpServletResponse response) {
        if (PlannerSocket.of(request) != PlannerSocket.TASKS) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            return null;
        }
        final String name = BoardController.name(project);
        plans.requireInstallation(name);
        final String id = PlanController.id(plan, name);
        final TaskReportRequest report =
                SentBody.of(request, SentBody.MOST)
                        .whole(TaskReportRequest::read, PlanDeputyController::reportRefused);
        if (!Ids.isTask(task)
                || (report.finding() == ReportFinding.RULE_BROKEN) != (report.rule() != null)) {
            throw reportRefused();
        }
        return reports.report(name, id, task, report, AccessFilter.caller(request));
    }

    private static RuntimeException reportRefused() {
        return WorkRefusal.invalidSettings(
                "A report names its finding, the rule of a broken one alone, its reason and the"
                        + " task's mark seen.");
    }
}
