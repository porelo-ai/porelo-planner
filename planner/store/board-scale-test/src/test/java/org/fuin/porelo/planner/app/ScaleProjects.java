package org.fuin.porelo.planner.app;

import java.util.Map;
import java.util.UUID;
import org.fuin.porelo.planner.core.ProjectRules;
import org.fuin.porelo.planner.core.features.FeatureHolder;
import org.fuin.porelo.planner.core.porelo.Installation;
import org.fuin.porelo.planner.store.PlanningStore;

/** Makes projects over one store for a measurement, with nothing kept on disk. */
public final class ScaleProjects {

    private ScaleProjects() {}

    /**
     * Makes the projects, each opened from the store given.
     *
     * @param store the store
     * @return the projects, their work told on the thread that tells
     */
    public static Projects of(final PlanningStore store) {
        final WorkRecord records = new WorkRecord(Map.of(), true);
        return new Projects(
                new TrackerProjects(
                        (project, repository, branch) -> new TrackerProjects.Opened(store),
                        records.files(),
                        new RunnerQueues(),
                        TrackerTells.atOnce()),
                (project, given) -> ProjectRules.NONE,
                records,
                PlanVelocities.NONE,
                Installation.READY,
                UUID.randomUUID().toString(),
                FeatureHolder.none(),
                null,
                Projects.WAIT);
    }
}
