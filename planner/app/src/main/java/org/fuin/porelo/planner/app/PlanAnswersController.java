package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import org.fuin.porelo.contracts.planner.NeedAnswered;
import org.fuin.porelo.contracts.planner.PlanRunningWork;
import org.fuin.porelo.planner.core.DeputyAnswers;
import org.fuin.porelo.planner.store.Ids;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** Serves what the issues of a plan ask and takes the answers of the person or its deputy. */
@RestController
public class PlanAnswersController {

    private final PlanService plans;

    private final PlanWorkService work;

    private final NeedsYouAnswers answers;

    /**
     * Makes the controller.
     *
     * @param plans the projects' plans
     * @param work the plans' running work
     * @param answers takes the answers
     */
    PlanAnswersController(
            final PlanService plans, final PlanWorkService work, final NeedsYouAnswers answers) {
        this.plans = plans;
        this.work = work;
        this.answers = answers;
    }

    /**
     * Answers a plan's running work.
     *
     * @param project the project's name
     * @param plan the plan's id
     * @param request the request, which names its caller
     * @return the plan's runs and the items that ask, each with the answers its deputy may give
     */
    @GetMapping("/projects/{project}/plans/{plan}/work")
    public PlanRunningWork getPlanWork(
            @PathVariable("project") final String project,
            @PathVariable("plan") final String plan,
            final HttpServletRequest request) {
        final String name = BoardController.name(project);
        plans.requireInstallation(name);
        return work.work(name, PlanController.id(plan, name), AccessFilter.caller(request));
    }

    /**
     * Takes an answer to what an issue of a plan asks.
     *
     * @param project the project's name
     * @param plan the plan's id
     * @param issue the issue's id
     * @param request the request, with the answer and the versions seen
     * @return the answer and the plan's revision that holds it
     */
    @PostMapping("/projects/{project}/plans/{plan}/issues/{issue}/needs-you")
    public NeedAnswered answerNeedsYou(
            @PathVariable("project") final String project,
            @PathVariable("plan") final String plan,
            @PathVariable("issue") final String issue,
            final HttpServletRequest request) {
        final String name = BoardController.name(project);
        final String id = PlanController.id(plan, name);
        final String checked = BoardController.checked(name, () -> Ids.issue(issue), "issue");
        final DeputyAnswers.Given given =
                answers.answer(
                        name,
                        id,
                        checked,
                        PlanRequests.needAnswer(SentBody.of(request, SentBody.MOST)),
                        AccessFilter.caller(request));
        return new NeedAnswered(given.issue(), given.answer().name(), given.revision());
    }
}
