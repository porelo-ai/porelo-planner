package org.fuin.porelo.planner.app;

import org.fuin.porelo.contracts.planner.PlanDeputyAct;
import org.fuin.porelo.contracts.planner.PlanDeputyRun;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.deputy.DeputyRole;
import org.fuin.porelo.planner.core.work.PlanDeputy;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.jspecify.annotations.Nullable;

/** A plan's deputy as the description answers it. */
final class PlanDeputyView {

    private PlanDeputyView() {}

    /**
     * When the plan's deputy ran and what it did, as the work record keeps it.
     *
     * @param rules the project's work rules
     * @param work the project's work record
     * @param plan the plan's id
     * @return the answer, or null where the work rules name no role of a deputy
     */
    static org.fuin.porelo.contracts.planner.@Nullable PlanDeputy of(
            final Work rules, final Snapshot work, final String plan) {
        if (DeputyRole.of(rules) == null) {
            return null;
        }
        final PlanDeputy deputy = work.deputies().getOrDefault(plan, PlanDeputy.NONE);
        return new org.fuin.porelo.contracts.planner.PlanDeputy(
                deputy.ran().stream()
                        .map(
                                ran ->
                                        PlanDeputyRun.builder()
                                                .since(ran.since().toString())
                                                .until(
                                                        ran.until() == null
                                                                ? null
                                                                : ran.until().toString())
                                                .build())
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
