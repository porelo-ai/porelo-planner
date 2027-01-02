package org.fuin.porelo.planner.core.deputy;

import java.util.Map;
import org.fuin.porelo.planner.core.DeputyRules;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.plan.PlanReasons;
import org.fuin.porelo.planner.core.plan.Reason;
import org.fuin.porelo.planner.core.porelo.PoreloStarts;
import org.fuin.porelo.planner.core.work.PlanDeputy;
import org.fuin.porelo.planner.core.work.PlanTaskKeys;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.jspecify.annotations.Nullable;

/** The plan's deputy, which answers for the person. */
final class DeputyKind implements PlanTaskKind {

    /** The one there is, as it keeps nothing. */
    static final PlanTaskKind INSTANCE = new DeputyKind();

    private static final PlanTaskWords WORDS =
            new PlanTaskWords("deputy", "it starts by itself", true);

    private DeputyKind() {}

    @Override
    public @Nullable Role role(final Work work) {
        return DeputyRole.of(work);
    }

    @Override
    public PlanTaskRules rules(final Work work) {
        final DeputyRules rules = work.deputy();
        return new PlanTaskRules(rules.interval(), rules.agent(), rules.model());
    }

    @Override
    public String key(final String plan) {
        return PlanTaskKeys.DEPUTY.next(plan);
    }

    @Override
    public PoreloStarts.Offer order(
            final String project,
            final String plan,
            final String name,
            final PlanDeputy.Current next,
            final Work work) {
        return DeputyOrder.of(project, plan, name, next.key(), next.role(), work.deputy());
    }

    @Override
    public Map<String, PlanDeputy> kept(final Snapshot work) {
        return work.deputies();
    }

    @Override
    public Snapshot withKept(final Snapshot work, final Map<String, PlanDeputy> tasks) {
        return work.withDeputies(tasks);
    }

    @Override
    public boolean on(final PlanDeputy task) {
        return task.on();
    }

    @Override
    public Reason silent() {
        return PlanReasons.DEPUTY_SILENT;
    }

    @Override
    public PlanTaskWords words() {
        return WORDS;
    }
}
