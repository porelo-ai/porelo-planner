package org.fuin.porelo.planner.core.deputy;

import java.util.List;
import org.fuin.porelo.planner.core.DeputyRules;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.WorkOrder;
import org.fuin.porelo.planner.core.porelo.OfferStarts;
import org.fuin.porelo.planner.core.porelo.PlanChat;
import org.fuin.porelo.planner.core.porelo.PoreloStarts;
import org.fuin.porelo.planner.core.porelo.StockPurposes;
import org.fuin.porelo.planner.core.work.Offered;

/**
 * What a deputy's Start is called with: a task of its plan, in no repository and for no issue, that
 * draws from the plan's own stock. It names the agent and the model of the work rules; without them
 * it names neither, so Porelo takes the one signed in and refuses where several are.
 */
public final class DeputyOrder {

    private DeputyOrder() {}

    public static PoreloStarts.Offer of(
            final String project,
            final String plan,
            final String key,
            final Role role,
            final DeputyRules rules) {
        return new PoreloStarts.Offer(
                project,
                new Offered(
                        key,
                        new WorkOrder.Task(
                                "",
                                List.of(),
                                role,
                                rules.agent(),
                                rules.model(),
                                null,
                                "UNATTENDED",
                                prompt(project, plan, rules),
                                List.of())),
                null,
                OfferStarts.RUN_MINUTES,
                true,
                StockPurposes.plan(plan),
                PlanChat.name(plan));
    }

    private static String prompt(final String project, final String plan, final DeputyRules rules) {
        final long minutes = rules.interval().toMinutes();
        return "You are the deputy of the plan "
                + plan
                + " of the project "
                + project
                + ". You answer for the person what is yours to answer in this plan, and you report"
                + " a task that stalls. You work on no issue and change no file.\n\n"
                + "Read the watch of this plan with the planner's getPlanWatch now, and then once"
                + " every "
                + minutes
                + (minutes == 1 ? " minute" : " minutes")
                + " for as long as you run. The plan starts no work before your first read, and it"
                + " stands still when you are silent for two such intervals.\n\n"
                + "After each read, read the plan's work with getPlanWork too: it names each issue"
                + " that asks, the cause where a start or a stop was refused, and the answers you"
                + " may give. Then:\n"
                + "- Answer an issue of the plan that asks and that the planner lets you answer:"
                + " have it started again, send it to rework, move it back, or leave it to the"
                + " person. Give your reason each time. An issue may be started again, or sent to"
                + " rework, at most "
                + rules.retries()
                + (rules.retries() == 1 ? " time" : " times")
                + ".\n"
                + "- Report each task the watch marks, with the finding it names.\n"
                + "- Leave to the person whatever the planner refuses you, and whatever you are"
                + " not sure of.\n\n"
                + "Do not end by yourself: wait for the interval to pass and read the watch again.";
    }
}
