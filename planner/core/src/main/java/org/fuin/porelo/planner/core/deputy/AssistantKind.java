package org.fuin.porelo.planner.core.deputy;

import java.util.Map;
import org.fuin.porelo.planner.core.AssistantRules;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.plan.PlanReasons;
import org.fuin.porelo.planner.core.plan.Reason;
import org.fuin.porelo.planner.core.porelo.PoreloStarts;
import org.fuin.porelo.planner.core.work.PlanDeputy;
import org.fuin.porelo.planner.core.work.PlanTaskKeys;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.jspecify.annotations.Nullable;

/** The plan's assistant, which watches the plan for the person and which no plan waits for. */
final class AssistantKind implements PlanTaskKind {

    /** The one there is, as it keeps nothing. */
    static final PlanTaskKind INSTANCE = new AssistantKind();

    private static final PlanTaskWords WORDS =
            new PlanTaskWords("assistant", "the planner starts it then", false);

    private AssistantKind() {}

    @Override
    public @Nullable Role role(final Work work) {
        return AssistantRole.of(work);
    }

    @Override
    public PlanTaskRules rules(final Work work) {
        final AssistantRules rules = work.assistant();
        return new PlanTaskRules(AssistantRules.INTERVAL, rules.agent(), rules.model());
    }

    @Override
    public String key(final String plan) {
        return PlanTaskKeys.ASSISTANT.next(plan);
    }

    @Override
    public PoreloStarts.Offer order(
            final String project,
            final String plan,
            final String name,
            final PlanDeputy.Current next,
            final Work work) {
        return AssistantOrder.of(project, plan, name, next.key(), next.role(), work.assistant());
    }

    @Override
    public Map<String, PlanDeputy> kept(final Snapshot work) {
        return work.assistants();
    }

    @Override
    public Snapshot withKept(final Snapshot work, final Map<String, PlanDeputy> tasks) {
        return work.withAssistants(tasks);
    }

    @Override
    public Reason silent() {
        return PlanReasons.ASSISTANT_SILENT;
    }

    @Override
    public PlanTaskWords words() {
        return WORDS;
    }
}
