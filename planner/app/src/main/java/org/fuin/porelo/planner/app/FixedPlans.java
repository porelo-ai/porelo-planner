package org.fuin.porelo.planner.app;

import java.time.Instant;
import org.fuin.porelo.planner.app.answers.Plan;
import org.fuin.porelo.planner.app.answers.PlansList;
import org.jspecify.annotations.Nullable;

/** Plans answered as they are written down, in place of the plans the projects hold. */
public interface FixedPlans {

    /**
     * Whether they are answered at all, decided as the planner starts.
     *
     * @return true when every plan's answer is a fixed one
     */
    boolean answered();

    /**
     * The fixed plan, as its project's one plan.
     *
     * @param placements whether the answer names the placements
     * @return the plan
     */
    Plan plan(boolean placements);

    /**
     * When the fixed plan started.
     *
     * @return the time
     */
    Instant started();

    /**
     * Names the fixed plan anew until the next reset.
     *
     * @param name the checked name
     */
    void rename(String name);

    /**
     * The fixed plans of every project.
     *
     * @return the plans
     */
    PlansList plans();

    /**
     * The fixed plans while they are answered.
     *
     * @param plans the fixed plans, or null for a service made without any
     * @return them, or null when the projects' own plans are answered
     */
    static @Nullable FixedPlans answered(final @Nullable FixedPlans plans) {
        return plans != null && plans.answered() ? plans : null;
    }
}
