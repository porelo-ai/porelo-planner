package org.fuin.porelo.planner.core.deputy;

import java.util.List;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.WorkOrder;
import org.fuin.porelo.planner.core.porelo.OfferStarts;
import org.fuin.porelo.planner.core.porelo.PlanChat;
import org.fuin.porelo.planner.core.porelo.PoreloStarts;
import org.fuin.porelo.planner.core.porelo.StockPurposes;
import org.fuin.porelo.planner.core.work.Offered;

/**
 * What the Start of a plan's standing task is called with, whatever its kind: a task of its plan,
 * in no repository and for no issue, that draws from the plan's own stock.
 *
 * @param project the project's name
 * @param plan the plan's id
 * @param key the caller key
 * @param role the role
 * @param agent the agent program, or empty for none, so Porelo takes the one signed in
 * @param model the model, or empty for none
 * @param display the name a person is shown for the task
 */
record PlanTaskOrder(
        String project,
        String plan,
        String key,
        Role role,
        String agent,
        String model,
        String display) {

    /** The Start with what the task is told first. */
    PoreloStarts.Offer told(final String prompt) {
        return new PoreloStarts.Offer(
                        project,
                        new Offered(
                                key,
                                new WorkOrder.Task(
                                        "",
                                        List.of(),
                                        role,
                                        agent,
                                        model,
                                        null,
                                        "UNATTENDED",
                                        prompt,
                                        List.of())),
                        null,
                        OfferStarts.RUN_MINUTES,
                        true,
                        StockPurposes.plan(plan),
                        PlanChat.name(plan))
                .named(display);
    }
}
