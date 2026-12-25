package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;
import org.fuin.porelo.contracts.planner.PlanInputChange;
import org.fuin.porelo.contracts.planner.PlanInputChangeRequest;
import org.fuin.porelo.contracts.planner.PlanPlacements;
import org.fuin.porelo.planner.core.Plans;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.plan.AssistantChange;
import org.jspecify.annotations.Nullable;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** Serves what a plan's assistant does to its own plan. */
@RestController
class PlanAssistantController {

    private final PlanService plans;

    private final AssistantInputs inputs;

    /**
     * Makes the controller.
     *
     * @param plans the projects' plans
     * @param inputs takes the changes
     */
    PlanAssistantController(final PlanService plans, final AssistantInputs inputs) {
        this.plans = plans;
        this.inputs = inputs;
    }

    /**
     * Takes one change of a running plan's inputs by its assistant.
     *
     * @param project the project's name
     * @param plan the plan's id
     * @param request the request, which names its caller and holds the change
     * @param response the response, whose status says not found
     * @return the placements the change gives; not found with an empty body for the person, who
     *     sets the inputs themselves
     */
    @PostMapping("/projects/{project}/plans/{plan}/inputs")
    @Nullable PlanPlacements changePlanInputs(
            @PathVariable("project") final String project,
            @PathVariable("plan") final String plan,
            final HttpServletRequest request,
            final HttpServletResponse response) {
        if (PlannerSocket.of(request) != PlannerSocket.TASKS) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            return null;
        }
        final String name = BoardController.name(project);
        plans.requireInstallation(name);
        final String id = PlanController.id(plan, name);
        final PlanInputChangeRequest sent =
                SentBody.of(request, SentBody.MOST)
                        .whole(PlanInputChangeRequest::read, PlanAssistantController::refused);
        return inputs.change(
                name,
                id,
                new Plans.InputCall(change(sent.change()), sent.reason(), sent.seen().revision()),
                AccessFilter.caller(request));
    }

    private static AssistantChange change(final PlanInputChange sent) {
        final var left = sent.remainingEstimate();
        final var blocker = sent.planBlocker();
        final var subAgents = sent.subAgents();
        final var wip = sent.wip();
        final List<AssistantChange> named =
                Stream.<@Nullable AssistantChange>of(
                                left == null
                                        ? null
                                        : new AssistantChange.RemainingEstimate(
                                                left.issue(), left.minutes()),
                                blocker == null
                                        ? null
                                        : new AssistantChange.PlanBlocker(
                                                blocker.issue(), blocker.blockedBy()),
                                subAgents == null
                                        ? null
                                        : new AssistantChange.SubAgents(
                                                subAgents.lane(), subAgents.count()),
                                wip == null ? null : new AssistantChange.WipLimit(wip.count()))
                        .filter(Objects::nonNull)
                        .toList();
        if (named.size() != 1) {
            throw refused();
        }
        return named.getFirst();
    }

    private static RuntimeException refused() {
        return WorkRefusal.invalidSettings(
                "A change names one of remainingEstimate, planBlocker, subAgents and wip, its"
                        + " reason and the revision seen, each in its shape.");
    }
}
