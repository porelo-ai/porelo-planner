package org.fuin.porelo.planner.app;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.fuin.porelo.planner.store.PlanningStore;
import org.jspecify.annotations.Nullable;

/** Makes the velocity samples a project's plan reads, read outside the work record's lock. */
@FunctionalInterface
interface PlanVelocities {

    /** No samples, so every 80th percentile end stays absent. */
    PlanVelocities NONE = (project, store) -> Map::of;

    /**
     * The samples of a project as it is opened.
     *
     * @param project the project's name
     * @param store its store
     * @return answers the samples by repository, then size, without waiting; null while none was
     *     read yet
     */
    Supplier<@Nullable Map<String, Map<String, List<Double>>>> of(
            String project, PlanningStore store);
}
