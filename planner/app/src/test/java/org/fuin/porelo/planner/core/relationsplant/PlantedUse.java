package org.fuin.porelo.planner.core.relationsplant;

import org.fuin.porelo.planner.store.files.FilePlanStore;
import org.fuin.porelo.planted.Unlisted;

/**
 * Breaks the core's package rule on purpose: it uses a store implementation, which nests in the
 * store's interface package the core declares, and a package no module lists.
 */
public final class PlantedUse {

    private PlantedUse() {}

    /** Names both classes, so the bytecode depends on them. */
    public static String reach() {
        return FilePlanStore.class.getName() + new Unlisted();
    }
}
