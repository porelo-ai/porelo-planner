package org.fuin.porelo.planner.app;

import java.util.Map;

/** Breaks the rule on the stores on purpose; only its test reads it. */
final class PlantedStoreUse {
    private PlantedStoreUse() {}

    static Object named() {
        return org.fuin.porelo.planner.store.tracker.TrackerStore.HOLD_BOUND;
    }

    static Object onlyAnswered() {
        return StoreConfiguration.gitProjects(Map.of());
    }
}
