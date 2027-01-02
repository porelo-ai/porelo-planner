package org.fuin.porelo.planner.core.deputy;

import java.util.Map;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.plan.Reason;
import org.fuin.porelo.planner.core.porelo.PoreloStarts;
import org.fuin.porelo.planner.core.work.PlanDeputy;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.jspecify.annotations.Nullable;

/** A kind of standing task that each running plan may have one of: what sets it apart. */
interface PlanTaskKind {

    /**
     * The role its task takes.
     *
     * @param work the work rules
     * @return the role, or null where they name none, so that no plan has such a task
     */
    @Nullable Role role(Work work);

    /**
     * What the work rules say of it.
     *
     * @param work the work rules
     * @return its rules
     */
    PlanTaskRules rules(Work work);

    /**
     * The key of its next Start.
     *
     * @param plan the plan's id
     * @return a key no task had before
     */
    String key(String plan);

    /**
     * What its Start is called with.
     *
     * @param project the project's name
     * @param plan the plan's id
     * @param name the plan's name
     * @param next the task to start
     * @param work the work rules
     * @return the order
     */
    PoreloStarts.Offer order(
            String project, String plan, String name, PlanDeputy.Current next, Work work);

    /**
     * Reads the tasks of this kind.
     *
     * @param work the work record
     * @return each plan's, by plan id; a plan that started none yet is not named
     */
    Map<String, PlanDeputy> kept(Snapshot work);

    /**
     * Replaces the tasks of this kind.
     *
     * @param work the work record
     * @param tasks each plan's, by plan id
     * @return the record with them, all else kept
     */
    Snapshot withKept(Snapshot work, Map<String, PlanDeputy> tasks);

    /**
     * Whether the person wants a plan to have one.
     *
     * @param task the plan's task as recorded
     * @return whether the plan is switched on for it; true for a kind nobody switches
     */
    default boolean on(final PlanDeputy task) {
        return true;
    }

    /**
     * Why the planner stopped a silent one.
     *
     * @return the reason its plan's event names
     */
    Reason silent();

    /**
     * What is said of one that does not go on.
     *
     * @return the words
     */
    PlanTaskWords words();

    /**
     * Reads the task of one plan.
     *
     * @param work the work record
     * @param plan the plan's id
     * @return its task, {@link PlanDeputy#NONE} where none was started yet
     */
    default PlanDeputy kept(final Snapshot work, final String plan) {
        return kept(work).getOrDefault(plan, PlanDeputy.NONE);
    }

    /**
     * Whether the rules name no role for it and have a fault, which may be what hides it.
     *
     * @param work the work rules
     * @return whether it may be hidden
     */
    default boolean hidden(final Work work) {
        return role(work) == null && !work.faults().isEmpty();
    }
}
