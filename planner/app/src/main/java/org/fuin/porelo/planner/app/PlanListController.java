package org.fuin.porelo.planner.app;

import org.fuin.porelo.contracts.planner.PlansList;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Serves the list of every plan of every project as the contract describes it. */
@RestController
public class PlanListController {

    private final PlanListService plans;

    /**
     * Makes the controller.
     *
     * @param plans the list of the projects' plans
     */
    public PlanListController(final PlanListService plans) {
        this.plans = plans;
    }

    /**
     * Answers every plan of every project, each summed up.
     *
     * @return the plans
     */
    @GetMapping("/plans")
    public PlansList listPlans() {
        return plans.list();
    }
}
