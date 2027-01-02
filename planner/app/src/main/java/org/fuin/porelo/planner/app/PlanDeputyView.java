package org.fuin.porelo.planner.app;

import java.util.function.Function;
import org.fuin.porelo.contracts.planner.PlanDeputyAct;
import org.fuin.porelo.contracts.planner.PlanDeputyRun;
import org.fuin.porelo.contracts.planner.PlanDeputySwitch;
import org.fuin.porelo.planner.core.TaskProtection;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.deputy.DeputyRole;
import org.fuin.porelo.planner.core.deputy.DeputyState;
import org.fuin.porelo.planner.core.work.PlanDeputy;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.jspecify.annotations.Nullable;

/** A plan's deputy as the description answers it. */
final class PlanDeputyView {

    private PlanDeputyView() {}

    /**
     * How the plan's deputy stands, when it was switched and ran and what it did, as the work
     * record keeps it.
     *
     * @param rules the project's work rules
     * @param work the project's work record
     * @param plan the plan's id
     * @param state how the deputy stands now
     * @param protections what Porelo's record of each time it ran says of its protection
     * @return the answer, or null where the work rules name no role of a deputy
     */
    static org.fuin.porelo.contracts.planner.@Nullable PlanDeputy of(
            final Work rules,
            final Snapshot work,
            final String plan,
            final DeputyState state,
            final Function<PlanDeputy.Ran, TaskProtection> protections) {
        if (DeputyRole.of(rules) == null) {
            return null;
        }
        final PlanDeputy deputy = work.deputies().getOrDefault(plan, PlanDeputy.NONE);
        return new org.fuin.porelo.contracts.planner.PlanDeputy(
                state.kind().name(),
                state.why(),
                deputy.switches().stream()
                        .map(each -> new PlanDeputySwitch(each.at().toString(), each.on()))
                        .toList(),
                deputy.ran().stream()
                        .map(
                                ran -> {
                                    final TaskProtection protection = protections.apply(ran);
                                    return PlanDeputyRun.builder()
                                            .since(ran.since().toString())
                                            .until(
                                                    ran.until() == null
                                                            ? null
                                                            : ran.until().toString())
                                            .weaker(protection.weaker())
                                            .runtime(protection.runtime())
                                            .lacks(protection.lacks())
                                            .build();
                                })
                        .toList(),
                deputy.acts().stream()
                        .map(
                                act ->
                                        new PlanDeputyAct(
                                                act.at().toString(),
                                                act.issue(),
                                                act.answer(),
                                                act.finding(),
                                                act.outcome()))
                        .toList());
    }
}
