package org.fuin.porelo.planner.core.views;

import java.util.List;
import org.fuin.porelo.planner.core.Plans;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.store.PlanStore;
import org.jspecify.annotations.Nullable;

/** Reads the project's plan for its views, only when a query reads one of them. */
public interface PlanReads {

    /** A project that keeps no plan. */
    PlanReads NONE =
            new PlanReads() {
                @Override
                public @Nullable Plan plan() {
                    return null;
                }

                @Override
                public List<PlanEvent> events() {
                    return List.of();
                }
            };

    /**
     * The plan as last computed, as {@code getPlan} answers it.
     *
     * @return the plan, or null while the project never had one
     * @throws PlanStore.Unavailable when the plan's files cannot be read
     */
    @Nullable Plan plan();

    /**
     * Every event the plan's log keeps, in revision order.
     *
     * @return the events
     * @throws PlanStore.Unavailable when the plan's log cannot be read
     */
    List<PlanEvent> events();

    /**
     * The reads of a project's plans.
     *
     * @param plans the project's plans, or null when it keeps none
     * @return the reads
     */
    static PlanReads of(final @Nullable Plans plans) {
        if (plans == null) {
            return NONE;
        }
        return new PlanReads() {
            @Override
            public @Nullable Plan plan() {
                try {
                    return plans.plan();
                } catch (final UnsupportedOperationException none) {
                    return null;
                }
            }

            @Override
            public List<PlanEvent> events() {
                try {
                    return plans.kept();
                } catch (final UnsupportedOperationException none) {
                    return List.of();
                }
            }
        };
    }
}
