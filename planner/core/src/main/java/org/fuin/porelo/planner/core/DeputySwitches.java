package org.fuin.porelo.planner.core;

import java.time.Clock;
import org.fuin.porelo.planner.core.deputy.DeputyRole;
import org.fuin.porelo.planner.core.plan.Plan;
import org.jspecify.annotations.Nullable;

/** Switches the deputy of a running plan on and off for the person. */
public final class DeputySwitches {

    private final ProjectRules rules;

    private final Clock clock;

    private final @Nullable PlanRecording recording;

    DeputySwitches(
            final ProjectRules rules, final Clock clock, final @Nullable PlanRecording recording) {
        this.rules = rules;
        this.clock = clock;
        this.recording = recording;
    }

    /**
     * Switches a plan's deputy. Off ends the rights of the deputy that runs in the same write, so
     * an answer is either taken before it or refused; the same value again writes nothing.
     *
     * @param project the project's name, for a refusal
     * @param plan the plan's checked id
     * @param on whether the plan is to have a deputy
     * @return the plan after it
     * @throws WorkRefusal {@code NoPlan} when the plan does not run, {@code InvalidSettings} when
     *     the work rules name no role of a deputy
     */
    public Plan set(final String project, final String plan, final boolean on) {
        final @Nullable PlanRecording plans = recording;
        if (plans == null) {
            throw WorkRefusal.noPlan(project, "The project keeps no plan.");
        }
        final Plans its = plans.plans(plan);
        plans.deputies()
                .switched(
                        plan,
                        on,
                        clock.instant(),
                        work -> {
                            if (!its.released(work, project).running()) {
                                throw WorkRefusal.noPlan(project, "The plan does not run.");
                            }
                            requireRole(rules.current());
                        });
        return its.released(plans.standing(), project);
    }

    /**
     * Refuses a switch where the work rules name no role a deputy could take.
     *
     * @param work the work rules
     * @throws WorkRefusal {@code InvalidSettings} when they name none
     */
    public static void requireRole(final Work work) {
        if (DeputyRole.of(work) == null) {
            throw WorkRefusal.invalidSettings("The work rules name no role of a deputy.");
        }
    }
}
